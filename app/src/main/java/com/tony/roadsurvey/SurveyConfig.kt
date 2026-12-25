package com.tony.roadsurvey

enum class VideoPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int
) {
    UHD_30("4K 30", 3840, 2160, 30, 55_000_000),
    UHD_60("4K 60", 3840, 2160, 60, 80_000_000),
    FHD_60("1080p 60", 1920, 1080, 60, 35_000_000),
    FHD_30("1080p 30", 1920, 1080, 30, 20_000_000);

    fun next(): VideoPreset {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }
}

data class CameraLensOption(
    val cameraId: String,
    val label: String,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val isPhysicalSubCamera: Boolean,
    val logicalParentId: String?,
    val timestampSource: String,
    val supportsManualFocus: Boolean,
    val supportsOis: Boolean,
    val intrinsicCalibration: FloatArray?,
    val lensDistortion: FloatArray?
)

data class SurveySettings(
    val videoPreset: VideoPreset = VideoPreset.UHD_30,
    val lockInfinityFocus: Boolean = true,
    val disableOis: Boolean = true,
    val logRawGnss: Boolean = true,
    val recordAudio: Boolean = true
)
