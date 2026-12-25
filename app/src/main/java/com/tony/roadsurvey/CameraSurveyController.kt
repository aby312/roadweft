package com.tony.roadsurvey

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor

class CameraSurveyController(
    private val context: Context,
    private val textureView: TextureView,
    private val onError: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var bgExecutor: Executor? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var previewSurface: Surface? = null

    val lensOptions: List<CameraLensOption> = discoverRearLenses()
    var selectedLensIndex: Int = pickDefaultLensIndex(lensOptions)
        private set
    val currentLens: CameraLensOption
        get() = lensOptions[selectedLensIndex]

    var activeSettings: SurveySettings = SurveySettings()
        private set
    var actualVideoSize: Size = Size(3840, 2160)
        private set

    @Volatile private var recording = false
    @Volatile private var framesWriter: BufferedCsvWriter? = null
    @Volatile private var frameCounter: Long = 0L
    @Volatile var firstFrameSensorTimestampNs: Long = -1L
        private set
    @Volatile var lastFrameSensorTimestampNs: Long = -1L
        private set

    fun startBackground() {
        if (bgThread != null) return
        val ht = HandlerThread("CameraSurveyThread")
        ht.start()
        bgThread = ht
        val h = Handler(ht.looper)
        bgHandler = h
        bgExecutor = Executor { cmd -> h.post(cmd) }
    }

    fun stopBackground() {
        closeCamera()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
        bgExecutor = null
    }

    fun selectNextLens(): CameraLensOption {
        if (lensOptions.size > 1) {
            selectedLensIndex = (selectedLensIndex + 1) % lensOptions.size
        }
        return currentLens
    }

    fun updateSettings(settings: SurveySettings) {
        activeSettings = settings
    }

    @SuppressLint("MissingPermission")
    fun openPreview(displayRotation: Int) {
        if (lensOptions.isEmpty()) {
            onError("No rear camera found")
            return
        }
        if (!textureView.isAvailable) return
        closeCamera()
        startBackground()

        val lens = currentLens
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
        actualVideoSize = chooseVideoSize(chars, activeSettings.videoPreset)
        val previewSize = choosePreviewSize(chars, actualVideoSize)
        configureTextureTransform(displayRotation, previewSize)

        try {
            cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreviewSession(camera, lens, previewSize)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    onError("Camera open error ($error) on ID ${lens.cameraId}")
                }
            }, bgHandler)
        } catch (t: Throwable) {
            onError("Failed to open camera ${lens.cameraId}: ${t.message}")
        }
    }

    private fun startPreviewSession(camera: CameraDevice, lens: CameraLensOption, previewSize: Size) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val pSurface = Surface(st)
        previewSurface = pSurface

        val outCfg = OutputConfiguration(pSurface)
        val executor = bgExecutor ?: return
        val sessionCfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(outCfg),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        req.addTarget(pSurface)
                        applySurveyCaptureOptions(req, lens, isRecording = false)
                        session.setRepeatingRequest(req.build(), null, bgHandler)
                        onStatus("Preview: ${lens.label} | ${actualVideoSize.width}x${actualVideoSize.height}@${activeSettings.videoPreset.fps}")
                    } catch (t: Throwable) {
                        onError("Preview request failed: ${t.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onError("Preview session config failed for ${lens.label}")
                }
            }
        )
        try {
            camera.createCaptureSession(sessionCfg)
        } catch (t: Throwable) {
            onError("createCaptureSession failed: ${t.message}")
        }
    }

    fun startRecording(
        sessionDir: File,
        displayRotation: Int,
        hasMicPermission: Boolean,
        onStarted: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        val camera = cameraDevice
        if (camera == null) {
            onFailed("Camera not ready")
            return
        }
        val lens = currentLens
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
        actualVideoSize = chooseVideoSize(chars, activeSettings.videoPreset)
        val previewSize = choosePreviewSize(chars, actualVideoSize)
        val st = textureView.surfaceTexture
        if (st == null) {
            onFailed("Preview surface unavailable")
            return
        }

        // Stop and close the preview session before reconfiguring surfaces
        try {
            captureSession?.stopRepeating()
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val pSurface = Surface(st)
        previewSurface = pSurface
        configureTextureTransform(displayRotation, previewSize)

        val videoFile = File(sessionDir, "video.mp4")
        val useAudio = activeSettings.recordAudio && hasMicPermission
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val orientationHint = computeOrientationHint(sensorOrientation, displayRotation)

        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            if (useAudio) {
                mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(videoFile.absolutePath)
            val effectiveBitrate = if (actualVideoSize.width <= 1920) {
                minOf(activeSettings.videoPreset.bitrateBps, if (activeSettings.videoPreset.fps >= 60) 24_000_000 else 14_000_000)
            } else {
                activeSettings.videoPreset.bitrateBps
            }
            mr.setVideoEncodingBitRate(effectiveBitrate)
            mr.setVideoFrameRate(activeSettings.videoPreset.fps)
            mr.setVideoSize(actualVideoSize.width, actualVideoSize.height)
            mr.setVideoEncoder(activeSettings.videoPreset.encoder)
            if (useAudio) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(128_000)
                mr.setAudioSamplingRate(48_000)
            }
            mr.setOrientationHint(orientationHint)
            mr.prepare()
        } catch (t: Throwable) {
            try { mr.release() } catch (_: Throwable) {}
            onFailed("MediaRecorder prepare failed: ${t.message}")
            return
        }

        mediaRecorder = mr
        val rSurface = mr.surface
        recorderSurface = rSurface

        framesWriter = BufferedCsvWriter(
            File(sessionDir, "frames.csv"),
            "frame_index,sensor_timestamp_ns,elapsed_realtime_ns,utc_ms,exposure_time_ns,iso,focal_length_mm,zoom_ratio,focus_distance_diopters,rolling_shutter_skew_ns,ois_mode,eis_mode"
        )
        frameCounter = 0L
        firstFrameSensorTimestampNs = -1L
        lastFrameSensorTimestampNs = -1L

        val outPreview = OutputConfiguration(pSurface)
        val outRecord = OutputConfiguration(rSurface)
        val executor = bgExecutor ?: return

        val sessionCfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(outPreview, outRecord),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        req.addTarget(pSurface)
                        req.addTarget(rSurface)
                        applySurveyCaptureOptions(req, lens, isRecording = true)
                        recording = true
                        mr.start()
                        session.setRepeatingRequest(req.build(), frameCaptureCallback, bgHandler)
                        onStarted()
                    } catch (t: Throwable) {
                        recording = false
                        cleanupRecorderOnly()
                        onFailed("Start recording failed: ${t.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    recording = false
                    cleanupRecorderOnly()
                    onFailed("Recording session config failed (${actualVideoSize.width}x${actualVideoSize.height}@${activeSettings.videoPreset.fps})")
                }
            }
        )
        try {
            camera.createCaptureSession(sessionCfg)
        } catch (t: Throwable) {
            cleanupRecorderOnly()
            onFailed("createCaptureSession(record) failed: ${t.message}")
        }
    }

    fun stopRecording(displayRotation: Int): Long {
        recording = false
        val totalFrames = frameCounter

        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
        } catch (_: Throwable) {
        }

        try {
            mediaRecorder?.stop()
        } catch (_: Throwable) {
        }
        cleanupRecorderOnly()

        framesWriter?.close()
        framesWriter = null

        val cam = cameraDevice
        if (cam != null && textureView.isAvailable) {
            val chars = cameraManager.getCameraCharacteristics(currentLens.cameraId)
            val previewSize = choosePreviewSize(chars, actualVideoSize)
            configureTextureTransform(displayRotation, previewSize)
            startPreviewSession(cam, currentLens, previewSize)
        }
        return totalFrames
    }

    private fun cleanupRecorderOnly() {
        try { mediaRecorder?.reset() } catch (_: Throwable) {}
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        recorderSurface = null
    }

    fun closeCamera() {
        recording = false
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        cleanupRecorderOnly()
        framesWriter?.close()
        framesWriter = null
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        previewSurface?.release()
        previewSurface = null
    }

    private val frameCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (!recording) return
            val writer = framesWriter ?: return
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val nowUtc = System.currentTimeMillis()
            val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: -1L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: -1
            val focalMm = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: currentLens.focalLengthMm
            val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: currentLens.zoomRatio
            } else {
                currentLens.zoomRatio
            }
            val focusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: -1f
            val rsSkew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: -1L
            val ois = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) ?: -1
            val eis = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: -1

            if (firstFrameSensorTimestampNs < 0L && sensorTs > 0L) {
                firstFrameSensorTimestampNs = sensorTs
            }
            if (sensorTs > 0L) {
                lastFrameSensorTimestampNs = sensorTs
            }
            val idx = frameCounter++
            writer.writeLine(
                String.format(
                    Locale.US,
                    "%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.5f,%d,%d,%d",
                    idx, sensorTs, nowNs, nowUtc, exposureNs, iso,
                    focalMm, zoom, focusDist, rsSkew, ois, eis
                )
            )
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            if (frameCounter == 0L) {
                onError("Capture failed: reason=${failure.reason} on ${currentLens.label}")
            }
        }
    }

    private fun applySurveyCaptureOptions(
        req: CaptureRequest.Builder,
        lens: CameraLensOption,
        isRecording: Boolean
    ) {
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId)

        // Select physical lens via Android 11+ CONTROL_ZOOM_RATIO on logical camera (0.6x UW, 1.0x MAIN, 2.0x TELE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zRange != null) {
                val clamped = lens.zoomRatio.coerceIn(zRange.lower, zRange.upper)
                req.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
            }
        }

        // Always force EIS OFF for rigid geometry matching with IMU
        req.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )

        // OIS control
        if (lens.supportsOis) {
            req.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (activeSettings.disableOis)
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
                else
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        }

        // Focus lock at infinity (0.0 diopters) so windshield glare never causes focus hunting
        if (activeSettings.lockInfinityFocus && lens.supportsManualFocus && lens.zoomRatio >= 1.0f) {
            req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            req.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
        } else {
            req.set(
                CaptureRequest.CONTROL_AF_MODE,
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }

        // Auto-exposure stays ON for bright sun <-> dark Waitakere bush transitions
        req.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)

        val targetFps = activeSettings.videoPreset.fps
        val fpsRange = pickFpsRange(chars, targetFps, fixed = isRecording)
        if (fpsRange != null) {
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }
    }

    private fun pickFpsRange(chars: CameraCharacteristics, targetFps: Int, fixed: Boolean): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        if (fixed) {
            ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        }
        return ranges
            .filter { it.upper == targetFps }
            .maxByOrNull { it.lower }
            ?: ranges.minByOrNull { kotlin.math.abs(it.upper - targetFps) }
    }

    private fun chooseVideoSize(chars: CameraCharacteristics, preset: VideoPreset): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(MediaRecorder::class.java) ?: return Size(1920, 1080)
        val standardSizes = listOf(
            Size(3840, 2160),
            Size(2560, 1440),
            Size(1920, 1080),
            Size(1280, 720)
        )
        for (std in standardSizes) {
            if (std.width <= preset.width && std.height <= preset.height) {
                if (sizes.any { it.width == std.width && it.height == std.height }) {
                    return std
                }
            }
        }
        return sizes
            .filter {
                it.width <= preset.width &&
                    it.width % 16 == 0 && it.height % 16 == 0 &&
                    kotlin.math.abs(it.width.toFloat() / it.height - 16f / 9f) < 0.05f
            }
            .maxByOrNull { it.width * it.height }
            ?: Size(1920, 1080)
    }

    private fun choosePreviewSize(chars: CameraCharacteristics, videoSize: Size): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1920, 1080)
        val targetAspect = videoSize.width.toFloat() / videoSize.height
        return sizes
            .filter { it.width <= 1920 && kotlin.math.abs(it.width.toFloat() / it.height - targetAspect) < 0.05f }
            .maxByOrNull { it.width * it.height }
            ?: sizes.firstOrNull { it.width <= 1920 }
            ?: Size(1280, 720)
    }

    private fun computeOrientationHint(sensorOrientation: Int, displayRotation: Int): Int {
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - deviceDegrees + 360) % 360
    }

    private fun configureTextureTransform(displayRotation: Int, previewSize: Size) {
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewW, viewH)
        val bufferRect = RectF(0f, 0f, previewSize.height.toFloat(), previewSize.width.toFloat())
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()
        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = maxOf(viewH / previewSize.height, viewW / previewSize.width)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
        } else if (displayRotation == Surface.ROTATION_180) {
            matrix.postRotate(180f, centerX, centerY)
        }
        textureView.post { textureView.setTransform(matrix) }
    }

    private fun discoverRearLenses(): List<CameraLensOption> {
        val out = mutableListOf<CameraLensOption>()
        val backIds = cameraManager.cameraIdList.filter { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        val primaryId = if ("0" in backIds) "0" else backIds.firstOrNull() ?: return emptyList()
        val chars = cameraManager.getCameraCharacteristics(primaryId)
        val zRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }

        // Add logical zoom-ratio stops (reliably supported for 4K/1080p MediaRecorder on Qualcomm/OnePlus HALs)
        if (zRange != null && zRange.lower <= 0.7f) {
            out.add(buildLensOption(primaryId, chars, zRange.lower, String.format(Locale.US, "%.1fx UW", zRange.lower)))
        }
        out.add(buildLensOption(primaryId, chars, 1.0f, "1.0x MAIN"))
        if (zRange != null && zRange.upper >= 2.0f) {
            out.add(buildLensOption(primaryId, chars, 2.0f, "2.0x TELE"))
        }

        // Also add any other standalone rear camera IDs exposed directly in cameraIdList
        for (id in backIds) {
            if (id != primaryId) {
                val c = cameraManager.getCameraCharacteristics(id)
                out.add(buildLensOption(id, c, 1.0f, "CAM $id"))
            }
        }
        return out
    }

    private fun pickDefaultLensIndex(options: List<CameraLensOption>): Int {
        val idxMain = options.indexOfFirst { it.zoomRatio == 1.0f }
        return if (idxMain >= 0) idxMain else 0
    }

    private fun buildLensOption(
        id: String,
        chars: CameraCharacteristics,
        zoomRatio: Float,
        label: String
    ): CameraLensOption {
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val focalMm = focals?.firstOrNull() ?: 0f
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val tsSrcInt = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val tsSrc = when (tsSrcInt) {
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
            else -> "OTHER($tsSrcInt)"
        }
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val supportsOis = oisModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val intrinsics = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val distortion = chars.get(CameraCharacteristics.LENS_DISTORTION)

        return CameraLensOption(
            cameraId = id,
            label = label,
            zoomRatio = zoomRatio,
            focalLengthMm = focalMm,
            sensorWidthMm = physSize?.width ?: 0f,
            sensorHeightMm = physSize?.height ?: 0f,
            pixelWidth = pixelArray?.width ?: 0,
            pixelHeight = pixelArray?.height ?: 0,
            timestampSource = tsSrc,
            supportsManualFocus = minFocusDist > 0f,
            supportsOis = supportsOis,
            intrinsicCalibration = intrinsics,
            lensDistortion = distortion
        )
    }

    fun concurrentCameraSets(): List<Set<String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            cameraManager.concurrentCameraIds.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun buildCameraDiagnosticsReport(): String {
        val sb = StringBuilder()
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        sb.appendLine()
        sb.appendLine("=== Selectable Survey Lenses (${lensOptions.size}) ===")
        for (l in lensOptions) {
            sb.appendLine(
                String.format(
                    Locale.US,
                    "• %s (cam %s, zoom=%.2fx) | ts=%s | MF=%b | OIS=%b",
                    l.label, l.cameraId, l.zoomRatio, l.timestampSource, l.supportsManualFocus, l.supportsOis
                )
            )
        }
        sb.appendLine()
        sb.appendLine("=== Physical Sub-Cameras Behind Logical Cam 0 ===")
        try {
            val c0 = cameraManager.getCameraCharacteristics("0")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val zr = c0.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                sb.appendLine("Zoom range: ${zr?.lower}x .. ${zr?.upper}x")
            }
            for (pid in c0.physicalCameraIds) {
                val pc = cameraManager.getCameraCharacteristics(pid)
                val f = pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val k = pc.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
                sb.appendLine(String.format(Locale.US, "• phys %s: f=%.2fmm | K=%s", pid, f, k?.joinToString(",") { String.format(Locale.US, "%.1f", it) } ?: "n/a"))
            }
        } catch (_: Throwable) {
        }
        sb.appendLine()
        val conc = concurrentCameraSets()
        sb.appendLine("=== Concurrent Camera Sets (Stereo Check) ===")
        if (conc.isEmpty()) {
            sb.appendLine("None reported by HAL")
        } else {
            for (set in conc) {
                val desc = set.joinToString(" + ") { id ->
                    val facing = try {
                        when (cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)) {
                            CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                            CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                            else -> "EXT"
                        }
                    } catch (_: Throwable) { "?" }
                    "$id($facing)"
                }
                sb.appendLine("• $desc")
            }
        }
        return sb.toString()
    }

    fun currentCameraMetadataJson(): JSONObject {
        val l = currentLens
        return JSONObject().apply {
            put("camera_id", l.cameraId)
            put("label", l.label)
            put("zoom_ratio", l.zoomRatio.toDouble())
            put("focal_length_mm", l.focalLengthMm.toDouble())
            put("sensor_width_mm", l.sensorWidthMm.toDouble())
            put("sensor_height_mm", l.sensorHeightMm.toDouble())
            put("pixel_array_width", l.pixelWidth)
            put("pixel_array_height", l.pixelHeight)
            put("timestamp_source", l.timestampSource)
            put("video_width", actualVideoSize.width)
            put("video_height", actualVideoSize.height)
            put("target_fps", activeSettings.videoPreset.fps)
            put("video_encoder", if (activeSettings.videoPreset.encoder == MediaRecorder.VideoEncoder.HEVC) "HEVC" else "H264")
            put("video_bitrate_bps", activeSettings.videoPreset.bitrateBps)
            put("eis_disabled", true)
            put("ois_disabled", activeSettings.disableOis)
            put("focus_locked_infinity", activeSettings.lockInfinityFocus)
            put("first_frame_sensor_timestamp_ns", firstFrameSensorTimestampNs)
            put("last_frame_sensor_timestamp_ns", lastFrameSensorTimestampNs)
            l.intrinsicCalibration?.let { arr ->
                put("intrinsic_calibration", JSONArray(arr.map { it.toDouble() }))
            }
            l.lensDistortion?.let { arr ->
                put("lens_distortion", JSONArray(arr.map { it.toDouble() }))
            }
            val physArr = JSONArray()
            try {
                val c = cameraManager.getCameraCharacteristics(l.cameraId)
                for (pid in c.physicalCameraIds) {
                    val pc = cameraManager.getCameraCharacteristics(pid)
                    physArr.put(JSONObject().apply {
                        put("physical_id", pid)
                        put("focal_length_mm", (pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f).toDouble())
                        pc.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.let { arr ->
                            put("intrinsic_calibration", JSONArray(arr.map { it.toDouble() }))
                        }
                    })
                }
            } catch (_: Throwable) {
            }
            put("physical_sub_cameras", physArr)
            val concArr = JSONArray()
            for (set in concurrentCameraSets()) {
                concArr.put(JSONArray(set.toList()))
            }
            put("concurrent_camera_ids", concArr)
        }
    }
}
