package com.tony.roadsurvey

import android.widget.EditText
import android.view.View
import android.text.InputType
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.tony.roadsurvey.databinding.ActivityMainBinding
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var imuLogger: ImuLogger
    private lateinit var gnssLogger: GnssLogger
    private lateinit var cameraController: CameraSurveyController

    private var settings = SurveySettings()
    private var isRecording = false
    private var videoRunning = false
    private var eventsWriter: BufferedCsvWriter? = null
    private var lastThermal = 0
    private var gpsLost = false
    private var videoStalled = false
    private var imuStalled = false
    private var fpsMark = 0L to 0L
    private var measuredFps = 0.0
    // Alarm volume, not media: media is often at 0, and then the driver would never hear it.
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_ALARM, 100) }
    private var currentSessionDir: File? = null
    private var lastCompletedSessionDir: File? = null
    private var markersWriter: BufferedCsvWriter? = null
    private var markerCount = 0

    private var recordStartElapsedNs = 0L
    private var recordStartUtcMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val exportExecutor = Executors.newSingleThreadExecutor()

    private val hudRunnable = object : Runnable {
        override fun run() {
            updateHud()
            uiHandler.postDelayed(this, 250L)
        }
    }

    /** Runs for the whole recording, also with the screen on another app. */
    private val guardRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            checkRecordingHealth()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camOk = results[Manifest.permission.CAMERA] == true || hasPermission(Manifest.permission.CAMERA)
        val locOk = results[Manifest.permission.ACCESS_FINE_LOCATION] == true || hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        if (camOk && binding.texturePreview.isAvailable) {
            cameraController.openPreview(currentDisplayRotation())
        }
        if (locOk) {
            gnssLogger.startMonitoring()
        }
        if (!camOk || !locOk) {
            Toast.makeText(this, "Camera + Precise Location permissions are required", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        imuLogger = ImuLogger(this)
        gnssLogger = GnssLogger(this)
        cameraController = CameraSurveyController(
            context = this,
            textureView = binding.texturePreview,
            onError = { msg ->
                runOnUiThread {
                    showStatus("ERR: $msg", R.color.status_bad)
                    if (isRecording) {
                        logEvent(msg)
                        alarm()
                    }
                }
            },
            onStatus = { msg -> runOnUiThread { if (!isRecording) showStatus(msg) } }
        )
        val saved = prefs.getString("preset", null)
        settings = settings.copy(
            videoPreset = VideoPreset.entries.firstOrNull { it.name == saved } ?: settings.videoPreset,
            recordAudio = prefs.getBoolean("mic", false),
            shutterLimit = prefs.getInt("shutter", 200),
            cameraHeightM = prefs.getFloat("camera_height", 1.3f).toDouble(),
            lockInfinityFocus = prefs.getBoolean("focus_far", true),
            logRawGnss = prefs.getBoolean("raw_gnss", true)
        )
        cameraController.selectLens(prefs.getString("lens", null))
        cameraController.updateSettings(settings)

        setupControls()
        refreshControlLabels()

        binding.texturePreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (hasPermission(Manifest.permission.CAMERA)) {
                    cameraController.openPreview(currentDisplayRotation())
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                cameraController.lastPreviewMs = SystemClock.elapsedRealtime()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isRecording) {
                    Toast.makeText(this@MainActivity, "Recording: press STOP first", Toast.LENGTH_SHORT).show()
                } else {
                    finish()
                }
            }
        })

        if (prefs.getBoolean("notice", false)) {
            requestMissingPermissions()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Before you record")
                .setMessage(
                    "Recordings hold video and your exact route. They stay on this phone until you copy or share them. " +
                        "Start and stop away from home if you will pass them on.\n\nSound is off unless you turn MIC on.\n\n" +
                        "New phone? Tap PHONE CHECK first, outside, and share the result."
                )
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ ->
                    prefs.edit().putBoolean("notice", true).apply()
                    requestMissingPermissions()
                }
                .show()
        }
        findLatestExistingSession()
    }

    override fun onResume() {
        super.onResume()
        imuLogger.startMonitoring()
        if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            gnssLogger.startMonitoring()
        }
        if (!isRecording && hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
            cameraController.openPreview(currentDisplayRotation())
        }
        uiHandler.post(hudRunnable)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(hudRunnable)
        if (!isRecording) {
            cameraController.stopBackground()
            imuLogger.stopMonitoring()
            gnssLogger.stopMonitoring()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (isRecording) {
            stopSurveyRecording()
        }
        cameraController.stopBackground()
        imuLogger.stopMonitoring()
        gnssLogger.stopMonitoring()
        exportExecutor.shutdown()
        tone.release()
        super.onDestroy()
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var phoneCheck = false
    private val endPhoneCheck = Runnable { if (isRecording) stopSurveyRecording() }

    private fun saveSettings() =
        prefs.edit().putString("preset", settings.videoPreset.name).putBoolean("mic", settings.recordAudio)
            .putInt("shutter", settings.shutterLimit)
            .putBoolean("focus_far", settings.lockInfinityFocus).putBoolean("raw_gnss", settings.logRawGnss)
            .putFloat("camera_height", settings.cameraHeightM.toFloat()).apply()

    private fun askCameraHeight() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.2f", settings.cameraHeightM))
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Road mode: lens height above the road, in metres")
            .setMessage(
                "Measure it with a tape. Depths are only as right as this number.\n\n" +
                    "Use the 1.0x MAIN lens. Mount the phone so road shows at a green line (5 m or nearer)."
            )
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val h = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (h == null || h !in 0.3..4.0) {
                    Toast.makeText(this, "Height must be 0.3 to 4 m. Kept ${settings.cameraHeightM} m", Toast.LENGTH_LONG).show()
                } else {
                    settings = settings.copy(cameraHeightM = h)
                    saveSettings()
                    cameraController.updateSettings(settings)
                }
            }
            .show()
    }

    private fun showPhoneCheck(dir: File) {
        val ois = cameraController.oisLabel
        exportExecutor.execute {
            val text = try {
                PhoneCheck.evaluate(this, dir, ois).text
            } catch (t: Throwable) {
                "Phone check failed: ${t.message}"
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Phone check")
                    .setMessage(text)
                    .setPositiveButton("Share") { _, _ ->
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                        startActivity(Intent.createChooser(send, "Share phone check"))
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun setupControls() {
        binding.btnPhoneCheck.setOnClickListener {
            if (isRecording) return@setOnClickListener
            phoneCheck = true
            startSurveyRecording()
            if (!isRecording) phoneCheck = false
        }

        binding.btnRecord.setOnClickListener {
            if (!isRecording) {
                startSurveyRecording()
            } else {
                stopSurveyRecording()
            }
        }

        binding.btnMark.setOnClickListener {
            if (isRecording) {
                dropMarker()
            }
        }

        binding.btnLens.setOnClickListener {
            if (isRecording) return@setOnClickListener
            prefs.edit().putString("lens", cameraController.selectNextLens().label).apply()
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnVideoMode.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(videoPreset = settings.videoPreset.next())
            saveSettings()
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnFocus.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(lockInfinityFocus = !settings.lockInfinityFocus)
            saveSettings()
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnShutter.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(
                shutterLimit = when (settings.shutterLimit) {
                    200 -> SurveySettings.ROAD_SHUTTER
                    SurveySettings.ROAD_SHUTTER -> 0
                    else -> 200
                }
            )
            saveSettings()
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (settings.roadMode) askCameraHeight()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnRawGnss.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(logRawGnss = !settings.logRawGnss)
            saveSettings()
            refreshControlLabels()
        }

        binding.btnMic.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(recordAudio = !settings.recordAudio)
            saveSettings()
            if (settings.recordAudio && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }
            cameraController.updateSettings(settings)
            refreshControlLabels()
        }

        binding.btnCamInfo.setOnClickListener {
            val report = cameraController.buildCameraDiagnosticsReport()
            AlertDialog.Builder(this)
                .setTitle("Camera2 & Stereo Diagnostics")
                .setMessage(report)
                .setPositiveButton("OK", null)
                .show()
        }

        binding.btnExport.setOnClickListener {
            if (isRecording) return@setOnClickListener
            val dir = lastCompletedSessionDir
            if (dir == null || !dir.exists()) {
                Toast.makeText(this, "No completed survey session yet", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnExport.isEnabled = false
            binding.tvSubHud.text = "Exporting ${dir.name} to Download/Bump Map..."
            exportExecutor.execute {
                try {
                    val res = SessionExporter.exportToDownloads(this, dir)
                    val mb = res.totalBytes / (1024.0 * 1024.0)
                    runOnUiThread {
                        binding.btnExport.isEnabled = true
                        binding.tvSubHud.text = String.format(
                            Locale.US,
                            "Exported %d files (%.1f MB) -> %s",
                            res.filesCopied, mb, res.relativeDest
                        )
                        Toast.makeText(this, "Exported to ${res.relativeDest}", Toast.LENGTH_LONG).show()
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        binding.btnExport.isEnabled = true
                        binding.tvSubHud.text = "Export failed: ${t.message}"
                    }
                }
            }
        }
    }

    private fun startSurveyRecording() {
        if (!hasPermission(Manifest.permission.CAMERA) || !hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestMissingPermissions()
            return
        }

        val surveysRoot = File(getExternalFilesDir(null), "surveys")
        surveysRoot.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val sessionDir = File(surveysRoot, "survey_$stamp")
        sessionDir.mkdirs()
        currentSessionDir = sessionDir

        recordStartElapsedNs = SystemClock.elapsedRealtimeNanos()
        recordStartUtcMs = System.currentTimeMillis()
        markerCount = 0

        markersWriter = BufferedCsvWriter(
            File(sessionDir, "markers.csv"),
            "marker_index,elapsed_realtime_ns,utc_ms,lat_deg,lon_deg,alt_wgs84_m,speed_mps,label"
        )

        eventsWriter = BufferedCsvWriter(File(sessionDir, "events.csv"), "elapsed_realtime_ns,utc_ms,event")
        lastThermal = 0
        gpsLost = false
        videoStalled = false
        imuStalled = false
        videoRunning = false
        fpsMark = SystemClock.elapsedRealtime() to 0L
        measuredFps = 0.0

        // Set before anything can be paused or tapped twice.
        isRecording = true
        setSettingsButtonsEnabled(false)
        binding.btnRecord.isEnabled = false

        // Start foreground service + GNSS + IMU first so video frames are bracketed by sensor data
        val useMic = settings.recordAudio && hasPermission(Manifest.permission.RECORD_AUDIO)
        RecordingForegroundService.start(this, sessionDir.name, useMic)
        imuLogger.startMonitoring()
        gnssLogger.startMonitoring()
        imuLogger.startRecording(sessionDir)
        gnssLogger.startRecording(sessionDir, settings.logRawGnss)

        showStatus("Starting: waiting for the camera", R.color.status_warn)
        cameraController.startRecording(
            sessionDir = sessionDir,
            displayRotation = currentDisplayRotation(),
            hasMicPermission = hasPermission(Manifest.permission.RECORD_AUDIO),
            onStarted = {
                runOnUiThread {
                    videoRunning = true
                    logEvent("recording started")
                    if (phoneCheck) uiHandler.postDelayed(endPhoneCheck, PhoneCheck.SECONDS * 1000L)
                    writeSessionMetadata(sessionDir, "recording", 0L, 0L, 0L, 0L, emptyMap(), emptyMap())
                    uiHandler.postDelayed(guardRunnable, 1000L)
                    binding.btnRecord.isEnabled = true
                    binding.btnRecord.text = "STOP"
                    binding.btnRecord.setBackgroundColor(getColor(R.color.status_bad))
                    binding.btnMark.isEnabled = true
                    binding.btnMark.text = "MARK"
                }
            },
            onFailed = { err ->
                runOnUiThread {
                    imuLogger.stopRecording()
                    gnssLogger.stopRecording()
                    markersWriter?.close()
                    markersWriter = null
                    eventsWriter?.close()
                    eventsWriter = null
                    RecordingForegroundService.stop(this)
                    isRecording = false
                    phoneCheck = false
                    currentSessionDir = null
                    setSettingsButtonsEnabled(true)
                    binding.btnRecord.isEnabled = true
                    sessionDir.deleteRecursively() // holds only empty files
                    showStatus("NOT RECORDING: $err", R.color.status_bad)
                    for (i in 0L..2L) uiHandler.postDelayed({ if (!isRecording) alarm() }, i * 1000L)
                    if (!isFinishing) {
                        AlertDialog.Builder(this)
                            .setTitle("NOT RECORDING")
                            .setMessage("$err.\n\nPress REC to try again.")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
        )
    }

    private fun stopSurveyRecording() {
        val sessionDir = currentSessionDir ?: return
        isRecording = false
        uiHandler.removeCallbacks(guardRunnable)
        uiHandler.removeCallbacks(endPhoneCheck)

        val frameCount = cameraController.stopRecording()
        val imuCounts = imuLogger.stopRecording()
        val gnssCounts = gnssLogger.stopRecording()
        val markersTotal = markersWriter?.rowCount ?: 0L
        markersWriter?.close()
        markersWriter = null
        logEvent("recording stopped")
        eventsWriter?.close()
        eventsWriter = null

        val stopElapsedNs = SystemClock.elapsedRealtimeNanos()
        val stopUtcMs = System.currentTimeMillis()
        RecordingForegroundService.stop(this)

        writeSessionMetadata(
            sessionDir = sessionDir,
            status = "complete",
            stopElapsedNs = stopElapsedNs,
            stopUtcMs = stopUtcMs,
            frameCount = frameCount,
            markerCount = markersTotal,
            imuCounts = imuCounts,
            gnssCounts = gnssCounts
        )

        lastCompletedSessionDir = sessionDir
        currentSessionDir = null

        setSettingsButtonsEnabled(true)
        binding.btnRecord.text = "REC"
        binding.btnRecord.setBackgroundColor(getColor(R.color.rec_red))
        binding.btnMark.isEnabled = false
        binding.btnMark.text = "MARK"

        val durSec = (stopElapsedNs - recordStartElapsedNs) / 1e9
        binding.tvSubHud.text = String.format(
            Locale.US,
            "SAVED %s (%.1fs | %d frames | %d GPS) — tap EXPORT for Downloads",
            sessionDir.name, durSec, frameCount, gnssCounts["gps_rows"] ?: 0L
        )
        if (phoneCheck) {
            phoneCheck = false
            if (!isDestroyed && !isFinishing) showPhoneCheck(sessionDir)
        }
    }

    private fun dropMarker() {
        val writer = markersWriter ?: return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowUtc = System.currentTimeMillis()
        val g = gnssLogger.hudSnapshot()
        markerCount++
        val lat = if (g.latDeg.isNaN()) "" else String.format(Locale.US, "%.9f", g.latDeg)
        val lon = if (g.lonDeg.isNaN()) "" else String.format(Locale.US, "%.9f", g.lonDeg)
        val alt = if (g.altWgs84M.isNaN()) "" else String.format(Locale.US, "%.3f", g.altWgs84M)
        writer.writeLine(
            String.format(
                Locale.US,
                "%d,%d,%d,%s,%s,%s,%.3f,MARK_%03d",
                markerCount, nowNs, nowUtc, lat, lon, alt, g.speedMps, markerCount
            )
        )
        writer.flush()
        binding.btnMark.text = "MARK ($markerCount)"
    }

    private fun writeSessionMetadata(
        sessionDir: File,
        status: String,
        stopElapsedNs: Long,
        stopUtcMs: Long,
        frameCount: Long,
        markerCount: Long,
        imuCounts: Map<String, Long>,
        gnssCounts: Map<String, Long>
    ) {
        val json = JSONObject().apply {
            put("schema_version", 2)
            put("status", status) // "recording" left behind means the app died mid-drive
            put("display_rotation", currentDisplayRotation())
            // Encoder timestamps may use the clock that stops in deep sleep; this is the difference.
            put("boottime_minus_monotonic_ns", SystemClock.elapsedRealtimeNanos() - System.nanoTime())
            put("app", "Bump Map")
            put("session_id", sessionDir.name)
            put("device_manufacturer", Build.MANUFACTURER)
            put("device_model", Build.MODEL)
            put("android_release", Build.VERSION.RELEASE)
            put("android_sdk", Build.VERSION.SDK_INT)
            put("clock_domain", "SystemClock.elapsedRealtimeNanos")
            put("start_elapsed_realtime_ns", recordStartElapsedNs)
            put("start_utc_ms", recordStartUtcMs)
            put("stop_elapsed_realtime_ns", stopElapsedNs)
            put("stop_utc_ms", stopUtcMs)
            put("duration_s", (stopElapsedNs - recordStartElapsedNs) / 1e9)
            put("utc_minus_elapsed_ms_start", recordStartUtcMs - (recordStartElapsedNs / 1_000_000L))
            put("utc_minus_elapsed_ms_stop", stopUtcMs - (stopElapsedNs / 1_000_000L))
            put("raw_gnss_enabled", settings.logRawGnss)
            put("audio_recorded", settings.recordAudio && hasPermission(Manifest.permission.RECORD_AUDIO))
            put("app_version", PhoneCheck.appVersion(this@MainActivity))
            put("imu_clock", imuLogger.clockNames)
            put("camera", cameraController.currentCameraMetadataJson())
            put("sensors", imuLogger.sensorMetadataJson())
            put("counts", JSONObject().apply {
                put("frames", frameCount)
                put("markers", markerCount)
                imuCounts.forEach { (k, v) -> put(k, v) }
                gnssCounts.forEach { (k, v) -> put(k, v) }
            })
        }
        File(sessionDir, "session.json").writeText(json.toString(2))
    }

    private fun updateHud() {
        val g = gnssLogger.hudSnapshot()
        val i = imuLogger.hudSnapshot()

        if (g.hasFix) {
            val kmh = g.speedMps * 3.6f
            val l5Tag = if (g.l5SatsUsed > 0) " (${g.l5SatsUsed} L5)" else ""
            val altTag = g.altMslM?.let { String.format(Locale.US, " | %.0fm", it) } ?: ""
            binding.tvGpsHud.text = String.format(
                Locale.US,
                "GPS ±%.1fm | %d/%d sats%s | %.0f km/h%s",
                g.horizAccM, g.satsUsed, g.satsInView, l5Tag, kmh, altTag
            )
            val colorRes = when {
                g.horizAccM <= 4.0f -> R.color.status_good
                g.horizAccM <= 10.0f -> R.color.status_warn
                else -> R.color.status_bad
            }
            binding.tvGpsHud.setTextColor(getColor(colorRes))
        } else {
            binding.tvGpsHud.text = String.format(
                Locale.US,
                "GPS NO FIX | %d/%d sats",
                g.satsUsed, g.satsInView
            )
            binding.tvGpsHud.setTextColor(getColor(R.color.status_bad))
        }

        binding.tvImuHud.text = String.format(
            Locale.US,
            "IMU %dHz | up %+.1f° level %+.1f°",
            i.gyroHz, i.cameraPitchDeg, i.cameraLevelDeg
        )

        cameraController.pitchUpDeg = i.cameraPitchDeg
        val guide = settings.roadMode && cameraController.lensOptions.isNotEmpty() && cameraController.currentLens.zoomRatio >= 1f
        binding.roadGuide.visibility = if (guide) View.VISIBLE else View.GONE
        if (guide) binding.roadGuide.show(settings.cameraHeightM, i.cameraPitchDeg.toDouble(), cameraController.viewFocal())

        val freeGb = freeStorageGb()
        if (isRecording) {
            val sec = ((SystemClock.elapsedRealtimeNanos() - recordStartElapsedNs) / 1_000_000_000L).coerceAtLeast(0L)
            val mm = sec / 60L
            val ss = sec % 60L
            binding.tvRecHud.text = String.format(Locale.US, "● %02d:%02d | %s | %d%%", mm, ss, timeLeft(freeGb), batteryPercent())
            binding.tvRecHud.setTextColor(getColor(R.color.status_bad))
            updateRecordingStatus(g)
        } else {
            binding.tvRecHud.text = String.format(Locale.US, "IDLE | %s | %d%%", timeLeft(freeGb), batteryPercent())
            binding.tvRecHud.setTextColor(getColor(R.color.text_primary))
        }
    }

    private fun updateRecordingStatus(g: GnssHudSnapshot) {
        if (!videoRunning) return
        val now = SystemClock.elapsedRealtime()
        if (now - fpsMark.first >= 1000L) {
            val n = cameraController.videoFrames
            measuredFps = (n - fpsMark.second) * 1000.0 / (now - fpsMark.first)
            fpsMark = now to n
        }
        if (now - cameraController.lastFrameArrivalMs > 1500L) return // leave the camera error on show
        val exp = cameraController.exposureNs
        val shutter = if (exp > 0) "1/${1_000_000_000L / exp}" else "--"
        val heat = if (lastThermal >= PowerManager.THERMAL_STATUS_SEVERE) " | PHONE HOT" else ""
        val imu = if (!imuLogger.hasGyro) " | NO GYRO" else if (imuStalled) " | NO IMU" else ""
        val text = String.format(
            Locale.US, "%s%.1f fps | OIS %s | %s ISO %d | carrier phase %d%s%s",
            if (cameraController.wideRecording) "2 LENSES | " else "", measuredFps, cameraController.oisLabel, shutter,
            cameraController.iso, g.carrierPhaseSignals, heat, imu
        )
        if (phoneCheck) {
            showStatus("PHONE CHECK: aim at something detailed a few metres away and turn the phone gently every way", R.color.status_warn)
            return
        }
        val warn = imuStalled || heat.isNotEmpty() || measuredFps < settings.videoPreset.fps * 0.9
        showStatus(text, if (warn) R.color.status_warn else R.color.text_primary)
    }

    /** Things that quietly ruin a drive. Each is logged, and beeps because the driver is not looking. */
    private fun checkRecordingHealth() {
        if (freeStorageGb() < 1.5) {
            stopSurveyRecording()
            showStatus("STOPPED: phone storage full. Recording saved", R.color.status_bad)
            alarm()
            return
        }
        val stalled = SystemClock.elapsedRealtime() - cameraController.lastFrameArrivalMs > 2000L
        if (stalled != videoStalled) {
            videoStalled = stalled
            logEvent(if (stalled) "video stalled" else "video running again")
            if (stalled) alarm()
        }
        val imuDead = imuLogger.hasGyro && SystemClock.elapsedRealtime() - imuLogger.lastGyroMs > 2000L
        if (imuDead != imuStalled) {
            imuStalled = imuDead
            logEvent(if (imuDead) "imu stalled" else "imu running again")
            if (imuDead) alarm()
        }
        val lost = !gnssLogger.hudSnapshot().hasFix
        if (lost != gpsLost) {
            gpsLost = lost
            logEvent(if (lost) "gps fix lost" else "gps fix back")
        }
        val thermal = (getSystemService(POWER_SERVICE) as PowerManager).currentThermalStatus
        if (thermal != lastThermal) {
            logEvent("thermal status $thermal")
            if (thermal > lastThermal && thermal >= PowerManager.THERMAL_STATUS_SEVERE) alarm()
            lastThermal = thermal
        }
    }

    private fun logEvent(event: String) {
        val line = "${SystemClock.elapsedRealtimeNanos()},${System.currentTimeMillis()},\"${event.replace('"', '\'')}\""
        eventsWriter?.writeLine(line)
        eventsWriter?.flush()
    }

    private fun alarm() {
        try { tone.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 800) } catch (_: Throwable) {}
    }

    private fun showStatus(text: String, color: Int = R.color.text_primary) {
        binding.tvSubHud.text = text
        binding.tvSubHud.setTextColor(getColor(color))
    }

    /** Recording time the free storage allows at the chosen bitrate, with 20 % for encoder overshoot. */
    private fun timeLeft(freeGb: Double): String {
        val bytesPerSec = (if (cameraController.lensOptions.isEmpty()) settings.videoPreset.bitrateBps else cameraController.totalBitrate()) / 8.0 * 1.2 + 150_000
        val min = ((freeGb - 1.5).coerceAtLeast(0.0) * 1024 * 1024 * 1024 / bytesPerSec / 60).toInt()
        return String.format(Locale.US, "%dh%02d left", min / 60, min % 60)
    }

    private fun batteryPercent(): Int =
        (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun refreshControlLabels() {
        val lensLabel = if (cameraController.lensOptions.isNotEmpty()) {
            cameraController.currentLens.label
        } else {
            "NO CAM"
        }
        binding.btnLens.text = lensLabel
        binding.btnVideoMode.text = settings.videoPreset.label

        val lens = if (cameraController.lensOptions.isNotEmpty()) cameraController.currentLens else null
        val locked = settings.lockInfinityFocus && lens?.farFocus != null
        binding.btnFocus.text = when {
            lens?.supportsManualFocus == false || (lens?.zoomRatio ?: 1f) < 1f -> "FOCUS: FIXED"
            locked -> "FOCUS: FAR"
            else -> "FOCUS: AF"
        }
        binding.btnFocus.setBackgroundColor(getColor(if (locked) R.color.btn_active else R.color.btn_bg))

        binding.btnShutter.text = if (settings.roadMode) "ROAD: 1/${settings.shutterLimit}" else if (settings.shutterLimit > 0) "SHUTTER: 1/${settings.shutterLimit}" else "SHUTTER: AUTO"
        binding.btnShutter.setBackgroundColor(getColor(if (settings.shutterLimit > 0) R.color.btn_active else R.color.btn_bg))

        binding.btnRawGnss.text = if (settings.logRawGnss) "RAW L5: ON" else "RAW L5: OFF"
        binding.btnRawGnss.setBackgroundColor(getColor(if (settings.logRawGnss) R.color.btn_active else R.color.btn_bg))

        binding.btnMic.text = if (settings.recordAudio) "MIC: ON" else "MIC: OFF"
        binding.btnMic.setBackgroundColor(getColor(if (settings.recordAudio) R.color.btn_active else R.color.btn_bg))
    }

    private fun setSettingsButtonsEnabled(enabled: Boolean) {
        binding.btnLens.isEnabled = enabled
        binding.btnVideoMode.isEnabled = enabled
        binding.btnFocus.isEnabled = enabled
        binding.btnShutter.isEnabled = enabled
        binding.btnRawGnss.isEnabled = enabled
        binding.btnMic.isEnabled = enabled
        binding.btnExport.isEnabled = enabled
        binding.btnCamInfo.isEnabled = enabled
        binding.btnPhoneCheck.isEnabled = enabled
    }

    private fun freeStorageGb(): Double {
        val dir = getExternalFilesDir(null) ?: filesDir
        val stat = StatFs(dir.absolutePath)
        return stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
    }

    private fun findLatestExistingSession() {
        val surveysRoot = File(getExternalFilesDir(null), "surveys")
        lastCompletedSessionDir = surveysRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "session.json").exists() }
            ?.maxByOrNull { it.name }
    }

    private fun currentDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_90
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, binding.root)
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun hasPermission(perm: String): Boolean {
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMissingPermissions() {
        val needed = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter { !hasPermission(it) }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}
