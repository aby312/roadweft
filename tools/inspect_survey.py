#!/usr/bin/env python3
"""
Check a Bump Map session and line its data up with the video.

Prints whether the recording is usable (stabilisation, dropped frames, GPS, IMU, carrier phase) and writes
  frame_telemetry.csv  one row per frame that is really in the video files
  track.gpx            the raw GPS track
  lens_pairs.csv       MAIN + WIDE only: the ultrawide frame taken with each main frame, and how far apart in time

Usage: C:/py/shared/Scripts/python.exe tools/inspect_survey.py <path/to/survey_YYYYMMDD_HHMMSS>

Position between the 1 Hz fixes follows a cubic through each fix's Doppler velocity, not a straight line: on
a 50 m radius bend at 90 km/h the straight line is 1.6 m off. Rows inside a GPS gap have gps_ok = 0.
"""

import csv
import datetime
import json
import sys
from pathlib import Path
from xml.sax.saxutils import escape

import numpy as np

MAX_GPS_GAP_S = 2.5
MIN_BEARING_SPEED = 1.5  # m/s; below this the GPS bearing is noise


def read_csv(path: Path):
    """Rows as dicts. Skips a half-written last line left by a crash."""
    if not path.exists():
        return []
    with path.open(encoding="utf-8-sig", newline="") as f:
        return [r for r in csv.DictReader(f) if None not in r.values() and None not in r]


def ints(rows, key):
    return np.array([int(r[key]) for r in rows], dtype=np.int64)


def floats(rows, key):
    return np.array([float(r[key]) if r[key] else np.nan for r in rows], dtype=float)


def match_frames(cam_ts_ns, sensor_ts_ns, *clock_offsets_ns):
    """Index into sensor_ts for each encoded frame, or -1. The encoder may use another clock than the app."""
    best = None
    for off in (0, *clock_offsets_ns):
        t = cam_ts_ns + off
        i = np.clip(np.searchsorted(sensor_ts_ns, t), 1, len(sensor_ts_ns) - 1)
        i = np.where((t - sensor_ts_ns[i - 1]) < (sensor_ts_ns[i] - t), i - 1, i)
        idx = np.where(np.abs(sensor_ts_ns[i] - t) < 2_000_000, i, -1)
        if best is None or (idx >= 0).sum() > (best >= 0).sum():
            best = idx
    return best


def hermite(t, x, v, q):
    """Cubic through positions x with velocities v at times t. Clamped outside the range."""
    q = np.clip(q, t[0], t[-1])
    i = np.clip(np.searchsorted(t, q, side="right") - 1, 0, len(t) - 2)
    h = t[i + 1] - t[i]
    s = (q - t[i]) / h
    return ((2 * s**3 - 3 * s**2 + 1) * x[i] + (s**3 - 2 * s**2 + s) * h * v[i]
            + (-2 * s**3 + 3 * s**2) * x[i + 1] + (s**3 - s**2) * h * v[i + 1])


def camera_angles(rows, display_rotation):
    """Camera pitch (up +) and roll in degrees from the logged quaternions.

    The logged Euler angles are for a phone lying flat and swap meaning when it is mounted upright."""
    x, y, z, w = (floats(rows, k) for k in ("qx", "qy", "qz", "qw"))
    up = np.stack([2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)])
    pitch = np.degrees(np.arcsin(np.clip(-up[2], -1, 1)))
    side = -1 if display_rotation == 3 else 1  # landscape, either way up
    roll = np.degrees(np.unwrap(np.arctan2(up[1] * side, up[0] * side)))
    return pitch, roll


