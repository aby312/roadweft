#!/usr/bin/env python3
"""
Measure the road surface from a Roadweft recording: potholes and bumps from the video, roughness from the accelerometer.

  C:/py/shared/Scripts/python.exe tools/road_surface.py <session> [--height 1.30] [--near 5] [--at 12.5] [--jobs 4]

Run inspect_survey.py first. Writes into <session>/road/:
  roughness.csv   one row per 20 m: shake at a nominal 50 km/h. Relative: compare roads driven in the same car. Not IRI.
  defects.csv     dips and bumps found in the video, with position, size, depth and how well two separate measurements agree
  *.jpg           each defect: the road from above beside its height map

Depth: the car's own movement is the stereo baseline. The road is flattened to a top view from 9 frames; anything
above or below the road plane shifts between them, by baseline x height / camera height. Odd and even frames are
measured separately, and the difference between them is the error estimate.
Not measured: dips longer than about 1 m (rutting, sagging), and fine texture. A steep-sided hole reads shallow
because the camera cannot see its near wall and the floor behind it.
"""
import argparse
import csv
import json
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import cv2
import numpy as np
from scipy.ndimage import label
from scipy.optimize import least_squares
from scipy.signal import butter, sosfiltfilt
from scipy.spatial.transform import Rotation

RES = 0.01     # m per top-view pixel
HALF = 1.6     # m measured either side of the camera
LENGTH = 4.0   # m measured along the road per patch
FRAMES = 8     # frames used behind the reference frame
MIN_MM = 15    # smallest dip or bump reported
MAX_ERR_MM = 8  # patches noisier than this report nothing
cv2.setNumThreads(2)


class Camera:
    """Pinhole for an upright picture: x right, y down, z forward."""

    def __init__(self, f, cx, cy, w, h):
        self.f, self.w, self.h = f, w, h
        self.k = np.array([[f, 0, cx], [0, f, cy], [0, 0, 1.0]])

    def project(self, p):
        return p[..., :2] / p[..., 2:] * self.f + self.k[:2, 2]

    def rays(self, uv):
        return np.c_[(uv - self.k[:2, 2]) / self.f, np.ones(len(uv))]


def session_camera(meta, upside_down):
    cam = meta["camera"]
    w, h = cam["video_width"], cam["video_height"]
    phys = {p["physical_id"]: p for p in cam.get("physical_sub_cameras", [])}.get(cam.get("active_physical_id"), cam)
    f, _, cx, cy = phys["intrinsic_calibration"][:4]
    s = w / phys["pixel_array_width"]
    cx, cy = cx * s, cy * s - (phys["pixel_array_height"] * s - h) / 2
    return Camera(f * s, w - 1 - cx if upside_down else cx, h - 1 - cy if upside_down else cy, w, h)


def grids(near):
    d = np.arange(near + LENGTH, near, -RES)
    return np.meshgrid(np.arange(-HALF, HALF, RES), d)


def road_points(pitch, roll, height, near):
    """Road plane points in the reference camera. pitch up +, radians."""
    n = Rotation.from_euler("xz", [-pitch, roll]).apply([0, 1.0, 0])
    fw = np.array([0, 0, 1.0]) - n * n[2]
    fw /= np.linalg.norm(fw)
    x, d = grids(near)
    return n * height + x[..., None] * np.cross(n, fw) + d[..., None] * fw


def move(v, height, back):
    """3x3 taking a road-plane point in the reference camera to an earlier camera `back` metres behind."""
    n = Rotation.from_euler("xz", [-v[0], v[1]]).apply([0, 1.0, 0])
    r = v[2:].reshape(-1, 5)
    out = []
    for q, b in zip(r, back):
        t = np.array([q[3], q[4], 1.0])
        out.append(Rotation.from_rotvec(q[:3]).as_matrix() @ (np.eye(3) + np.outer(t / np.linalg.norm(t) * b, n) / height))
    return out


def prepare(g):
    return cv2.createCLAHE(3, (4, 4)).apply(cv2.GaussianBlur(g, (0, 0), 1.2))


