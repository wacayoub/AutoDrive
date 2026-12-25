package com.incardrive.home

import kotlin.math.hypot

/** One thing of the map: its lines, outline or point in tile units (0..4096), and the few tags the drawing needs. */
internal class MapFeature(val type: Int, val points: IntArray, val starts: IntArray, val tags: Map<String, String>) {
    val left: Int
    val top: Int
    val right: Int
    val bottom: Int

    init {
        var l = Int.MAX_VALUE
        var t = Int.MAX_VALUE
        var r = Int.MIN_VALUE
        var b = Int.MIN_VALUE
        var i = 0
        while (i < points.size) {
            l = minOf(l, points[i]); r = maxOf(r, points[i])
            t = minOf(t, points[i + 1]); b = maxOf(b, points[i + 1])
            i += 2
        }
        left = l; top = t; right = r; bottom = b
    }

    /** The first and past-the-last index in [points] of part [part]. */
    fun from(part: Int) = starts[part]
    fun to(part: Int) = if (part + 1 < starts.size) starts[part + 1] else points.size

    companion object {
        const val POINT = 1
        const val LINE = 2
        const val AREA = 3
    }
}

/** A name to write on the map: where, along which direction, and how much street there is to carry it. */
internal class MapLabel(
    val text: String, val kind: Int, /** 0 is the most important. */ val rank: Int,
    /** Position in the whole world, 0..1 each way. */ val x: Double, val y: Double,
    /** Direction of the street there, y down. */ val angle: Float,
    /** Length of the street, in the same world units. */ val length: Double,
) {
    companion object {
        const val STREET = 0
        const val SHIELD = 1
        const val PLACE = 2
    }
}

/**
 * A Mapbox Vector Tile in the OpenMapTiles schema, as OpenFreeMap serves it: the map's shapes rather than a picture,
 * so Incar Drive chooses the colours and widths and writes the names upright. Only the layers and tags it draws are kept.
 */
internal class VectorTile private constructor(val layers: Map<String, List<MapFeature>>) {
    operator fun get(layer: String): List<MapFeature> = layers[layer].orEmpty()

    /** The street names, road numbers and places of this tile, [z]/[x]/[y]. */
    fun labels(z: Int, x: Int, y: Int): List<MapLabel> {
        val out = ArrayList<MapLabel>()
        val world = (1 shl z).toDouble() * EXTENT
        fun wx(px: Double) = (x.toDouble() * EXTENT + px) / world
        fun wy(py: Double) = (y.toDouble() * EXTENT + py) / world
        for (feature in this["place"]) {
            val rank = PLACES.indexOf(feature.tags["class"])
            val name = nameOf(feature.tags)
            // The tile's margin repeats its neighbour's names.
            if (rank < 0 || name == null || feature.points.size < 2 || !inside(feature.points[0], feature.points[1])) continue
            out += MapLabel(name, MapLabel.PLACE, rank, wx(feature.points[0].toDouble()), wy(feature.points[1].toDouble()), 0f, 0.0)
        }
        for (feature in this["transportation_name"]) {
            if (feature.type != MapFeature.LINE) continue
            val rank = roadRank(feature.tags["class"])
            val name = nameOf(feature.tags)
            val ref = feature.tags["ref"]?.takeIf { it.length in 1..7 }
            if (name == null && ref == null) continue
            for (part in feature.starts.indices) {
                val from = feature.from(part)
                val to = feature.to(part)
                val length = lengthOf(feature.points, from, to)
                if (length < 40) continue
                // Along a long street the name comes back, at fixed places so that it does not slide as the car moves.
                val count = (length / SPACING).toInt().coerceIn(1, 40)
                for (i in 0 until count) {
                    val at = length * (i + .5) / count
                    val window = minOf(130.0, length / 2)
                    val here = along(feature.points, from, to, at)
                    if (!inside(here.first.toInt(), here.second.toInt())) continue
                    val before = along(feature.points, from, to, at - window)
                    val after = along(feature.points, from, to, at + window)
                    val chord = hypot(after.first - before.first, after.second - before.second)
                    // Not in a bend, where a straight name would leave the street.
                    if (name != null && chord > window * 2 * .94) out += MapLabel(name, MapLabel.STREET, rank, wx(here.first), wy(here.second),
                        Math.toDegrees(kotlin.math.atan2(after.second - before.second, after.first - before.first)).toFloat(), length / world)
                    if (ref != null && rank <= 3 && i % 4 == 0) {
                        val spot = along(feature.points, from, to, (at - length / count * .4).coerceAtLeast(0.0))
                        if (inside(spot.first.toInt(), spot.second.toInt()))
                            out += MapLabel(ref, MapLabel.SHIELD, rank, wx(spot.first), wy(spot.second), 0f, length / world)
                    }
                }
            }
        }
        return out
    }