def match_two_lenses(d, meta, frames, video, warnings):
    """For MAIN + WIDE: the row in frames and the true time of each main video frame, and the wide video's rows.

    The OnePlus 13R stamps both videos with one lens's time (which lens changes between recordings), and for some
    frames gives both lenses that same time. Really the two frames of one request are some ms apart, and that jumps by
    whole frames when the phone is busy. So take it from the nearest frame where both times are given, then pair on
    real time."""
    clocks = 0, meta["boottime_minus_monotonic_ns"], meta["camera"].get("clock_offset_ns", 0)
    main = ints(frames, "sensor_timestamp_ns")
    by_row = {r["frame_index"]: int(r["sensor_timestamp_ns"]) for r in read_csv(d / "wide_camera.csv")}
    wide = np.array([by_row.get(r["frame_index"], t) for r, t in zip(frames, main)], dtype=np.int64)
    told = np.abs(wide - main) > 100_000
    apart = np.zeros(len(main), dtype=np.int64)
    if told.any():
        t = np.flatnonzero(told)
        i = np.clip(np.searchsorted(t, np.arange(len(main))), 1, max(len(t) - 1, 1)) if len(t) > 1 else np.zeros(len(main), dtype=int)
        if len(t) > 1:
            i = np.where(np.arange(len(main)) - t[i - 1] < t[i] - np.arange(len(main)), i - 1, i)
        apart = (wide - main)[t[i]]

    def nearest(t, stamps):
        order = np.argsort(stamps)
        x = stamps[order]
        i = np.clip(np.searchsorted(x, t), 1, len(x) - 1)
        i = np.where(t - x[i - 1] < x[i] - t, i - 1, i)
        return order[i], np.abs(x[i] - t)

    def rows(path_rows):
        """Row in frames for each video frame, or -1, and whether the video carries the ultrawide's time."""
        best = None
        for off in clocks:
            t = ints(path_rows, "camera_pts_us") * 1000 + off
            (im, em), (iw, ew) = nearest(t, main), nearest(t, wide)
            k = np.where(np.minimum(em, ew) < 2_000_000, np.where(em <= ew, im, iw), -1)
            if best is None or (k >= 0).sum() > (best[0] >= 0).sum():
                ask = (k >= 0) & told[k]
                best = k, bool(ask.any() and (ew < em)[ask].mean() > 0.5)
        return best

    match, has_wide_time = rows(video)
    main_true = np.where(told, main, main - apart if has_wide_time else main)
    wide_true = main_true + apart
    times = main_true[match]
    wvideo = read_csv(d / "wide_frames.csv")
    wmatch = rows(wvideo)[0] if wvideo else np.array([], dtype=int)

    info = meta["camera"]["wide"]
    if info.get("ended_early"):
        warnings.append(f"second lens stopped early: {info['ended_early']}")
    if (wmatch >= 0).sum() < 2:
        warnings.append("second lens recorded nothing usable")
        return match, times
    wrows = [r for r, k in zip(wvideo, wmatch) if k >= 0]
    i, _ = nearest(times, wide_true[wmatch[wmatch >= 0]])
    off = (wide_true[wmatch[wmatch >= 0]][i] - times) / 1e6
    half_frame = 500 / meta["camera"]["target_fps"] + 1
    good = [(v, wrows[j], o) for v, k, j, o in zip(video, match, i, off) if k >= 0 and abs(o) < half_frame]
    with (d / "lens_pairs.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["video_file", "frame_in_file", "wide_file", "wide_frame_in_file", "wide_minus_main_ms"])
        for v, x, o in good:
            w.writerow([f"video_{int(v['segment']):03d}.mp4", v["frame_in_segment"],
                        f"wide_{int(x['segment']):03d}.mp4", x["frame_in_segment"], f"{o:.3f}" if told.any() else ""])
    share = len(good) / max((match >= 0).sum(), 1)
    print(f"2nd lens: {info.get('video_width')}x{info.get('video_height')}, {len(wvideo)} frames, {share:.1%} of main frames "
          f"paired, " + (f"{np.median([o for *_, o in good] or [0]):+.2f} ms apart (given on {told.mean():.0%} of frames)" if told.any() else "time apart not given"))
    if share < 0.99:
        warnings.append(f"{1 - share:.1%} of main frames have no ultrawide frame")
    return match, times


def write_gpx(gps, path, name):
    out = ['<?xml version="1.0" encoding="UTF-8"?>',
           '<gpx version="1.1" creator="Bump Map" xmlns="http://www.topografix.com/GPX/1/1">',
           f"  <trk><name>{escape(name)}</name><trkseg>"]
    key = altitude_key(gps)
    for r in gps:
        t = datetime.datetime.fromtimestamp(int(r["fix_utc_ms"]) / 1000, tz=datetime.timezone.utc)
        ele = f"<ele>{r[key]}</ele>" if r[key] else ""
        out.append(f'    <trkpt lat="{r["lat_deg"]}" lon="{r["lon_deg"]}">{ele}'
                   f'<time>{t.isoformat(timespec="milliseconds").replace("+00:00", "Z")}</time></trkpt>')
    out += ["  </trkseg></trk>", "</gpx>"]
    path.write_text("\n".join(out), encoding="utf-8")


def altitude_key(gps):
    """One height reference for the whole drive. Sea level and WGS84 differ by over 30 m in New Zealand."""
    return "alt_msl_m" if sum(bool(r["alt_msl_m"]) for r in gps) > 0.9 * len(gps) else "alt_wgs84_m"


def interp_known(q, t, a):
    """np.interp that skips missing values instead of spreading them."""
    k = np.isfinite(a)
    return np.interp(q, t[k], a[k]) if k.any() else np.full(len(q), np.nan)


def rate(ts):
    return (len(ts) - 1) * 1e9 / (ts[-1] - ts[0]) if len(ts) > 1 else 0.0


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    d = Path(sys.argv[1])
    meta = json.loads((d / "session.json").read_text(encoding="utf-8-sig"))
    if meta.get("schema_version", 1) < 2:
        sys.exit("Recorded by app 1.0, which does not log which camera frame became which video frame.")
    cam = meta["camera"]
    warnings = []

    print(f"Session:  {meta['session_id']} ({meta['status']})")
    print(f"Camera:   {cam['label']} {cam['video_width']}x{cam['video_height']}@{cam['target_fps']}")
    if meta["status"] != "complete":
        warnings.append("app stopped mid-recording; the last video segment is probably unreadable")

    frames, video = read_csv(d / "frames.csv"), read_csv(d / "video_frames.csv")
    gps, orient = read_csv(d / "gps.csv"), read_csv(d / "orientation.csv")
    if len(frames) < 2 or not video:
        sys.exit("No video frames recorded.")

    # Video
    sensor_ts = ints(frames, "sensor_timestamp_ns")
    match = match_frames(ints(video, "camera_pts_us") * 1000, sensor_ts, meta["boottime_minus_monotonic_ns"],
                         cam.get("clock_offset_ns", 0))
    times = sensor_ts[match]
    if "wide" in cam:
        match, times = match_two_lenses(d, meta, frames, video, warnings)
    ok = match >= 0
    if not ok.any():
        sys.exit("Video and camera timestamps do not match at all.")
    vts = times[ok]
    gaps = np.diff(vts) / 1e9
    period = 1 / cam["target_fps"]
    dropped = int(np.round(gaps / period - 1).clip(0).sum())
    exposure = floats(frames, "exposure_time_ns") / 1e6
    print(f"Video:    {len(video)} frames in {len({r['segment'] for r in video})} file(s), {rate(vts):.2f} fps, "
          f"{dropped} dropped, longest gap {gaps.max() * 1000 if len(gaps) else 0:.0f} ms")
    print(f"Exposure: median {np.median(exposure):.1f} ms, 95 % under {np.percentile(exposure, 95):.1f} ms")
    if (~ok).sum() > 5:  # the last couple are always cut off by STOP
        warnings.append(f"{(~ok).sum()} video frames have no camera metadata and are left out")
    if dropped > 0.01 * len(video):
        warnings.append(f"{dropped} frames dropped")
    limit = cam.get("shutter_limit", 0)
    slow = (exposure > (1000 / limit if limit else 5) * 1.05).mean()
    print(f"Shutter:  limit {f'1/{limit} s' if limit else 'off'}, {slow:.0%} of frames slower than 1/{limit or 200} s")
    if slow > 0.2:
        warnings.append(f"{slow:.0%} of frames may be motion-blurred: too dark, or the shutter limit is off")

    if "focus_distance_diopters" in frames[0] and cam.get("zoom_ratio", 1) >= 1:
        focus = floats(frames, "focus_distance_diopters")
        jumps = (np.abs(np.diff(focus)) > 0.3).sum()
        print(f"Focus:    median {np.nanmedian(focus):.2f} dioptres, {jumps} jumps")
        if meta.get("device_model") == "CPH2645" and np.nanmedian(focus) < 0.5:
            warnings.append("main lens focused past infinity: the picture is blurred (FOCUS: INF in app 1.3.2 and older)")
        if jumps > 5:
            warnings.append("autofocus was hunting: use FOCUS: FAR")

    # Phones' own flags can be wrong. On the OnePlus 13R EIS always says on (the video is not cropped for it) and OIS
    # says off while the main lens is stabilising. Measure any phone with check_stabilisation.py.
    known = meta.get("device_model") == "CPH2645"
    if known and cam.get("zoom_ratio", 1) >= 1:
        print("OIS:      active: trust the gyro for roll and slow turns, not for quick pitch and yaw")
    elif known:
        print("OIS:      none (ultrawide)")
    else:
        for key, name in (("eis_mode", "EIS"), ("ois_mode", "OIS")):
            if key not in frames[0]:
                continue
            on = (ints(frames, key) > 0).mean()
            print(f"{name}:      reported {'off' if on == 0 else f'on for {on:.0%} of frames'}")
            if on:
                warnings.append(f"{name} reported on: run check_stabilisation.py on a twist clip from this phone")
    if cam.get("clock") == "unknown":
        warnings.append("camera uses an unknown clock: video and GPS are lined up only to a few tens of ms")

    # IMU
    for name in ("gyro", "accel"):
        ts = ints(read_csv(d / f"{name}.csv"), "sensor_timestamp_ns")
        if len(ts) < 2:
            warnings.append(f"no {name} data")
            continue
        worst = np.diff(ts).max() / 1e6
        print(f"{name.capitalize() + ':':<9} {rate(ts):.0f} Hz, longest gap {worst:.0f} ms")
        if worst > 50:
            warnings.append(f"{name} has a {worst:.0f} ms gap")

    # Raw GNSS
    counts = meta.get("counts", {})
    if counts.get("gnss_raw_rows"):
        share = counts.get("gnss_carrier_phase_rows", 0) / counts["gnss_raw_rows"]
        print(f"Raw GNSS: {counts['gnss_raw_rows']} rows, {share:.0%} with carrier phase")
        if share < 0.3:
            warnings.append("little or no carrier phase: PPK will not work on this drive")

    # GPS onto frames
    n = len(vts)
    cols = {k: np.full(n, np.nan) for k in ("lat", "lon", "alt", "speed", "bearing", "acc")}
    gps_ok = np.zeros(n, dtype=int)
    if len(gps) >= 2:
        write_gpx(gps, d / "track.gpx", meta["session_id"])
        t_ns = ints(gps, "fix_elapsed_realtime_ns")
        keep = np.concatenate([[True], np.diff(t_ns) > 0])
        gps, t_ns = [r for r, k in zip(gps, keep) if k], t_ns[keep]
    if len(gps) >= 2:
        t, q = (t_ns - t_ns[0]) / 1e9, (vts - t_ns[0]) / 1e9
        lat, lon, acc = floats(gps, "lat_deg"), floats(gps, "lon_deg"), floats(gps, "horiz_acc_m")
        alt, speed, bearing = floats(gps, altitude_key(gps)), floats(gps, "speed_mps"), floats(gps, "bearing_deg")
        print(f"GPS:      {rate(t_ns):.2f} Hz, accuracy median {np.nanmedian(acc):.1f} m, worst {np.nanmax(acc):.1f} m, "
              f"longest gap {np.diff(t).max():.1f} s, height = {altitude_key(gps)}")

        m_lat = 111_132.95 - 559.85 * np.cos(2 * np.radians(lat[0]))
        m_lon = 111_412.88 * np.cos(np.radians(lat[0])) - 93.5 * np.cos(3 * np.radians(lat[0]))
        north, east = (lat - lat[0]) * m_lat, (lon - lon[0]) * m_lon
        vn, ve = np.gradient(north, t), np.gradient(east, t)
        moving = (speed > MIN_BEARING_SPEED) & np.isfinite(bearing)
        vn = np.where(moving, speed * np.cos(np.radians(bearing)), vn)
        ve = np.where(moving, speed * np.sin(np.radians(bearing)), ve)
        still = speed < 0.3
        vn[still] = ve[still] = 0

        cols["lat"] = lat[0] + hermite(t, north, vn, q) / m_lat
        cols["lon"] = lon[0] + hermite(t, east, ve, q) / m_lon
        cols["alt"], cols["speed"], cols["acc"] = (interp_known(q, t, a) for a in (alt, speed, acc))
        # Hold the last real bearing while stopped; never invent north.
        if moving.any():
            tm, bm = t[moving], np.degrees(np.unwrap(np.radians(bearing[moving])))
            cols["bearing"] = np.interp(q, tm, bm) % 360
        i = np.clip(np.searchsorted(t, q), 1, len(t) - 1)
        gps_ok = ((q >= t[0]) & (q <= t[-1] + 1.1) & (t[i] - t[i - 1] <= MAX_GPS_GAP_S)).astype(int)
        if gps_ok.mean() < 0.99:
            warnings.append(f"{1 - gps_ok.mean():.1%} of frames have no trustworthy GPS (gps_ok = 0)")
    else:
        warnings.append("no GPS track")

    pitch = roll = np.full(n, np.nan)
    game = [r for r in orient if r["source"] == "game"]
    if len(game) >= 2:
        ot = ints(game, "sensor_timestamp_ns")
        p, r = camera_angles(game, meta["display_rotation"])
        pitch = np.interp(vts - ot[0], ot - ot[0], p)
        roll = (np.interp(vts - ot[0], ot - ot[0], r) + 180) % 360 - 180

    def f(x, places):
        return "" if np.isnan(x) else f"{x:.{places}f}"

    out = d / "frame_telemetry.csv"
    with out.open("w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["video_file", "frame_in_file", "file_time_s", "elapsed_realtime_ns", "gps_ok", "lat_deg", "lon_deg",
                    "alt_m", "speed_mps", "bearing_deg", "horiz_acc_m", "cam_pitch_deg", "cam_roll_deg", "exposure_ms"])
        for k, (v, m) in enumerate(zip([v for v, o in zip(video, ok) if o], match[ok])):
            w.writerow([f"video_{int(v['segment']):03d}.mp4", v["frame_in_segment"], f"{int(v['segment_pts_us']) / 1e6:.6f}",
                        vts[k], gps_ok[k], f(cols["lat"][k], 9), f(cols["lon"][k], 9), f(cols["alt"][k], 3),
                        f(cols["speed"][k], 3), f(cols["bearing"][k], 3), f(cols["acc"][k], 2),
                        f(pitch[k], 3), f(roll[k], 3), f(exposure[m], 3)])
    print(f"Wrote:    {out.name}, track.gpx")
    for r in read_csv(d / "events.csv"):
        print(f"Event:    {(int(r['elapsed_realtime_ns']) - vts[0]) / 1e9:8.1f} s  {r['event']}")
    print("\n" + ("\n".join("WARNING:  " + w for w in warnings) if warnings else "Usable: no problems found."))


if __name__ == "__main__":
    main()
