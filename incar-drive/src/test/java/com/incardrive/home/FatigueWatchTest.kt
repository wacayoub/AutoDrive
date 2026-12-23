package com.incardrive.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FatigueWatchTest {
    private val minute = 60_000L

    /** Drives at 90 km/h from [from] to [to], one fix a minute; true if any fix asked for a break. */
    private fun FatigueWatch.drive(from: Long, to: Long, kmh: Int = 90): Boolean {
        var alerted = false
        var t = from
        while (t <= to) { if (check(t, kmh)) alerted = true; t += minute }
        return alerted
    }

    @Test fun twoHoursOfDrivingAsksForABreakOnce() {
        val watch = FatigueWatch()
        assertFalse(watch.drive(0, 119 * minute))
        assertTrue(watch.check(120 * minute, 90))
        assertFalse(watch.drive(121 * minute, 149 * minute))
        assertTrue(watch.check(150 * minute, 90))
    }

    @Test fun aRealBreakStartsTheCountAgain() {
        val watch = FatigueWatch()
        watch.drive(0, 100 * minute)
        watch.drive(101 * minute, 116 * minute, kmh = 0)
        assertEquals(0L, watch.drivingMs(116 * minute))
        assertFalse(watch.drive(117 * minute, 200 * minute))
    }

    @Test fun aRedLightIsNotABreak() {
        val watch = FatigueWatch()
        watch.drive(0, 100 * minute)
        watch.drive(101 * minute, 104 * minute, kmh = 0)
        assertTrue(watch.drive(105 * minute, 125 * minute))
    }

    @Test
    fun aLongSilenceIsABreak() {
        val watch = FatigueWatch()
        for (minute in 0L..100L) assertFalse(watch.check(minute * 60_000L, 80))
        // Parked an hour with the head unit asleep, then on the road again.
        assertFalse(watch.check(165 * 60_000L, 80))
        assertFalse(watch.check(166 * 60_000L, 80))
        assertEquals(60_000L, watch.drivingMs(166 * 60_000L))
    }
}
