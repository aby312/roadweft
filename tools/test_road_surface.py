"""Simulated drive over a road with a known pothole, shallow dish and bump: the depths must come back.
Run: C:/py/shared/Scripts/python.exe tools/test_road_surface.py"""
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import cv2
import numpy as np
from scipy.spatial.transform import Rotation

sys.path.insert(0, str(Path(__file__).parent))
import road_surface as rs  # noqa: E402

H, G = 1.30, 0.005  # camera height; road grid
X0, D0 = -3.0, 2.0  # road grid corner: right, ahead of the last camera
CAM = rs.Camera(2697.0, 1919.5, 1079.5, 3840, 2160)
SHAPES = [("pothole", 6.6, -0.7, 0.30, -0.050, 6), ("dish", 7.6, 0.6, 0.35, -0.025, 2), ("bump", 5.8, 0.5, 0.30, 0.030, 2)]


def road(seed=1):
    rng = np.random.default_rng(seed)
    n = (int(14 / G), int(6 / G))
    y, x = np.mgrid[:n[0], :n[1]] * G
    x, y = x + X0, y + D0
    z = sum(dep * np.exp(-(np.hypot(x - cx, y - d) / r) ** p) for _, d, cx, r, dep, p in SHAPES)
    z = z + 0.006 * np.sin(y / 3) + 0.01 * x  # crossfall and a gentle wave
    tex = sum(cv2.GaussianBlur(rng.normal(size=n), (0, 0), s) * s * w for s, w in ((1, 1), (3, 0.6), (12, 0.5)))
    return z.astype(np.float32), np.clip(110 + 22 * tex / tex.std(), 0, 255).astype(np.float32)


def render(z, tex, rot, pos, blur_m, rng):
    """First hit of each ray with the height field, so hidden hole floors stay hidden."""
    img = np.full((CAM.h, CAM.w), 128, np.uint8)
    v, u = np.mgrid[1000:2160, 700:3140]
    ray = np.stack([(u - CAM.k[0, 2]) / CAM.f, (v - CAM.k[1, 2]) / CAM.f, np.ones(u.shape)], -1) @ rot.T
    ray = ray.astype(np.float32)
    ray /= np.maximum(ray[..., 1:2], 0.02)
    look = lambda im, q: cv2.remap(im, np.float32((q[..., 0] + pos[0] - X0) / G), np.float32((q[..., 2] + pos[2] - D0) / G), cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
    cam_h = H - pos[1]
    lo, hi = np.full(u.shape, 0.06, np.float32), np.full(u.shape, -0.09, np.float32)
    done = np.zeros(u.shape, bool)
    prev = lo.copy()
    for lev in np.linspace(0.06, -0.09, 13)[1:]:
        under = (look(z, ray * (cam_h - lev)) >= lev) & ~done
        lo[under], hi[under] = prev[under], lev
        done |= under
        prev[:] = lev
    for _ in range(7):
        mid = (lo + hi) / 2
        q = look(z, ray * (cam_h - mid)[..., None]) >= mid
        hi, lo = np.where(q, mid, hi), np.where(q, lo, mid)
    p = ray * (cam_h - (lo + hi) / 2)[..., None]
    out = 0
    for s in np.linspace(-0.5, 0.5, 5):
        q = p.copy()
        q[..., 2] += s * blur_m
        out = out + look(tex, q) / 5
    img[1000:2160, 700:3140] = np.clip(out + rng.normal(0, 4, out.shape), 0, 255).astype(np.uint8)
    return img


def drive(speed=13.9, shutter=1000, pitch=-6.0, seed=1):
    """Nine frames ending at the origin, with a shaking car, and the speed 2 % wrong as from GPS."""
    rng = np.random.default_rng(seed)
    z, tex = road(seed)
    back = np.arange(rs.FRAMES, -1, -1) * speed / 30
    ang = np.radians(rng.normal(0, 0.15, (len(back), 3)) + [pitch, 0, 0.3])
    pos = np.c_[rng.normal(0, 0.003, (len(back), 2)), -back]
    rots = [Rotation.from_euler("xyz", a).as_matrix() for a in ang]
    seeds = rng.integers(1 << 30, size=len(back))
    with ThreadPoolExecutor(5) as pool:
        im = list(pool.map(lambda k: render(z, tex, rots[k], pos[k], speed / shutter, np.random.default_rng(seeds[k])), range(len(back))))
    return im, back[:-1] * 1.02, z


def check(m):
    """True depth and the depth reported by the defect found there, mm. None if it was missed."""
    found = rs.defects(m)
    return {name: (dep * 1000, next((f["depth_mm"] * (1 if f["kind"] == "bump" else -1) for f in found
                                     if np.hypot(f["ahead_m"] - d, f["right_m"] - cx) < 0.25), None))
            for name, d, cx, _, dep, _ in SHAPES}, len(found)


def main():
    im, back, _ = drive()
    m = rs.measure(im, back, CAM, H, np.radians(-6.0), 5.0)
    assert m, "no result"
    got, n = check(m)
    for k, (true, meas) in got.items():
        print(f"{k:8} true {true:4.0f} mm  measured {meas or 0:4.0f} mm")
    print(f"own error estimate {m['err'] * 1000:.1f} mm")
    if len(sys.argv) > 1:
        rs.picture(m, sys.argv[1], rs.defects(m))
    assert n == 3, f"{n} defects found"
    for k, (true, meas) in got.items():
        assert meas and abs(true - meas) < max(4, 0.15 * abs(true)), k

    # Roughness: 3 mm waves 2 m long, then 9 mm, at a steady speed; the phone lies on its side.
    t = np.arange(0, 60, 0.0025)
    amp = np.where(t < 30, 0.003, 0.009)
    a = amp * (2 * np.pi * 6.95) ** 2 * np.sin(2 * np.pi * 6.95 * t)
    acc = np.c_[t * 1e9, 9.81 + a, np.zeros((len(t), 2))]
    r = rs.roughness(acc, 0, np.array([0, 60.0]), np.array([13.9, 13.9]))
    ratio = np.median(r[r[:, 1] > 32, 3]) / np.median(r[r[:, 1] < 28, 3])
    assert abs(ratio - 3) < 0.1, ratio
    print(f"ok: roughness ratio {ratio:.2f} of 3")


if __name__ == "__main__":
    main()
