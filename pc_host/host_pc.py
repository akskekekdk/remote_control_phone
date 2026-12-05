"""
원격조종 — Windows 미니PC 호스트.

폰 앱(A/조종기)이 지금 쓰는 그대로(신호 서버 + Cloudflare TURN + 방코드 + PIN)
이 PC에 접속해 화면을 보고 마우스/키보드로 조종한다.

폰 → PC 입력 매핑:
  - 탭            → 좌클릭
  - 길게 누르기   → 우클릭
  - 밀기(스와이프)→ 드래그(좌버튼 누른 채 이동)
  - 뒤로/홈/최근  → Esc / 윈도우키 / Alt+Tab
  - 볼륨 +/-      → 시스템 볼륨
  - 키보드(앱 자판)→ 글자 입력 / Enter·Backspace 등

실행: run.bat (처음 한 번은 자동으로 파이썬 패키지를 설치)
설정: config.ini (방코드·PIN·Cloudflare 키를 폰 앱과 똑같이)
"""

import asyncio
import concurrent.futures
import configparser
import fractions
import json
import os
import sys
import threading
import time

import requests

# 고해상도(DPI 배율) 모니터에서 캡처 픽셀과 커서 좌표를 일치시킨다(클릭 위치 정확).
if sys.platform == "win32":
    try:
        import ctypes
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)  # PER_MONITOR_AWARE
        except Exception:
            ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass

try:
    import numpy as np
    import mss
    from PIL import Image
    from aiortc import (
        RTCPeerConnection, RTCSessionDescription, RTCConfiguration,
        RTCIceServer, RTCIceCandidate, VideoStreamTrack,
    )
    from aiortc.sdp import candidate_from_sdp
    from av import VideoFrame
    import websockets
    from pynput.mouse import Button, Controller as Mouse
    from pynput.keyboard import Key, Controller as Keyboard
    from hangul import HangulComposer
    from capture import Capturer
    from convert import Converter
    import pacer
except Exception as e:  # noqa
    print("필요한 패키지가 없습니다. run.bat 로 실행하면 자동 설치됩니다.")
    print("수동 설치: pip install -r requirements.txt")
    print("원인:", e)
    sys.exit(1)


# GPU 인코딩(선택). 불러오기 실패해도 CPU 인코딩으로 계속 동작한다.
try:
    import gpu_encoder
except Exception as _e:  # noqa
    gpu_encoder = None
    print("[인코더] GPU 모듈을 불러오지 못해 CPU 로 진행:", _e)


def _selftest():
    """빌드 직후 CI 에서 exe 가 제대로 포장됐는지 확인한다(설정/네트워크/GPU 없이 동작). 실패하면 배포를 막는다."""
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    import av as _av
    import aiortc as _aiortc
    from aiortc.codecs.h264 import H264Encoder as _H264
    failed = []
    print(f"[selftest] av {_av.__version__} / aiortc {_aiortc.__version__} / frozen={getattr(sys, 'frozen', False)}")

    def check(name, fn, required):
        try:
            res = fn()
            print(f"[selftest] OK   {name}" + (f" ({res})" if res else ""))
        except Exception as e:  # noqa
            print(f"[selftest] {'FAIL' if required else 'INFO'} {name}: {type(e).__name__}: {e}")
            if required:
                failed.append(name)

    def _hangul():
        buf = []
        hc = HangulComposer(buf.append, lambda: buf.pop() if buf else None)
        for ch in "ㅎㅏㄴㄱㅡㄹ":
            hc.feed(ch)
        assert "".join(buf) == "한글", "".join(buf)

    def _cpu_encode():
        enc = _H264()
        f = _av.VideoFrame.from_ndarray(np.zeros((144, 256, 4), np.uint8), format="bgra").reformat(format="yuv420p")
        f.pts, f.time_base = 0, fractions.Fraction(1, 90000)
        pk, _ = enc.encode(f, True)
        assert pk, "인코딩 결과 없음"

    def _convert():
        f = _av.VideoFrame.from_ndarray(np.zeros((2160, 3840, 4), np.uint8), format="bgra").reformat(
            width=1366, height=768, format="yuv420p")
        assert (f.width, f.height) == (1366, 768)

    def _banded():
        import convert as _cv
        rng = np.random.default_rng(1)
        img = rng.integers(0, 256, (720, 1280, 4), dtype=np.uint8)
        pool = concurrent.futures.ThreadPoolExecutor(max_workers=3)
        for fmt in ("nv12", "yuv420p"):
            a = _cv.convert_single(img, 1280, 720, fmt)
            b = _cv.convert_banded(img, fmt, pool, 3)
            for pa, pb in zip(a.planes, b.planes):
                assert bytes(pa)[:pa.line_size * pa.height] == bytes(pb)[:pb.line_size * pb.height], fmt
        pool.shutdown()

    def _gpu_codec():
        _av.codec.Codec("h264_mf", "w")
        return "h264_mf 있음"

    def _dxcam():
        import dxcam  # noqa: F401
        return "import 가능"

    def _gpu_module():
        assert gpu_encoder is not None, "gpu_encoder 모듈 없음"

    check("한글 조합", _hangul, True)
    check("CPU H.264 인코딩", _cpu_encode, True)
    check("4K→1366 변환", _convert, True)
    check("병렬 변환 일치", _banded, True)
    check("pacer 모듈 포함", lambda: pacer.limit_keyframe_requests() or None, True)
    check("gpu_encoder 모듈 포함", _gpu_module, True)
    check("Capturer 모듈 포함", lambda: Capturer("mss") and None, True)
    check("h264_mf 코덱(GPU 인코더)", _gpu_codec, False)
    check("dxcam 모듈(GPU 캡처)", _dxcam, False)
    print("[selftest] " + ("실패: " + ", ".join(failed) if failed else "통과"))
    sys.exit(1 if failed else 0)


