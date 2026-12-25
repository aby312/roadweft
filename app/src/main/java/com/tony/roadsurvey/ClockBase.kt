package com.tony.roadsurvey

/**
 * Puts one stream's timestamps on SystemClock.elapsedRealtimeNanos.
 *
 * GPS always uses that clock. Cameras and motion sensors on some phones use System.nanoTime instead, which stops
 * while the phone sleeps, so the two can be hours apart. The first sample shows which one it is, because a sample
 * can only be slightly old.
 */
class ClockBase(private val declaredBoottime: Boolean? = null) {
    var name = "none"
        private set
    var offsetNs = 0L
        private set

    @Synchronized
    fun toBoottime(ts: Long, bootNow: Long, monoNow: Long): Long {
        if (name == "none") detect(ts, bootNow, monoNow)
        return ts + offsetNs
    }

    private fun detect(ts: Long, bootNow: Long, monoNow: Long) {
        val boot = bootNow - ts in PLAUSIBLE_AGE
        val mono = monoNow - ts in PLAUSIBLE_AGE
        if (boot && !(mono && declaredBoottime == false)) {
            name = "boottime"
        } else if (mono) {
            name = "monotonic"
            offsetNs = bootNow - monoNow
        } else {
            name = "unknown" // aligned by arrival time, good to a few tens of ms
            offsetNs = bootNow - ts - TYPICAL_AGE_NS
        }
    }

    companion object {
        private val PLAUSIBLE_AGE = -5_000_000L..5_000_000_000L
        private const val TYPICAL_AGE_NS = 50_000_000L
    }
}
