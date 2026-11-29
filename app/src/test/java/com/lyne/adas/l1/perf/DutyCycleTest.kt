package com.lyne.adas.l1.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DutyCycleTest {
    @Test fun unknownSpeedRunsAtFullRate() {
        val d = DutyCycle(targetFps = 15)
        assertEquals(Pace.MOVING, d.update(Float.NaN, 0L))
        assertEquals(66L, d.objIntervalMs())
        assertEquals(DutyCycle.MOVING_SEG_INTERVAL_MS, d.segIntervalMs())
    }

    @Test fun stoppedOnlyAfterHoldingStill() {
        val d = DutyCycle(15)
        assertEquals(Pace.SLOW, d.update(0f, 0L))          // just stopped: still crawling pace
        assertEquals(Pace.SLOW, d.update(0.2f, 2_900L))
        assertEquals(Pace.STOPPED, d.update(0.1f, 3_000L))
        assertEquals(250L, d.objIntervalMs())
        assertTrue(d.segIntervalMs() >= 2_000L)
    }

    @Test fun pullingAwayRestoresTheRateAtOnce() {
        val d = DutyCycle(15)
        d.update(0f, 0L); d.update(0f, 5_000L)
        assertEquals(Pace.STOPPED, d.pace)
        assertEquals(Pace.SLOW, d.update(2f, 5_100L))      // 7 km/h
        assertEquals(100L, d.objIntervalMs())
        assertEquals(Pace.MOVING, d.update(8f, 6_000L))    // 29 km/h
        assertEquals(66L, d.objIntervalMs())
        // Stopping again must re-arm the hold, not reuse the old timestamp.
        assertEquals(Pace.SLOW, d.update(0f, 7_000L))
        assertEquals(Pace.STOPPED, d.update(0f, 10_000L))
    }

    @Test fun losingGpsWhileStoppedGoesBackToFullRate() {
        val d = DutyCycle(15)
        d.update(0f, 0L); d.update(0f, 4_000L)
        assertEquals(Pace.MOVING, d.update(Float.NaN, 4_100L))
    }
}
