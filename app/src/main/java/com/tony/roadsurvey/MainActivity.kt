package com.tony.roadsurvey

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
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
            onError = { msg -> runOnUiThread { binding.tvSubHud.text = "ERR: $msg" } },
            onStatus = { msg -> runOnUiThread { binding.tvSubHud.text = msg } }
        )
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
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        requestMissingPermissions()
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
        super.onDestroy()
    }

    private fun setupControls() {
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
            cameraController.selectNextLens()
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnVideoMode.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(videoPreset = settings.videoPreset.next())
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnFocus.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(lockInfinityFocus = !settings.lockInfinityFocus)
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnOis.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(disableOis = !settings.disableOis)
            cameraController.updateSettings(settings)
            refreshControlLabels()
            if (hasPermission(Manifest.permission.CAMERA) && binding.texturePreview.isAvailable) {
                cameraController.openPreview(currentDisplayRotation())
            }
        }

        binding.btnRawGnss.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(logRawGnss = !settings.logRawGnss)
            refreshControlLabels()
        }

        binding.btnMic.setOnClickListener {
            if (isRecording) return@setOnClickListener
            settings = settings.copy(recordAudio = !settings.recordAudio)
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
            binding.tvSubHud.text = "Exporting ${dir.name} to Download/RoadSurvey..."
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

        // Start foreground service + GNSS + IMU first so video frames are bracketed by sensor data
        val useMic = settings.recordAudio && hasPermission(Manifest.permission.RECORD_AUDIO)
        RecordingForegroundService.start(this, sessionDir.name, useMic)
        imuLogger.startRecording(sessionDir)
        gnssLogger.startRecording(sessionDir, settings.logRawGnss)

        cameraController.startRecording(
            sessionDir = sessionDir,
            displayRotation = currentDisplayRotation(),
            hasMicPermission = hasPermission(Manifest.permission.RECORD_AUDIO),
            onStarted = {
                runOnUiThread {
                    isRecording = true
                    setSettingsButtonsEnabled(false)
                    binding.btnRecord.text = "STOP"
                    binding.btnRecord.setBackgroundColor(getColor(R.color.status_bad))
                    binding.btnMark.isEnabled = true
                    binding.btnMark.text = "MARK"
                    binding.tvSubHud.text = "RECORDING -> ${sessionDir.name} (EIS OFF)"
                }
            },
            onFailed = { err ->
                imuLogger.stopRecording()
                gnssLogger.stopRecording()
                markersWriter?.close()
                markersWriter = null
                RecordingForegroundService.stop(this)
                runOnUiThread {
                    isRecording = false
                    setSettingsButtonsEnabled(true)
                    binding.tvSubHud.text = "START FAILED: $err"
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun stopSurveyRecording() {
        val sessionDir = currentSessionDir ?: return
        isRecording = false

        val frameCount = cameraController.stopRecording(currentDisplayRotation())
        val imuCounts = imuLogger.stopRecording()
        val gnssCounts = gnssLogger.stopRecording()
        val markersTotal = markersWriter?.rowCount ?: 0L
        markersWriter?.close()
        markersWriter = null

        val stopElapsedNs = SystemClock.elapsedRealtimeNanos()
        val stopUtcMs = System.currentTimeMillis()
        RecordingForegroundService.stop(this)

        writeSessionMetadata(
            sessionDir = sessionDir,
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
        stopElapsedNs: Long,
        stopUtcMs: Long,
        frameCount: Long,
        markerCount: Long,
        imuCounts: Map<String, Long>,
        gnssCounts: Map<String, Long>
    ) {
        val json = JSONObject().apply {
            put("schema_version", 1)
            put("app", "RoadSurveyCam")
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
            "GYRO %dHz | P:%+.1f° R:%+.1f°",
            i.gyroHz, i.pitchDeg, i.rollDeg
        )

        val freeGb = freeStorageGb()
        if (isRecording) {
            val sec = ((SystemClock.elapsedRealtimeNanos() - recordStartElapsedNs) / 1_000_000_000L).coerceAtLeast(0L)
            val mm = sec / 60L
            val ss = sec % 60L
            binding.tvRecHud.text = String.format(Locale.US, "● %02d:%02d | %.1f GB", mm, ss, freeGb)
            binding.tvRecHud.setTextColor(getColor(R.color.status_bad))
        } else {
            binding.tvRecHud.text = String.format(Locale.US, "IDLE | %.1f GB", freeGb)
            binding.tvRecHud.setTextColor(getColor(R.color.text_primary))
        }
    }

    private fun refreshControlLabels() {
        val lensLabel = if (cameraController.lensOptions.isNotEmpty()) {
            cameraController.currentLens.label
        } else {
            "NO CAM"
        }
        binding.btnLens.text = lensLabel
        binding.btnVideoMode.text = settings.videoPreset.label

        binding.btnFocus.text = if (settings.lockInfinityFocus) "FOCUS: INF" else "FOCUS: AF"
        binding.btnFocus.setBackgroundColor(getColor(if (settings.lockInfinityFocus) R.color.btn_active else R.color.btn_bg))

        binding.btnOis.text = if (settings.disableOis) "OIS: OFF" else "OIS: ON"
        binding.btnOis.setBackgroundColor(getColor(if (settings.disableOis) R.color.btn_active else R.color.btn_bg))

        binding.btnRawGnss.text = if (settings.logRawGnss) "RAW L5: ON" else "RAW L5: OFF"
        binding.btnRawGnss.setBackgroundColor(getColor(if (settings.logRawGnss) R.color.btn_active else R.color.btn_bg))

        binding.btnMic.text = if (settings.recordAudio) "MIC: ON" else "MIC: OFF"
        binding.btnMic.setBackgroundColor(getColor(if (settings.recordAudio) R.color.btn_active else R.color.btn_bg))
    }

    private fun setSettingsButtonsEnabled(enabled: Boolean) {
        binding.btnLens.isEnabled = enabled
        binding.btnVideoMode.isEnabled = enabled
        binding.btnFocus.isEnabled = enabled
        binding.btnOis.isEnabled = enabled
        binding.btnRawGnss.isEnabled = enabled
        binding.btnMic.isEnabled = enabled
        binding.btnExport.isEnabled = enabled
        binding.btnCamInfo.isEnabled = enabled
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
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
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
