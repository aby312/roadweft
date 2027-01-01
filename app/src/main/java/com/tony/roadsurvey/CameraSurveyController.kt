package com.tony.roadsurvey

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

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

    // Everything below is touched only on bgHandler, except the @Volatile values read by the HUD.
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: SegmentedVideoEncoder? = null
    private var audio: MediaRecorder? = null

    // Second lens. Anything that goes wrong with it ends only its own video, never the main one.
    private var wideEncoder: SegmentedVideoEncoder? = null
    @Volatile private var wideWriter: BufferedCsvWriter? = null
    private var wideSize: Size? = null
    private var wideFramesAtLoss = 0L
    private var wideFrames = 0L
    private var wideSegments = 0
    private var wideEnded = ""
    val wideRecording: Boolean get() = wideEncoder != null
    private var previewSurface: Surface? = null
    private var displayRotation = Surface.ROTATION_90
    private var generation = 0
    private var pendingStarted: (() -> Unit)? = null

    val lensOptions: List<CameraLensOption> = discoverRearLenses()
    var selectedLensIndex: Int = pickDefaultLensIndex(lensOptions)
        private set
    val currentLens: CameraLensOption
        get() = lensOptions[selectedLensIndex]

    var activeSettings: SurveySettings = SurveySettings()
        private set
    var actualVideoSize: Size = Size(3840, 2160)
        private set

    @Volatile private var wantOpen = false
    @Volatile private var recording = false
    @Volatile private var framesWriter: BufferedCsvWriter? = null
    @Volatile private var frameCounter = 0L
    private var firstFrameSensorTimestampNs = -1L
    private var lastFrameSensorTimestampNs = -1L
    private var framesWithEis = 0L
    private var framesWithOis = 0L

    @Volatile var exposureNs = 0L
        private set
    @Volatile var iso = 0
        private set
    @Volatile var activePhysicalId = ""
        private set
    @Volatile private var reportedOis = -1
    val oisLabel: String
        get() = when {
            KnownPhones.mainLensOisStuckOn -> if (currentLens.zoomRatio < 1f) "none" else "active"
            reportedOis > 0 -> "reported on"
            else -> "reported off"
        }

    private var cameraClock = ClockBase()
    private var recordDir: File? = null
    private var orientationHint = 0
    private var encoderStartMs = 0L
    private var videoMime = ""
    private var useSessionParameters = true

    // Shutter limit. The meter reads the preview on the main thread; the camera is only touched on bgHandler.
    private val uiHandler = Handler(Looper.getMainLooper())
    private val meterBitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
    private val meterPixels = IntArray(64 * 36)
    @Volatile var lastPreviewMs = 0L
    private var liveRequest: CaptureRequest.Builder? = null
    private var exposureControl: ExposureControl? = null
    private var manualExposure = false
    private var aeSettled = false
    private var sessionStartMs = 0L

    private val meter = object : Runnable {
        override fun run() {
            if (activeSettings.shutterLimit > 0) {
                val fresh = SystemClock.elapsedRealtime() - lastPreviewMs < 700L
                val luma = if (fresh) previewLuma() else null
                bgHandler?.post { applyExposure(luma) }
            }
            uiHandler.postDelayed(this, 200L)
        }
    }

    private fun previewLuma(): Double? {
        if (!textureView.isAvailable) return null
        textureView.getBitmap(meterBitmap)
        meterBitmap.getPixels(meterPixels, 0, 64, 0, 0, 64, 36)
        val rows = if (activeSettings.roadMode) roadRows() else 0..35
        val cols = if (activeSettings.roadMode) 19..44 else 0..63
        return rows.sumOf { y ->
            cols.sumOf { x ->
                val c = meterPixels[y * 64 + x]
                Color.red(c) * 0.299 + Color.green(c) * 0.587 + Color.blue(c) * 0.114
            }
        } / (rows.count() * cols.count())
    }

    /** Camera angle above the horizon, set by the screen. */
    @Volatile var pitchUpDeg = 0f

    /** Focal length in preview pixels on screen. */
    fun viewFocal(): Double {
        val shown = maxOf(textureView.width, textureView.height * actualVideoSize.width / actualVideoSize.height)
        return currentLens.focalLengthMm / currentLens.sensorWidthMm.toDouble() * shown
    }

    /** Meter rows holding the road 7 to 20 m ahead: nearer is often the bonnet, which may be white or in the sun. */
    private fun roadRows(): IntRange {
        fun row(d: Double) = 18 + RoadAim.row(d, activeSettings.cameraHeightM, pitchUpDeg.toDouble(), viewFocal()) * 36 / textureView.height
        val top = row(20.0).toInt().coerceIn(0, 32)
        return top..row(7.0).toInt().coerceIn(top + 2, 35)
    }

    /** No [luma] means the preview is hidden, so there is nothing to meter: hand exposure back to the phone. */
    private fun applyExposure(luma: Double?) {
        val session = captureSession ?: return
        val req = liveRequest ?: return
        val control = exposureControl ?: return
        if (luma == null) {
            if (!manualExposure) return
            manualExposure = false
        } else if (!manualExposure) {
            // Start from what the phone's own auto-exposure settled on.
            if (exposureNs <= 0L || iso <= 0) return
            if (!aeSettled && SystemClock.elapsedRealtime() - sessionStartMs < 2000L) return
            control.seed(exposureNs, iso)
            manualExposure = true
        } else if (!control.update(luma)) {
            return
        }
        setExposure(req)
        try {
            session.setRepeatingRequest(req.build(), frameCaptureCallback, bgHandler)
        } catch (_: Throwable) {
            // The session is closing; the next one starts from the same settings.
        }
    }

    private fun setExposure(req: CaptureRequest.Builder) {
        val control = exposureControl
        if (!manualExposure || control == null) {
            req.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            return
        }
        req.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        req.set(CaptureRequest.SENSOR_EXPOSURE_TIME, control.exposureNs)
        req.set(CaptureRequest.SENSOR_SENSITIVITY, control.iso)
        req.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / activeSettings.videoPreset.fps)
    }

    /** Null if the limit is off or this camera has no manual exposure. */
    private fun newExposureControl(chars: CameraCharacteristics): ExposureControl? {
        val limit = activeSettings.shutterLimit
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        val times = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val isos = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        if (limit <= 0 || CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) return null
        return ExposureControl(1_000_000_000L / limit, times.lower, isos.lower, isos.upper)
    }
    @Volatile var lastFrameArrivalMs = 0L
        private set
    @Volatile var cameraRestarts = 0
        private set
    val videoFrames: Long get() = encoder?.frameCount ?: 0L

    fun startBackground() {
        if (bgThread != null) return
        val ht = HandlerThread("CameraSurveyThread")
        ht.start()
        bgThread = ht
        val h = Handler(ht.looper)
        bgHandler = h
        bgExecutor = Executor { cmd -> h.post(cmd) }
        uiHandler.post(meter)
    }

    fun stopBackground() {
        wantOpen = false
        uiHandler.removeCallbacks(meter)
        val h = bgHandler ?: return
        runAndWait(h) { closeCamera() }
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
        bgExecutor = null
    }

    private fun runAndWait(h: Handler, block: () -> Unit) {
        val done = CountDownLatch(1)
        h.post { try { block() } finally { done.countDown() } }
        done.await(8, TimeUnit.SECONDS)
    }

    fun selectLens(label: String?) {
        val i = lensOptions.indexOfFirst { it.label == label }
        if (i >= 0) selectedLensIndex = i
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

    fun openPreview(displayRotation: Int) {
        if (lensOptions.isEmpty()) {
            onError("No rear camera found")
            return
        }
        if (!textureView.isAvailable) return
        startBackground()
        wantOpen = true
        this.displayRotation = displayRotation
        bgHandler?.post { openCamera() }
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        closeCamera()
        if (!wantOpen) return
        val gen = generation
        val lens = currentLens
        if (!recording) {
            val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
            actualVideoSize = videoSizes(chars, activeSettings.videoPreset).first()
            wideSize = lens.wide?.let { wideSizes(it).firstOrNull() }
            cameraClock = ClockBase(lens.timestampSource == "REALTIME")
            exposureControl = newExposureControl(chars)
            manualExposure = false
        }
        try {
            cameraManager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    configureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (gen == generation) cameraLost("Camera taken by another app or the system")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen == generation) cameraLost("Camera error $error")
                }
            }, bgHandler)
        } catch (t: Throwable) {
            cameraLost("Failed to open camera: ${t.message}")
        }
    }

    /** Keep trying: during a drive nobody is watching the screen. The encoder and its files stay open. */
    private fun cameraLost(reason: String) {
        closeCamera()
        if (recording) cameraRestarts++
        wideEncoder?.let {
            // No new ultrawide frames since the last failure: two lenses are likely the cause.
            if (it.frameCount == wideFramesAtLoss) endWide("camera failed with two lenses") else wideFramesAtLoss = it.frameCount
        }
        onError("$reason, retrying")
        val gen = generation
        bgHandler?.postDelayed({ if (wantOpen && gen == generation) openCamera() }, RETRY_MS)
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!recording) return
            val enc = encoder
            if (enc != null && enc.frameCount == 0L && SystemClock.elapsedRealtime() - encoderStartMs > NO_VIDEO_MS) {
                stepDownVideo()
            } else if (wideEncoder?.frameCount == 0L && SystemClock.elapsedRealtime() - encoderStartMs > NO_VIDEO_MS) {
                endWide("no video from it")
                configureSession()
            } else if (cameraDevice != null && SystemClock.elapsedRealtime() - lastFrameArrivalMs > STALL_MS) {
                lastFrameArrivalMs = SystemClock.elapsedRealtime()
                cameraLost("No camera frames for ${STALL_MS / 1000} s")
            }
            bgHandler?.postDelayed(this, 1000L)
        }
    }

    /** One path for preview and recording: the encoder surface is simply an extra output. */
    private fun configureSession() {
        val camera = cameraDevice ?: return
        val executor = bgExecutor ?: return
        val lens = currentLens
        val gen = generation
        val chars = cameraManager.getCameraCharacteristics(lens.cameraId)
        try {
            val targets = mutableListOf<Surface>()
            textureView.surfaceTexture?.let { st ->
                val previewSize = choosePreviewSize(chars, actualVideoSize)
                st.setDefaultBufferSize(previewSize.width, previewSize.height)
                configureTextureTransform(displayRotation, previewSize)
                previewSurface?.release()
                previewSurface = Surface(st).also { targets.add(it) }
            }
            val enc = encoder
            if (enc != null) targets.add(enc.surface)
            val wide = wideEncoder
            if (wide != null) targets.add(wide.surface)
            if (targets.isEmpty()) return

            val req = camera.createCaptureRequest(
                if (enc != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            )
            targets.forEach { req.addTarget(it) }
            applySurveyCaptureOptions(req, lens, isRecording = enc != null)
            val request = req.build()
            liveRequest = req
            aeSettled = false
            sessionStartMs = SystemClock.elapsedRealtime()

            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                targets.map { target ->
                    OutputConfiguration(target).apply {
                        // The preview too: the OnePlus 13R refuses two lenses beside an ordinary preview (2 Jan 2027).
                        if (wide != null) setPhysicalCameraId(if (target === wide.surface) lens.wide!!.id else lens.wide!!.mainId)
                    }
                },
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation || enc !== encoder || wide !== wideEncoder) return
                        captureSession = session
                        try {
                            session.setRepeatingRequest(request, frameCaptureCallback, bgHandler)
                            lastFrameArrivalMs = SystemClock.elapsedRealtime()
                            if (enc == null) {
                                onStatus("Preview: ${lens.label} | ${actualVideoSize.width}x${actualVideoSize.height}@${activeSettings.videoPreset.fps}")
                            }
                            pendingStarted?.invoke()
                            pendingStarted = null
                        } catch (t: Throwable) {
                            cameraLost("Capture request failed: ${t.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        useSessionParameters = false // some cameras refuse a session because of them
                        if (gen == generation) cameraLost("Camera session rejected for ${lens.label}")
                    }
                }
            )
            // The phone lists stabilisation and frame rate as session settings, so give them at creation too.
            if (useSessionParameters) cfg.sessionParameters = request
            camera.createCaptureSession(cfg)
        } catch (t: Throwable) {
            cameraLost("Camera session failed: ${t.message}")
        }
    }

    fun startRecording(
        sessionDir: File,
        displayRotation: Int,
        hasMicPermission: Boolean,
        onStarted: () -> Unit,
        onFailed: (String) -> Unit
    ) {
        val h = bgHandler
        if (h == null) {
            onFailed("Camera not ready")
            return
        }
        this.displayRotation = displayRotation
        val giveUpMs = SystemClock.elapsedRealtime() + CAMERA_WAIT_MS
        fun begin() {
            if (cameraDevice == null) {
                // Still opening, or another app has it and openCamera is retrying.
                if (SystemClock.elapsedRealtime() < giveUpMs) {
                    h.postDelayed(::begin, 200L)
                } else {
                    onFailed("The camera did not open within ${CAMERA_WAIT_MS / 1000} s")
                }
                return
            }
            val chars = cameraManager.getCameraCharacteristics(currentLens.cameraId)
            orientationHint = computeOrientationHint(chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90, displayRotation)
            try {
                framesWriter = BufferedCsvWriter(
                    File(sessionDir, "frames.csv"),
                    "frame_index,sensor_timestamp_ns,elapsed_realtime_ns,utc_ms,exposure_time_ns,iso,focal_length_mm,zoom_ratio,focus_distance_diopters,rolling_shutter_skew_ns,ois_mode,eis_mode,physical_camera_id,crop_left,crop_top,crop_right,crop_bottom"
                )
                recordDir = sessionDir
                openEncoder()
                openWide()
            } catch (t: Throwable) {
                framesWriter?.close()
                framesWriter = null
                onFailed("Encoder start failed: ${t.message}")
                return
            }
            if (activeSettings.recordAudio && hasMicPermission) startAudio(sessionDir)
            frameCounter = 0L
            framesWithEis = 0L
            framesWithOis = 0L
            cameraRestarts = 0
            firstFrameSensorTimestampNs = -1L
            lastFrameSensorTimestampNs = -1L
            lastFrameArrivalMs = SystemClock.elapsedRealtime()
            recording = true
            pendingStarted = onStarted
            configureSession()
            h.postDelayed(watchdog, 1000L)
        }
        h.post(::begin)
    }

    /** The chosen size and codec, or the nearest thing this phone's encoder accepts. */
    private fun openEncoder() {
        val preset = activeSettings.videoPreset
        val chars = cameraManager.getCameraCharacteristics(currentLens.cameraId)
        val sizes = videoSizes(chars, preset).filter { it.width <= actualVideoSize.width }
        var last: Throwable? = null
        for (size in sizes) {
            for (mime in listOf(preset.mime, MediaFormat.MIMETYPE_VIDEO_AVC).distinct()) {
                try {
                    actualVideoSize = size
                    encoder = SegmentedVideoEncoder(
                        recordDir!!, size, preset.fps, bitrateFor(preset), mime, orientationHint, onFailure = onError
                    )
                    videoMime = mime
                    encoderStartMs = SystemClock.elapsedRealtime()
                    return
                } catch (t: Throwable) {
                    last = t
                }
            }
        }
        throw last ?: IllegalStateException("no usable video size")
    }

    private fun openWide() {
        wideFramesAtLoss = 0L
        wideFrames = 0L
        wideSegments = 0
        wideEnded = ""
        val wide = currentLens.wide ?: return
        var last: Throwable? = null
        for (size in wideSizes(wide)) {
            try {
                wideEncoder = SegmentedVideoEncoder(
                    recordDir!!, size, activeSettings.videoPreset.fps, wideBitrate(size), videoMime, orientationHint, "wide"
                ) { onError("Second lens: $it") }
                wideSize = size
                wideWriter = BufferedCsvWriter(
                    File(recordDir!!, "wide_camera.csv"),
                    "frame_index,sensor_timestamp_ns,exposure_time_ns,iso,focus_distance_diopters,rolling_shutter_skew_ns,crop_left,crop_top,crop_right,crop_bottom"
                )
                return
            } catch (t: Throwable) {
                last = t
            }
        }
        wideEnded = last?.message ?: "no size at ${activeSettings.videoPreset.fps} fps"
        onError("Second lens off ($wideEnded). Main lens carries on")
    }

    /** Finish the ultrawide's files. The caller sets up the camera again without it. */
    private fun endWide(reason: String) {
        val w = wideEncoder ?: return
        try { captureSession?.stopRepeating() } catch (_: Throwable) {}
        try { captureSession?.abortCaptures() } catch (_: Throwable) {}
        captureSession = null
        finishWide(w)
        wideEnded = reason
        onError("Second lens stopped: $reason. Main lens carries on")
    }

    private fun finishWide(w: SegmentedVideoEncoder) {
        wideEncoder = null
        w.stop()
        wideFrames = w.frameCount
        wideSegments = w.segmentCount
        wideWriter?.close()
        wideWriter = null
    }

    /** The camera accepted the size but delivers nothing, as 4K does on some ultrawides. Try the next one down. */
    private fun stepDownVideo() {
        val chars = cameraManager.getCameraCharacteristics(currentLens.cameraId)
        val next = videoSizes(chars, activeSettings.videoPreset).firstOrNull { it.width < actualVideoSize.width }
        encoderStartMs = SystemClock.elapsedRealtime()
        if (next == null) return
        onError("No video at ${actualVideoSize.width}x${actualVideoSize.height}, trying ${next.width}x${next.height}")
        closeCamera()
        encoder?.stop()
        encoder = null
        actualVideoSize = next
        try {
            openEncoder()
        } catch (t: Throwable) {
            onError("Encoder start failed: ${t.message}")
        }
        openCamera()
    }

    /** Blocks until the files are finalised, normally well under a second. */
    fun stopRecording(): Long {
        val h = bgHandler ?: return frameCounter
        runAndWait(h) {
            recording = false
            pendingStarted = null
            h.removeCallbacks(watchdog)
            try { captureSession?.stopRepeating() } catch (_: Throwable) {}
            try { captureSession?.abortCaptures() } catch (_: Throwable) {}
            captureSession = null
            try { audio?.stop() } catch (_: Throwable) {}
            try { audio?.release() } catch (_: Throwable) {}
            audio = null
            val enc = encoder
            encoder = null
            enc?.stop()
            encodedFrames = enc?.frameCount ?: 0L
            segments = enc?.segmentCount ?: 0
            wideEncoder?.let { finishWide(it) }
            framesWriter?.close()
            framesWriter = null
            configureSession()
        }
        return frameCounter
    }

    @Volatile private var encodedFrames = 0L
    @Volatile private var segments = 0
    @Volatile private var audioStartNs = -1L

    /** Voice notes in their own ADTS file: playable up to the last write even after a crash. */
    private fun startAudio(dir: File) {
        audioStartNs = -1L
        @Suppress("DEPRECATION")
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioEncodingBitRate(96_000)
            mr.setAudioSamplingRate(48_000)
            mr.setOutputFile(File(dir, "audio.aac").absolutePath)
            mr.prepare()
            mr.start()
            audioStartNs = SystemClock.elapsedRealtimeNanos()
            audio = mr
        } catch (t: Throwable) {
            mr.release()
            onError("No voice notes: ${t.message}")
        }
    }

    private fun closeCamera() {
        generation++
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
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
            if (session !== captureSession) return
            lastFrameArrivalMs = SystemClock.elapsedRealtime()
            // With two lenses each has its own result, and the shared one may describe either.
            @Suppress("DEPRECATION")
            val each = if (wideEncoder != null) result.physicalCameraResults else emptyMap()
            val main: CaptureResult = each[currentLens.wide?.mainId] ?: result
            val eis = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: -1
            val ois = main.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) ?: -1
            val exp = main.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: -1L
            val sens = main.get(CaptureResult.SENSOR_SENSITIVITY) ?: -1
            val phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: ""
            exposureNs = exp
            iso = sens
            activePhysicalId = phys
            reportedOis = ois
            aeSettled = result.get(CaptureResult.CONTROL_AE_STATE) == CameraMetadata.CONTROL_AE_STATE_CONVERGED
            val rawTs = main.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
            val bootNow = SystemClock.elapsedRealtimeNanos()
            val sensorTs = if (rawTs > 0L) cameraClock.toBoottime(rawTs, bootNow, System.nanoTime()) else -1L

            if (!recording) return
            val writer = framesWriter ?: return
            val zoom = if (wideEncoder == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: currentLens.zoomRatio
            } else {
                currentLens.zoomRatio
            }
            val crop = main.get(CaptureResult.SCALER_CROP_REGION)
            if (sensorTs > 0L) {
                if (firstFrameSensorTimestampNs < 0L) firstFrameSensorTimestampNs = sensorTs
                lastFrameSensorTimestampNs = sensorTs
            }
            if (eis > 0) framesWithEis++
            if (ois > 0) framesWithOis++
            each[currentLens.wide?.id]?.let { w ->
                val t = w.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
                val c = w.get(CaptureResult.SCALER_CROP_REGION)
                wideWriter?.writeLine(
                    String.format(
                        Locale.US,
                        "%d,%d,%d,%d,%.5f,%d,%d,%d,%d,%d",
                        frameCounter, if (t > 0L) cameraClock.toBoottime(t, bootNow, System.nanoTime()) else -1L,
                        w.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: -1L, w.get(CaptureResult.SENSOR_SENSITIVITY) ?: -1,
                        w.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: -1f, w.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: -1L,
                        c?.left ?: -1, c?.top ?: -1, c?.right ?: -1, c?.bottom ?: -1
                    )
                )
            }
            writer.writeLine(
                String.format(
                    Locale.US,
                    "%d,%d,%d,%d,%d,%d,%.3f,%.3f,%.5f,%d,%d,%d,%s,%d,%d,%d,%d",
                    frameCounter++, sensorTs, bootNow, System.currentTimeMillis(), exp, sens,
                    main.get(CaptureResult.LENS_FOCAL_LENGTH) ?: currentLens.focalLengthMm,
                    zoom,
                    main.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: -1f,
                    main.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: -1L,
                    ois, eis, phys,
                    crop?.left ?: -1, crop?.top ?: -1, crop?.right ?: -1, crop?.bottom ?: -1
                )
            )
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
                // At 1.0 the ultrawide is cropped to near the main lens's view; zoomed out both give their whole sensor.
                val wanted = if (wideEncoder != null) zRange.lower else lens.zoomRatio
                val clamped = wanted.coerceIn(zRange.lower, zRange.upper)
                req.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
            }
        }

        // EIS off, so the picture moves rigidly with the IMU. The OnePlus 13R reports EIS on whatever is
        // asked for, but its video covers the full sensor width, so no EIS crop is applied (25 Dec 2026).
        req.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        )

        // Asked for, but not obeyed: the main lens of the OnePlus 13R keeps stabilising and reports OFF
        // (tools/check_stabilisation.py, 25 Dec 2026). The ultrawide has no OIS.
        req.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (activeSettings.disableOis)
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            else
                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
        )

        // Focus lock, so windscreen dirt and glare never cause focus hunting
        val far = lens.farFocus
        if (activeSettings.lockInfinityFocus && far != null) {
            req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            // Focused far away, the road 4 m ahead is about 2 pixels soft at 4K; 6 m keeps both usable.
            req.set(CaptureRequest.LENS_FOCUS_DISTANCE, if (activeSettings.roadMode) far + 1 / 6f else far)
        } else {
            req.set(
                CaptureRequest.CONTROL_AF_MODE,
                CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }

        setExposure(req)

        val targetFps = activeSettings.videoPreset.fps
        val fpsRange = pickFpsRange(chars, targetFps, fixed = isRecording)
        if (fpsRange != null) {
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
        }
    }

    /** The preset's bitrate, scaled down when the lens cannot give the preset's size. */
    private fun bitrateFor(p: VideoPreset): Int {
        val share = actualVideoSize.width.toDouble() * actualVideoSize.height / (p.width.toDouble() * p.height)
        return (p.bitrateBps * share.coerceIn(0.6, 1.0)).toInt()
    }

    /** Same bits per pixel as the main video. */
    private fun wideBitrate(s: Size): Int {
        val p = activeSettings.videoPreset
        return (p.bitrateBps.toLong() * s.width * s.height / (p.width.toLong() * p.height)).toInt()
    }

    /** Everything a recording writes, for the time-left display. */
    fun totalBitrate(): Int =
        activeSettings.videoPreset.bitrateBps + (if (currentLens.wide != null) wideSize?.let { wideBitrate(it) } ?: 0 else 0)

    /** 16:9 sizes of the ultrawide at the preset's frame rate, largest first. */
    private fun wideSizes(wide: WideLens): List<Size> {
        val map = cameraManager.getCameraCharacteristics(wide.id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val p = activeSettings.videoPreset
        return map?.getOutputSizes(MediaCodec::class.java).orEmpty()
            .filter { it.width <= p.width && it.width * 9 == it.height * 16 && it.width >= 1280 }
            .filter { map!!.getOutputMinFrameDuration(MediaCodec::class.java, it) <= 1_000_000_000L / p.fps * 102 / 100 }
            .sortedByDescending { it.width }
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

    /** 16:9 sizes this lens offers at the preset's frame rate, largest first. Never empty. */
    private fun videoSizes(chars: CameraCharacteristics, preset: VideoPreset): List<Size> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val offered = map?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
        // 4K crashes the OnePlus 13R's camera service on the ultrawide, whose sensor is only 3264 pixels wide.
        val maxWidth = if (currentLens.zoomRatio < 1f) minOf(2560, preset.width) else preset.width
        val fits = listOf(Size(3840, 2160), Size(2560, 1440), Size(1920, 1080), Size(1280, 720))
            .filter { it.width <= maxWidth && it in offered }
        val frameNs = 1_000_000_000L / preset.fps
        val fast = fits.filter { map!!.getOutputMinFrameDuration(MediaCodec::class.java, it) <= frameNs * 102 / 100 }
        return fast.ifEmpty { fits }.ifEmpty {
            listOf(offered.filter { it.width <= maxWidth && it.width % 16 == 0 }.maxByOrNull { it.width * it.height } ?: Size(1280, 720))
        }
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

        // Add logical zoom-ratio stops (reliably supported for 4K/1080p video on Qualcomm/OnePlus HALs)
        if (zRange != null && zRange.lower <= 0.7f) {
            out.add(buildLensOption(primaryId, chars, zRange.lower, String.format(Locale.US, "%.1fx UW", zRange.lower)))
        }
        out.add(buildLensOption(primaryId, chars, 1.0f, "1.0x MAIN"))
        findWideLens(primaryId, chars)?.let {
            out.add(buildLensOption(primaryId, chars, 1.0f, "MAIN + WIDE").copy(wide = it))
        }
        // No 2x stop: the telephoto is not open to other apps, so 2x here is only a crop of the main camera.

        // Also add any other standalone rear camera IDs exposed directly in cameraIdList
        for (id in backIds) {
            if (id != primaryId) {
                val c = cameraManager.getCameraCharacteristics(id)
                out.add(buildLensOption(id, c, 1.0f, "CAM $id"))
            }
        }
        return out
    }

    /** The main lens and a wider one behind this camera, if apps may use them separately. */
    private fun findWideLens(logicalId: String, chars: CameraCharacteristics): WideLens? {
        fun focal(c: CameraCharacteristics) = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        fun view(c: CameraCharacteristics) = (c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f) / focal(c)
        return try {
            val lenses = chars.physicalCameraIds.associateWith { cameraManager.getCameraCharacteristics(it) }.filterValues { focal(it) > 0f }
            val main = lenses.entries.firstOrNull { kotlin.math.abs(focal(it.value) - focal(chars)) < 0.01f } ?: return null
            val (id, c) = lenses.entries.filter { it.key != main.key }.maxByOrNull { view(it.value) } ?: return null
            if (view(c) < view(main.value) * 1.2f) return null
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            WideLens(main.key, id, focal(c), size.width, size.height)
        } catch (_: Throwable) {
            null
        }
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
            // Unless the lens is calibrated, 0 dioptres can be well past infinity and blur everything.
            farFocus = when {
                minFocusDist <= 0f || zoomRatio < 1f -> null
                KnownPhones.mainLensFarFocus != null -> KnownPhones.mainLensFarFocus
                chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ==
                    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> 0f
                else -> null
            },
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
            put("video_encoder", videoMime)
            put("clock", cameraClock.name)
            put("clock_offset_ns", cameraClock.offsetNs) // already added to frames.csv
            put("ois_label", oisLabel)
            put("shutter_limit", if (exposureControl != null) activeSettings.shutterLimit else 0)
            put("road_mode", activeSettings.roadMode)
            put("camera_height_m", activeSettings.cameraHeightM)
            put("video_bitrate_bps", bitrateFor(activeSettings.videoPreset))
            // Requested versus what the camera reported on the recorded frames.
            put("eis_requested", false)
            put("ois_requested", !activeSettings.disableOis)
            put("frames_with_eis_on", framesWithEis)
            put("frames_with_ois_on", framesWithOis)
            put("active_physical_id", activePhysicalId)
            put("camera_restarts", cameraRestarts)
            l.wide?.let { w ->
                put("wide", JSONObject().apply {
                    put("physical_id", w.id)
                    put("main_physical_id", w.mainId)
                    put("focal_length_mm", w.focalLengthMm.toDouble())
                    put("sensor_width_mm", w.sensorWidthMm.toDouble())
                    put("sensor_height_mm", w.sensorHeightMm.toDouble())
                    put("video_width", wideSize?.width ?: 0)
                    put("video_height", wideSize?.height ?: 0)
                    put("video_frames", wideFrames)
                    put("video_segments", wideSegments)
                    put("ended_early", wideEnded)
                    val c = cameraManager.getCameraCharacteristics(w.id)
                    c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.let { put("pose_translation_m", JSONArray(it.map { v -> v.toDouble() })) }
                    c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.let { put("pose_rotation", JSONArray(it.map { v -> v.toDouble() })) }
                })
            }
            put("video_frames", encodedFrames)
            put("video_segments", segments)
            put("audio_start_elapsed_realtime_ns", audioStartNs)
            put("focus_locked_infinity", activeSettings.lockInfinityFocus && l.farFocus != null)
            put("focus_locked_diopters", l.farFocus ?: JSONObject.NULL)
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
                        pc.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.let {
                            put("pixel_array_width", it.width)
                            put("pixel_array_height", it.height)
                        }
                        pc.get(CameraCharacteristics.LENS_DISTORTION)?.let { arr ->
                            put("lens_distortion", JSONArray(arr.map { it.toDouble() }))
                        }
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

    companion object {
        private const val RETRY_MS = 2000L
        private const val STALL_MS = 3000L
        private const val CAMERA_WAIT_MS = 8000L
        private const val NO_VIDEO_MS = 5000L
    }
}
