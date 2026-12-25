package com.tony.roadsurvey

import org.junit.Assert.assertEquals
import org.junit.Test

class ClockBaseTest {
    private val ms = 1_000_000L
    private val mono = 10_000_000 * ms
    private val slept = 3_600_000 * ms
    private val boot = mono + slept

    @Test fun boottimeIsKept() {
        val c = ClockBase()
        assertEquals(boot - 60 * ms, c.toBoottime(boot - 60 * ms, boot, mono))
        assertEquals("boottime", c.name)
    }

    @Test fun monotonicIsShifted() {
        val c = ClockBase()
        assertEquals(boot - 60 * ms, c.toBoottime(mono - 60 * ms, boot, mono))
        assertEquals("monotonic", c.name)
        // The choice sticks: a late sample does not switch clocks.
        assertEquals(boot, c.toBoottime(mono, boot + 9000 * ms, mono + 9000 * ms))
    }

    @Test fun shortSleepFollowsWhatTheCameraDeclares() {
        val b = mono + 800 * ms
        assertEquals("monotonic", ClockBase(false).also { it.toBoottime(mono - 60 * ms, b, mono) }.name)
        assertEquals("boottime", ClockBase(true).also { it.toBoottime(b - 60 * ms, b, mono) }.name)
    }

    @Test fun strangeClockIsAlignedByArrival() {
        val c = ClockBase()
        assertEquals(boot - 50 * ms, c.toBoottime(123L, boot, mono))
        assertEquals("unknown", c.name)
    }
}