if "--selftest" in sys.argv:
    _selftest()


# 호스트 버전. pc_version.json 의 version 이 더 크면 자동 업데이트를 제안한다.
HOST_VERSION = 20
VERSION_URL = "https://raw.githubusercontent.com/akskekekdk/remote_control_phone/main/pc_host/pc_version.json"

# ---------------- 설정 읽기 ----------------
# PyInstaller 로 만든 exe(frozen)면 exe 가 있는 폴더, 아니면 이 스크립트 폴더에서 config.ini 를 찾는다.
if getattr(sys, "frozen", False):
    HERE = os.path.dirname(sys.executable)
else:
    HERE = os.path.dirname(os.path.abspath(__file__))
CFG_PATH = os.path.join(HERE, "config.ini")
CFG = configparser.ConfigParser()

_CFG_TEMPLATE = """; 원격조종 PC 호스트 설정 — 폰 앱과 "똑같이" 채우세요.
[signaling]
url = wss://rc-k7m2x9q3.onrender.com/ws
room =
pin =

[cloudflare]
key_id =
token =

[video]
; 폰에서 화질 설정이 오기 전(또는 못 받았을 때) 쓰는 시작값: 화면 긴 변(px)과 초당 프레임
start_dim = 1920
start_fps = 30
; 인코더: auto = GPU(AMD/NVIDIA/Intel) H.264 우선, 안 되면 CPU / software = CPU 만 사용
encoder = auto
; GPU 인코딩 최대 전송량(kbps). 실제 값은 폰에서 고른 화질 단계(0.8/2.5/5/9Mbps)를 따르되 이 값을 넘지 않음.
bitrate_kbps = 9000
; 폰 화질 단계별 최대 해상도(긴 변 px). 4K 화면을 확대해서 볼 때 글자 선명도를 정한다. 높일수록 선명하지만 무거움.
dim_saver = 1366
dim_standard = 1920
dim_fast = 2560
dim_ultra = 3840
; 화면 캡처: auto = DXGI(GPU, 빠름) 우선·안 되면 mss / mss = 항상 mss(CPU)
capture = auto
; 4K 변환에 쓸 쓰레드 수. 0 = 자동(CPU 코어 수, 최대 4), 1 = 병렬 끔
convert_threads = 0
"""

if not os.path.exists(CFG_PATH):
    try:
        with open(CFG_PATH, "w", encoding="utf-8") as f:
            f.write(_CFG_TEMPLATE)
        print(f"[설정] config.ini 를 새로 만들었습니다:\n  {CFG_PATH}")
        print("이 파일을 메모장으로 열어 방코드(room)·PIN·Cloudflare 값을 폰 앱과 똑같이 채운 뒤 다시 실행하세요.")
        input("엔터를 누르면 종료합니다...")
        sys.exit(0)
    except Exception as e:  # noqa
        print("config.ini 생성 실패:", e)

CFG.read(CFG_PATH, encoding="utf-8")

