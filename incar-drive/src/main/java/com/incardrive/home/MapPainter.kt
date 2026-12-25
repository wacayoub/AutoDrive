package com.incardrive.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws the map's shapes ([VectorTile]) as pictures without any name: pale ground, white streets with a grey edge,
 * main roads in yellow, green parks, blue water; dark at night. One instance per thread at a time (its paints are shared).
 */
internal class MapPainter(private val night: Boolean, private val density: Float) {
    val ground = if (night) 0xFF1A2331.toInt() else 0xFFF1F3F5.toInt()
    private val built = if (night) 0xFF1E2838.toInt() else 0xFFEBEDF1.toInt()
    private val green = if (night) 0xFF1B3530.toInt() else 0xFFCBEBCB.toInt()
    private val sand = if (night) 0xFF2B2C2C.toInt() else 0xFFF6EED2.toInt()
    private val care = if (night) 0xFF33262F.toInt() else 0xFFFBE3E3.toInt()
    private val water = if (night) 0xFF10304F.toInt() else 0xFF9BD0F2.toInt()
    private val house = if (night) 0xFF273247.toInt() else 0xFFDFE3E9.toInt()
    private val rail = if (night) 0xFF44506A.toInt() else 0xFFB9BFC9.toInt()
    private val pathway = if (night) 0xFF3F5A55.toInt() else 0xFFA9C7B0.toInt()

    private fun roadColor(rank: Int) = when {
        rank <= 1 -> if (night) 0xFFA8843A.toInt() else 0xFFFFC95C.toInt()
        rank <= 2 -> if (night) 0xFF7D7150.toInt() else 0xFFFFE08F.toInt()
        rank <= 4 -> if (night) 0xFF5D6D89.toInt() else Color.WHITE
        else -> if (night) 0xFF465571.toInt() else Color.WHITE
    }

    private fun edgeColor(rank: Int) = when {
        rank <= 1 -> if (night) 0xFF4A3B1C.toInt() else 0xFFD9952B.toInt()
        rank <= 2 -> if (night) 0xFF353124.toInt() else 0xFFDDB554.toInt()
        else -> if (night) 0xFF10161F.toInt() else 0xFFBFC6D1.toInt()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** The picture of tile [z]/[x]/[y], [size] pixels wide, from [data], the shapes of the tile itself or of the level 14 one around it. */
    fun paint(data: VectorTile, dataZ: Int, z: Int, x: Int, y: Int, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ground)
        val deeper = z - dataZ
        val scale = size.toFloat() * (1 shl deeper) / VectorTile.EXTENT
        val shiftX = (x - ((x shr deeper) shl deeper)) * size.toFloat()
        val shiftY = (y - ((y shr deeper) shl deeper)) * size.toFloat()
        // Pixels of this picture per pixel of an ordinary 256 tile.
        val unit = size / 256f
        val margin = 30 * unit

        fun near(f: MapFeature) = f.right * scale - shiftX > -margin && f.left * scale - shiftX < size + margin &&
            f.bottom * scale - shiftY > -margin && f.top * scale - shiftY < size + margin

        fun trace(f: MapFeature) {
            path.rewind()
            path.fillType = Path.FillType.EVEN_ODD
            for (part in f.starts.indices) {
                var i = f.from(part)
                val end = f.to(part)
                path.moveTo(f.points[i] * scale - shiftX, f.points[i + 1] * scale - shiftY)
                i += 2
                while (i < end) {
                    path.lineTo(f.points[i] * scale - shiftX, f.points[i + 1] * scale - shiftY)
                    i += 2
                }
                if (f.type == MapFeature.AREA) path.close()
            }
        }

        fun area(f: MapFeature, color: Int) {
            if (f.type != MapFeature.AREA || !near(f)) return
            trace(f)
            fill.color = color
            canvas.drawPath(path, fill)
        }

        for (f in data["landuse"]) when (f.tags["class"]) {
            "residential", "commercial", "industrial", "retail", "school", "university" -> area(f, built)
            "hospital" -> area(f, care)
            "cemetery", "pitch", "playground", "stadium" -> area(f, green)
        }
        for (f in data["landcover"]) when (f.tags["class"]) {
            "wood", "grass", "wetland" -> area(f, green)
            "sand" -> area(f, sand)
        }
        for (f in data["park"]) area(f, green)
        for (f in data["water"]) area(f, water)
        line.strokeCap = Paint.Cap.ROUND
        for (f in data["waterway"]) if (f.type == MapFeature.LINE && near(f) && f.tags["brunnel"] != "tunnel") {
            trace(f)
            line.color = water
            line.strokeWidth = (if (f.tags["class"] == "river") 3f else 1.4f) * unit
            canvas.drawPath(path, line)
        }
        if (z >= 15) for (f in data["building"]) area(f, house)
        for (f in data["aeroway"]) if (f.type == MapFeature.LINE && near(f)) {
            trace(f)
            line.color = if (night) 0xFF3A465C.toInt() else 0xFFD3D8E0.toInt()
            line.strokeWidth = (if (f.tags["class"] == "runway") 10f else 4f) * unit * (1 shl (z - 13).coerceIn(0, 4)) / 4f
            canvas.drawPath(path, line)
        }

        val roads = data["transportation"].filter { near(it) }
        for (f in roads) {
            val kind = f.tags["class"]
            if (f.type == MapFeature.AREA && (kind == "path" || kind == "pedestrian")) area(f, if (night) 0xFF2C384D.toInt() else 0xFFF8F8FA.toInt())
        }
        val lines = roads.filter { it.type == MapFeature.LINE }
        for (f in lines) if (f.tags["class"] == "rail" && f.tags["brunnel"] != "tunnel" && z >= 13) {
            trace(f)
            line.color = rail
            line.strokeWidth = 1.6f * unit
            canvas.drawPath(path, line)
        }
        // From the smallest street to the motorway, the bridges last; all edges of a level first, so crossings stay open.
        val drawn = lines.mapNotNull { f ->
            val rank = VectorTile.roadRank(f.tags["class"])
            if (rank == 8 && f.tags["class"] !in WALKS) return@mapNotNull null
            val width = roadWidth(rank, z) * (if (f.tags["ramp"] == "1") .65f else 1f)
            if (width <= 0f) null else Road(f, rank, width * unit)
        }.sortedByDescending { it.rank }
        for (bridges in listOf(false, true)) {
            val level = drawn.filter { (it.shape.tags["brunnel"] == "bridge") == bridges }
            for (road in level) if (road.rank < 7) {
                trace(road.shape)
                line.color = edgeColor(road.rank)
                line.strokeCap = if (bridges) Paint.Cap.BUTT else Paint.Cap.ROUND
                line.alpha = if (road.shape.tags["brunnel"] == "tunnel") 90 else 255
                line.strokeWidth = road.width + 1.8f * unit
                canvas.drawPath(path, line)
            }
            line.strokeCap = Paint.Cap.ROUND
            for (road in level) {
                trace(road.shape)
                line.color = if (road.rank >= 7) pathway else roadColor(road.rank)
                line.alpha = if (road.shape.tags["brunnel"] == "tunnel") 110 else 255
                line.strokeWidth = road.width
                canvas.drawPath(path, line)
            }
            line.alpha = 255
        }
        return bitmap
    }

