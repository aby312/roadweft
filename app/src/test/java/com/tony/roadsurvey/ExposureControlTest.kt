package com.tony.roadsurvey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ExposureControlTest {
    private val limit = 5_000_000L
    private fun control() = ExposureControl(limit, 78_120L, 100, 6400).also { it.seed(20_000_000L, 200) }

    /** A scene whose correct exposure is [need] (ns x ISO), seen through a gamma curve, two updates late. */
    private fun run(c: ExposureControl, need: Double, steps: Int = 60): List<Double> {
        val sent = MutableList(3) { c.exposureNs.toDouble() * c.iso }
        return List(steps) {
            val luma = (118 * (sent[sent.size - 3] / need).pow(0.5)).coerceIn(0.0, 255.0)
            c.update(luma)
            sent.add(c.exposureNs.toDouble() * c.iso)
            luma
        }
    }

    @Test fun shadeRaisesIsoNotShutter() {
        val c = control()
        assertEquals(limit, c.exposureNs)
        assertEquals(800, c.iso)
        run(c, limit * 1600.0)
        assertEquals(limit, c.exposureNs)
        assertTrue(c.iso in 1350..1900)
    }

    @Test fun sunShortensShutter() {
        val c = control()
        run(c, 1_000_000.0 * 100)
        assertEquals(100, c.iso)
        assertTrue(c.exposureNs in 800_000L..1_250_000L)
    }

    @Test fun darkGivesUpTheLimitLast() {
        val c = control()
        run(c, 10_000_000.0 * 3200)
        assertEquals(3200, c.iso)
        assertTrue(c.exposureNs in 8_000_000L..12_500_000L)
        run(c, 1e15)
        assertEquals(6400, c.iso)
        assertEquals(20_000_000L, c.exposureNs)
    }

    @Test fun settlesWithoutHunting() {
        val c = control()
        for (need in listOf(limit * 3000.0, limit * 100.0, limit * 1000.0)) {
            val tail = run(c, need).takeLast(15)
            assertTrue("$need: $tail", tail.max() - tail.min() < 3 && tail.all { it in 108.0..128.0 })
        }
    }
}
