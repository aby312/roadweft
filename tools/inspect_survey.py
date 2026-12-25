#!/usr/bin/env python3
"""
Inspect and align a RoadSurveyCam session folder:
  - Checks clock sync between video frames, GPS, IMU, and orientation
  - Prints sample rates, GPS accuracy stats, and L5 dual-frequency lock stats
  - Exports `frame_telemetry.csv` (interpolated GPS + speed + bearing + pitch/roll
    for every video frame) and `track.gpx` for GIS / Blender / sim track builders.

Usage:
  C:/py/shared/Scripts/python.exe tools/inspect_survey.py <path/to/survey_YYYYMMDD_HHMMSS>
"""

import csv
import json
import math
import sys
from pathlib import Path
from xml.sax.saxutils import escape


def read_csv_rows(path: Path):
    if not path.exists():
        return []
    with path.open("r", encoding="utf-8-sig") as f:
        return list(csv.DictReader(f))


def interp_series(ts_ns, vals, query_ns):
    """Linear interpolation on sorted timestamp array (returns None outside range)."""
    if not ts_ns:
        return None
    if query_ns <= ts_ns[0]:
        return vals[0]
    if query_ns >= ts_ns[-1]:
        return vals[-1]
    lo, hi = 0, len(ts_ns) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if ts_ns[mid] <= query_ns:
            lo = mid
        else:
            hi = mid
    t0, t1 = ts_ns[lo], ts_ns[hi]
    if t1 == t0:
        return vals[lo]
    alpha = (query_ns - t0) / (t1 - t0)
    return vals[lo] + alpha * (vals[hi] - vals[lo])


def interp_angle_deg(ts_ns, degs, query_ns):
    """Shortest-arc linear interpolation for headings/angles in degrees."""
    if not ts_ns:
        return None
    if query_ns <= ts_ns[0]:
        return degs[0]
    if query_ns >= ts_ns[-1]:
        return degs[-1]
    lo, hi = 0, len(ts_ns) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if ts_ns[mid] <= query_ns:
            lo = mid
        else:
            hi = mid
    t0, t1 = ts_ns[lo], ts_ns[hi]
    if t1 == t0:
        return degs[lo]
    alpha = (query_ns - t0) / (t1 - t0)
    diff = ((degs[hi] - degs[lo] + 180.0) % 360.0) - 180.0
    return (degs[lo] + alpha * diff) % 360.0


def write_gpx(gps_rows, out_path: Path, name: str):
    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<gpx version="1.1" creator="RoadSurveyCam" xmlns="http://www.topografix.com/GPX/1/1">',
        f"  <trk><name>{escape(name)}</name><trkseg>",
    ]
    for r in gps_rows:
        lat = r["lat_deg"]
        lon = r["lon_deg"]
        ele = r["alt_msl_m"] or r["alt_wgs84_m"]
        utc_ms = int(r["fix_utc_ms"])
        sec = utc_ms / 1000.0
        import datetime

        iso = datetime.datetime.fromtimestamp(sec, tz=datetime.timezone.utc).strftime(
            "%Y-%m-%dT%H:%M:%S.%f"
        )[:-3] + "Z"
        ele_xml = f"<ele>{ele}</ele>" if ele else ""
        lines.append(f'    <trkpt lat="{lat}" lon="{lon}">{ele_xml}<time>{iso}</time></trkpt>')
    lines.append("  </trkseg></trk>")
    lines.append("</gpx>")
    out_path.write_text("\n".join(lines), encoding="utf-8")


