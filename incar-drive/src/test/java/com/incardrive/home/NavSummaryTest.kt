package com.incardrive.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavSummaryTest {
    private fun nav(remaining: String? = null, distance: String? = null, instruction: String? = null, step: String? = null) =
        NavInfo(remaining, distance, "21:10", instruction, step)

    @Test
    fun theTurnSaysItsDistanceOnce() {
        assertEquals("300 m", nav(instruction = "300 m", step = "300 m").turnLine())
        assertEquals("300 m - Tournez à droite", nav(instruction = "300 m - Tournez à droite", step = "300 m").turnLine())
        assertEquals("300 m", nav(instruction = "300 m", step = "300 m").turnLine())
    }

    @Test
    fun theTurnJoinsAnInstructionThatAddsSomething() {
        assertEquals("Avenue Hassan II", nav(instruction = "Avenue Hassan II").turnLine())
        assertNull(nav().turnLine())
    }

    @Test
    fun theTripLineKeepsWhatMapsGave() {
        assertEquals("18 min · 7,2 km", nav("18 min", "7,2 km").summary())
        assertEquals("18 min", nav("18 min").summary())
        assertEquals("Guidage en cours", nav().summary())
    }
}
