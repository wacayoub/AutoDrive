package com.incardrive.home

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaTrackTest {
    @Test
    fun times() {
        assertEquals("0:00", MediaTrack.time(0))
        assertEquals("3:07", MediaTrack.time(187_400))
        assertEquals("1:02:07", MediaTrack.time(3_727_000))
    }
}
