"""
GPU(H.264) 인코딩 — AMD Radeon 등.

aiortc 는 기본으로 CPU(libx264/VP8)로 인코딩한다. 4K 같은 큰 화면에선 CPU 가 병목이 되어
렉이 생기므로, Windows 내장 Media Foundation 인코더(h264_mf)로 GPU 를 쓰게 한다.
(PyAV 의 Windows 빌드에는 h264_amf/nvenc 가 없지만 h264_mf 는 있고,
 AMD·NVIDIA·Intel 드라이버가 하드웨어 H.264 인코더를 MF 에 등록해 둔다.)

안전장치: 하드웨어 인코더가 없거나 열기/시험 인코딩에 실패하면 원래의 CPU 인코더(libx264)로 자동 복귀한다.
config.ini [video] encoder = auto(기본) | software
"""

import fractions
import time
from time import perf_counter as _pc

import av
from aiortc import RTCRtpSender
from aiortc.codecs import h264 as _h264

_GPU_CODEC = "h264_mf"
# 위에서부터 시도. 앞쪽일수록 '원격 화면용 저지연' 설정. 드라이버가 거부하면 다음 후보로.
_OPTION_SETS = [
    {"hw_encoding": "1", "scenario": "display_remoting", "rate_control": "ld_vbr"},
    {"hw_encoding": "1", "scenario": "display_remoting"},
    {"hw_encoding": "1"},
]
_PIX_FMTS = ["nv12", "yuv420p"]   # MF 인코더는 NV12 가 기본 입력 → 먼저 시도(실패한 후보를 거치느라 시작이 늦어지지 않게)

_state = {"choice": None, "failed": False, "announced": False}
_stats = {"t": 0.0, "n": 0}   # 인코딩에 걸린 시간 측정(성능 로그용)
# GPU 인코더는 비트레이트를 거의 고정한다. aiortc 는 목표 전송량이 10% 넘게 변하면 인코더를 새로 만드는데,
# 그러면 키프레임이 다시 나가 끊기고 로그도 계속 뜬다. 그래서 '혼잡이 확실할 때만' 낮추고 회복되면 천천히 올린다.
#   max : 설정 파일의 최대치   bitrate : 폰이 고른 화질의 상한   current : 지금 인코더에 쓸 값
#   rebuilt_at : 마지막으로 인코더를 만든 시각(재생성 간격 제한용)
_cfg = {"max": 9_000_000, "bitrate": 5_000_000, "current": 5_000_000, "rebuilt_at": 0.0,
        "loss_until": 0.0, "adapt_at": 0.0, "clean_since": 0.0}
_DOWN_RATIO, _UP_RATIO = 0.6, 1.6          # 목표가 현재의 60% 미만이면 낮추고, 160% 초과면 올린다
_DOWN_COOLDOWN, _UP_COOLDOWN = 8.0, 30.0   # 초: 재생성 최소 간격
_WARMUP = 25.0   # 초: 접속 직후엔 낮추지 않는다(수신측 대역폭 추정이 낮게 시작해 올라가는 구간이라 혼잡이 아님)
_orig_create = _h264.create_encoder_context
_orig_encode_frame = _h264.H264Encoder._encode_frame


def _make(width, height, bitrate, opts, pix_fmt):
    c = av.CodecContext.create(_GPU_CODEC, "w")
    c.width = width
    c.height = height
    c.bit_rate = bitrate
    c.pix_fmt = pix_fmt
    c.framerate = fractions.Fraction(_h264.MAX_FRAME_RATE, 1)
    c.time_base = fractions.Fraction(1, _h264.MAX_FRAME_RATE)
    c.gop_size = 240          # 주기적 키프레임(4K 키프레임은 커서 자주 보내면 유실이 늘어남)
    try:
        c.max_b_frames = 0    # B프레임 끔 = 지연 감소
    except Exception:
        pass
    c.options = dict(opts)
    c.open()
    return c


def _smoke_test(width, height, bitrate, opts, pix_fmt):
    """열기만 되고 실제 인코딩은 실패하는 경우를 걸러내기 위해 몇 프레임 시험 인코딩."""
    c = _make(width, height, bitrate, opts, pix_fmt)
    fr = av.VideoFrame(width, height, "yuv420p")
    for i in range(4):
        fr.pts = i
        fr.time_base = fractions.Fraction(1, _h264.MAX_FRAME_RATE)
        list(c.encode(fr))


