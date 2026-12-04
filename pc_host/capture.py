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

    # ---- dxcam ----
    def _dx_init(self, mon):
        try:
            import dxcam
            cam = dxcam.create(output_color="BGRA")
            if cam is None:
                raise RuntimeError("dxcam.create 실패")
            w, h = getattr(cam, "width", None), getattr(cam, "height", None)
            if w and h and (w != mon["width"] or h != mon["height"]):
                raise RuntimeError(
                    f"주 모니터와 해상도가 달라 사용 안 함 ({w}x{h} vs {mon['width']}x{mon['height']})")
            frame = None
            for _ in range(20):           # 화면이 안 바뀌면 None 이 올 수 있어 잠시 재시도
                frame = cam.grab()
                if frame is not None:
                    break
                time.sleep(0.05)
            if frame is None or frame.ndim != 3 or frame.shape[2] != 4:
                raise RuntimeError("첫 프레임을 받지 못함")
            self._cam, self._last = cam, frame
            self.backend = "dxgi"
            print("[캡처] DXGI(GPU) 캡처 사용")
        except Exception as e:  # noqa
            self._dx_fail(e)

    def _dx_fail(self, err):
        if self._cam is not None:
            try:
                self._cam.release()
            except Exception:
                pass
        self._cam = None
        self._last = None
        self.backend = "mss"
        self._retry_at = time.monotonic() + RETRY_SEC
        if not self._warned:             # 같은 안내가 반복되지 않게 첫 번째만 출력
            self._warned = True
            print(f"[캡처] DXGI 사용 불가 → mss(CPU) 로 진행 ({err})")

    # ---- 공통 ----
    def grab(self, mon):
        """BGRA ndarray(H,W,4) 한 장. 캡처 쓰레드에서 호출."""
        if (self.prefer != "mss" and self._cam is None
                and time.monotonic() >= self._retry_at):
            self._dx_init(mon)
        if self._cam is not None:
            try:
                f = self._cam.grab()
                if f is None:             # 화면이 안 바뀜 → 직전 프레임 재사용
                    f = self._last
                else:
                    self._last = f
                if f is not None:
                    return f
            except Exception as e:  # noqa
                self._dx_fail(e)
        return self._grab_mss()

    def _grab_mss(self):
        sct = getattr(self._tl, "sct", None)
        if sct is None:
            import mss
            sct = self._tl.sct = mss.mss()
        return np.asarray(sct.grab(sct.monitors[1]))   # BGRA (복사 없이 보기만)
