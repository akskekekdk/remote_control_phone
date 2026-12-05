"""
영상 패킷 '페이싱' + 키프레임 폭주 방지.

aiortc 는 한 프레임을 이루는 RTP 패킷 수십~수백 개를 간격 없이 한꺼번에 내보낸다.
4K 키프레임은 수백 KB 라 순간적으로 중계(TURN) 서버·공유기 버퍼를 넘쳐 패킷이 대량 유실되고,
폰이 키프레임을 다시 요청(PLI)하면 또 큰 키프레임이 나가 유실이 더 커지는 악순환이 생긴다.
 - pace(): 보내는 속도를 목표 전송량의 1.5배 이내로 고르게 편다(토큰 버킷).
 - limit_keyframe_requests(): 키프레임 재요청을 몇 초에 한 번만 받아들인다.
"""

import asyncio
import time

from aiortc import RTCRtpSender

_BURST = 14_000   # 바이트: 한 번에 보내도 되는 양(약 11개 패킷)
_KF_GAP = 4.0     # 초: 키프레임 재요청 최소 간격


def enable_fine_timer():
    """Windows 기본 타이머는 약 15ms 단위라 짧은 sleep 이 부정확하다 → 1ms 로."""
    try:
        import ctypes
        ctypes.windll.winmm.timeBeginPeriod(1)
    except Exception:
        pass


def pace(transport, rate_bps_fn):
    """transport._send_rtp 를 속도 제한 버전으로 바꾼다. rate_bps_fn(): 현재 목표 전송량(bps)."""
    orig = transport._send_rtp
    st = {"tokens": float(_BURST), "t": time.monotonic()}

    async def paced(data):
        rate = max(1.5 * rate_bps_fn() / 8.0, 200_000.0)   # bytes/s
        now = time.monotonic()
        st["tokens"] = min(_BURST, st["tokens"] + (now - st["t"]) * rate)
        st["t"] = now
        need = len(data)
        if st["tokens"] < need:
            wait = (need - st["tokens"]) / rate
            if wait > 0.0008:
                await asyncio.sleep(wait)
                now = time.monotonic()
                st["tokens"] = min(_BURST, st["tokens"] + (now - st["t"]) * rate)
                st["t"] = now
        st["tokens"] -= need
        await orig(data)

    transport._send_rtp = paced


_orig_kf = RTCRtpSender._send_keyframe
_last_kf = {"t": 0.0}


def _limited_kf(self):
    now = time.monotonic()
    if now - _last_kf["t"] >= _KF_GAP:
        _last_kf["t"] = now
        _orig_kf(self)


def limit_keyframe_requests():
    RTCRtpSender._send_keyframe = _limited_kf