def match_quality(a, b, k=31):
    a, b = a.astype(np.float32), b.astype(np.float32)
    m = lambda z: cv2.blur(z, (k, k))
    ma, mb = m(a), m(b)
    return (m(a * b) - ma * mb) / np.sqrt(np.maximum(m(a * a) - ma**2, 0) * np.maximum(m(b * b) - mb**2, 0) + 4)


def measure(images, back, cam, height, pitch, near, roll=0.0):
    """Height map (m, up +) of the road patch `near`..`near`+LENGTH ahead of the last image, or None.

    images: upright grey frames, oldest first. back: metres each earlier frame is behind the last one."""
    n = len(images) - 1
    x, d = grids(near)
    flow_of = cv2.DISOpticalFlow_create(cv2.DISOPTICAL_FLOW_PRESET_MEDIUM)
    flow_of.setFinestScale(0)
    gx, gy = np.meshgrid(np.arange(x.shape[1], dtype=np.float32), np.arange(x.shape[0], dtype=np.float32))
    pick = np.s_[20:-20:18, 20:-20:18]
    window = cv2.createHanningWindow(x.shape[::-1], cv2.CV_32F)
    v = np.r_[pitch, roll, np.zeros(5 * n)]
    # The camera leaves the road plane's angle uncertain by about a degree; relative turns are small.
    def prior(q):
        r = q[2:].reshape(-1, 5)
        return np.r_[(q[0] - pitch) / 0.01, (q[1] - roll) / 0.02, (r[:, 3:] / 0.05).ravel(), ((r[:, 3:] - r[:, 3:].mean(0)) / 0.01).ravel()]

    for step in range(4):
        pts = road_points(v[0], v[1], height, near)
        uv0 = cam.project(pts).astype(np.float32)
        top = cv2.remap(images[n], uv0[..., 0], uv0[..., 1], cv2.INTER_CUBIC)
        a = prepare(top)
        inside = (uv0[..., 1] < cam.h - 2) & (uv0[..., 0] > 1) & (uv0[..., 0] < cam.w - 2)
        ray0 = cam.rays(uv0[pick].reshape(-1, 2).astype(float))
        flows, good, pairs = [None] * n, [None] * n, [None] * n
        for j in range(n - 1, -1, -1):
            if step == 0 and j < n - 1:  # carry on from the neighbouring frame
                r = v[2:].reshape(-1, 5)
                r[j, :3], r[j, 3:] = r[j + 1, :3] * back[j] / back[j + 1], r[j + 1, 3:]
            def view(w, j=j):
                uv = cam.project(pts @ move(w, height, back)[j].T).astype(np.float32)
                b = prepare(cv2.remap(images[j], uv[..., 0], uv[..., 1], cv2.INTER_CUBIC))
                return uv, b, cv2.phaseCorrelate(np.float32(a), np.float32(b), window)

            if step == 0:  # a car shaking by 0.2 degrees moves the far road by 30 cm: search for the pitch first
                tries = []
                for tilt in np.radians(np.arange(-0.6, 0.61, 0.15)):
                    w = v.copy()
                    w[2 + 5 * j] += tilt
                    tries.append((view(w)[2][1], tilt))
                v[2 + 5 * j] += max(tries)[1]
            uv, b, ((sx, sy), _) = view(v)
            fl = flow_of.calc(a, b, np.full((*a.shape, 2), (sx, sy), np.float32))
            mx, my = gx + fl[..., 0], gy + fl[..., 1]
            q = match_quality(a, cv2.remap(b, mx, my, cv2.INTER_LINEAR))
            hit = cv2.remap(uv, mx, my, cv2.INTER_LINEAR)
            ok = (q > 0.6) & inside & (hit[..., 0] > 0)
            flows[j], good[j] = fl, ok
            k = ok[pick].ravel()
            if k.sum() < 40:
                return None
            pairs[j] = (ray0[k], hit[pick].reshape(-1, 2)[k])
            if step == 0:
                def one(r, j=j):
                    w = v.copy()
                    w[2 + 5 * j:7 + 5 * j] = r
                    y = pairs[j][0] @ move(w, height, back)[j].T
                    return np.r_[(cam.project(y) - pairs[j][1]).ravel(), r[3:] / 0.02]
                v[2 + 5 * j:7 + 5 * j] = least_squares(one, v[2 + 5 * j:7 + 5 * j], loss="soft_l1").x

        def all_(w):
            m = move(w, height, back)
            e = [((cam.project(p @ m[j].T) - q) / np.sqrt(len(p) / 60)).ravel() for j, (p, q) in enumerate(pairs)]
            return np.r_[np.concatenate(e), prior(w)]
        if step < 3:
            v = least_squares(all_, v, loss="soft_l1", max_nfev=20).x

    ahead = np.array([-f[..., 1] for f in flows]) * RES  # shift away from the camera
    side = np.array([f[..., 0] for f in flows]) * RES
    seen = np.mean(good, 0) > 0.7

    def slope(z, js):
        b = back[js] - back[js].mean()
        return np.tensordot(b, z[js], 1) / (b @ b) * height

    js = np.arange(n)
    halves = [flatten(slope(ahead, js[s::2]), seen) for s in (0, 1)]
    if halves[0] is None:
        return None
    z = (halves[0] + halves[1]) / 2
    return dict(z=z, err=float(np.std((halves[0] - halves[1])[seen]) / 2), halves=halves, seen=seen, top=top,
                pitch=float(v[0]), near=near, side=float(np.std(flatten(slope(side, js), seen)[seen])))


