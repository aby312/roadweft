"""Does the picture move rigidly with the phone? Compares each frame's rotation with the gyro.
Record 10 s of twisting the phone every way at a detailed scene at least a few metres off.
Run: C:/py/shared/Scripts/python.exe tools/check_stabilisation.py <session_dir>

Ratio 1 = rigid. Lens stabilisation (OIS) lowers pitch and yaw in quick motion but cannot touch roll."""
import json
import sys
from pathlib import Path

import cv2
import numpy as np

from inspect_survey import floats, ints, match_frames, read_csv


def rotation(a, b):
    u, _, v = np.linalg.svd(a.T @ b)
    return v.T @ np.diag([1, 1, np.sign(np.linalg.det(v.T @ u.T))]) @ u.T


def frame_rotations(video, frames, f, c, k=2):
    """Rotation vector between consecutive frames, camera axes, from tracked points with RANSAC."""
    cap = cv2.VideoCapture(str(video))
    cap.set(cv2.CAP_PROP_ORIENTATION_AUTO, 0)
    lk = dict(winSize=(41, 41), maxLevel=5)
    rng = np.random.default_rng(0)
    prev, rot, at = None, [], []
    for i in range(frames):
        ok, img = cap.read()
        if not ok:
            break
        g = cv2.cvtColor(cv2.resize(img, None, fx=1 / k, fy=1 / k, interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2GRAY)
        p = cv2.goodFeaturesToTrack(prev, 600, 0.005, 12) if prev is not None else None
        if p is not None and len(p) > 20:
            q, s1, _ = cv2.calcOpticalFlowPyrLK(prev, g, p, None, **lk)
            r, s2, _ = cv2.calcOpticalFlowPyrLK(g, prev, q, None, **lk)
            good = (s1.ravel() == 1) & (s2.ravel() == 1) & (np.linalg.norm(r - p, axis=2).ravel() < 0.7)
            P, Q = (np.c_[(z[good].reshape(-1, 2) * k - c) / f, np.ones(good.sum())] for z in (p, q))
            P, Q = (z / np.linalg.norm(z, axis=1)[:, None] for z in (P, Q))
            if len(P) > 20:
                best = max((np.linalg.norm(P @ rotation(P[j], Q[j]).T - Q, axis=1) * f < 6
                            for j in (rng.choice(len(P), 3, replace=False) for _ in range(150))), key=np.sum)
                if best.mean() > 0.6 and best.sum() > 15:
                    rot.append(cv2.Rodrigues(rotation(P[best], Q[best]))[0].ravel())
                    at.append(i)
        prev = g
    return np.array(rot), np.array(at)


def main():
    d = Path(sys.argv[1])
    meta = json.loads((d / "session.json").read_text())
    cam = meta["camera"]
    fr, gy = read_csv(d / "frames.csv"), read_csv(d / "gyro.csv")
    vf = [r for r in read_csv(d / "video_frames.csv") if r["segment"] == "0"][:900]
    ts = ints(fr, "sensor_timestamp_ns")
    m = match_frames(ints(vf, "camera_pts_us") * 1000, ts, meta["boottime_minus_monotonic_ns"],
                     cam.get("clock_offset_ns", 0))
    mid = ts + (ints(fr, "exposure_time_ns") + ints(fr, "rolling_shutter_skew_ns")) // 2

    # Calibrated intrinsics are for the full 4:3 sensor; the video is its full-width 16:9 middle.
    default = {"physical_id": "", **{k: cam[k] for k in ("intrinsic_calibration", "pixel_array_width") if k in cam}}
    lenses = {p["physical_id"]: p for p in cam["physical_sub_cameras"]}
    pid = fr[0]["physical_camera_id"] or ("2" if meta["device_model"] == "CPH2645" else cam["camera_id"])
    lens = lenses.get(pid, default)
    sensor_w = lens.get("pixel_array_width", 3264 if pid == "3" else cam["pixel_array_width"])
    k = lens.get("intrinsic_calibration")
    if k and k[0]:
        fx, _, cx, cy, _ = k
    else:  # no calibration given: nominal lens, picture centre
        fx = cam["focal_length_mm"] / cam["sensor_width_mm"] * sensor_w
        cx, cy = sensor_w / 2, sensor_w * 0.375
    sc = cam["video_width"] / sensor_w
    f, c = fx * sc, np.array([cx * sc, cy * sc - (sensor_w * 0.75 * sc - cam["video_height"]) / 2])

    img, at = frame_rotations(d / "video_000.mp4", len(vf), f, c)
    keep = (m[at] >= 0) & (m[at - 1] >= 0)
    img, at = img[keep], at[keep]
    print(f"{len(at)} of {len(vf) - 1} frame pairs tracked")
    if len(at) < 60:
        sys.exit("Too few. Record a more detailed scene, further away, with gentler motion.")

    t = ints(gy, "sensor_timestamp_ns")
    w, s = np.stack([floats(gy, a) for a in ("wx_rad_s", "wy_rad_s", "wz_rad_s")], 1), (t - t[0]) / 1e9
    ang = np.vstack([np.zeros(3), np.cumsum((w[1:] + w[:-1]) / 2 * np.diff(s)[:, None], 0)])
    tm = (mid - t[0]) / 1e9

    def gyro(shift):
        a = np.stack([np.interp(tm + shift, s, ang[:, j]) for j in range(3)], 1)
        return a[m[at]] - a[m[at - 1]]

    def misfit(shift):
        g = gyro(shift)
        return ((img - g @ np.linalg.lstsq(g, img, rcond=None)[0]) ** 2).sum()

    shift = min(np.arange(-0.03, 0.0301, 0.0005), key=misfit)
    g = gyro(shift)
    # Fixed phone-to-camera axes: the camera looks along -z and is turned 90 degrees.
    u, _, v = np.linalg.svd(np.linalg.lstsq(g, img, rcond=None)[0])
    g = g @ (u @ v)
    print(f"clock offset {shift * 1000:+.1f} ms\n{'motion':>10}   pitch   yaw    roll   (correlation)")

    run = max(np.split(np.arange(len(at)), np.where(np.diff(at) > 1)[0] + 1), key=len)
    win = np.hanning(len(run))[:, None]
    X, Y = (np.fft.rfft((z[run] - z[run].mean(0)) * win, axis=0) for z in (g, img))
    fq = np.fft.rfftfreq(len(run), 1 / cam["target_fps"])
    for lo, hi in ((0.3, 1.5), (1.5, 3), (3, 6), (6, 10)):
        b = (fq >= lo) & (fq < hi)
        xx, yy, xy = (abs(X[b]) ** 2).sum(0), (abs(Y[b]) ** 2).sum(0), (X[b].conj() * Y[b]).sum(0)
        print(f"{lo:>4}-{hi:<3} Hz  " + "  ".join(f"{r:5.2f}" for r in xy.real / xx)
              + "   (" + " ".join(f"{q:.2f}" for q in abs(xy) / np.sqrt(xx * yy)) + ")")


if __name__ == "__main__":
    main()
