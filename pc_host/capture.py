"""
화면 캡처 백엔드.

 - dxgi : dxcam (DXGI Desktop Duplication, GPU). 4K 에서도 매우 빠름. 우선 사용.
 - mss  : GDI BitBlt (CPU). 4K 에서는 프레임당 수십~백 ms 로 느려서 끊김의 주원인.

dxcam 을 못 쓰는 환경(원격 데스크톱, 화면 잠금, 드라이버 문제 등)이면 mss 로 자동 복귀하고,
일정 시간 뒤 다시 dxcam 을 시도한다. 모든 캡처는 전용 쓰레드 1개(self.exec)에서 한다.
"""

import concurrent.futures
import threading
import time

import numpy as np

RETRY_SEC = 120
STALL_SEC = 3.0      # dxcam 이 이 시간 동안 '변화 없음'만 돌려주면 정말 정지인지 확인
RESET_GAP = 30.0     # 재초기화 사이 최소 간격
RETRY_MIN = 3.0      # dxcam 재시도 간격: 처음엔 빨리(해상도 전환 직후 등), 계속 실패하면 RETRY_SEC 까지 늘림


class Capturer:
    def __init__(self, prefer="auto"):
        self.prefer = prefer              # "auto" | "mss"
        self.exec = concurrent.futures.ThreadPoolExecutor(
            max_workers=1, thread_name_prefix="capture")
        self.backend = "mss"
        self._tl = threading.local()
        self._cam = None
        self._last = None
        self._retry_at = 0.0
        self._warned = False
        self._fail_n = 0
        self._last_err = None
        self._none_since = None
        self._busy_since = None
        self._reset_ok_at = 0.0

    # ---- dxcam ----
    def _dx_init(self, mon):
        try:
            import dxcam
            if self._fail_n:
                self._reset_dxcam_factory(dxcam)
            cam = dxcam.create(output_color="BGRA")
            if cam is None:
                raise RuntimeError("dxcam.create 실패")
            frame = None
            for _ in range(40):           # 화면이 안 바뀌거나 해상도 전환 직후면 None 이 올 수 있어 잠시 재시도(최대 2초)
                frame = cam.grab()
                if frame is not None:
                    break
                time.sleep(0.05)
            if frame is None or frame.ndim != 3 or frame.shape[2] != 4:
                raise RuntimeError("첫 프레임을 받지 못함")
            if (frame.shape[1], frame.shape[0]) != (mon["width"], mon["height"]):
                raise RuntimeError(
                    f"주 모니터와 해상도가 달라 사용 안 함 ({frame.shape[1]}x{frame.shape[0]} vs {mon['width']}x{mon['height']})")
            self._cam, self._last = cam, frame
            self.backend = "dxgi"
            self._fail_n = 0
            print("[캡처] DXGI(GPU) 캡처 사용")
        except Exception as e:  # noqa
            self._dx_fail(e)

    @staticmethod
    def _reset_dxcam_factory(dxcam):
        """dxcam 은 처음 한 번 조사한 모니터 목록을 계속 쓴다. 해상도/모니터 구성이 바뀐 뒤엔 새로 조사하게 만든다."""
        try:
            old = getattr(dxcam, "__factory", None)
            if old is not None:
                try:
                    old.clean_up()
                except Exception:
                    pass
                type(old)._instances.pop(type(old), None)
                setattr(dxcam, "__factory", type(old)())
        except Exception:
            pass

    def _dx_fail(self, err):
        if self._cam is not None:
            try:
                self._cam.release()
            except Exception:
                pass
        self._cam = None
        self._last = None
        self.backend = "mss"
        self._fail_n += 1
        self._retry_at = time.monotonic() + min(RETRY_SEC, RETRY_MIN * 2 ** (self._fail_n - 1))
        if not self._warned:
            self._warned = True
            print(f"[캡처] DXGI 사용 불가 → mss(CPU) 로 진행 ({err})")
        elif err != self._last_err:      # 사유가 바뀔 때만 추가 안내(재시도 간격이 늘어나 도배되진 않음)
            print(f"[캡처] DXGI 재시도 실패 ({err})")
        self._last_err = err

    # ---- 공통 ----
    def stuck(self, sec=3.0):
        """캡처 쓰레드가 한 장을 sec 초 넘게 못 끝내고 있는가."""
        t = self._busy_since
        return t is not None and time.monotonic() - t > sec

    def grab(self, mon):
        """BGRA ndarray(H,W,4) 한 장. 캡처 쓰레드에서 호출."""
        self._busy_since = time.monotonic()
        try:
            return self._grab(mon)
        finally:
            self._busy_since = None

    def _grab(self, mon):
        if (self.prefer != "mss" and self._cam is None
                and time.monotonic() >= self._retry_at):
            self._dx_init(mon)
        if self._cam is not None:
            try:
                f = self._cam.grab()
                if f is None:             # 화면이 안 바뀜 → 직전 프레임 재사용
                    f = self._stalled_check()
                else:
                    self._none_since = None
                    self._last = f
                if f is not None:
                    return f
            except Exception as e:  # noqa
                self._dx_fail(e)
        return self._grab_mss()

    def abandon(self):
        """캡처 쓰레드가 dxcam 안에서 멈춰 돌아오지 않을 때: 그 쓰레드는 버리고 새 쓰레드로 mss 캡처를 이어간다.
        (해상도 전환 중 dxcam 복구가 오래 걸리면 영상이 한 장도 못 나가 폰이 포기하는 문제 대비)"""
        old = self.exec
        self.exec = concurrent.futures.ThreadPoolExecutor(max_workers=1, thread_name_prefix="capture")
        try:
            old.shutdown(wait=False)
        except Exception:
            pass
        self._cam = None          # 멈춘 쓰레드가 쥔 dxcam 은 건드리지 않고 버림(나중에 새로 만듦)
        self._last = None
        self.backend = "mss"
        self._fail_n += 1
        self._retry_at = time.monotonic() + RETRY_MIN
        self._none_since = None
        return self.exec

    def _stalled_check(self):
        """dxcam 이 계속 '변화 없음'만 돌려줄 때: 진짜 정지 화면인지, dxcam 이 멈춘 건지 mss 로 한 번 확인한다.
        (더미 플러그/해상도 변경/화면 전환 뒤에 dxcam 이 멈춰 검은 화면·0fps 가 되는 경우 대비)"""
        now = time.monotonic()
        if self._none_since is None:
            self._none_since = now
            return self._last
        if now - self._none_since < STALL_SEC or now < self._reset_ok_at:
            return self._last
        self._none_since = now           # 다음 확인은 STALL_SEC 뒤
        try:
            chk = self._grab_mss()
        except Exception:
            return self._last
        last = self._last
        same = (last is not None and chk.shape == last.shape and
                np.count_nonzero(np.abs(chk[::16, ::16, :3].astype(np.int16)
                                        - last[::16, ::16, :3]) > 8) < 0.01 * chk[::16, ::16, 0].size)
        if same:
            return last
        print("[캡처] 화면이 바뀌었는데 DXGI 가 멈춤 → DXGI 다시 시작")
        self._reset_ok_at = now + RESET_GAP
        self._warned, self._last_err = True, "멈춤 감지"   # '사용 불가' 안내는 내지 않음
        self._dx_fail("멈춤 감지")
        self._retry_at = 0.0
        return chk

    def _grab_mss(self):
        sct = getattr(self._tl, "sct", None)
        if sct is None:
            import mss
            sct = self._tl.sct = mss.mss()
        return np.asarray(sct.grab(sct.monitors[1]))   # BGRA (복사 없이 보기만)