def flatten(z, seen):
    """Remove the road's own shape: a smooth surface fitted without the defects."""
    z = cv2.GaussianBlur(z.astype(np.float32), (0, 0), 0.03 / RES).astype(float)
    if seen.mean() < 0.3:
        return None
    y, x = np.mgrid[-1:1:z.shape[0] * 1j, -1:1:z.shape[1] * 1j]
    a = np.stack([x**i * y**j for i in range(4) for j in range(4 - i)], -1)
    k = seen.copy()
    for _ in range(4):
        r = z - a @ np.linalg.lstsq(a[k][::7], z[k][::7], rcond=None)[0]
        s = 1.48 * np.median(np.abs(r[k]))
        k = seen & (np.abs(r) < max(2.5 * s, 0.004))
    return r


def defects(m):
    """Dips and bumps that both halves of the frames agree on."""
    out = []
    if m["err"] * 1000 > MAX_ERR_MM:
        return out
    lim = max(MIN_MM / 1000, 3 * m["err"])
    for sign in (-1, 1):
        lab, n = label((sign * m["z"] > lim / 2) & m["seen"])
        for i in range(1, n + 1):
            k = lab == i
            if k.sum() * RES**2 < 0.01:
                continue
            peaks = [np.percentile(sign * h[k], 95) for h in m["halves"]]
            peak = np.mean(peaks)
            if peak < lim or min(peaks) < 0.5 * max(peaks):
                continue
            r, c = np.nonzero(k)
            out.append(dict(kind="dip" if sign < 0 else "bump", depth_mm=peak * 1000, error_mm=abs(peaks[0] - peaks[1]) * 500 + m["err"] * 1000,
                            length_m=np.ptp(r) * RES, width_m=np.ptp(c) * RES, area_m2=k.sum() * RES**2,
                            ahead_m=m["near"] + LENGTH - r.mean() * RES, right_m=c.mean() * RES - HALF))
    return out


def picture(m, path, found):
    z = np.clip(m["z"] * 1000, -60, 60)
    col = cv2.applyColorMap(((z + 60) / 120 * 255).astype(np.uint8), cv2.COLORMAP_TURBO)
    col[~m["seen"]] = 40
    im = np.hstack([cv2.cvtColor(prepare(m["top"]), cv2.COLOR_GRAY2BGR), col])
    for f in found:
        x, y = int((f["right_m"] + HALF) / RES), int((m["near"] + LENGTH - f["ahead_m"]) / RES)
        cv2.putText(im, f"{f['kind']} {f['depth_mm']:.0f} mm", (x + col.shape[1] - 40, y), 0, 0.5, (255, 255, 255), 1)
    cv2.imwrite(str(path), im)


