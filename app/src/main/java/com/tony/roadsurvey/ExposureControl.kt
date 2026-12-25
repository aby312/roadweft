package com.tony.roadsurvey

import kotlin.math.abs
import kotlin.math.pow

/**
 * Auto-exposure with a shutter limit, because Android's own always picks a slow shutter in shade and blurs the road.
 * Raises ISO to keep the shutter at the limit. Only when ISO reaches [ISO_SOFT] does the shutter get slower.
 */
class ExposureControl(
    private val limitNs: Long,
    private val minExposureNs: Long,
    private val isoMin: Int,
    private val isoMax: Int
) {
    private var light = 0.0 // exposure time x ISO
    var exposureNs = limitNs
        private set
    var iso = isoMin
        private set

    fun seed(exposureNs: Long, iso: Int) {
        light = exposureNs.toDouble() * iso
        split()
    }

    /** [luma] is the mean brightness of the picture, 0 to 255. Returns true if the camera needs new settings. */
    fun update(luma: Double): Boolean {
        if (abs(luma - TARGET_LUMA) < DEAD_BAND) return false
        light *= (TARGET_LUMA / luma.coerceAtLeast(4.0)).pow(GAIN).coerceIn(1 / MAX_STEP, MAX_STEP)
        val before = exposureNs to iso
        split()
        return before != exposureNs to iso
    }

    private fun split() {
        val isoSoft = minOf(ISO_SOFT, isoMax)
        val slowest = maxOf(limitNs, SLOWEST_NS)
        light = light.coerceIn(minExposureNs.toDouble() * isoMin, slowest.toDouble() * isoMax)
        val exposure = when {
            light <= limitNs.toDouble() * isoMin -> light / isoMin
            light <= limitNs.toDouble() * isoSoft -> limitNs.toDouble()
            else -> minOf(light / isoSoft, slowest.toDouble())
        }
        exposureNs = exposure.toLong().coerceAtLeast(minExposureNs)
        iso = (light / exposure).toInt().coerceIn(isoMin, isoMax)
    }

    companion object {
        const val TARGET_LUMA = 118.0 // what the OnePlus 13R's own auto-exposure averaged on 25 Dec 2026
        private const val DEAD_BAND = 5.0
        private const val GAIN = 0.8
        private const val MAX_STEP = 1.6
        private const val ISO_SOFT = 3200
        private const val SLOWEST_NS = 20_000_000L
    }
}
