# Road Survey Cam

Android Camera2 + GNSS + IMU synchronized road-survey recorder for the OnePlus 13R (Android 15/16).

## What It Records (per session in `survey_YYYYMMDD_HHMMSS/`)
All timestamps share one monotonic hardware clock (`SystemClock.elapsedRealtimeNanos()`):

| File | Contents |
|---|---|
| `video.mp4` | H.265 HEVC / H.264 video (`4K30 HEVC` default ~12.6 GB/hr, `4K30 H264`, `4K60 HEVC`, `1080p 60`, `1080p 30`), **EIS forced OFF**, focus lock at infinity, optional OIS off, optional voice-note mic |
| `frames.csv` | Per-frame `SENSOR_TIMESTAMP`, `elapsed_realtime_ns`, UTC, exposure, ISO, focal length, focus distance, rolling shutter skew, OIS/EIS state |
| `gps.csv` | Raw `GPS_PROVIDER` (no OS snapping): full-precision lat/lon, WGS84 & MSL altitude, Doppler speed/accuracy, bearing/accuracy, H/V accuracy, sat count & L5 dual-frequency sat count |
| `gps_fused.csv` | Concurrent Android `FUSED_PROVIDER` stream |
| `gnss_raw.csv` | Raw dual-frequency L1+L5 `GnssMeasurements` in Google GnssLogger CSV format (ready for RINEX/PPK) |
| `gyro.csv` / `gyro_uncal.csv` | High-rate calibrated + uncalibrated gyroscope (rad/s + bias) |
| `accel.csv` | High-rate accelerometer (m/s²) |
| `mag.csv` | High-rate magnetometer (µT) |
| `orientation.csv` | Both `GAME_ROTATION_VECTOR` (gyro+accel, immune to car chassis magnetism) and `ROTATION_VECTOR` (compass), with quaternions + roll/pitch/yaw |
| `markers.csv` | Timestamped + geotagged waypoints from tapping **MARK** while driving |
| `session.json` | Clock anchor (`elapsedRealtimeNanos` ↔ UTC), camera intrinsics/distortion, sensor list, concurrent camera IDs, row counts |

## Install on OnePlus 13R
1. Enable USB debugging or copy `app/build/outputs/apk/debug/app-debug.apk` to the phone.
2. Install via USB:
   ```powershell
   & "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
   ```
   Or tap the `.apk` on the phone and allow install from unknown sources.
3. On first launch, grant **Camera**, **Precise Location**, **Microphone** (for voice notes), and **Notifications** (foreground service).
4. Set **Battery → Don't optimize** for *Road Survey* in OxygenOS settings for long drives.

## Pull & Inspect a Drive Session
Tap **EXPORT** in the app to copy the latest session into `Download/RoadSurvey/<session>/` (visible directly over USB), or pull directly via ADB:
```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/com.tony.roadsurvey/files/surveys/ D:\Data\road-survey-cam\
C:\py\shared\Scripts\python.exe tools\inspect_survey.py D:\Data\road-survey-cam\surveys\survey_YYYYMMDD_HHMMSS
```
`inspect_survey.py` prints sync/accuracy stats and generates `frame_telemetry.csv` (interpolated GPS + speed + bearing + pitch/roll for every video frame) and `track.gpx`.
