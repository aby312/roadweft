"""Simulated drive with known answers: 50 m radius bend at 25 m/s, a stop, and a 6 s GPS gap.
Run: C:/py/shared/Scripts/python.exe tools/test_inspect_survey.py"""
import csv
import json
import subprocess
import sys
import tempfile
from pathlib import Path

import numpy as np

R, V, MONO = 50.0, 25.0, 36_307_000_000_000
LAT0, LON0 = -36.9, 174.6
M_LAT = 111_132.95 - 559.85 * np.cos(2 * np.radians(LAT0))
M_LON = 111_412.88 * np.cos(np.radians(LAT0)) - 93.5 * np.cos(3 * np.radians(LAT0))
T0 = 50_000_000_000_000


def truth(t):
    """North, east, speed, bearing. Moving for 20 s round the bend, then stopped."""
    a = V * np.minimum(t, 20.0) / R
    return R * np.sin(a), R * (1 - np.cos(a)), np.where(t < 20, V, 0.0), np.degrees(a) % 360


def dump(path, header, rows):
    with path.open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(header.split(","))
        w.writerows(rows)


def run(stamps, late_ms, wander=False):
    """stamps, as the OnePlus 13R does in turn:  main: both videos carry the main lens's time
    wide: both carry the ultrawide's, and 9 in 10 main frames are logged with it too.  own: each carries its own.
    late_ms: how long after the main lens the ultrawide exposes; over half a frame, the one before is nearer."""
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        (d / "session.json").write_text(json.dumps({
            "schema_version": 2, "status": "complete", "session_id": "sim", "display_rotation": 1,
            "boottime_minus_monotonic_ns": MONO,
            "camera": {"label": "sim", "video_width": 3840, "video_height": 2160, "target_fps": 30,
                       "wide": {"video_width": 3264, "video_height": 1836}},
            "counts": {"gnss_raw_rows": 100, "gnss_carrier_phase_rows": 90}}))
        ft = np.arange(0, 40, 1 / 30)
        ts = T0 + (ft * 1e9).astype(np.int64)
        wts = ts + late_ms * 1_000_000
        if wander:  # a busy phone: a frame later for a while, then a new steady gap
            wts[500:800] += 33_333_333
            wts[800:] += 7_000_000
        logged = np.where(np.arange(len(ts)) % 10 > 0, wts, ts) if stamps == "wide" else ts
        dump(d / "frames.csv", "frame_index,sensor_timestamp_ns,exposure_time_ns,ois_mode",
             [(i, x, 4_000_000, 0) for i, x in enumerate(logged)])
        # The encoder misses the first 3 frames and uses the other clock; new file at frame 600.
        kept = ts[3:]
        on_video = (wts if stamps == "wide" else ts)[3:]
        dump(d / "video_frames.csv", "video_frame,segment,frame_in_segment,segment_pts_us,camera_pts_us",
             [(i, i // 600, i % 600, (x - on_video[i // 600 * 600]) // 1000, (x - MONO) // 1000) for i, x in enumerate(on_video)])
        # Ultrawide: other clock, its video misses frames 0-4 and 900.
        dump(d / "wide_camera.csv", "frame_index,sensor_timestamp_ns", list(enumerate(wts)))
        wide_kept = [i for i in range(5, len(ts)) if i != 900]
        dump(d / "wide_frames.csv", "video_frame,segment,frame_in_segment,segment_pts_us,camera_pts_us",
             [(k, k // 500, k % 500, 0, ((ts if stamps == "main" else wts)[i] - MONO) // 1000) for k, i in enumerate(wide_kept)])
        gt = np.array([t for t in np.arange(-1, 42) if not 30 < t < 36], dtype=float)
        n, e, v, b = truth(np.maximum(gt, 0))
        dump(d / "gps.csv", "fix_elapsed_realtime_ns,fix_utc_ms,lat_deg,lon_deg,alt_wgs84_m,alt_msl_m,speed_mps,bearing_deg,horiz_acc_m",
             [(T0 + int(t * 1e9), 1_798_000_000_000 + int(t * 1000), LAT0 + n[i] / M_LAT, LON0 + e[i] / M_LON,
               43, "" if i == 5 else 9, v[i], b[i] if v[i] else "", 3) for i, t in enumerate(gt)])
        it = T0 + (np.arange(-0.5, 41, 0.0025) * 1e9).astype(np.int64)
        for name in ("gyro", "accel"):
            dump(d / f"{name}.csv", "sensor_timestamp_ns", [(x,) for x in it])
        # Phone upright in landscape (+x up, camera level), then tipped 5 deg so the camera looks up.
        h = np.radians(90 - 5) / 2
        dump(d / "orientation.csv", "sensor_timestamp_ns,source,qx,qy,qz,qw",
             [(x, "game", 0, -np.sin(h + np.radians(5)), 0, np.cos(h + np.radians(5))) for x in it[::4]])

        out = subprocess.run([sys.executable, Path(__file__).with_name("inspect_survey.py"), d],
                             capture_output=True, text=True)
        assert out.returncode == 0, out.stderr
        with (d / "frame_telemetry.csv").open() as f:
            rows = list(csv.DictReader(f))
        assert len(rows) == len(kept)
        assert [int(r["elapsed_realtime_ns"]) for r in rows] == list(kept), "wrong frame matched"
        assert (rows[600]["video_file"], rows[600]["frame_in_file"]) == ("video_001.mp4", "0")
        with (d / "lens_pairs.csv").open() as f:
            pairs = list(csv.DictReader(f))
        true_wide = wts[wide_kept]
        apart = np.array([np.abs(true_wide - x).min() for x in kept]) / 1e6
        assert abs(len(pairs) - (apart < 17).sum()) <= 2, "wrong number of lens pairs"
        for p in pairs:
            i = int(p["video_file"][6:9]) * 600 + int(p["frame_in_file"])
            k = int(p["wide_file"][5:8]) * 500 + int(p["wide_frame_in_file"])
            real = (true_wide[k] - kept[i]) / 1e6
            assert abs(real - float(p["wide_minus_main_ms"])) < 0.01 and abs(abs(real) - apart[i]) < 0.01, ("wrong lens pair", p)
        t = (kept - T0) / 1e9
        n, e, _, b = truth(t)
        dn = (np.array([float(r["lat_deg"]) for r in rows]) - LAT0) * M_LAT - n
        de = (np.array([float(r["lon_deg"]) for r in rows]) - LON0) * M_LON - e
        bend = (t > 1) & (t < 19)
        err = np.hypot(dn, de)[bend].max()
        assert err < 0.1, f"position error {err:.2f} m in the bend"
        stopped = t > 21
        assert np.ptp([float(r["bearing_deg"]) for r, s in zip(rows, stopped) if s]) < 0.01, "bearing moves while stopped"
        assert {r["alt_m"] for r in rows} == {"9.000"}, "height reference mixed"
        ok = np.array([int(r["gps_ok"]) for r in rows])
        assert not ok[(t > 30.1) & (t < 35.9)].any() and ok[t < 29.9].all()
        pitch, roll = float(rows[0]["cam_pitch_deg"]), float(rows[0]["cam_roll_deg"])
        assert abs(pitch - 5) < 0.1 and abs(roll) < 0.1, (pitch, roll)
        print(f"ok: bend error {err * 100:.1f} cm, camera pitch {pitch:.2f}, roll {roll:.2f}")


if __name__ == "__main__":
    for stamps, late_ms in (("main", -8), ("wide", -8), ("own", -8), ("main", 18)):
        run(stamps, late_ms)
    run("main", -8, wander=True)