def load(session):
    d = Path(session)
    if not (d / "frame_telemetry.csv").exists():
        sys.exit("Run tools/inspect_survey.py on this session first.")
    rows = list(csv.DictReader((d / "frame_telemetry.csv").open()))
    num = lambda k: np.array([float(r[k] or "nan") for r in rows])
    return json.loads((d / "session.json").read_text(encoding="utf-8-sig")), rows, num


def read_frames(session, rows, i, upside_down):
    c = cv2.VideoCapture(str(Path(session) / rows[i]["video_file"]))
    c.set(cv2.CAP_PROP_ORIENTATION_AUTO, 0)
    c.set(cv2.CAP_PROP_POS_FRAMES, int(rows[i - FRAMES]["frame_in_file"]))
    out = []
    for _ in range(FRAMES + 1):
        ok, im = c.read()
        if not ok:
            return None
        g = cv2.cvtColor(im, cv2.COLOR_BGR2GRAY)
        out.append(cv2.rotate(g, cv2.ROTATE_180) if upside_down else g)
    return out


def patch(session, i, height, near):
    meta, rows, num = load(session)
    down = meta["display_rotation"] == 3
    im = read_frames(session, rows, i, down)
    if im is None:
        return None
    s = np.r_[0, np.cumsum(num("speed_mps")[i - FRAMES + 1:i + 1] * np.diff(num("elapsed_realtime_ns")[i - FRAMES:i + 1]) / 1e9)]
    return measure(im, s[-1] - s[:-1], session_camera(meta, down), height, np.radians(num("cam_pitch_deg")[i]), near)


def job(a):
    session, i, height, near, out = a
    try:
        m = patch(session, i, height, near)
    except (np.linalg.LinAlgError, ValueError, cv2.error) as e:
        return i, None, [], str(e)
    if m is None:
        return i, None, [], "too little road detail"
    found = defects(m)
    if found or out[1]:
        picture(m, Path(out[0]) / f"frame_{i:06d}.jpg", found)
    return i, (m["err"] * 1000, m["seen"].mean()), found, ""