    private class Road(val shape: MapFeature, val rank: Int, val width: Float)

    /** Names over the map, upright whichever way it is turned; called on the main thread. */
    private val halo = if (night) 0xF0131A25.toInt() else 0xF5FFFFFF.toInt()
    private val ink = if (night) 0xFFEAEFF7.toInt() else 0xFF343B47.toInt()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        strokeJoin = Paint.Join.ROUND
    }
    private val box = RectF()

    private fun sizeOf(label: MapLabel) = density * when (label.kind) {
        MapLabel.PLACE -> if (label.rank <= 1) 17f else if (label.rank == 2) 15f else 13f
        MapLabel.SHIELD -> 11f
        else -> if (label.rank <= 4) 15f else 13.5f
    }

    class Shown(val label: MapLabel, val halfWidth: Float, val halfHeight: Float)

    /**
     * Which names to write: the ones already there first, then the most important, none over another nor over the car,
     * nor under what the card shows on top of the map ([covered]), a street's name only where the street is long enough for it. [at] gives a world position on the screen.
     */
    fun choose(all: Sequence<MapLabel>, before: Set<MapLabel>, zoom: Float, worldSize: Double, turned: Float,
        width: Int, height: Int, carX: Float, carY: Float, covered: List<RectF>, at: (MapLabel) -> Pair<Float, Float>): List<Shown> {
        class Candidate(val shown: Shown, val x: Float, val y: Float, val order: Int)
        val candidates = ArrayList<Candidate>()
        for (label in all) {
            val fits = when (label.kind) {
                MapLabel.PLACE -> if (label.rank <= 2) zoom < 15.5f else label.rank <= 5 && zoom in 13.5f..16.2f
                MapLabel.SHIELD -> true
                else -> label.rank <= 2 || label.rank <= 4 && zoom >= 14.3f || label.rank <= 5 && zoom >= 15.2f || zoom >= 16.6f
            }
            if (!fits) continue
            val (x, y) = at(label)
            if (x < 12 || y < 12 || x > width - 12 || y > height - 12) continue
            text.textSize = sizeOf(label)
            val half = text.measureText(label.text) / 2
            if (label.kind == MapLabel.STREET && label.length * worldSize < half * 1.4f) continue
            // Cut by the card's edge: another place along the street carries it better.
            val angle = Math.toRadians((upright(label, turned)).toDouble())
            val reachX = abs(cos(angle)).toFloat() * half
            val reachY = abs(sin(angle)).toFloat() * half
            if (x - reachX < 2 || x + reachX > width - 2 || y - reachY < 2 || y + reachY > height - 2) continue
            val order = (if (label in before) 0 else 100) + label.rank * 10 + (if (label.kind == MapLabel.PLACE) 0 else 5)
            candidates += Candidate(Shown(label, half, text.textSize * .6f), x, y, order)
        }
        candidates.sortBy { it.order }
        val kept = ArrayList<Candidate>()
        // Each name as a row of small discs: closer to a slanted name than one large upright box.
        val taken = ArrayList<FloatArray>()
        taken += floatArrayOf(carX, carY, 24 * density)
        for (c in candidates) {
            if (kept.size >= MOST) break
            val label = c.shown.label
            val apart = (if (label.kind == MapLabel.SHIELD) 190 else 170) * density
            if (kept.any { it.shown.label.text == label.text && hypot(it.x - c.x, it.y - c.y) < apart }) continue
            val angle = Math.toRadians(upright(label, turned).toDouble())
            val radius = c.shown.halfHeight + 2 * density
            val steps = (c.shown.halfWidth / radius).toInt()
            val discs = (-steps..steps).map { i ->
                floatArrayOf(c.x + (cos(angle) * i * radius).toFloat(), c.y + (sin(angle) * i * radius).toFloat(), radius)
            }
            if (discs.any { d -> covered.any { d[0] > it.left - radius && d[0] < it.right + radius && d[1] > it.top - radius && d[1] < it.bottom + radius } }) continue
            if (discs.any { d -> taken.any { hypot(it[0] - d[0], it[1] - d[1]) < it[2] + d[2] } }) continue
            taken += discs
            kept += c
        }
        return kept.map { it.shown }
    }

    /** The label's slant on the screen, between −90° and 90° so that it always reads left to right. */
    private fun upright(label: MapLabel, turned: Float): Float {
        if (label.kind != MapLabel.STREET) return 0f
        var angle = (label.angle - turned) % 360f
        if (angle > 180f) angle -= 360f
        if (angle < -180f) angle += 360f
        return if (angle > 90f) angle - 180f else if (angle < -90f) angle + 180f else angle
    }

    fun write(canvas: Canvas, shown: Shown, turned: Float, x: Float, y: Float) {
        val label = shown.label
        text.textSize = sizeOf(label)
        val base = y - (text.ascent() + text.descent()) / 2
        if (label.kind == MapLabel.SHIELD) {
            box.set(x - shown.halfWidth - 4 * density, y - 8 * density, x + shown.halfWidth + 4 * density, y + 8 * density)
            text.style = Paint.Style.FILL
            text.color = Color.WHITE
            canvas.drawRoundRect(box, 4 * density, 4 * density, text)
            box.inset(1.2f * density, 1.2f * density)
            // French and Moroccan road signs: motorways in blue, national roads in red, the others in amber.
            text.color = when {
                label.rank == 0 || label.text.startsWith("A") -> 0xFF1F5FBF.toInt()
                label.text.startsWith("N") || label.text.startsWith("RN") -> 0xFFC62F2F.toInt()
                else -> 0xFFB77A08.toInt()
            }
            canvas.drawRoundRect(box, 3 * density, 3 * density, text)
            text.color = Color.WHITE
            canvas.drawText(label.text, x, base, text)
            return
        }
        canvas.save()
        canvas.rotate(upright(label, turned), x, y)
        text.style = Paint.Style.STROKE
        text.strokeWidth = 4 * density
        text.color = halo
        canvas.drawText(label.text, x, base, text)
        text.style = Paint.Style.FILL
        text.color = ink
        canvas.drawText(label.text, x, base, text)
        canvas.restore()
    }

    companion object {
        /** More names than this is a wall of text at the wheel. */
        private const val MOST = 14
        private val WALKS = setOf("path", "pedestrian")

        /** Width of a road, in pixels of a 256 tile, by level 12 to 18; 0 = not drawn. */
        private val WIDTHS = arrayOf(
            floatArrayOf(3f, 4f, 5.5f, 8f, 12f, 18f, 28f),
            floatArrayOf(2.8f, 3.6f, 5f, 7.5f, 11.5f, 17f, 27f),
            floatArrayOf(2.2f, 3f, 4.5f, 7f, 11f, 16f, 25f),
            floatArrayOf(1.8f, 2.4f, 3.8f, 6f, 9.5f, 14.5f, 23f),
            floatArrayOf(1.2f, 1.8f, 3f, 5f, 8f, 12.5f, 20f),
            floatArrayOf(.6f, 1f, 1.9f, 3.8f, 6.8f, 11f, 18f),
            floatArrayOf(0f, 0f, .8f, 1.6f, 3.4f, 6f, 10f),
            floatArrayOf(0f, 0f, .6f, .8f, 1.2f, 1.8f, 2.6f),
            floatArrayOf(0f, 0f, 0f, .7f, 1f, 1.6f, 2.4f),
        )

        fun roadWidth(rank: Int, z: Int) = WIDTHS[rank.coerceIn(0, 8)][(z - 12).coerceIn(0, 6)]
    }
}
