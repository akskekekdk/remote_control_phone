"""
화면(BGRA) → 인코더 입력(NV12 / YUV420P) 변환.

4K 원본은 색변환만 해도 한 프레임에 40~50ms(1코어)라 초당 15프레임이 한계가 된다.
크기를 바꾸지 않는 경우(원본 그대로)에는 화면을 가로띠 여러 개로 나눠 여러 코어에서 동시에 변환한다.
색 정보(UV)는 위아래 이웃한 줄을 참고하므로 각 띠를 위아래로 몇 줄 겹쳐서 변환하고 겹친 부분은 버려,
결과가 한 번에 변환한 것과 정확히 같다(시험으로 확인).
크기를 줄이는 경우는 띠 경계에 이음매가 생길 수 있어 기존처럼 한 번에 변환한다.
"""

import concurrent.futures
import os

import numpy as np
from av import VideoFrame

_OVERLAP = 4   # 띠마다 위아래로 더 포함할 줄 수(짝수). 2 이상이면 결과가 동일함


def convert_single(img, nw, nh, fmt):
    return VideoFrame.from_ndarray(img, format="bgra").reformat(width=nw, height=nh, format=fmt)


def convert_banded(img, fmt, pool, n):
    """img(H,W,4 BGRA)를 크기 변경 없이 fmt 로 변환. 띠 n 개를 pool 에서 병렬 처리."""
    h, w = img.shape[:2]
    bh = (h // n) // 2 * 2                       # 4:2:0 이라 띠 높이는 짝수
    edges = [i * bh for i in range(n)] + [h]

    def one(i):
        r0, r1 = edges[i], edges[i + 1]
        s0, s1 = max(0, r0 - _OVERLAP), min(h, r1 + _OVERLAP)
        f = VideoFrame.from_ndarray(img[s0:s1], format="bgra").reformat(format=fmt)
        return r0, r1, s0, f

    parts = list(pool.map(one, range(n)))
    out = VideoFrame(w, h, fmt)
    for pi, dp in enumerate(out.planes):
        dst = np.frombuffer(dp, np.uint8).reshape(-1, dp.line_size)
        k = 1 if pi == 0 else 2                  # 색 평면은 세로가 1/2
        for r0, r1, s0, f in parts:
            sp = f.planes[pi]
            src = np.frombuffer(sp, np.uint8).reshape(-1, sp.line_size)
            wb = sp.width * (2 if (fmt == "nv12" and pi == 1) else 1)   # NV12 의 UV 는 2바이트씩 섞여 있음
            a = (r0 - s0) // k
            rows = (r1 - r0) // k
            dst[r0 // k: r0 // k + rows, :wb] = src[a:a + rows, :wb]
    return out


class Converter:
    def __init__(self, threads=0):
        n = threads or min(4, os.cpu_count() or 1)
        self.n = n
        self.pool = (concurrent.futures.ThreadPoolExecutor(max_workers=n, thread_name_prefix="convert")
                     if n > 1 else None)
        self.banding_ok = n > 1

    def convert(self, img, nw, nh, fmt):
        h, w = img.shape[:2]
        if self.banding_ok and (nw, nh) == (w, h) and h >= 720 and fmt in ("nv12", "yuv420p"):
            try:
                return convert_banded(img, fmt, self.pool, self.n)
            except Exception as e:  # noqa
                self.banding_ok = False
                print(f"[변환] 병렬 변환 사용 불가 → 한 쓰레드로 진행 ({e})")
        return convert_single(img, nw, nh, fmt)
