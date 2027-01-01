# Roadweft

Records road video, GNSS and IMU on one clock, for building sim tracks. Android 10 or newer. Built on a OnePlus 13R; other phones adapt automatically but are untested until they pass the phone check.

The name was picked on 25 Dec 2026: no app, GitHub project or company called Roadweft was found, and the .com, .app and .com.au were free. Trademark registers were not searched directly. The app ID is `app.roadweft` and must never change once released. (The code package is still `com.tony.roadsurvey`.)

## Using another phone
1. Install the APK, allow **Camera** and **Precise location**, and set the app's battery use to **Unrestricted**.
2. Outside, tap **PHONE CHECK**, aim at something detailed a few metres away and turn the phone gently every way for 20 s. Tap **Share** and send the result. It holds no position.
3. FAIL on any line means that phone's drives cannot be used yet.
4. To see whether stabilisation is really off, run `tools/check_stabilisation.py` on that recording. The phone's own flags can be wrong.

The app corrects a camera or sensor that uses the other Android clock (`clock` and `imu_clock` in `session.json`), falls back to H.264 or a smaller size, and steps the size down if no video arrives in 5 s. Sound is off unless MIC is turned on.

## Shutter limit
**SHUTTER: 1/200** (on by default) stops the blur that Android's own auto-exposure causes in shade, where it picks 1/50 s. The app meters the preview five times a second and raises ISO instead. Past ISO 3200 it lets the shutter get slower rather than go dark. If the app is hidden, the phone's own auto-exposure takes over until it is back. Tap the button for AUTO.

Why (25 Dec 2026, 8 places rebuilt in 3D with each lens): the worst rebuild with each lens was at 1/50 s. Tested on the OnePlus 13R the same evening by torchlight: both lenses held 1/200 s at the brightness the phone's own exposure gives, at 30 fps, and settled in about a second when the light went out. Not yet tried on a drive.

The phone's own exposure adds about 2 to 3 times more gain than the ISO it reports, so expect a higher ISO here for the same picture. The ultrawide stops at ISO 1600. Keep the screen on: the limit does not work while the phone is locked.

## Focus
**FOCUS: FAR** locks the lens on the far distance. On the OnePlus 13R's main lens that is about 0.9 dioptres on its own scale, taken from where autofocus sat on a day of driving. App 1.3.2 and older locked it at 0 (**FOCUS: INF**), which blurs the whole picture on that lens. Phones whose lens is not calibrated use autofocus. Checked on a still phone in daylight: houses and power lines across a road are sharp. Not yet checked in a moving car.

## Two lenses at once
Tap the lens button until it says **MAIN + WIDE**. The ultrawide is then recorded beside the main lens: more verge, kerb and signs, at about 1.7 times the storage. It is only offered on phones that let apps use both lenses. If the ultrawide fails, the app beeps, logs it and carries on with the main lens.

`inspect_survey.py` writes `lens_pairs.csv`, which says which ultrawide frame belongs to each main frame and how far apart they were taken. The lenses are 17 mm apart on the OnePlus 13R, too close for pothole depth: that still comes from the main lens moving along the road.

The app remembers the lens, focus, shutter, video size, raw GPS and microphone choices.

## ROAD mode: potholes and bumps
Tap **SHUTTER** until it says **ROAD: 1/1000**. It exposes for the road, not the scenery, and focuses nearer. Needs daylight: in shade the shutter gets slower. It asks for the lens height above the road; depth scales with that number.

The lines on the preview show how far ahead the road is, for a flat road. Road must be visible at a **green line (5 m or nearer)** above the bonnet. If the bonnet hides it, tilting does not help: move the phone higher or further forward.

```powershell
C:\py\shared\Scripts\python.exe tools\inspect_survey.py <session>
C:\py\shared\Scripts\python.exe tools\road_surface.py <session> --near 5
```
`road_surface.py` writes `road/roughness.csv` (relative shake per 20 m, not IRI), `road/defects.csv` and a picture of each defect. Patches with an error over 8 mm report nothing.

| Simulated road, camera 1.3 m up (26 Dec 2026) | True | Measured |
|---|---|---|
| Pothole 60 cm wide | 50 mm | 48 mm |
| Shallow dish | 25 mm | 22 mm |
| Bump | 30 mm | 28 mm |
| Pothole 24 cm wide | 50 mm | **17 mm**: the camera cannot see its floor |

The simulation leaves out lens stabilisation, lens distortion and dull light, so real roads will be worse. **Not yet checked against a real pothole.** An evening drive with the bonnet hiding the nearest 7 m gave errors of about 50 mm: unusable. Test: `tools/test_road_surface.py`.

