package com.incardrive.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TomTomRouteTest {
    private fun route(sections: String) = """
        {"routes":[{"legs":[{"points":[
          {"latitude":33.0,"longitude":-7.0},{"latitude":33.1,"longitude":-7.0},{"latitude":33.2,"longitude":-7.0},
          {"latitude":33.3,"longitude":-7.0},{"latitude":33.4,"longitude":-7.0}]}],
          "sections":[$sections]}]}
    """

    @Test fun noTrafficIsOneGreenLine() {
        val pieces = TomTomRoute.pieces(route("""{"sectionType":"TRAVEL_MODE","startPointIndex":0,"endPointIndex":4}"""))!!
        assertEquals(1, pieces.size)
        assertEquals(Flow.FLUID, pieces[0].flow)
        assertEquals(5, pieces[0].points.size)
    }

    @Test fun aJamInTheMiddleIsRedBetweenGreen() {
        val pieces = TomTomRoute.pieces(route(
            """{"sectionType":"TRAFFIC","startPointIndex":1,"endPointIndex":3,"magnitudeOfDelay":3,"simpleCategory":"JAM"}"""))!!
        assertEquals(listOf(Flow.FLUID, Flow.JAM, Flow.FLUID), pieces.map { it.flow })
        assertEquals(listOf(2, 3, 2), pieces.map { it.points.size })
        // Each stretch begins where the one before ends.
        assertEquals(pieces[0].points.last(), pieces[1].points.first())
        assertEquals(pieces[1].points.last(), pieces[2].points.first())
    }

    @Test fun aMinorDelayIsOrangeAndAClosureRed() {
        val pieces = TomTomRoute.pieces(route(
            """{"sectionType":"TRAFFIC","startPointIndex":0,"endPointIndex":2,"magnitudeOfDelay":1},
               {"sectionType":"TRAFFIC","startPointIndex":2,"endPointIndex":4,"magnitudeOfDelay":0,"simpleCategory":"ROAD_CLOSURE"}"""))!!
        assertEquals(listOf(Flow.SLOW, Flow.JAM), pieces.map { it.flow })
    }

    @Test fun coordinatesAreReadAndNonsenseIsNot() {
        assertEquals(33.57 to -7.59, TomTomRoute.coordinates("33.57,-7.59"))
        assertNull(TomTomRoute.coordinates("Casablanca"))
        assertNull(TomTomRoute.coordinates("120,5"))
        assertNull(TomTomRoute.pieces("""{"routes":[]}"""))
    }
}