def main():
    if len(sys.argv) < 2:
        print("Usage: python inspect_survey.py <session_dir>")
        sys.exit(1)

    session_dir = Path(sys.argv[1])
    meta_path = session_dir / "session.json"
    if not meta_path.exists():
        print(f"Missing session.json in {session_dir}")
        sys.exit(1)

    meta = json.loads(meta_path.read_text(encoding="utf-8-sig"))
    print(f"Session:  {meta['session_id']}")
    print(f"Device:   {meta['device_manufacturer']} {meta['device_model']} (Android {meta['android_release']})")
    print(f"Duration: {meta['duration_s']:.2f} s")
    cam = meta["camera"]
    print(
        f"Camera:   {cam['label']} {cam['video_width']}x{cam['video_height']}@{cam['target_fps']}fps "
        f"| ts_src={cam['timestamp_source']} | EIS_off={cam['eis_disabled']} OIS_off={cam['ois_disabled']} INF={cam['focus_locked_infinity']}"
    )

    frames = read_csv_rows(session_dir / "frames.csv")
    gps = read_csv_rows(session_dir / "gps.csv")
    gyro = read_csv_rows(session_dir / "gyro.csv")
    orient = read_csv_rows(session_dir / "orientation.csv")

    dur = max(meta["duration_s"], 1e-6)
    print(f"Counts:   frames={len(frames)} ({len(frames)/dur:.1f} fps), gps={len(gps)} ({len(gps)/dur:.2f} Hz), gyro={len(gyro)} ({len(gyro)/dur:.1f} Hz)")

    if gps:
        accs = [float(r["horiz_acc_m"]) for r in gps if r["horiz_acc_m"]]
        l5 = [int(r["l5_satellites_used"]) for r in gps if r.get("l5_satellites_used")]
        if accs:
            accs_sorted = sorted(accs)
            med = accs_sorted[len(accs_sorted) // 2]
            print(f"GPS acc:  median={med:.2f} m, min={accs_sorted[0]:.2f} m, max={accs_sorted[-1]:.2f} m")
        if l5:
            print(f"L5 sats:  max={max(l5)}, avg={sum(l5)/len(l5):.1f}")
        write_gpx(gps, session_dir / "track.gpx", meta["session_id"])
        print(f"Wrote:    {session_dir / 'track.gpx'}")

    if frames and gps:
        use_sensor_ts = cam.get("timestamp_source") == "REALTIME"
        gps_t = [int(r["fix_elapsed_realtime_ns"]) for r in gps]
        gps_lat = [float(r["lat_deg"]) for r in gps]
        gps_lon = [float(r["lon_deg"]) for r in gps]
        gps_alt = [float(r["alt_msl_m"] or r["alt_wgs84_m"] or 0.0) for r in gps]
        gps_spd = [float(r["speed_mps"] or 0.0) for r in gps]
        gps_brg = [float(r["bearing_deg"] or 0.0) for r in gps]
        gps_acc = [float(r["horiz_acc_m"] or 99.0) for r in gps]

        game_o = [r for r in orient if r["source"] == "game"]
        o_t = [int(r["sensor_timestamp_ns"]) for r in game_o]
        o_pitch = [float(r["pitch_deg"]) for r in game_o]
        o_roll = [float(r["roll_deg"]) for r in game_o]

        t0 = int(frames[0]["sensor_timestamp_ns" if use_sensor_ts else "elapsed_realtime_ns"])
        out_csv = session_dir / "frame_telemetry.csv"
        with out_csv.open("w", newline="", encoding="utf-8") as f:
            w = csv.writer(f)
            w.writerow([
                "frame_index", "video_time_s", "elapsed_realtime_ns",
                "lat_deg", "lon_deg", "alt_m", "speed_mps", "bearing_deg",
                "horiz_acc_m", "pitch_deg", "roll_deg"
            ])
            for fr in frames:
                t = int(fr["sensor_timestamp_ns" if use_sensor_ts else "elapsed_realtime_ns"])
                vt = (t - t0) * 1e-9
                w.writerow([
                    fr["frame_index"],
                    f"{vt:.6f}",
                    t,
                    f"{interp_series(gps_t, gps_lat, t):.9f}",
                    f"{interp_series(gps_t, gps_lon, t):.9f}",
                    f"{interp_series(gps_t, gps_alt, t):.3f}",
                    f"{interp_series(gps_t, gps_spd, t):.3f}",
                    f"{interp_angle_deg(gps_t, gps_brg, t):.3f}",
                    f"{interp_series(gps_t, gps_acc, t):.2f}",
                    f"{interp_series(o_t, o_pitch, t):.3f}" if o_t else "",
                    f"{interp_series(o_t, o_roll, t):.3f}" if o_t else "",
                ])
        print(f"Wrote:    {out_csv}")


if __name__ == "__main__":
    main()