def _open_gpu(width, height, bitrate):
    if _state["choice"] is None:
        for pix_fmt in _PIX_FMTS:
            for opts in _OPTION_SETS:
                try:
                    _smoke_test(width, height, bitrate, opts, pix_fmt)
                except Exception:
                    continue
                _state["choice"] = (opts, pix_fmt)
                break
            if _state["choice"]:
                break
        if _state["choice"] is None:
            raise RuntimeError("하드웨어 H.264 인코더를 열 수 없음")
    opts, pix_fmt = _state["choice"]
    bitrate = _cfg["current"]
    ctx = _make(width, height, bitrate, opts, pix_fmt)
    _cfg["rebuilt_at"] = time.monotonic()
    if not _state["announced"]:
        _state["announced"] = True
        print(f"[인코더] GPU 인코딩 사용 ({_GPU_CODEC}, {pix_fmt}, {opts.get('scenario', '기본')}, "
              f"{bitrate // 1000}kbps)")
    else:
        print(f"[인코더] 재시작 {width}x{height} {bitrate // 1000}kbps")
    return ctx


def _create_encoder_context(codec_name, width, height, bitrate):
    # aiortc 는 먼저 "h264_omx" 를 시도하고 실패하면 "libx264" 로 간다. 첫 시도에 GPU 를 끼워 넣는다.
    if codec_name == "h264_omx" and not _state["failed"]:
        try:
            return _open_gpu(width, height, bitrate), False
        except Exception as e:  # noqa
            _state["failed"] = True
            print(f"[인코더] GPU 인코딩 불가 → CPU 로 진행 ({e})")
    return _orig_create(codec_name, width, height, bitrate)


def _safe_encode_frame(self, frame, force_keyframe):
    """GPU 인코딩 도중 오류가 나면 CPU 인코더로 바꿔서 계속한다."""
    c = self.codec
    if (c is not None and getattr(c, "name", "") == _GPU_CODEC
            and frame.width == c.width and frame.height == c.height):
        cur, tgt = c.bit_rate, self.target_bitrate
        remb = getattr(self, "_gpu_remb_seen", False)
        if tgt != _h264.DEFAULT_BITRATE:
            remb = self._gpu_remb_seen = True   # 수신측이 대역폭 추정(REMB)을 보내기 시작함
        now = time.monotonic()
        if not hasattr(self, "_gpu_born"):
            self._gpu_born = now
        since = now - _cfg["rebuilt_at"]
        warm = now - self._gpu_born > _WARMUP
        if abs(_cfg["current"] - cur) > cur * 0.1:
            self.target_bitrate = _cfg["current"]   # 폰에서 화질 단계를 바꿈 → 그 값으로 인코더 재시작
        elif remb and warm and tgt < cur * _DOWN_RATIO and since > _DOWN_COOLDOWN:
            _cfg["current"] = max(500_000, int(tgt))             # 혼잡이 확실 → 낮춰서 재시작
        elif (remb and tgt > cur * _UP_RATIO and cur < _cfg["bitrate"] and since > _UP_COOLDOWN
              and now > _cfg["loss_until"]):
            _cfg["current"] = min(_cfg["bitrate"], int(tgt))     # 회복 → 천천히 올림
        else:
            self.target_bitrate = cur      # 작은 변동은 무시 → 인코더 재생성 방지
    try:
        yield from _orig_encode_frame(self, frame, force_keyframe)
    except Exception as e:  # noqa
        if self.codec is not None and getattr(self.codec, "name", "") == _GPU_CODEC:
            _state["failed"] = True
            print(f"[인코더] GPU 인코딩 오류 → CPU 로 전환 ({e})")
            self.codec = None
            self.buffer_data = b""
            self.buffer_pts = None
            yield from _orig_encode_frame(self, frame, True)
        else:
            raise


def _timed_encode_frame(self, frame, force_keyframe):
    t0 = _pc()
    try:
        yield from _safe_encode_frame(self, frame, force_keyframe)
    finally:
        _stats["t"] += _pc() - t0
        _stats["n"] += 1


