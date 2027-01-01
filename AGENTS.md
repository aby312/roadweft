# Bump Map (`road-survey-cam`)

Android Camera2 + GNSS + IMU synchronized road-survey recorder built on a OnePlus 13R, meant for any Android 10+ phone, to capture survey drives for building accurate sim tracks (e.g. `scenic-drive-nz`).

## Architecture
- Pure Kotlin Android app (app ID `app.roadweft`, from the old name Roadweft: never change it, code package `com.tony.roadsurvey`, minSdk 29, targetSdk 35).
- All streams share one monotonic hardware clock (`SystemClock.elapsedRealtimeNanos()`):
  - `video_NNN.mp4` (MediaCodec, 2-minute segments) + `frames.csv` (every camera frame) + `video_frames.csv` (every encoded frame, joined by camera timestamp, never by row).
  - `gps.csv` (raw `GPS_PROVIDER`: lat, lon, WGS84 + MSL altitude, Doppler speed, bearing, accuracies, sat/L5 counts) + `gps_fused.csv`.
  - `gnss_raw.csv` (Google GnssLogger-format raw L1+L5 `GnssMeasurements` for optional PPK).
  - `gyro.csv`, `gyro_uncal.csv`, `accel.csv`, `mag.csv`, `orientation.csv` (`GAME_ROTATION_VECTOR` + `ROTATION_VECTOR`).
  - `markers.csv` (live one-tap `MARK` waypoints) and `session.json` (camera intrinsics, distortion, clock anchor, concurrent camera sets).
- `tools/inspect_survey.py` verifies sync and generates per-frame interpolated `frame_telemetry.csv` and `track.gpx` using `C:/py/shared/Scripts/python.exe`.

## Build
- Requires JDK 17 (`JAVA_HOME`) and Android SDK 35 (`ANDROID_HOME`).
- Build APK: `.\gradlew.bat assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`.
- Install over USB: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
- Clock tests: `.\gradlew.bat testDebugUnitTest`. An Android 10 emulator image is installed for testing the app without a phone.
- `ClockBase` puts every camera and sensor timestamp on boottime; anything measured wrong on one phone goes in `KnownPhones`.
- Test the inspector: `C:/py/shared/Scripts/python.exe tools/test_inspect_survey.py`.
- Test the road surface tool (25 s, simulated potholes): `C:/py/shared/Scripts/python.exe tools/test_road_surface.py`.
- `MAIN + WIDE` records both physical lenses behind camera 0. A fault in the second lens must never stop the main video (`endWide`).
- A lens reporting `APPROXIMATE` focus calibration must not be locked at 0 dioptres; see `farFocus`.
