package com.incardrive.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether a video may open: parked only. */
class RoadWatchMovingTest {
    @Test
    fun theLastKnownSpeedHoldsInATunnel() {
        RoadWatch.speed(90, now = 1_000_000L)
        assertTrue(RoadWatch.moving(now = 1_000_000L + 60_000L))
        RoadWatch.speed(null, now = 1_060_000L)
        assertTrue(RoadWatch.moving(now = 1_120_000L))
        assertFalse(RoadWatch.moving(now = 1_000_000L + 11 * 60_000L))
    }

    @Test
    fun stoppedMeansParked() {
        RoadWatch.speed(90, now = 0L)
        RoadWatch.speed(0, now = 1_000L)
        assertFalse(RoadWatch.moving(now = 2_000L))
    }
}