def roughness(acc, t0, t, speed, step=20.0):
    """Vertical shake per `step` metres, scaled to 50 km/h. acc: rows of time ns, ax, ay, az."""
    ta = (acc[:, 0] - t0) / 1e9
    a = acc[:, 1:]
    g = sosfiltfilt(butter(2, 0.3, fs=1 / np.median(np.diff(ta)), output="sos"), a, axis=0)
    up = ((a - g) * g).sum(1) / np.linalg.norm(g, axis=1)
    up = sosfiltfilt(butter(2, (0.8, 25), "band", fs=1 / np.median(np.diff(ta)), output="sos"), up)
    v = np.interp(ta, t, speed)
    s = np.r_[0, np.cumsum(v[1:] * np.diff(ta))]
    out = []
    for q in range(int(s[-1] // step)):
        k = (s >= q * step) & (s < (q + 1) * step) & (v > 5) & (ta >= t[0]) & (ta <= t[-1])
        if k.sum() > 20:
            out.append((q * step, ta[k].mean(), v[k].mean() * 3.6, np.sqrt(np.mean(up[k] ** 2)) * 13.9 / v[k].mean(), np.abs(up[k]).max()))
    return np.array(out)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("session")
    p.add_argument("--height", type=float, help="lens height above the road in m; default from the app")
    p.add_argument("--near", type=float, default=5.0, help="nearest road visible above the bonnet, m")
    p.add_argument("--at", type=float, help="only this time, in seconds from the start of the video")
    p.add_argument("--jobs", type=int, default=4)
    p.add_argument("--limit", type=int, default=0, help="at most this many patches, spread over the drive")
    a = p.parse_args()
    meta, rows, num = load(a.session)
    out = Path(a.session) / "road"
    out.mkdir(exist_ok=True)
    t = num("elapsed_realtime_ns")
    t0, t = t[0], (t - t[0]) / 1e9
    v, lat, lon, brg = (num(k) for k in ("speed_mps", "lat_deg", "lon_deg", "bearing_deg"))

    acc = [(int(r["sensor_timestamp_ns"]), *(float(r[k]) for k in ("ax_m_s2", "ay_m_s2", "az_m_s2")))
           for r in csv.DictReader((Path(a.session) / "accel.csv").open()) if None not in r.values()]
    rough = roughness(np.array(acc, float), t0, t, np.nan_to_num(v))
    with (out / "roughness.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow("distance_m,time_s,lat_deg,lon_deg,speed_kmh,shake_ms2_at_50,peak_ms2".split(","))
        for s, q, k, r, pk in rough:
            w.writerow([f"{s:.0f}", f"{q:.2f}", f"{np.interp(q, t, lat):.7f}", f"{np.interp(q, t, lon):.7f}", f"{k:.1f}", f"{r:.3f}", f"{pk:.2f}"])
    if len(rough):
        print(f"Roughness: {len(rough)} lengths of 20 m, median {np.median(rough[:, 3]):.2f}, roughest {rough[:, 3].max():.2f} m/s2 at {rough[rough[:, 3].argmax(), 1]:.0f} s")

    height = a.height or meta["camera"].get("camera_height_m") or sys.exit("Give the lens height above the road: --height 1.30")
    if meta["camera"].get("zoom_ratio", 1) < 1:
        sys.exit("Depth needs the main lens; the ultrawide's distortion is not calibrated.")
    dist = np.cumsum(np.nan_to_num(v) * np.gradient(t))
    if a.at is not None:
        todo = [int(np.argmin(np.abs(t - a.at)))]
    else:  # overlap by a quarter
        todo = [int(np.searchsorted(dist, s)) for s in np.arange(5, dist[-1], LENGTH * 0.75)]
    todo = [i for i in dict.fromkeys(todo) if i >= FRAMES and v[i] > 3 and rows[i]["gps_ok"] == "1"
            and rows[i - FRAMES]["video_file"] == rows[i]["video_file"]]
    if a.limit and len(todo) > a.limit:
        todo = [todo[int(k)] for k in np.linspace(0, len(todo) - 1, a.limit)]
    errs, bad = [], 0
    with (out / "defects.csv").open("w", newline="") as f, ProcessPoolExecutor(a.jobs) as pool:
        w = csv.writer(f)
        w.writerow("time_s,frame,lat_deg,lon_deg,kind,depth_mm,error_mm,length_m,width_m,area_m2,ahead_m,right_m".split(","))
        for i, stat, found, why in pool.map(job, [(a.session, i, height, a.near, (str(out), a.at is not None)) for i in todo]):
            if stat is None:
                bad += 1
                continue
            errs.append(stat[0])
            for q in found:
                b = np.radians(brg[i])
                n, e = q["ahead_m"] * np.cos(b) - q["right_m"] * np.sin(b), q["ahead_m"] * np.sin(b) + q["right_m"] * np.cos(b)
                w.writerow([f"{t[i]:.2f}", i, f"{lat[i] + n / 111000:.7f}", f"{lon[i] + e / 111320 / np.cos(np.radians(lat[i])):.7f}", q["kind"],
                            *(f"{q[k]:.0f}" for k in ("depth_mm", "error_mm")), *(f"{q[k]:.2f}" for k in ("length_m", "width_m", "area_m2", "ahead_m", "right_m"))])
                print(f"{t[i]:7.1f} s  {q['kind']:4} {q['depth_mm']:4.0f} mm +/- {q['error_mm']:.0f}, {q['length_m']:.2f} x {q['width_m']:.2f} m")
    print(f"Depth:     {len(errs)} patches measured, {bad} without enough road detail" + (f", typical error {np.median(errs):.1f} mm" if errs else ""))
    rough_ones = sum(e > MAX_ERR_MM for e in errs)
    if rough_ones:
        print(f"           {rough_ones} of them were too rough to report defects from (error over {MAX_ERR_MM} mm)")
    if errs and np.median(errs) > MAX_ERR_MM:
        print("WARNING:   too rough for potholes. Get the road nearer in the picture, in better light, with ROAD mode on.")


if __name__ == "__main__":
    main()
