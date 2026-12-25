package com.tony.roadsurvey

import android.media.MediaRecorder

enum class VideoPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val encoder: Int
) {
    UHD_30_HEVC("4K30 HEVC", 3840, 2160, 30, 28_000_000, MediaRecorder.VideoEncoder.HEVC),
    UHD_30_H264("4K30 H264", 3840, 2160, 30, 50_000_000, MediaRecorder.VideoEncoder.H264),
    UHD_60_HEVC("4K60 HEVC", 3840, 2160, 60, 45_000_000, MediaRecorder.VideoEncoder.HEVC),
    FHD_60_H264("1080p 60", 1920, 1080, 60, 24_000_000, MediaRecorder.VideoEncoder.H264),
    FHD_30_H264("1080p 30", 1920, 1080, 30, 14_000_000, MediaRecorder.VideoEncoder.H264);

    fun next(): VideoPreset {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }
}

data class CameraLensOption(
    val cameraId: String,
    val label: String,
    val zoomRatio: Float,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val timestampSource: String,
    val supportsManualFocus: Boolean,
    val supportsOis: Boolean,
    val intrinsicCalibration: FloatArray?,
    val lensDistortion: FloatArray?
)

data class SurveySettings(
    val videoPreset: VideoPreset = VideoPreset.UHD_30_HEVC,
    val lockInfinityFocus: Boolean = true,
    val disableOis: Boolean = true,
    val logRawGnss: Boolean = true,
    val recordAudio: Boolean = true
)
