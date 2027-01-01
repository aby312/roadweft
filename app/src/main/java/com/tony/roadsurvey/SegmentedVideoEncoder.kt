package com.tony.roadsurvey

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Surface-input encoder writing video_000.mp4, video_001.mp4, ... cut on keyframes with no lost frames.
 *
 * Why not MediaRecorder: it stops at 4 GB (about 17 min of 4K30), a crash loses the whole file, and it hides
 * which camera frame became which video frame. Here every encoded frame keeps its camera timestamp in
 * video_frames.csv, so it can be joined to frames.csv exactly.
 *
 * [name] replaces "video" in the file names, for the second lens.
 */
class SegmentedVideoEncoder(
    private val dir: File,
    size: Size,
    fps: Int,
    bitrate: Int,
    mime: String,
    private val orientationHint: Int,
    private val name: String = "video",
    private val onFailure: (String) -> Unit
) {
    private val thread = HandlerThread("VideoEncoderThread").apply { start() }
    private val closer: ExecutorService = Executors.newSingleThreadExecutor()
    private val codec = MediaCodec.createEncoderByType(mime)
    private val eos = CountDownLatch(1)
    private val index: BufferedCsvWriter
    val surface: Surface

    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var segment = -1
    private var segmentStartUs = 0L
    private var frameInSegment = 0L
    @Volatile var frameCount = 0L
        private set
    @Volatile private var failed = false
    val segmentCount: Int get() = segment + 1

    init {
        val f = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        var s: Surface? = null
        try {
            codec.setCallback(callback(), Handler(thread.looper))
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            s = codec.createInputSurface()
            index = BufferedCsvWriter(
                File(dir, "${name}_frames.csv"),
                "video_frame,segment,frame_in_segment,segment_pts_us,camera_pts_us"
            )
            codec.start()
        } catch (t: Throwable) {
            s?.release()
            codec.release()
            thread.quitSafely()
            closer.shutdown()
            throw t
        }
        surface = s!!
    }

    private fun callback() = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, i: Int) {}

        override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
            format = f
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = fail("Encoder error: ${e.message}")

        override fun onOutputBufferAvailable(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
            try {
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!failed && !isConfig && info.size > 0) writeFrame(c, i, info)
            } catch (t: Throwable) {
                fail("Video write failed: ${t.message}")
            }
            try { c.releaseOutputBuffer(i, false) } catch (_: Throwable) {}
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                closeSegment()
                eos.countDown()
            }
        }
    }

    private fun writeFrame(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        val pts = info.presentationTimeUs
        if (key && (muxer == null || pts - segmentStartUs >= SEGMENT_US)) openSegment(pts)
        val m = muxer ?: return // nothing before the first keyframe
        val rel = pts - segmentStartUs
        info.presentationTimeUs = rel
        m.writeSampleData(track, c.getOutputBuffer(i)!!, info)
        index.writeLine("$frameCount,$segment,$frameInSegment,$rel,$pts")
        frameCount++
        frameInSegment++
    }

    private fun openSegment(pts: Long) {
        closeSegment()
        segment++
        val file = File(dir, String.format(Locale.US, "%s_%03d.mp4", name, segment))
        val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        m.setOrientationHint(orientationHint)
        track = m.addTrack(format!!)
        m.start()
        muxer = m
        segmentStartUs = pts
        frameInSegment = 0
    }

    /** Finalising an MP4 can take a while; keep it off the encoder thread. */
    private fun closeSegment() {
        val m = muxer ?: return
        muxer = null
        closer.execute {
            try { m.stop() } catch (t: Throwable) { onFailure("Segment close failed: ${t.message}") }
            try { m.release() } catch (_: Throwable) {}
        }
    }

    private fun fail(msg: String) {
        if (failed) return
        failed = true
        onFailure(msg)
    }

    /** Call after the camera has stopped feeding [surface]. Blocks briefly while the last file is finalised. */
    fun stop() {
        try {
            codec.signalEndOfInputStream()
            eos.await(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }
        // Let the encoder thread close the segment itself if EOS never arrived.
        if (eos.count > 0L) {
            val done = CountDownLatch(1)
            Handler(thread.looper).post { closeSegment(); failed = true; done.countDown() }
            done.await(1, TimeUnit.SECONDS)
        }
        try { codec.stop() } catch (_: Throwable) {}
        codec.release()
        surface.release()
        thread.quitSafely()
        closer.shutdown()
        closer.awaitTermination(3, TimeUnit.SECONDS)
        index.close()
    }

    companion object {
        private const val SEGMENT_US = 120_000_000L
    }
}
