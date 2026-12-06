package com.incardrive.home

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** A stretch of the route line on the home map, in one traffic colour. */
internal data class RoutePiece(val points: List<Pair<Double, Double>>, val flow: Flow)

/**
 * The route to the destination picked in Incar Drive, with TomTom's live traffic on it, from TomTom's documented
 * Routing API (and its Search API for an address), with the driver's own TomTom key, as for the traffic tiles.
 * Green where it flows, orange for a minor delay, red for a jam or a closure. Only the car's position, the
 * destination and the key are sent. It is TomTom's route, not the one Google Maps follows: they agree on most trips.
 */
internal object TomTomRoute {
    private val COORDINATES = Regex("""\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*""")

    /** Network: the route from [from] to [destination] (an address or « lat,lon »), or null. Not on the main thread. */
    fun fetch(key: String, from: Pair<Double, Double>, destination: String): List<RoutePiece>? {
        val to = coordinates(destination) ?: geocode(key, from, destination) ?: return null
        val path = "${from.first},${from.second}:${to.first},${to.second}"
        val body = get("https://api.tomtom.com/routing/1/calculateRoute/$path/json?key=${Uri.encode(key)}" +
            "&traffic=true&sectionType=traffic&routeRepresentation=polyline&computeTravelTimeFor=none") ?: return null
        return pieces(body)
    }

    fun coordinates(value: String): Pair<Double, Double>? = COORDINATES.matchEntire(value)?.let {
        val lat = it.groupValues[1].toDouble()
        val lon = it.groupValues[2].toDouble()
        if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }

    private fun geocode(key: String, near: Pair<Double, Double>, address: String): Pair<Double, Double>? {
        val body = get("https://api.tomtom.com/search/2/geocode/${Uri.encode(address)}.json?key=${Uri.encode(key)}" +
            "&limit=1&lat=${near.first}&lon=${near.second}") ?: return null
        val position = JSONObject(body).optJSONArray("results")?.optJSONObject(0)?.optJSONObject("position") ?: return null
        return position.getDouble("lat") to position.getDouble("lon")
    }

    private fun get(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", "IncarDrive")
            if (connection.responseCode != 200) null
            else connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } finally { connection.disconnect() }
    }

    /**
     * TomTom's answer cut into coloured stretches: the whole line green, then each TRAFFIC section in its colour
     * (magnitudeOfDelay 1 orange, 2 and more, or a closure, red).
     */
    fun pieces(json: String): List<RoutePiece>? {
        val route = JSONObject(json).optJSONArray("routes")?.optJSONObject(0) ?: return null
        val points = ArrayList<Pair<Double, Double>>()
        val legs = route.optJSONArray("legs") ?: return null
        for (l in 0 until legs.length()) {
            val list = legs.getJSONObject(l).optJSONArray("points") ?: continue
            for (p in 0 until list.length()) {
                val point = list.getJSONObject(p)
                points += point.getDouble("latitude") to point.getDouble("longitude")
            }
        }
        if (points.size < 2) return null
        val flows = Array(points.size) { Flow.FLUID }
        val sections = route.optJSONArray("sections")
        if (sections != null) for (s in 0 until sections.length()) {
            val section = sections.getJSONObject(s)
            if (section.optString("sectionType") != "TRAFFIC") continue
            val start = section.optInt("startPointIndex", -1)
            val end = section.optInt("endPointIndex", -1)
            if (start < 0 || end <= start || end >= points.size) continue
            val closed = section.optString("simpleCategory") == "ROAD_CLOSURE"
            val flow = when {
                closed || section.optInt("magnitudeOfDelay", 0) >= 2 -> Flow.JAM
                section.optInt("magnitudeOfDelay", 0) == 1 -> Flow.SLOW
                else -> continue
            }
            for (i in start until end) if (flow.ordinal > flows[i].ordinal) flows[i] = flow
        }
        // flows[j] colours the segment from point j to j + 1. Segments of one colour make one stretch; a stretch
        // starts at the point where the one before ends.
        val result = ArrayList<RoutePiece>()
        var start = 0
        for (j in 1 until points.size - 1) {
            if (flows[j] != flows[start]) {
                result += RoutePiece(points.subList(start, j + 1).toList(), flows[start])
                start = j
            }
        }
        result += RoutePiece(points.subList(start, points.size).toList(), flows[start])
        return result
    }
}