SIGNAL_URL = CFG.get("signaling", "url", fallback="wss://example.com/ws").strip()
ROOM = CFG.get("signaling", "room", fallback="").strip()
PIN = CFG.get("signaling", "pin", fallback="").strip()
CF_KEY = CFG.get("cloudflare", "key_id", fallback="").strip()
CF_TOKEN = CFG.get("cloudflare", "token", fallback="").strip()
MAX_DIM = CFG.getint("video", "start_dim", fallback=1920)
FPS = CFG.getint("video", "start_fps", fallback=30)
ENCODER = CFG.get("video", "encoder", fallback="auto").strip().lower()
BITRATE_KBPS = CFG.getint("video", "bitrate_kbps", fallback=9000)
# 폰 화질 단계(데이터절약/표준/고속/초고속)별 화면 긴 변 최대 해상도(px). 글자를 확대해서 볼 땐 키운다.
DIM_TIERS = [CFG.getint("video", k, fallback=v) for k, v in
             (("dim_saver", 1366), ("dim_standard", 1920), ("dim_fast", 2560), ("dim_ultra", 3840))]
CAPTURE = CFG.get("video", "capture", fallback="auto").strip().lower()
CAP_TIMEOUT = 3.0   # 초: 캡처 한 장이 이보다 오래 걸리면 멈춘 것으로 보고 쓰레드를 바꿈
CAPTURER = Capturer(CAPTURE)   # 캡처 전용 쓰레드 1개를 모든 접속이 공유
CONVERTER = Converter(CFG.getint("video", "convert_threads", fallback=0))   # 0 = 자동(코어 수, 최대 4)
CONV_EXEC = concurrent.futures.ThreadPoolExecutor(max_workers=1, thread_name_prefix="convert-main")

if not ROOM or not PIN:
    print("config.ini 의 room(방코드) 과 pin 을 폰 앱과 똑같이 채워주세요.")
    sys.exit(1)


# ---------------- ICE 서버 (Cloudflare TURN + STUN) ----------------
def build_ice_servers():
    servers = [RTCIceServer(urls=["stun:stun.l.google.com:19302"])]
    if CF_KEY and CF_TOKEN:
        data = None
        for path in ("generate-ice-servers", "generate"):
            try:
                url = f"https://rtc.live.cloudflare.com/v1/turn/keys/{CF_KEY}/credentials/{path}"
                r = requests.post(url, headers={"Authorization": f"Bearer {CF_TOKEN}"},
                                  json={"ttl": 86400}, timeout=12)
                if r.ok:
                    data = r.json()
                    break
                else:
                    print(f"[ICE] Cloudflare {path} HTTP {r.status_code}")
            except Exception as e:  # noqa
                print(f"[ICE] Cloudflare {path} 오류: {e}")
        if data is not None:
            try:
                for ice in data.get("iceServers", []):
                    urls = ice.get("urls")
                    urls = urls if isinstance(urls, list) else [urls]
                    stun = [u for u in urls if u.startswith("stun:")]
                    turn = [u for u in urls if u.startswith(("turn:", "turns:"))]
                    if stun:
                        servers.append(RTCIceServer(urls=stun))
                    if turn:
                        servers.append(RTCIceServer(
                            urls=turn,
                            username=ice.get("username", ""),
                            credential=ice.get("credential", ""),
                        ))
                print(f"[ICE] Cloudflare TURN OK ({len(data.get('iceServers', []))})")
            except Exception as e:  # noqa
                print(f"[ICE] Cloudflare 응답 파싱 오류: {e} — STUN 만 사용")
        else:
            print("[ICE] Cloudflare 발급 실패 — STUN 만 사용")
    else:
        print("[ICE] Cloudflare 키 없음 — STUN 만 사용(같은 망/포트개방에서만 연결될 수 있음)")
    return servers


