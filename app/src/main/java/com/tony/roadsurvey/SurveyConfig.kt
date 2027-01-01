package com.tony.roadsurvey

import android.media.MediaFormat

enum class VideoPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val mime: String
) {
    UHD_30_HEVC("4K30 HEVC", 3840, 2160, 30, 28_000_000, MediaFormat.MIMETYPE_VIDEO_HEVC),
    UHD_30_H264("4K30 H264", 3840, 2160, 30, 50_000_000, MediaFormat.MIMETYPE_VIDEO_AVC),
    UHD_60_HEVC("4K60 HEVC", 3840, 2160, 60, 45_000_000, MediaFormat.MIMETYPE_VIDEO_HEVC),
    FHD_60_H264("1080p 60", 1920, 1080, 60, 24_000_000, MediaFormat.MIMETYPE_VIDEO_AVC),
    FHD_30_H264("1080p 30", 1920, 1080, 30, 14_000_000, MediaFormat.MIMETYPE_VIDEO_AVC);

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
    /** Focus setting, in dioptres, that is sharp far away. Null = not known, so use autofocus. */
    val farFocus: Float?,
    val supportsOis: Boolean,
    val intrinsicCalibration: FloatArray?,
    val lensDistortion: FloatArray?,
    /** Set on the two-lens choice: the ultrawide to record at the same time as the main lens. */
    val wide: WideLens? = null
)

/** Two lenses behind one logical camera, recorded together as physical streams. */
class WideLens(
    val mainId: String,
    val id: String,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float
)

data class SurveySettings(
    val videoPreset: VideoPreset = VideoPreset.UHD_30_HEVC,
    val lockInfinityFocus: Boolean = true,
    val disableOis: Boolean = true,
    val logRawGnss: Boolean = true,
    val recordAudio: Boolean = false,
    /** Slowest shutter as 1/x s; 0 = leave it to the phone. */
    val shutterLimit: Int = 200,
    /** Lens height above the road, for ROAD mode's distance lines and the depth scale. */
    val cameraHeightM: Double = 1.3
) {
    /** Measures the road surface: fast shutter, exposed and focused for the near road, not the scenery. */
    val roadMode get() = shutterLimit == ROAD_SHUTTER

    companion object {
        const val ROAD_SHUTTER = 1000
    }
}