    companion object {
        const val EXTENT = 4096
        private const val SPACING = 300.0
        private val PLACES = listOf("city", "town", "village", "suburb", "quarter", "neighbourhood", "hamlet")
        private val LAYERS = setOf("landcover", "landuse", "park", "water", "waterway", "building", "aeroway",
            "transportation", "transportation_name", "place")
        private val TAGS = setOf("class", "subclass", "brunnel", "ramp", "name", "name:latin", "name:fr", "ref", "intermittent")

        /** From motorway (0) to path; the drawing order and the names' importance follow it. */
        fun roadRank(kind: String?) = when (kind) {
            "motorway" -> 0
            "trunk" -> 1
            "primary" -> 2
            "secondary" -> 3
            "tertiary" -> 4
            "minor", "street", "street_limited" -> 5
            "service" -> 6
            "track" -> 7
            else -> 8
        }

        /** The French name, else the one in Latin letters, else the local one. */
        private fun nameOf(tags: Map<String, String>) =
            (tags["name:fr"] ?: tags["name:latin"] ?: tags["name"])?.trim()?.takeIf { it.isNotEmpty() }

        private fun inside(px: Int, py: Int) = px in 0 until EXTENT && py in 0 until EXTENT

        private fun lengthOf(points: IntArray, from: Int, to: Int): Double {
            var sum = 0.0
            var i = from + 2
            while (i < to) {
                sum += hypot((points[i] - points[i - 2]).toDouble(), (points[i + 1] - points[i - 1]).toDouble())
                i += 2
            }
            return sum
        }

        /** The point [distance] units along the line. */
        private fun along(points: IntArray, from: Int, to: Int, distance: Double): Pair<Double, Double> {
            var left = distance.coerceAtLeast(0.0)
            var i = from + 2
            while (i < to) {
                val dx = (points[i] - points[i - 2]).toDouble()
                val dy = (points[i + 1] - points[i - 1]).toDouble()
                val step = hypot(dx, dy)
                if (step > 0 && left <= step) return points[i - 2] + dx * left / step to points[i - 1] + dy * left / step
                left -= step
                i += 2
            }
            return points[to - 2].toDouble() to points[to - 1].toDouble()
        }

        /** Reads a tile (already unzipped); throws when it is not one. */
        fun parse(data: ByteArray): VectorTile {
            val layers = HashMap<String, List<MapFeature>>()
            val tile = Reader(data, 0, data.size)
            while (tile.more()) {
                val tag = tile.varint().toInt()
                if (tag == (3 shl 3 or 2)) layer(tile.block())?.let { (name, features) -> layers[name] = features } else tile.skip(tag)
            }
            return VectorTile(layers)
        }

        private fun layer(reader: Reader): Pair<String, List<MapFeature>>? {
            var name = ""
            var extent = EXTENT
            val features = ArrayList<Reader>()
            val keys = ArrayList<String>()
            val values = ArrayList<Reader>()
            while (reader.more()) {
                val tag = reader.varint().toInt()
                when (tag) {
                    1 shl 3 or 2 -> {
                        name = reader.text()
                        if (name !in LAYERS) return null
                    }
                    2 shl 3 or 2 -> features += reader.block()
                    3 shl 3 or 2 -> keys += reader.text()
                    4 shl 3 or 2 -> values += reader.block()
                    5 shl 3 -> extent = reader.varint().toInt().coerceAtLeast(1)
                    else -> reader.skip(tag)
                }
            }
            if (name !in LAYERS) return null
            val texts = arrayOfNulls<String>(values.size)
            fun value(index: Int): String {
                texts[index]?.let { return it }
                val v = values[index]
                val tag = if (v.more()) v.varint().toInt() else 0
                val text = when (tag shr 3) {
                    1 -> v.text()
                    4, 5, 7 -> v.varint().toString()
                    6 -> v.zigzag().toString()
                    else -> ""
                }
                texts[index] = text
                return text
            }
            val scale = EXTENT.toDouble() / extent
            return name to features.mapNotNull { f ->
                var type = 0
                val tags = HashMap<String, String>(4)
                var shape: Reader? = null
                while (f.more()) {
                    val tag = f.varint().toInt()
                    when (tag) {
                        2 shl 3 or 2 -> {
                            val pairs = f.block()
                            while (pairs.more()) {
                                val key = keys.getOrNull(pairs.varint().toInt())
                                val index = pairs.varint().toInt()
                                if (key in TAGS && index in values.indices) tags[key!!] = value(index)
                            }
                        }
                        3 shl 3 -> type = f.varint().toInt()
                        4 shl 3 or 2 -> shape = f.block()
                        else -> f.skip(tag)
                    }
                }
                shape?.let { geometry(it, type, tags, scale) }
            }
        }

        private fun geometry(shape: Reader, type: Int, tags: Map<String, String>, scale: Double): MapFeature? {
            var points = IntArray(32)
            var size = 0
            val starts = ArrayList<Int>(2)
            var px = 0
            var py = 0
            while (shape.more()) {
                val command = shape.varint().toInt()
                val id = command and 7
                if (id == 7) continue
                if (id != 1 && id != 2) return null
                repeat(command ushr 3) {
                    if (!shape.more()) return@repeat
                    px += shape.zigzag()
                    py += shape.zigzag()
                    if (id == 1) starts += size
                    if (size + 2 > points.size) points = points.copyOf(points.size * 2)
                    points[size++] = if (scale == 1.0) px else (px * scale).toInt()
                    points[size++] = if (scale == 1.0) py else (py * scale).toInt()
                }
            }
            if (size == 0 || starts.isEmpty()) return null
            return MapFeature(type, points.copyOf(size), starts.toIntArray(), tags)
        }
    }

    /** The little of the protobuf wire format a tile uses. */
    private class Reader(private val data: ByteArray, private var at: Int, private val end: Int) {
        fun more() = at < end

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(at < end && shift < 64) { "tile cut short" }
                val b = data[at++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }

        fun zigzag(): Int = varint().let { ((it ushr 1) xor -(it and 1)).toInt() }

        fun block(): Reader {
            val size = varint()
            require(size >= 0 && size <= end - at) { "tile cut short" }
            val start = at
            at += size.toInt()
            return Reader(data, start, at)
        }

        fun text() = block().let { String(it.data, it.at, it.end - it.at, Charsets.UTF_8) }

        fun skip(tag: Int) {
            when (tag and 7) {
                0 -> varint()
                1 -> at += 8
                2 -> block()
                5 -> at += 4
                else -> throw IllegalArgumentException("not a tile")
            }
            require(at <= end) { "tile cut short" }
        }
    }
}