# ---------------- 화면 캡처 트랙 ----------------
class ScreenTrack(VideoStreamTrack):
    def __init__(self, max_dim, fps):
        super().__init__()
        self.max_dim = max_dim
        self.fps = max(5, min(60, fps))
        self.crop = None  # (x,y,w,h) 0~1, None=전체
        self._start = time.monotonic()
        self._next = time.monotonic()
        self._task = None              # 미리 캡처해 두는 다음 프레임
        self._raw_task = None          # 미리 캡처해 두는 다음 화면(1단계)
        self._avg_cap = 0.02           # 최근 캡처 평균 소요(초)
        self._avg_conv = 0.02          # 최근 변환 평균 소요(초)
        self._st_t0 = time.monotonic()
        self._st_n = 0
        self._st_cap = 0.0
        self._st_conv = 0.0
        self._st_first = True
        self._seen_size = None
        self.quality_set = False       # 폰에서 화질 설정을 받았는지(진단용)
        # 주 모니터 좌표(입력 매핑에 사용)
        with mss.mss() as s:
            self.mon = dict(s.monitors[1])

    def set_quality(self, max_dim, fps):
        self.quality_set = True
        if max_dim:
            self.max_dim = max_dim
        if fps:
            self.fps = max(5, min(60, fps))

    def set_crop(self, x, y, w, h):
        full = x <= 0 and y <= 0 and w >= 1 and h >= 1
        self.crop = None if full else (
            max(0.0, min(0.98, x)), max(0.0, min(0.98, y)),
            max(0.02, min(1.0, w)), max(0.02, min(1.0, h)))

    def _capture(self):
        """1단계(캡처 쓰레드): 화면을 BGRA 로 가져와 선택 영역만 잘라냄."""
        t0 = time.perf_counter()
        img = CAPTURER.grab(self.mon)  # BGRA
        sz = (img.shape[1], img.shape[0])
        if sz != self._seen_size:      # 해상도가 바뀜 → 마우스 좌표 변환용 모니터 정보 갱신
            self._seen_size = sz
            try:
                with mss.mss() as s:
                    self.mon = dict(s.monitors[1])
                print(f"[화면] 해상도 변경 {sz[0]}x{sz[1]}")
            except Exception:
                pass
        c = self.crop
        if c:
            H, W = img.shape[0], img.shape[1]
            cw = max(2, int(c[2] * W)); ch = max(2, int(c[3] * H))
            x0 = min(int(c[0] * W), W - cw); y0 = min(int(c[1] * H), H - ch)
            img = np.ascontiguousarray(img[y0:y0 + ch, x0:x0 + cw])
        return img, time.perf_counter() - t0

    def _convert(self, img):
        """2단계(변환 쓰레드): 목표 크기·형식으로 변환. 원본 크기면 여러 코어로 나눠서 변환."""
        t0 = time.perf_counter()
        h, w = img.shape[0], img.shape[1]
        m = max(w, h)
        scale = self.max_dim / m if (self.max_dim and m > self.max_dim) else 1.0
        nw = max(2, (int(w * scale) // 2) * 2)
        nh = max(2, (int(h * scale) // 2) * 2)
        fmt = gpu_encoder.frame_format() if gpu_encoder else "yuv420p"   # GPU 인코더가 바로 받는 형식(NV12)
        frame = CONVERTER.convert(img, nw, nh, fmt)
        return frame, time.perf_counter() - t0

    async def _next_raw(self):
        # 다음 프레임이 나갈 시각에 맞춰 캡처 시작 시점을 정한다(캡처+변환 소요만큼 앞당김).
        # 밀려 있을 땐(느린 화면) 기다리지 않고 바로 시작한다.
        delay = (self._next + 1.0 / self.fps) - self._avg_cap - self._avg_conv - time.monotonic()
        if delay > 0:
            await asyncio.sleep(delay)
        loop = asyncio.get_running_loop()
        fut = loop.run_in_executor(CAPTURER.exec, self._capture)
        try:
            img, tc = await asyncio.wait_for(asyncio.shield(fut), CAP_TIMEOUT)
        except asyncio.TimeoutError:
            fut.add_done_callback(lambda f: f.cancelled() or f.exception())   # 버린 작업의 오류는 무시
            print(f"[캡처] {CAP_TIMEOUT:.0f}초 넘게 응답 없음(해상도 전환 중?) → mss 로 이어서 진행")
            ex = CAPTURER.abandon()
            img, tc = await loop.run_in_executor(ex, self._capture)
        self._avg_cap = self._avg_cap * 0.8 + tc * 0.2
        self._st_cap += tc
        return img

    async def _prefetch(self):
        # 캡처(1단계)와 변환(2단계)을 파이프라인으로 겹친다:
        #  이 프레임을 변환하는 동안 다음 프레임 캡처가 이미 진행 중이라 한 단계씩 차례로 하는 것보다 빠르다.
        if self._raw_task is None:
            self._raw_task = asyncio.ensure_future(self._next_raw())
        img = await self._raw_task
        self._raw_task = asyncio.ensure_future(self._next_raw())
        loop = asyncio.get_running_loop()
        frame, tv = await loop.run_in_executor(CONV_EXEC, self._convert, img)
        self._avg_conv = self._avg_conv * 0.8 + tv * 0.2
        self._st_conv += tv
        return frame

    def _report(self):
        self._st_n += 1
        dt = time.monotonic() - self._st_t0
        if dt < (5 if self._st_first else 10):
            return
        fps = self._st_n / dt
        if self._st_first or fps < self.fps * 0.9:   # 처음 한 번, 이후엔 목표보다 느릴 때만 알림
            enc = gpu_encoder.take_stats() if gpu_encoder else None
            enc_txt = f" + 인코딩 {enc:.0f}ms" if enc is not None else ""
            print(f"[성능] {CAPTURER.backend} 캡처 {self._st_cap / self._st_n * 1000:.0f}ms"
                  f" + 변환 {self._st_conv / self._st_n * 1000:.0f}ms{enc_txt}"
                  f" → 실제 {fps:.0f}fps (목표 {self.fps}fps, {self.max_dim}px)")
            if self._st_first and not self.quality_set:
                print("[화질] 폰에서 화질 설정을 아직 받지 못했어요 → 시작값 사용 "
                      "(폰의 화질 버튼을 한 번 눌러 보세요)")
        self._st_first = False
        self._st_t0 = time.monotonic()
        self._st_n = 0
        self._st_cap = self._st_conv = 0.0

    async def recv(self):
        if self._task is None:
            self._task = asyncio.ensure_future(self._prefetch())
        frame = await self._task

        wait = self._next - time.monotonic()
        if wait > 0:
            await asyncio.sleep(wait)
        self._next = max(self._next + 1.0 / self.fps, time.monotonic())
        # 다음 프레임 캡처를 바로 시작 → 이 프레임을 인코딩·전송하는 동안 병렬로 진행
        self._task = asyncio.ensure_future(self._prefetch())

        frame.pts = int((time.monotonic() - self._start) * 90000)
        frame.time_base = fractions.Fraction(1, 90000)
        self._report()
        return frame

    def stop(self):
        for name in ("_task", "_raw_task"):
            t = getattr(self, name, None)
            setattr(self, name, None)
            if t is not None and not t.done():
                t.cancel()
        super().stop()


# ---------------- 입력 주입 ----------------
mouse = Mouse()
kbd = Keyboard()
# 폰이 한글을 자모(ㅎ,ㅏ,ㄴ)로 하나씩 보내므로 PC 에서 음절(한)로 조합한다.
hangul = HangulComposer(kbd.type, lambda: kbd.tap(Key.backspace))

VK = {
    "enter": Key.enter, "back": Key.backspace, "tab": Key.tab, "esc": Key.esc,
    "space": Key.space, "up": Key.up, "down": Key.down, "left": Key.left,
    "right": Key.right, "home": Key.home, "end": Key.end, "del": Key.delete,
}


def to_px(nx, ny, mon, crop=None):
    # 크롭 중이면 A가 보는 좌표(선택 영역 기준)를 전체 화면 좌표로 환산
    cx, cy, cw, ch = crop if crop else (0.0, 0.0, 1.0, 1.0)
    x = mon["left"] + (cx + nx * cw) * mon["width"]
    y = mon["top"] + (cy + ny * ch) * mon["height"]
    return int(x), int(y)


def do_drag(sx, sy, ex, ey, dur_ms):
    mouse.position = (sx, sy)
    mouse.press(Button.left)
    steps = max(2, int(dur_ms / 15))
    for i in range(1, steps + 1):
        t = i / steps
        mouse.position = (int(sx + (ex - sx) * t), int(sy + (ey - sy) * t))
        time.sleep(dur_ms / 1000.0 / steps)
    mouse.release(Button.left)


def handle_input(msg, track, loop):
    """데이터채널 수신(JSON) → 실제 입력. 블로킹이라 실행기 스레드에서 호출됨."""
    try:
        o = json.loads(msg)
    except Exception:
        return
    t = o.get("t")
    mon = track.mon
    cr = track.crop
    if t not in ("text", "vkey"):
        hangul.reset()  # 마우스/기능키 등 다른 입력이 끼면 한글 조합을 끝낸다
    if t == "tap":
        mouse.position = to_px(o["x"], o["y"], mon, cr)
        mouse.click(Button.left, 1)
    elif t == "long":
        mouse.position = to_px(o["x"], o["y"], mon, cr)
        mouse.click(Button.right, 1)
    elif t == "swipe":
        sx, sy = to_px(o["x1"], o["y1"], mon, cr)
        ex, ey = to_px(o["x2"], o["y2"], mon, cr)
        do_drag(sx, sy, ex, ey, int(o.get("d", 200)))
    elif t == "key":
        k = o.get("k")
        if k == 0:
            kbd.tap(Key.esc)
        elif k == 1:
            kbd.tap(Key.cmd)  # 윈도우 키
        elif k == 2:
            with kbd.pressed(Key.alt):
                kbd.tap(Key.tab)
        elif k == 3:
            kbd.tap(Key.media_volume_up)
        elif k == 4:
            kbd.tap(Key.media_volume_down)
    elif t == "text":
        for ch in o.get("s", ""):
            hangul.feed(ch)
    elif t == "vkey":
        name = o.get("k", "")
        if name == "back":
            hangul.backspace()
        else:
            hangul.reset()
            key = VK.get(name)
            if key:
                kbd.tap(key)
    elif t == "crop":
        track.set_crop(float(o.get("x", 0)), float(o.get("y", 0)),
                       float(o.get("w", 1)), float(o.get("h", 1)))
        print(f"[영역] crop={track.crop}")
    elif t == "quality":
        # 전송량 단계 → 해상도/프레임으로 반영 (대략)
        br = int(o.get("bitrate", 2_500_000))
        fps = int(o.get("fps", 20))
        tier = 0 if br <= 1_000_000 else (1 if br <= 3_000_000 else (2 if br <= 6_000_000 else 3))
        max_dim = DIM_TIERS[tier]
        track.set_quality(max_dim, min(fps, 30))
        if gpu_encoder and ENCODER != "software":
            gpu_encoder.set_cap(br)   # GPU 인코딩 전송량을 폰에서 고른 화질에 맞춤
        print(f"[화질] {max_dim}px / {min(fps,30)}fps / {br // 1000}kbps")


# ---------------- WebRTC/신호 ----------------
class Session:
    def __init__(self, ice_servers):
        self.ice_servers = ice_servers
        self.ice_time = time.monotonic()
        self.pc = None
        self.track = None
        self.channel = None
        self.pending_candidates = []
        self.input_exec = concurrent.futures.ThreadPoolExecutor(max_workers=1)

    async def close_pc(self, background=False):
        # 닫을 대상을 먼저 '따로' 빼고 self 를 비운다(중간에 await 없음).
        # 닫는 동안 다른 호출(끊김 핸들러 등)이 끼어들어도, 그 사이 새로 만든 연결을 지우지 않는다.
        pc, self.pc = self.pc, None
        channel, self.channel = self.channel, None
        track, self.track = self.track, None
        self.pending_candidates = []
        if track is not None:
            try:
                track.stop()  # 미리 캡처 중인 작업부터 취소 (캡처 쓰레드는 공유라 닫지 않음)
            except Exception:
                pass
        if channel is not None:
            try:
                channel.close()
            except Exception:
                pass

        async def _close():
            # 폰 앱이 갑자기 꺼진(업데이트 등) 연결은 닫는 데 오래 걸리거나 멈출 수 있어 시간을 제한한다.
            try:
                await asyncio.wait_for(pc.close(), 5)
            except Exception:
                pass

        if pc is not None:
            if background:
                asyncio.ensure_future(_close())   # 기다리지 않고 새 접속을 바로 진행
            else:
                await _close()

    async def refresh_ice(self, loop):
        """Cloudflare TURN 인증은 24시간짜리라, 오래 켜 두면 만료된다. 6시간 지나면 새로 받는다."""
        if time.monotonic() - self.ice_time < 6 * 3600:
            return
        try:
            new = await loop.run_in_executor(None, build_ice_servers)
        except Exception as e:  # noqa
            print("[ICE] 갱신 실패(이전 값 유지):", e)
            new = []
        if any(getattr(sv, "username", None) for sv in new):
            self.ice_servers = new
            self.ice_time = time.monotonic()
            print("[ICE] TURN 인증 갱신 완료")
        else:
            self.ice_time = time.monotonic() - 5.5 * 3600  # 30분 뒤 다시 시도

    async def start(self, ws, loop):
        await self.close_pc(background=True)
        if CAPTURER.stuck():                      # 이전 접속에서 캡처가 멈춰 있었다면 새 쓰레드로 갈아탐
            print("[캡처] 이전 캡처가 멈춰 있어 새로 시작합니다")
            CAPTURER.abandon()
        await self.refresh_ice(loop)
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=self.ice_servers))
        self.track = ScreenTrack(MAX_DIM, FPS)
        self.pc.addTrack(self.track)
        try:
            for snd in self.pc.getSenders():
                if gpu_encoder:
                    pacer.pace(snd.transport, gpu_encoder.current_bitrate)   # 패킷을 고르게 전송(유실 방지)
        except Exception as e:  # noqa
            print("[전송] 페이싱 설정 실패(기본 전송):", e)
        if gpu_encoder and ENCODER != "software":
            try:
                gpu_encoder.prefer_h264(self.pc)  # H.264 를 앞에 둬야 GPU 인코더가 쓰인다
            except Exception as e:  # noqa
                print("[인코더] H.264 우선 설정 실패(기본 코덱 사용):", e)
        self.channel = self.pc.createDataChannel("input")

        track = self.track

        @self.channel.on("message")
        def on_message(message):
            if isinstance(message, bytes):
                try:
                    message = message.decode("utf-8")
                except Exception:
                    return
            loop.run_in_executor(self.input_exec, handle_input, message, track, loop)

        this_pc = self.pc

        @this_pc.on("connectionstatechange")
        async def on_state():
            print(f"[PC] 연결상태: {this_pc.connectionState}")
            if this_pc.connectionState == "connected" and gpu_encoder and ENCODER != "software":
                asyncio.ensure_future(self._loss_loop(this_pc))
            # 끊긴 연결은 즉시 정리 (남은 SCTP 태스크 경고 방지). 이미 새 pc로 교체됐으면 건드리지 않음.
            if this_pc.connectionState in ("failed", "closed") and self.pc is this_pc:
                await self.close_pc()

        offer = await self.pc.createOffer()
        await self.pc.setLocalDescription(offer)
        await ws.send(json.dumps({"type": "offer", "sdp": self.pc.localDescription.sdp}))
        print("[신호] offer 전송 — 폰의 응답 대기")

    async def _loss_loop(self, pc):
        """2초마다 폰이 보고한 영상 손실률을 읽어 전송량을 맞춘다."""
        while self.pc is pc and pc.connectionState == "connected":
            await asyncio.sleep(2)
            try:
                fl = None
                for st in (await pc.getStats()).values():
                    if getattr(st, "type", "") == "remote-inbound-rtp" and getattr(st, "kind", "video") == "video":
                        fl = float(st.fractionLost)
                        if fl > 1.0:
                            fl /= 256.0        # aiortc 는 0~255 정수로 줌
                if fl is None:
                    continue
                ch = gpu_encoder.adapt_to_loss(fl)
                if ch:
                    print(f"[전송] 손실 {fl * 100:.0f}% → 목표 {ch[0]}kbps → {ch[1]}kbps")
            except Exception:
                pass

    async def on_answer(self, sdp):
        if not self.pc:
            return
        await self.pc.setRemoteDescription(RTCSessionDescription(sdp=sdp, type="answer"))
        for c in self.pending_candidates:
            try:
                await self.pc.addIceCandidate(c)
            except Exception:
                pass
        self.pending_candidates = []

    async def on_candidate(self, cand, mid, mline):
        if not cand:
            return
        s = cand[len("candidate:"):] if cand.startswith("candidate:") else cand
        try:
            ic = candidate_from_sdp(s)
            ic.sdpMid = mid
            ic.sdpMLineIndex = mline
        except Exception as e:  # noqa
            print("[신호] candidate 파싱 실패:", e)
            return
        if self.pc and self.pc.remoteDescription:
            try:
                await self.pc.addIceCandidate(ic)
            except Exception:
                pass
        else:
            self.pending_candidates.append(ic)


async def run():
    ice_servers = build_ice_servers()
    session = Session(ice_servers)
    loop = asyncio.get_event_loop()

    # 연결 종료 직후 aiortc SCTP 백그라운드 태스크의 무해한 ConnectionError 로그 숨김
    def _quiet_handler(lp, ctx):
        if isinstance(ctx.get("exception"), ConnectionError):
            return
        lp.default_exception_handler(ctx)
    loop.set_exception_handler(_quiet_handler)

    print(f"[시작] v{HOST_VERSION}  방코드={ROOM}  PIN 설정됨  신호서버={SIGNAL_URL}")
    print("폰 앱에서 같은 방코드/PIN 으로 '인터넷'으로 접속하세요. (Ctrl+C 로 종료)")

    while True:
        try:
            async with websockets.connect(SIGNAL_URL, max_size=None) as ws:
                await ws.send(json.dumps({"type": "join", "room": ROOM, "role": "host"}))
                print("[신호] 서버 연결됨, 방 참가")
                async for raw in ws:
                    try:
                        o = json.loads(raw)
                    except Exception:
                        continue
                    typ = o.get("type")
                    if typ == "auth":
                        if o.get("pin", "") != PIN:
                            print("[보안] PIN 불일치 — 접속 거부")
                            await ws.send(json.dumps({"type": "auth-fail"}))
                        else:
                            print("[보안] PIN 확인 — 세션 시작")
                            await session.start(ws, loop)
                    elif typ == "answer":
                        await session.on_answer(o.get("sdp", ""))
                    elif typ == "candidate":
                        await session.on_candidate(
                            o.get("candidate", ""), o.get("sdpMid"),
                            int(o.get("sdpMLineIndex", 0)))
                    elif typ == "peer-left":
                        print("[신호] 폰이 나감")
                    elif typ == "error":
                        print("[신호] 서버 오류:", o.get("message"))
        except Exception as e:  # noqa
            print(f"[신호] 연결 끊김: {e} — 3초 후 재접속")
        await session.close_pc()
        await asyncio.sleep(3)


UPDATED_FLAG = os.path.join(HERE, ".updated")


def show_updated_notice():
    """업데이트 직후 재시작된 경우 안내 문구를 보여준다."""
    try:
        if os.path.exists(UPDATED_FLAG):
            with open(UPDATED_FLAG, encoding="utf-8") as f:
                ver = f.read().strip()
            os.remove(UPDATED_FLAG)
            print("=" * 40)
            print(f" 업데이트 완료! v{ver} 버전으로 업데이트되었습니다.")
            print("=" * 40 + "\n")
    except Exception:
        pass


def check_update():
    """exe(frozen)로 실행 중일 때, 새 버전이 있으면 받아서 교체·재시작한다."""
    if not getattr(sys, "frozen", False):
        return  # 파이썬으로 실행 중이면 git 으로 갱신
    try:
        r = requests.get(VERSION_URL, timeout=10)
        if not r.ok:
            return
        info = r.json()
        latest = int(info.get("version", 0))
        exe_url = info.get("url", "")
        if latest <= HOST_VERSION or not exe_url:
            return
        print(f"\n새 버전 v{latest} 이 있습니다 (현재 v{HOST_VERSION}).")
        print("자동으로 업데이트합니다.")
        exe_path = sys.executable
        new_path = os.path.join(HERE, "host_pc.new.exe")
        print("내려받는 중...")
        with requests.get(exe_url, stream=True, timeout=180) as dl:
            dl.raise_for_status()
            with open(new_path, "wb") as f:
                for chunk in dl.iter_content(1 << 16):
                    if chunk:
                        f.write(chunk)
        if os.path.getsize(new_path) < 1_000_000:  # 비정상적으로 작으면 실패로 간주
            os.remove(new_path)
            raise RuntimeError("내려받은 파일이 올바르지 않습니다")
        # 재시작 후 "업데이트됐다"고 알리기 위한 표시
        with open(UPDATED_FLAG, "w", encoding="utf-8") as f:
            f.write(str(latest))
        bat = os.path.join(HERE, "_update.bat")
        with open(bat, "w", encoding="utf-8") as f:
            f.write(
                "@echo off\r\n"
                "timeout /t 2 /nobreak >nul\r\n"
                f'move /y "{new_path}" "{exe_path}" >nul\r\n'
                f'start "" "{exe_path}"\r\n'
                'del "%~f0"\r\n'
            )
        print("업데이트를 적용하고 재시작합니다...")
        import subprocess
        subprocess.Popen(["cmd", "/c", bat], creationflags=0x00000008)  # DETACHED_PROCESS
        sys.exit(0)
    except Exception as e:  # noqa
        print("업데이트 확인 실패(그대로 실행):", e)


if __name__ == "__main__":
    try:
        print(f"원격조종 PC 호스트 v{HOST_VERSION}")
        show_updated_notice()
        if gpu_encoder and ENCODER != "software":
            gpu_encoder.install(BITRATE_KBPS)
            pacer.limit_keyframe_requests()
            pacer.enable_fine_timer()
        else:
            print("[인코더] CPU 인코딩(software)")
        check_update()
        asyncio.run(run())
    except KeyboardInterrupt:
        print("\n종료합니다.")
