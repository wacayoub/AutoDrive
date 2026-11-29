package com.incardrive.home

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** The traffic the car feels from its own speed, with the clock played here. */
class TrafficAheadTest {
    private var now = 1_000_000L
    private var told = 0

    @Before
    fun start() {
        TrafficAhead.reset()
        TrafficAhead.clock = { now }
        TrafficAhead.changed = { told++ }
    }

    @After
    fun stop() {
        TrafficAhead.changed = null
        TrafficAhead.reset()
    }

    /** One GPS fix a second for [seconds] at [kmh]. */
    private fun crawl(seconds: Int, kmh: Int, limit: Int? = 100) = repeat(seconds) { now += 1_000; TrafficAhead.drive(kmh, limit) }

    private fun label() = TrafficAhead.label(TrafficAhead.ownReading)

    @Test
    fun aLongCrawlOnAFastRoadIsAJam() {
        crawl(30, 6)
        // Half a minute: not yet.
        assertNull(label())
        crawl(35, 6)
        assertEquals("Bouchon · 6 km/h", label())
        assertEquals(listOf(FlowStretch(0, 500, Flow.JAM)), TrafficAhead.flowStretches)
        // Moving freely again: within the minute and a half, nothing left.
        crawl(95, 95)
        assertNull(TrafficAhead.ownReading)
        assertEquals(emptyList<FlowStretch>(), TrafficAhead.flowStretches)
    }

    @Test
    fun halfTheLimitIsSlow() {
        crawl(70, 50)
        assertEquals("Ralenti · 50 km/h", label())
    }

    @Test
    fun aRedLightInTownIsNotAJam() {
        // A 60 km/h street: stopping a minute at a light says nothing.
        crawl(70, 0, limit = 60)
        assertNull(TrafficAhead.ownReading)
        // No known limit either: nothing.
        TrafficAhead.reset()
        crawl(70, 0, limit = null)
        assertNull(TrafficAhead.ownReading)
    }

    @Test
    fun noSpeedForgetsTheCrawl() {
        crawl(70, 5)
        assertEquals(Flow.JAM, TrafficAhead.ownReading?.flow)
        TrafficAhead.drive(null, 100)
        assertNull(TrafficAhead.ownReading)
        assertEquals(2, told)
    }

    @Test
    fun theWorseOfTheCarAndMapsColoursTheRoad() {
        assertEquals(Flow.JAM, TrafficAhead.worst(listOf(Flow.FLUID, Flow.JAM)))
        assertEquals(Flow.SLOW, TrafficAhead.worst(listOf(null, Flow.SLOW)))
        assertNull(TrafficAhead.worst(listOf(null, null)))
    }
}