**Pothole check, about 20 minutes.** Pick a quiet, legal, safe spot and measure only when there is no traffic.
1. Find 3 to 5 potholes or dips, some over 40 cm wide. Lay a straight edge across each and measure the deepest point, length and width. Photograph each with the ruler.
2. Mount the phone, measure the lens height, turn on ROAD mode and check the green line.
3. Drive over each one at 30 and 50 km/h, twice, in daylight with the sun behind. A passenger taps MARK at each.
4. Compare the depths with `road/defects.csv`.

**Privacy:** a recording holds the exact route. Start and stop away from home before sharing it.

## What It Records (per session in `survey_YYYYMMDD_HHMMSS/`)
All timestamps share one monotonic hardware clock (`SystemClock.elapsedRealtimeNanos()`):

| File | Contents |
|---|---|
| `video_000.mp4`, `video_001.mp4`, ... | Video in 2-minute files with no frames lost between them (`4K30 HEVC` default, about 16 GB/h). A crash can lose only the last file |
| `audio.aac` | Voice notes, only if MIC is on; start time is in `session.json` |
| `frames.csv` | Every camera frame: `SENSOR_TIMESTAMP`, exposure, ISO, focus, rolling shutter skew, OIS state, active physical camera |
| `video_frames.csv` | Every frame that is really in the video files, with its camera timestamp. Join to `frames.csv` on time, **not** on row number |
| `wide_000.mp4`, ..., `wide_frames.csv`, `wide_camera.csv` | Only with MAIN + WIDE: the ultrawide's video, its encoded frames and its camera data |
| `events.csv` | Camera restarts, stalls, GPS lost and back, IMU stalls, heat warnings |
| `gps.csv` | Raw `GPS_PROVIDER` (no OS snapping): full-precision lat/lon, WGS84 & MSL altitude, Doppler speed/accuracy, bearing/accuracy, H/V accuracy, sat count & L5 dual-frequency sat count |
| `gps_fused.csv` | Concurrent Android `FUSED_PROVIDER` stream |
| `gnss_raw.csv` | Raw dual-frequency L1+L5 `GnssMeasurements` in Google GnssLogger CSV format (PPK needs carrier phase, see below) |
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
3. On first launch, grant **Camera**, **Precise Location**, and **Notifications** (foreground service). Microphone is asked for only when you turn MIC on.
4. Set **Battery → Don't optimize** for *Roadweft* in OxygenOS settings for long drives.

## Before a drive
1. PPK does not work on the OnePlus 13R so far: even with Developer options → **Force full GNSS measurements** on (25 Dec 2026, indoors), the GNSS clock still resets every second and no carrier phase is logged. Still to try: a restart after turning it on, and open sky. Normal GPS is unaffected.
2. Turn the screen lock off or set a long timeout, and plug in power. 4K recording runs warm: keep the phone out of direct sun.
3. Mount it in landscape. The HUD shows `up` (camera above the horizon) and `level` (picture tilt); aim for level 0.
4. Outside, press REC and check the status line: about 30 fps and a green GPS line.

REC waits up to 8 s for the camera. If recording cannot start, the phone beeps three times and shows **NOT RECORDING**. All beeps use the alarm volume.

The phone beeps if the camera, video or IMU stops, or if it gets too hot. If another app takes the camera, it reconnects by itself once the camera is free (tested: 10 s gap, GPS and IMU kept recording). Recording stops and saves when 1.5 GB of storage is left.

## Known about the OnePlus 13R
- It reports EIS on whatever is requested. Measured 25 Dec 2026: the video covers the full sensor width (scale 0.9365 against 0.9375 for no crop), so EIS is not applied.
- **OIS cannot be switched off on the main lens**, though the camera reports it off. In a hand-twist clip (25 Dec 2026) quick pitch and yaw moved the picture only about half as far as the gyro turned, and roll the full amount. Check any clip with `tools/check_stabilisation.py`.
- The ultrawide has no OIS, so it moves rigidly with the IMU, but its rolling shutter is 32.5 ms against 10.2 ms on the main lens. It records at 1440p at most: 4K crashes the phone's camera service.
- Default choice: main lens for sharp video and photogrammetry; ultrawide when the picture must match the IMU.
- The 2x telephoto is not available to other apps. Camera 0 reports nominal intrinsics; the calibrated ones are under `physical_sub_cameras` in `session.json` (id 2 = main, 3 = ultrawide).

## Pull & Inspect a Drive Session
Tap **EXPORT** in the app to copy the latest session into `Download/Roadweft/<session>/` (visible directly over USB), or pull directly via ADB:
```powershell
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" pull /sdcard/Android/data/app.roadweft/files/surveys/ D:\Data\road-survey-cam\
C:\py\shared\Scripts\python.exe tools\inspect_survey.py D:\Data\road-survey-cam\surveys\survey_YYYYMMDD_HHMMSS
```
`inspect_survey.py` says whether the drive is usable and writes `frame_telemetry.csv` (position, speed, bearing, camera pitch and roll for every video frame; `gps_ok` = 0 inside GPS gaps) and `track.gpx`. Test it with `tools/test_inspect_survey.py`.