def take_stats():
    """마지막 호출 이후 평균 인코딩 시간(ms). 측정값이 없으면 None."""
    n, t = _stats["n"], _stats["t"]
    _stats["t"], _stats["n"] = 0.0, 0
    return (t / n * 1000) if n else None


def frame_format():
    """GPU 인코더가 그대로 받는 픽셀 형식. 이 형식으로 변환해 넘기면 인코더 안에서 또 변환하지 않는다."""
    choice = _state["choice"]
    return choice[1] if choice and not _state["failed"] else "yuv420p"


_LOSS_HI, _LOSS_OK = 0.04, 0.01     # 폰이 알려준 패킷 손실률: 4% 넘으면 줄이고, 1% 미만이 이어지면 천천히 올림
_ADAPT_GAP, _CLEAN_SEC, _MIN_BR = 6.0, 20.0, 1_500_000


def current_bitrate():
    return _cfg["current"]


def adapt_to_loss(fraction_lost):
    """폰이 보고한 손실률(0~1)에 맞춰 목표 전송량을 조절한다. 바뀌었으면 (이전, 새) kbps, 아니면 None.
    중계(TURN) 경로나 약한 회선에서 전송량이 넘치면 패킷이 대량으로 유실돼 화면이 멈추기 때문."""
    now = time.monotonic()
    cur = _cfg["current"]
    if fraction_lost >= _LOSS_HI:
        _cfg["clean_since"] = 0.0
        _cfg["loss_until"] = now + 60.0
        if now - _cfg["adapt_at"] >= _ADAPT_GAP and cur > _MIN_BR:
            _cfg["adapt_at"] = now
            _cfg["current"] = max(_MIN_BR, int(cur * 0.8))
            return cur // 1000, _cfg["current"] // 1000
        return None
    if fraction_lost < _LOSS_OK:
        if not _cfg["clean_since"]:
            _cfg["clean_since"] = now
        if (now - _cfg["clean_since"] >= _CLEAN_SEC and now - _cfg["adapt_at"] >= _CLEAN_SEC
                and cur < _cfg["bitrate"]):
            _cfg["adapt_at"] = now
            _cfg["current"] = min(_cfg["bitrate"], int(cur * 1.15))
            return cur // 1000, _cfg["current"] // 1000
    else:
        _cfg["clean_since"] = 0.0
    return None


def set_cap(bitrate_bps):
    """폰에서 고른 화질 단계의 전송량으로 상한을 바꾼다(설정 파일의 최대치를 넘지 않음)."""
    cap = max(500_000, min(int(bitrate_bps), _cfg["max"]))
    _cfg["bitrate"] = _cfg["current"] = cap


def install(max_kbps=9000):
    """aiortc 의 H.264 인코더 생성 경로를 GPU 우선으로 바꾼다. 한 번만 호출."""
    _cfg["max"] = max(500, int(max_kbps)) * 1000
    _cfg["bitrate"] = _cfg["current"] = min(_cfg["max"], 5_000_000)   # 폰 기본 화질(고속, 5Mbps)
    _h264.MAX_BITRATE = max(_h264.MAX_BITRATE, _cfg["max"])  # aiortc 기본 상한(3Mbps)보다 높게
    try:
        av.logging.set_level(av.logging.PANIC)   # ffmpeg 의 정보/오류 로그("MFT name", "format negotiation failed" 등) 숨김. 실패는 예외로 처리됨
    except Exception:
        pass
    _h264.create_encoder_context = _create_encoder_context
    _h264.H264Encoder._encode_frame = _timed_encode_frame


def prefer_h264(pc):
    """SDP 협상에서 H.264 를 가장 앞에 둔다(폰이 지원 안 하면 나머지 코덱으로 자동 협상)."""
    caps = RTCRtpSender.getCapabilities("video").codecs
    h264 = [c for c in caps if c.mimeType.lower() == "video/h264"]
    rest = [c for c in caps if c not in h264]
    for t in pc.getTransceivers():
        if t.kind == "video":
            t.setCodecPreferences(h264 + rest)
