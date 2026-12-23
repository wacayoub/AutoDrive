package com.incardrive.home

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.graphics.ColorUtils
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the speed card needs from its dial, whichever style the driver picked. */
internal interface SpeedDial {
    var limit: Int?
    fun setSpeed(value: Int?)
}

/**
 * The « Route » speed style: the speed in large figures over the road seen from behind the car, three lanes running
 * to the horizon, in the spirit of the lane view of a recent Toyota's digital dashboard (no brand mark). The lane
 * marks scroll at the car's pace and stand still when it stops; the road's edges are ice blue, red above the limit,
 * like the number.
 */
internal class RoadGauge(context: Context, private val accent: Int, private val textColor: Int,
    private val mutedColor: Int, private val badge: android.graphics.Bitmap? = null,
    private val bodyColor: Int = 0xFFF2F5F9.toInt(), private val night: Boolean = true) : View(context), SpeedDial {
    private val guideColor = 0xFF3B8CFF.toInt()
    // Road markings are white on the asphalt in both themes.
    private val laneColor = Color.WHITE
    private val arriveColor = 0xFF1D9E75.toInt()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // What the navigation app asks next, drawn on the road; null when it is not guiding.
    private var maneuver: Maneuver? = null
    private var turnIcon: android.graphics.drawable.Drawable? = null
    private var stepText: String? = null
    // The speed camera ahead: its distance in metres and its limit.
    private var cameraMeters: Int? = null
    private var cameraLimit: Int? = null
    private var skyTop = 0xFF0A1020.toInt()
    private var skyBottom = 0xFF1B2C4A.toInt()

    /** The next instruction of Google Maps or Waze, or null when guidance stops. */
    fun guide(nav: NavInfo?) {
        maneuver = nav?.let {
            val read = Maneuver.of(it.instruction, it.step ?: it.instruction)
            // No direction in the words (often there are none): the arrow's own shape says it.
            when {
                read.turn == Turn.STRAIGHT && it.turn != null -> read.copy(turn = it.turn, slight = it.slight)
                // The words say « à droite », the arrow leans off to that side: a slip road or a fork, not a square turn.
                read.turn == it.turn && it.slight -> read.copy(slight = true)
                else -> read
            }
        }
        turnIcon = nav?.arrow
        // The whole route, from where the guidance started (A) to the destination (B): the longest distance left
        // seen is the route's length, and the bar under the road fills as that distance shrinks.
        val left = Maneuver.meters(nav?.distance)
        if (nav == null) {
            // The guidance this view was showing has ended (a view just built starts with nothing to end).
            if (routeLeft != null) TripRoute.end(context)
            routeLeft = null
        } else if (left != null) {
            routeLeft = left
            TripRoute.seen(context, left, nav.flow)
        }
        val text = nav?.let { it.step ?: it.remaining }
        // A new value from the navigation app sets the distance again; the same text repeated lets the countdown
        // that runs between its updates carry on.
        if (text != stepText || nav == null) {
            baseMeters = Maneuver.meters(nav?.step)
            travelled = 0f
        }
        stepText = text
        invalidate()
    }

    /** The traffic the car is in, which colours the road green, orange or red; null leaves it ice blue. */
    var flow: Flow? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    /**
     * The traffic along the road ahead, stretch by stretch (metres from the car), nearest first: Google's along the
     * whole trip, or TomTom's over the next kilometres. Drawn on the road's edges like the coloured route line of a
     * navigation app, and on the A to B bar at its place on the trip.
     */
    var aheadFlow: List<FlowStretch> = emptyList()
        set(value) { if (field != value) { field = value; invalidate() } }

    /** TomTom's traffic ahead in words (« Bouchon à 500 m · 18 km/h »), or null while the road is free. */
    var traffic: String? = null
        set(value) { if (field != value) { field = value; invalidate() } }

    // The foot of the card, kept for the navigation's destinations and instruction: the car stops above it.
    private var footer = 0f
    private var footerColor = 0

    fun footer(height: Float, color: Int) {
        footer = height
        footerColor = color
        invalidate()
    }

    /** The speed camera ahead on this road, or null. */
    fun camera(meters: Int?, limit: Int?) {
        cameraMeters = meters
        cameraLimit = limit
        invalidate()
    }

    /** The sky of the moment, behind the horizon. */
    fun sky(top: Int, bottom: Int) {
        if (top == skyTop && bottom == skyBottom) return
        skyTop = top
        skyBottom = bottom
        invalidate()
    }

    // The sky outside: its colours for this hour and weather, where the sun stands, and what falls from it.
    private var outside: Sky? = null
    private var elevation = 45f
    private var weather: com.autodrive.radiomaroc.WeatherCondition? = null
    // Dark outside (the sun well below the horizon): night road, headlights and light figures, whatever the theme.
    private var dark = night

    /**
     * The « Studio » look: no sky, the road drawn lightly on the card itself, light or dark with the theme and not
     * with the hour outside.
     */
    var flat = false
        set(value) { field = value; if (value) dark = night; invalidate() }

    /**
     * The « Cabine » look, on top of [flat]: a vehicle card. The car seen from above, large in the middle on a soft
     * wash, the speed small in the upper left, the traffic as a glow under the car instead of a route line.
     */
    var vehicle = false
        set(value) { field = value; invalidate() }

    // Cabine: how the road bends under the car, from how fast the GPS heading turns (-1 left to 1 right), and how far
    // the car has rolled, for the lane marks.
    private var lastBearing: Int? = null
    private var bearingAt = 0L
    private var steerTarget = 0f
    private var steer = 0f
    private var rolled = 0f

    // When the car stopped (0 while it moves): after a few seconds the road fades and « À l'arrêt » shows.
    private var stoppedSince = 0L
    // Where the car is drawn across the card this frame.
    private var carX = 0f

    /** The head unit's own turning, in degrees a second clockwise seen from above, from its gyroscope: the road
     * bends as the car turns, without waiting for the next GPS heading. */
    fun turnRate(degreesPerSecond: Float) {
        steerTarget = (degreesPerSecond / 15f).coerceIn(-1f, 1f)
        bearingAt = android.os.SystemClock.elapsedRealtime()
    }

    /** Each GPS heading while moving (null when stopped or unsure): the road under the car bends as the car turns. */
    fun heading(bearing: Int?) {
        val now = android.os.SystemClock.elapsedRealtime()
        val before = lastBearing
        if (bearing == null) { lastBearing = null; steerTarget = 0f; return }
        if (before != null && now > bearingAt) {
            val delta = ((bearing - before + 540) % 360) - 180
            val rate = delta * 1000f / (now - bearingAt)
            // About 15 degrees a second, a town corner, is a full bend.
            steerTarget = (rate / 15f).coerceIn(-1f, 1f)
        }
        lastBearing = bearing
        bearingAt = now
        invalidate()
    }

    /** The sky of this hour and this weather: [elevation] is the sun's height in degrees, negative below the horizon. */
    fun outside(sky: Sky, elevation: Float, weather: com.autodrive.radiomaroc.WeatherCondition?) {
        if (sky == outside && weather == this.weather && kotlin.math.abs(elevation - this.elevation) < .3f) return
        outside = sky
        this.elevation = elevation
        this.weather = weather
        dark = if (flat) night else elevation < -4f
        invalidate()
    }

    private val ink get() = if (dark) Color.WHITE else 0xFF10161F.toInt()

    // The same scattered stars and clouds every time.
    private val starSeeds = FloatArray(90) {
        // Well mixed, so stars and drops never line up.
        val value = kotlin.math.sin(it * 12.9898 + 78.233) * 43758.5453
        (value - kotlin.math.floor(value)).toFloat()
    }
    private var drift = 0f

    /** The sky above the horizon, and by day the ground on both sides of the road. */
    private fun drawOutside(canvas: Canvas, sky: Sky, w: Float, h: Float, horizon: Float) {
        val cloudy = when (weather) {
            com.autodrive.radiomaroc.WeatherCondition.PARTLY_CLOUDY -> .45f
            com.autodrive.radiomaroc.WeatherCondition.CLOUDY, com.autodrive.radiomaroc.WeatherCondition.FOG -> 1f
            com.autodrive.radiomaroc.WeatherCondition.DRIZZLE, com.autodrive.radiomaroc.WeatherCondition.SHOWERS -> .8f
            com.autodrive.radiomaroc.WeatherCondition.RAIN, com.autodrive.radiomaroc.WeatherCondition.STORM,
            com.autodrive.radiomaroc.WeatherCondition.SNOW -> 1f
            else -> 0f
        }
        // The palette's colours are pastel, made for the home screen behind the cards: here a clear day gets a
        // fuller blue, less so as clouds cover it or as the low sun colours it.
        val blue = if (dark) 0f else (.55f * (1f - cloudy * .8f) * (elevation / 22f).coerceIn(0f, 1f))
        val top = ColorUtils.blendARGB(sky.top, 0xFF3A86E2.toInt(), blue)
        val mid = ColorUtils.blendARGB(sky.mid, 0xFFCFE6FF.toInt(), blue * .7f)
        roadPaint.shader = linear(0f, 0f, 0f, horizon, top, if (dark) sky.bottom else mid)
        canvas.drawRect(0f, 0f, w, horizon, roadPaint)
        if (dark) {
            // Stars, fewer and fainter under clouds.
            val shine = (sky.stars.coerceAtLeast(if (cloudy < .5f) .5f else 0f) * (1f - cloudy)).coerceIn(0f, 1f)
            if (shine > 0f) {
                arrowPaint.shader = null
                for (i in 0 until starSeeds.size / 3) {
                    val x = starSeeds[i * 3] * w
                    val y = starSeeds[i * 3 + 1] * horizon * .92f
                    val twinkle = .55f + .45f * kotlin.math.sin(drift * 6f + i * 1.7f)
                    arrowPaint.color = ColorUtils.setAlphaComponent(Color.WHITE,
                        (220 * shine * twinkle * (1f - y / horizon * .6f)).toInt().coerceIn(0, 255))
                    canvas.drawCircle(x, y, (0.6f + starSeeds[i * 3 + 2]) * density * .8f, arrowPaint)
                }
            }
        } else {
            // The sun, where it stands now: east on the left, west on the right, low near the horizon.
            if (elevation > -2f && cloudy < 1f) {
                val x = w * sky.sunX.coerceIn(.06f, .94f)
                val y = horizon * (1f - (elevation / 70f).coerceIn(0f, 1f) * .82f)
                val low = (1f - elevation / 18f).coerceIn(0f, 1f)
                val warm = ColorUtils.blendARGB(0xFFFFF6D8.toInt(), 0xFFFF9A45.toInt(), low)
                val strength = (1f - cloudy * .75f)
                glowPaint.shader = radial(x, y, w * (.3f + .2f * low), ColorUtils.setAlphaComponent(warm, (150 * strength).toInt()),
                    ColorUtils.setAlphaComponent(warm, 0))
                canvas.save()
                canvas.clipRect(0f, 0f, w, horizon)
                canvas.drawRect(0f, 0f, w, horizon, glowPaint)
                arrowPaint.shader = null
                arrowPaint.color = ColorUtils.setAlphaComponent(warm, (255 * strength).toInt())
                canvas.drawCircle(x, y, 7 * density, arrowPaint)
                canvas.restore()
            }
            // Ground beside the road: lit by the sky's own colour at the horizon.
            roadPaint.shader = linear(0f, horizon, 0f, h, ColorUtils.blendARGB(sky.bottom, 0xFFDFE9F1.toInt(), .55f),
                ColorUtils.blendARGB(sky.bottom, 0xFFA9BCCD.toInt(), .7f))
            canvas.drawRect(0f, horizon, w, h, roadPaint)
        }
        // Clouds drifting across, more of them as the sky covers.
        if (cloudy > 0f) {
            arrowPaint.shader = null
            val count = (2 + cloudy * 4).toInt()
            for (i in 0 until count) {
                val seed = starSeeds[i * 5 + 2]
                val x = ((seed + drift * (.012f + .01f * starSeeds[i + 40])) % 1.3f - .15f) * w
                val y = horizon * (.12f + .55f * starSeeds[i * 2 + 7])
                val size = w * (.14f + .1f * starSeeds[i + 20])
                arrowPaint.color = if (dark) ColorUtils.setAlphaComponent(0xFF8A94A6.toInt(), (60 + 60 * cloudy).toInt())
                    else ColorUtils.setAlphaComponent(Color.WHITE, (150 + 80 * cloudy).toInt())
                rect.set(x - size, y - size * .26f, x + size, y + size * .26f)
                canvas.drawRoundRect(rect, size * .26f, size * .26f, arrowPaint)
                canvas.drawCircle(x - size * .3f, y - size * .2f, size * .3f, arrowPaint)
                canvas.drawCircle(x + size * .2f, y - size * .28f, size * .38f, arrowPaint)
            }
        }
        // Rain or snow falling over the whole view.
        val falling = when (weather) {
            com.autodrive.radiomaroc.WeatherCondition.DRIZZLE -> 14
            com.autodrive.radiomaroc.WeatherCondition.SHOWERS, com.autodrive.radiomaroc.WeatherCondition.RAIN -> 26
            com.autodrive.radiomaroc.WeatherCondition.STORM -> 36
            com.autodrive.radiomaroc.WeatherCondition.SNOW -> 22
            else -> 0
        }
        if (falling > 0) {
            val snow = weather == com.autodrive.radiomaroc.WeatherCondition.SNOW
            // Pale drops against the night, slate ones against the day's light sky; snow stays white.
            linePaint.color = ColorUtils.setAlphaComponent(if (dark || snow) 0xFFD6E4F7.toInt() else 0xFF5B7896.toInt(),
                if (snow) 230 else 150)
            linePaint.strokeWidth = (if (snow) 2.2f else 1.1f) * density
            for (i in 0 until falling) {
                val x = starSeeds[i] * w
                val speed = if (snow) .25f else 1.6f
                val y = ((starSeeds[i + 30] + drift * speed * (.7f + starSeeds[i + 50] * .6f)) % 1f) * h
                if (snow) canvas.drawPoint(x + kotlin.math.sin(drift * 2f + i) * 4 * density, y, linePaint)
                else canvas.drawLine(x, y, x - 3 * density, y + 9 * density, linePaint)
            }
        }
    }

    /** What is drawn on the road: a bend or a roundabout when close, else the straight road with what lies on it. */
    private data class Scene(val shape: Turn?, val onRoad: Turn?, val exit: Int?, val street: String?, val ahead: Boolean,
                             val slight: Boolean = false)

    private var shownScene: Scene? = null
    private var previousScene: Scene? = null
    private var enter = 1f
    private var enterStart = 0L
    private var flowPhase = 0f
    // The time between two frames, smoothed: how well this head unit keeps up with the animation.
    private var frameMs = 16f

    // Where the car is drawn, worked out each frame: the Studio route line starts just above it.
    private var carWidth = 0f
    private var carBottom = 0f

    private fun drawScene(canvas: Canvas, scene: Scene, w: Float, h: Float, horizon: Float, road: Float, tone: Int) {
        val cx = w / 2f
        if (flat) {
            val bend = when (scene.shape) {
                Turn.LEFT -> if (scene.slight) -.5f else -1f
                Turn.RIGHT -> if (scene.slight) .5f else 1f
                else -> 0f
            }
            if (vehicle) drawAssist(canvas, w, h, bend) else drawRibbon(canvas, w, horizon, tone, bend)
            return
        }
        when (scene.shape) {
            Turn.LEFT, Turn.RIGHT -> if (scene.slight) drawFork(canvas, w, horizon, road, tone, left = scene.shape == Turn.LEFT)
                else drawBend(canvas, w, horizon, road, tone, left = scene.shape == Turn.LEFT)
            Turn.ROUNDABOUT -> drawRoundabout(canvas, w, horizon, road, tone, scene.exit)
            else -> {
                drawStraight(canvas, w, h, horizon, tone)
                when (scene.onRoad) {
                    Turn.UTURN -> drawUTurn(canvas, cx, horizon, road, w)
                    Turn.ARRIVE -> drawFlag(canvas, cx, horizon, road)
                    null -> Unit
                    else -> if (scene.ahead) drawAhead(canvas, cx, horizon, road, w)
                }
            }
        }
        // The street to take, on a road sign over the far end of the turn.
        if (scene.street != null) drawStreetSign(canvas, w, horizon, road, scene.street, left = scene.shape == Turn.LEFT)
    }

    /**
     * Studio: the route ahead as one line from the car to the horizon, thick near the car and fine far away, bending
     * towards a close turn ([bend] -1 left to 1 right), in the traffic colour, each known stretch in its own colour.
     */
    private fun drawRibbon(canvas: Canvas, w: Float, horizon: Float, tone: Int, bend: Float) {
        val x0 = w / 2f
        val y0 = carBottom - carWidth * 2.05f - 5 * density
        if (y0 <= horizon) return
        val x3 = x0 + bend * w * .34f
        val y1 = y0 - (y0 - horizon) * .5f
        val x2 = x0 + bend * w * .05f
        val y2 = horizon + (y0 - horizon) * .25f
        fun at(t: Float, a: Float, b: Float, c: Float, d: Float): Float {
            val u = 1 - t
            return u * u * u * a + 3 * u * u * t * b + 3 * u * t * t * c + t * t * t * d
        }
        fun band(from: Float, to: Float, color: Int, extra: Float) {
            if (to <= from) return
            val steps = 20
            val xs = FloatArray(steps + 1)
            val ys = FloatArray(steps + 1)
            for (i in 0..steps) {
                val t = from + (to - from) * i / steps
                xs[i] = at(t, x0, x0, x2, x3)
                ys[i] = at(t, y0, y1, y2, horizon)
            }
            path.reset()
            val left = FloatArray((steps + 1) * 2)
            val right = FloatArray((steps + 1) * 2)
            for (i in 0..steps) {
                val t = from + (to - from) * i / steps
                val a = maxOf(i - 1, 0)
                val b = minOf(i + 1, steps)
                var dx = xs[b] - xs[a]
                var dy = ys[b] - ys[a]
                val length = kotlin.math.hypot(dx, dy).coerceAtLeast(.001f)
                dx /= length; dy /= length
                val half = (3.2f * (1 - t) + .9f * t) * density + extra
                left[i * 2] = xs[i] + dy * half; left[i * 2 + 1] = ys[i] - dx * half
                right[i * 2] = xs[i] - dy * half; right[i * 2 + 1] = ys[i] + dx * half
            }
            path.moveTo(left[0], left[1])
            for (i in 1..steps) path.lineTo(left[i * 2], left[i * 2 + 1])
            for (i in steps downTo 0) path.lineTo(right[i * 2], right[i * 2 + 1])
            path.close()
            roadPaint.shader = null
            roadPaint.color = color
            canvas.drawPath(path, roadPaint)
        }
        val base = flow?.color ?: tone
        band(0f, 1f, ColorUtils.setAlphaComponent(base, 0x26), 3 * density)
        roadPaint.shader = null
        band(0f, 1f, base, 0f)
        for ((start, end, stretchFlow) in aheadFlow) {
            val a = sqrt(start / TrafficAhead.FAR_METERS.toFloat()).coerceIn(0f, 1f)
            val b = sqrt(end / TrafficAhead.FAR_METERS.toFloat()).coerceIn(0f, 1f)
            band(a, b, stretchFlow.color, 0f)
        }
    }

    /** An arrow filled with light: a soft halo, a body that brightens towards its head, a thin bright rim. */
    private fun drawLitArrow(canvas: Canvas, arrow: Path, top: Float, bottom: Float) {
        linePaint.color = ColorUtils.setAlphaComponent(guideColor, 0x38)
        linePaint.strokeWidth = 7 * density
        canvas.drawPath(arrow, linePaint)
        arrowPaint.shader = linear(0f, top, 0f, bottom, 0xFF7CC0FF.toInt(), 0xFF2468E0.toInt())
        canvas.drawPath(arrow, arrowPaint)
        arrowPaint.shader = null
        linePaint.color = 0x73FFFFFF
        linePaint.strokeWidth = 1.1f * density
        canvas.drawPath(arrow, linePaint)
    }

    /** The turn is drawn on the road only once it is close; before that the road stays straight. */
    // Where along the route (0 at A, 1 at B) each traffic colour of Google Maps began; null = no colour given.
    private val stretches get() = TripRoute.stretches
    private val routeMeters get() = TripRoute.meters
    private var routeLeft: Int? = null
    private val close get() = (liveMeters ?: 0) <= NEAR_M
    private val cameraFirst get() = cameraMeters != null && (maneuver == null || cameraMeters!! < (liveMeters ?: Int.MAX_VALUE))

    // The navigation app updates its distance in steps and a little late. Between two of its values the distance is
    // counted down here from the car's own speed, frame by frame, and set again at each new value.
    private var baseMeters: Int? = null
    private var travelled = 0f
    private val liveMeters: Int? get() = baseMeters?.let { (it - travelled).toInt().coerceAtLeast(0) }

    /** The distance to the next turn as counted down now, written like the navigation app does; null when unknown. */
    fun liveStep(): String? {
        val metres = liveMeters ?: return null
        return when {
            metres >= 1000 -> String.format(java.util.Locale.FRENCH, "%.1f km", metres / 1000f)
            metres >= 100 -> "${metres / 10 * 10} m"
            metres >= 15 -> "${metres / 5 * 5} m"
            else -> "maintenant"
        }
    }

    private val density = resources.displayMetrics.density
    private val alert = 0xFFFF4D4F.toInt()
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.get(700)
        textAlign = Paint.Align.CENTER
    }
    // A soft dark (or light) edge under the speed, so it stays readable over bright clouds or a dark night sky.
    private val valueEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Fonts.get(700)
        textAlign = Paint.Align.CENTER
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = mutedColor
        letterSpacing = .12f
    }
    private val roadPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val carPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // The logo in dark chrome on the light body, whatever its own colours.
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = android.graphics.PorterDuffColorFilter(0xFF39414E.toInt(), android.graphics.PorterDuff.Mode.SRC_IN)
    }
    // Gradients are built once and kept: making them again at every frame was most of the drawing time.
    private val shaders = HashMap<Long, Shader>()

    private fun key(a: Float, b: Float, c: Float, d: Float, e: Int, f: Int, kind: Int): Long {
        var hash = kind.toLong()
        for (bits in intArrayOf(a.toBits(), b.toBits(), c.toBits(), d.toBits(), e, f)) hash = hash * 1_000_003L + bits
        return hash
    }

    private fun linear(x0: Float, y0: Float, x1: Float, y1: Float, from: Int, to: Int): Shader {
        if (shaders.size > 160) shaders.clear()
        return shaders.getOrPut(key(x0, y0, x1, y1, from, to, 1)) { LinearGradient(x0, y0, x1, y1, from, to, Shader.TileMode.CLAMP) }
    }

    private fun radial(x: Float, y: Float, radius: Float, from: Int, to: Int): Shader {
        if (shaders.size > 160) shaders.clear()
        return shaders.getOrPut(key(x, y, radius, 0f, from, to, 2)) { RadialGradient(x, y, radius, from, to, Shader.TileMode.CLAMP) }
    }

    private val path = Path()
    private val part = Path()
    private val rect = RectF()

    override var limit: Int? = null
        set(value) { field = value; invalidate() }
    private val over get() = limit?.let { (speed ?: 0) > it } == true
    private var speed: Int? = null
    private var shown = 0f
    private var easing: ValueAnimator? = null
    // How far the lane marks have travelled, in road units, and when they were last drawn.
    private var travel = 0f
    private var lastFrame = 0L

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    // Brake lights on while the speed drops quickly.
    private var braking = false

    override fun setSpeed(value: Int?) {
        braking = value != null && speed != null && value <= speed!! - 3
        // Stopped: counted from the speed itself, since no frame is drawn while the car stands still.
        if ((value ?: 0) < 1) { if (stoppedSince == 0L) stoppedSince = android.os.SystemClock.elapsedRealtime() } else stoppedSince = 0L
        speed = value
        easing?.cancel()
        easing = ValueAnimator.ofFloat(shown, (value ?: 0).toFloat()).apply {
            duration = 600
            interpolator = DecelerateInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidate() }
            start()
        }
        contentDescription = value?.let { "$it km/h" } ?: "Vitesse inconnue"
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        // Everything is drawn above the card's foot, which is filled plainly for the navigation.
        val h = height.toFloat() - footer
        if (w < 40 * density || h < 40 * density) return
        if (footer > 0f) {
            roadPaint.shader = null
            roadPaint.color = footerColor
            canvas.drawRect(0f, h, w, height.toFloat(), roadPaint)
            canvas.save()
            canvas.clipRect(0f, 0f, w, h)
        }
        val turn = maneuver
        val guiding = turn != null || cameraMeters != null
        val arriving = turn?.turn == Turn.ARRIVE
        val tone = if (over) alert else flow?.color ?: accent
        val cx = w / 2f
        // The figure on top, then the horizon just under it; while guiding the figure is smaller and to the right,
        // leaving the left for the instruction and more of the card for the road.
        val size = when {
            // Studio: a modest figure at the top, the card left open for the route line and the car.
            flat && vehicle -> h * .03f
            flat -> min(h * .1f, w * .13f)
            guiding -> min(h * .2f, w * .22f)
            else -> min(h * .27f, w * .3f)
        }
        val baseline = when {
            flat -> size + 18 * density
            guiding -> size + 8 * density
            else -> maxOf(size * .95f + 6 * density, h * .35f)
        }
        val horizon = when {
            flat -> maxOf(h * .3f, baseline + 22 * density)
            guiding -> maxOf(h * .36f, baseline + 16 * density)
            else -> baseline + 20 * density
        }
        carWidth = if (flat && vehicle) minOf(w * .34f, 88 * density) else if (flat) minOf(w * .2f, h * .14f, 52 * density) else min(w * .26f, 76 * density)
        carBottom = if (flat && vehicle) h - 14 * density else if (flat) h - 22 * density else h - 12 * density + 3 * density
        val road = h - horizon
        // The sky outside above the horizon (this hour's sun, today's weather), then a soft glow where the road
        // meets it. Until the first sky is known: the theme's own.
        val real = outside
        if (flat) { if (vehicle) drawVehicleWash(canvas, w, h) }
        else if (real != null) drawOutside(canvas, real, w, h, horizon)
        else if (night) {
            roadPaint.shader = linear(0f, 0f, 0f, horizon, ColorUtils.setAlphaComponent(skyTop, 0xB0),
                ColorUtils.setAlphaComponent(skyBottom, 0xB0))
            canvas.drawRect(0f, 0f, w, horizon, roadPaint)
        } else {
            roadPaint.shader = linear(0f, 0f, 0f, horizon, ColorUtils.blendARGB(skyTop, 0xFF3F8BE6.toInt(), .6f),
                ColorUtils.blendARGB(skyBottom, 0xFFD6EAFF.toInt(), .6f))
            canvas.drawRect(0f, 0f, w, horizon, roadPaint)
            roadPaint.shader = linear(0f, horizon, 0f, h, 0xFFDFE9F1.toInt(), 0xFFB4C6D6.toInt())
            canvas.drawRect(0f, horizon, w, h, roadPaint)
        }
        if (!flat) {
            glowPaint.shader = radial(cx, horizon, w * .55f, ColorUtils.setAlphaComponent(tone, 0x26),
                ColorUtils.setAlphaComponent(tone, 0))
            canvas.drawRect(0f, 0f, w, h, glowPaint)
        }

        val now = System.nanoTime()
        if (lastFrame != 0L) {
            val seconds = (now - lastFrame) / 1e9f
            if (seconds < .5f) frameMs += (seconds * 1000f - frameMs) * .08f
            travel = (travel + shown * seconds * .05f) % 2f
            if (seconds < 1.5f) drift += seconds
            // The light running along the arrows: slow when stopped, quicker with the car.
            if (seconds < 1.5f) flowPhase = (flowPhase + seconds * (.55f + shown / 110f)) % 1f
            // Only over short gaps: after a pause in drawing (another app in front) the app's own value is kept.
            if (seconds < 1.5f) travelled += shown / 3.6f * seconds
            if (seconds < 1.5f) {
                rolled = (rolled + shown / 3.6f * seconds) % 1000f
                // A heading not renewed for three seconds: the road straightens again.
                val target = if (android.os.SystemClock.elapsedRealtime() - bearingAt > 3000) 0f else steerTarget
                steer += (target - steer) * min(1f, seconds * 1.6f)
            }
        }
        lastFrame = now
        val bend = turn != null && close && (turn.turn == Turn.LEFT || turn.turn == Turn.RIGHT)
        val circle = turn != null && close && turn.turn == Turn.ROUNDABOUT
        val scene = Scene(when { bend -> turn!!.turn; circle -> Turn.ROUNDABOUT; else -> null },
            turn?.turn.takeIf { !bend && !circle }, turn?.exit.takeIf { circle }, turn?.street.takeIf { bend || circle },
            ahead = !cameraFirst, slight = bend && turn!!.slight)
        // A new scene fades in over the one before it instead of replacing it at once.
        if (scene != shownScene) {
            if (shownScene != null && isLaidOut) {
                previousScene = shownScene
                enter = 0f
                enterStart = now
            }
            shownScene = scene
        }
        if (previousScene != null) {
            enter = ((now - enterStart) / 1e9f / FADE_S).coerceIn(0f, 1f)
            if (enter >= 1f) previousScene = null
        }
        val before = previousScene
        if (before != null) {
            val eased = enter * enter * (3f - 2f * enter)
            canvas.saveLayerAlpha(0f, horizon - 30 * density, w, h, ((1f - eased) * 255).toInt())
            drawScene(canvas, before, w, h, horizon, road, tone)
            canvas.restore()
            canvas.saveLayerAlpha(0f, horizon - 30 * density, w, h, (eased * 255).toInt())
            drawScene(canvas, scene, w, h, horizon, road, tone)
            canvas.restore()
        } else drawScene(canvas, scene, w, h, horizon, road, tone)
        if (cameraMeters != null && !bend && !circle) drawCamera(canvas, cx, w, h, horizon)

        // A dark band at the bottom keeps the trip line readable over the road.
        // A short shade at the road's foot, under the car.
        val band = 12 * density
        if (!flat) {
            roadPaint.shader = linear(0f, h - band, 0f, h, 0x000B1018, 0xD90B1018.toInt())
            canvas.drawRect(0f, h - band, w, h, roadPaint)
        }
        // The line where the road meets the card's foot. Idle: plain, in the road's colour. While guiding: the route
        // from A (where the guidance started) to B (the destination), filled as far as the car has come, its colour
        // running from A's blue to B's green, with a dot at each end and one for the car.
        run {
            val thick = 4 * density
            val y = h - thick - 1.5f * density
            val middle = y + thick / 2
            arrowPaint.shader = null
            val leftMetres = routeLeft
            if (turn != null && leftMetres != null && routeMeters > 0) {
                val dot = 4.5f * density
                val from = 10 * density + dot
                val to = w - 10 * density - dot
                val fraction = (1f - leftMetres / routeMeters.toFloat()).coerceIn(0f, 1f)
                val head = from + (to - from) * fraction
                // Ahead: the colour Maps gives the rest of the trip now, faint; plain when it gives none.
                arrowPaint.color = flow?.let { ColorUtils.setAlphaComponent(it.color, 0x66) } ?: ColorUtils.setAlphaComponent(ink, 0x33)
                rect.set(from, y, to, y + thick)
                canvas.drawRoundRect(rect, thick / 2, thick / 2, arrowPaint)
                // The traffic ahead as measured, stretch by stretch, at its place on the trip.
                for ((start, end, stretchFlow) in aheadFlow) {
                    val a = (fraction + start / routeMeters.toFloat()).coerceIn(fraction, 1f)
                    val b = (fraction + end / routeMeters.toFloat()).coerceIn(a, 1f)
                    if (b <= a) continue
                    arrowPaint.color = stretchFlow.color
                    rect.set(from + (to - from) * a, y, from + (to - from) * b, y + thick)
                    canvas.drawRect(rect, arrowPaint)
                }
                // Behind: each stretch in the colour Maps gave while the car drove it (blue where it gave none).
                for (index in stretches.indices) {
                    val start = stretches[index].first.coerceIn(0f, fraction)
                    val end = (stretches.getOrNull(index + 1)?.first ?: fraction).coerceIn(start, fraction)
                    if (end <= start) continue
                    arrowPaint.color = stretches[index].second?.color ?: guideColor
                    rect.set(from + (to - from) * start, y, from + (to - from) * end, y + thick)
                    canvas.drawRect(rect, arrowPaint)
                }
                // A: a blue dot. B: a green one, hollow until the car is there.
                arrowPaint.color = guideColor
                canvas.drawCircle(from, middle, dot, arrowPaint)
                arrowPaint.color = arriveColor
                canvas.drawCircle(to, middle, dot, arrowPaint)
                if (fraction < .97f) {
                    arrowPaint.color = footerColor.takeIf { footer > 0f } ?: 0xFF0B1018.toInt()
                    canvas.drawCircle(to, middle, dot * .5f, arrowPaint)
                }
                // The car on the route.
                arrowPaint.color = Color.WHITE
                canvas.drawCircle(head, middle, dot * .95f, arrowPaint)
                arrowPaint.color = flow?.color ?: guideColor
                canvas.drawCircle(head, middle, dot * .5f, arrowPaint)
            } else if (!flat) {
                val left = 10 * density
                rect.set(left, y, w - left, y + thick)
                arrowPaint.color = Color.WHITE
                arrowPaint.shader = linear(left, 0f, w - left, 0f, tone, ColorUtils.setAlphaComponent(tone, 0x26))
                canvas.drawRoundRect(rect, thick / 2, thick / 2, arrowPaint)
                arrowPaint.shader = null
            }
        }
        // Indicator on the side of a close turn, blinking.
        val blinkSide = if (bend && (liveMeters ?: 0) <= 300) (if (turn!!.turn == Turn.LEFT) -1 else 1) else 0
        val blinkOn = blinkSide != 0 && (System.nanoTime() / 450_000_000L) % 2L == 0L
        // Cabine: the car from behind in the middle lane, as on an assisted-driving screen.
        if (flat && vehicle) drawCarRear(canvas, carX, carBottom, carWidth, if (blinkOn) blinkSide else 0)
        else if (flat) drawCarAbove(canvas, cx, carBottom, carWidth, if (blinkOn) blinkSide else 0)
        else drawCar(canvas, cx, carBottom, carWidth, if (blinkOn) blinkSide else 0)

        // The speed.
        valuePaint.textSize = size
        valuePaint.color = if (over) alert else ink
        unitPaint.color = ColorUtils.setAlphaComponent(ink, 0xB3)
        if (flat) valuePaint.clearShadowLayer()
        else valuePaint.setShadowLayer(10 * density, 0f, 0f, ColorUtils.setAlphaComponent(tone, 0x80))
        val speedX = if (guiding) w * .64f else cx
        val figure = speed?.let { shown.roundToInt().toString() } ?: "—"
        valueEdge.textSize = size
        valueEdge.strokeWidth = size * .09f
        valueEdge.color = if (dark || over) 0x8C0B1018.toInt() else 0x99FFFFFF.toInt()
        if (!flat) canvas.drawText(figure, speedX, baseline, valueEdge)
        if (vehicle && flat) drawPlainSpeed(canvas, figure, w, over, guiding)
        else canvas.drawText(figure, speedX, baseline, valuePaint)
        if (flat && vehicle && !guiding) drawStopped(canvas, w)
        if (flat) { if (guiding) drawPill(canvas, turn, arriving) } else if (!guiding) {
            unitPaint.textSize = 10 * density
            canvas.drawText("KM/H", cx, baseline + 13 * density, unitPaint)
        } else drawPill(canvas, turn, arriving)
        // Cabine: under the speed (and « À l'arrêt »), off the road.
        traffic?.let { drawTraffic(canvas, it, w, when {
            vehicle && flat -> (if (guiding) 94 else 86) * density
            guiding -> 54 * density
            else -> horizon + 8 * density
        }, !guiding || (vehicle && flat)) }
        if (footer > 0f) canvas.restore()

        when {
            // Every display frame where the head unit keeps up; every other one where it does not, rather than
            // asking for frames it cannot draw.
            (shown > .5f || guiding || previousScene != null) && isShown && windowVisibility == VISIBLE ->
                if (frameMs < 24f) postInvalidateOnAnimation() else postInvalidateDelayed(33)
            blinkSide != 0 && isShown && windowVisibility == VISIBLE -> { lastFrame = 0L; postInvalidateDelayed(225) }
            // Cabine: the road fading out once stopped, then the minutes stopped.
            vehicle && flat && stoppedSince != 0L && isShown && windowVisibility == VISIBLE ->
                postInvalidateDelayed(if (stoppedFade < 1f) 33 else 20_000)
            else -> lastFrame = 0L
        }
    }

    /** The straight road to the horizon: asphalt, lit curbs, white edge lines, lane marks and reflector posts. */
    private fun drawStraight(canvas: Canvas, w: Float, h: Float, horizon: Float, tone: Int) {
        val cx = w / 2f
        val far = w * .035f
        val near = w * .78f
        fun half(y: Float) = far + (near - far) * ((y - horizon) / (h - horizon))
        path.reset()
        path.moveTo(cx - far, horizon)
        path.lineTo(cx + far, horizon)
        path.lineTo(cx + near, h)
        path.lineTo(cx - near, h)
        path.close()
        // Asphalt: fading into the dark at night, solid under the daylight.
        roadPaint.shader = when {
            // Studio: a pale road fading in from the horizon on the card's own white (or graphite).
            flat && dark -> linear(0f, horizon, 0f, h, 0x002A313C, 0xFF2A313C.toInt())
            flat -> linear(0f, horizon, 0f, h, 0x00C3CCD8, 0xFFCDD5E0.toInt())
            dark -> linear(0f, horizon, 0f, h, 0x001A2230, 0xF01A2230.toInt())
            else -> linear(0f, horizon, 0f, h, 0xFF5A6676.toInt(), 0xFF2C343F.toInt())
        }
        canvas.drawPath(path, roadPaint)
        roadPaint.shader = linear(0f, horizon, 0f, h, ColorUtils.setAlphaComponent(tone, 0),
            ColorUtils.setAlphaComponent(tone, 0x2E))
        canvas.drawPath(path, roadPaint)
        edgePaint.shader = linear(0f, horizon, 0f, h, ColorUtils.setAlphaComponent(tone, 0x10),
            ColorUtils.setAlphaComponent(tone, 0x50))
        edgePaint.strokeWidth = 7 * density
        canvas.drawLine(cx - far, horizon, cx - near, h, edgePaint)
        canvas.drawLine(cx + far, horizon, cx + near, h, edgePaint)
        edgePaint.shader = linear(0f, horizon, 0f, h, ColorUtils.setAlphaComponent(tone, 0x20), tone)
        edgePaint.strokeWidth = 2.2f * density
        canvas.drawLine(cx - far, horizon, cx - near, h, edgePaint)
        canvas.drawLine(cx + far, horizon, cx + near, h, edgePaint)
        edgePaint.shader = linear(0f, horizon, 0f, h, ColorUtils.setAlphaComponent(laneColor, 0x10),
            ColorUtils.setAlphaComponent(laneColor, 0xB0))
        edgePaint.strokeWidth = 1.6f * density
        canvas.drawLine(cx - far * .86f, horizon, cx - near * .86f, h, edgePaint)
        canvas.drawLine(cx + far * .86f, horizon, cx + near * .86f, h, edgePaint)
        edgePaint.shader = null
        drawFlowAhead(canvas, cx, h, horizon, ::half)
        var step = 0
        while (step < 16) {
            val z0 = 1f + step - (travel % 1f)
            val z1 = z0 + .45f
            val post = (step + if (travel >= 1f) 1 else 0) % 2 == 0
            step++
            if (z0 < 1f) continue
            val y0 = horizon + (h - horizon) / z0
            val y1 = horizon + (h - horizon) / z1
            val fade = ((y0 - horizon) / (h - horizon)).coerceIn(0f, 1f)
            markPaint.color = ColorUtils.setAlphaComponent(laneColor, (30 + 190 * fade).roundToInt())
            val wide = 1.5f * density * (.4f + 2.2f * fade)
            for (lane in LANES) {
                path.reset()
                path.moveTo(cx + lane * 2 * half(y1) - wide * .6f, y1)
                path.lineTo(cx + lane * 2 * half(y1) + wide * .6f, y1)
                path.lineTo(cx + lane * 2 * half(y0) + wide, y0)
                path.lineTo(cx + lane * 2 * half(y0) - wide, y0)
                path.close()
                canvas.drawPath(path, markPaint)
            }
            if (post) for (side in SIDES) {
                val x = cx + side * half(y0) * 1.1f
                val tall = (4 + 16 * fade) * density
                markPaint.color = ColorUtils.setAlphaComponent(laneColor, (25 + 120 * fade).roundToInt())
                canvas.drawRect(x - wide * .5f, y0 - tall, x + wide * .5f, y0, markPaint)
                markPaint.color = ColorUtils.setAlphaComponent(0xFFFFB020.toInt(), (60 + 190 * fade).roundToInt())
                canvas.drawRect(x - wide * .5f, y0 - tall, x + wide * .5f, y0 - tall * .75f, markPaint)
            }
        }
    }

    /**
     * The traffic ahead along both edges of the straight road, each stretch in its colour, from the car (bottom) to
     * 3.5 km (the horizon). Small marks name 1, 2 and 3 km.
     */
    private fun drawFlowAhead(canvas: Canvas, cx: Float, h: Float, horizon: Float, half: (Float) -> Float) {
        val stretches = aheadFlow
        if (stretches.isEmpty()) return
        // Not true perspective, which would squeeze 1 to 3.5 km into a few pixels under the horizon: a gentler scale
        // where 500 m is about a third of the way up, 1 km half and 2 km three quarters.
        fun y(meters: Int) = h - (h - horizon) * sqrt(meters / TrafficAhead.FAR_METERS.toFloat()).coerceAtMost(1f)
        edgePaint.shader = null
        edgePaint.strokeCap = Paint.Cap.BUTT
        for ((from, end, flow) in stretches) {
            if (from >= TrafficAhead.FAR_METERS) break
            val to = end.coerceAtMost(TrafficAhead.FAR_METERS)
            if (to <= from) continue
            val y0 = y(from)
            val y1 = y(to)
            val fade = ((y0 - horizon) / (h - horizon)).coerceIn(0f, 1f)
            edgePaint.color = flow.color
            edgePaint.strokeWidth = (2f + 5f * fade) * density
            for (side in SIDES) canvas.drawLine(cx + side * half(y0), y0, cx + side * half(y1), y1, edgePaint)
        }
        edgePaint.strokeCap = Paint.Cap.ROUND
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 9 * density
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = ColorUtils.setAlphaComponent(ink, 0xB3)
        for ((meters, name) in DISTANCE_MARKS) {
            if (stretches.none { meters in it.from..it.to }) continue
            val y = y(meters)
            canvas.drawText(name, cx + half(y) + 6 * density, y + 3 * density, textPaint)
        }
    }

    /**
     * Going straight on while guiding: chevrons of light running up the car's lane towards the horizon, smaller and
     * fainter with the distance, like the lane guidance of a recent head-up display.
     */
    private fun drawAhead(canvas: Canvas, cx: Float, horizon: Float, road: Float, w: Float) {
        val count = 5
        for (index in 0 until count) {
            // 0 just ahead of the car, 1 at the far end; evenly spread in depth and moving away.
            val t = (index + flowPhase) / count
            val depth = 1f + t * 5.2f
            val y = horizon + road * .66f / depth
            val scale = 1f / depth
            val half = w * .15f * scale
            val tall = road * .2f * scale
            val thick = tall * .52f
            val fade = (minOf(t / .14f, 1f) * minOf((1f - t) / .3f, 1f)).coerceIn(0f, 1f)
            path.reset()
            path.moveTo(cx, y - tall)
            path.lineTo(cx + half, y)
            path.lineTo(cx + half, y + thick)
            path.lineTo(cx, y - tall + thick)
            path.lineTo(cx - half, y + thick)
            path.lineTo(cx - half, y)
            path.close()
            arrowPaint.shader = null
            arrowPaint.color = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(0xFF2E78F0.toInt(), 0xFF9CD0FF.toInt(), t), (fade * 245).toInt())
            canvas.drawPath(path, arrowPaint)
        }
        arrowPaint.shader = null
    }

    /**
     * A turn that is close: the road itself bends to that side and the arrow follows it, with chevrons running
     * along it. Drawn for a right turn and mirrored for a left one.
     */
    private fun drawBend(canvas: Canvas, w: Float, horizon: Float, road: Float, tone: Int, left: Boolean) {
        fun x(f: Float) = w * f
        fun y(f: Float) = horizon + road * f
        canvas.save()
        if (left) canvas.scale(-1f, 1f, w / 2f, 0f)
        path.reset()
        path.moveTo(x(.02f), y(1f))
        path.lineTo(x(.367f), y(.284f))
        path.cubicTo(x(.43f), y(.137f), x(.508f), y(.084f), x(.625f), y(.084f))
        path.lineTo(x(1f), y(.084f))
        path.lineTo(x(1f), y(.4f))
        path.lineTo(x(.696f), y(.4f))
        path.cubicTo(x(.633f), y(.4f), x(.608f), y(.453f), x(.592f), y(.547f))
        path.lineTo(x(.98f), y(1f))
        path.close()
        roadPaint.shader = null
        roadPaint.color = 0xF01C2535.toInt()
        canvas.drawPath(path, roadPaint)
        roadPaint.color = ColorUtils.setAlphaComponent(tone, 0x22)
        canvas.drawPath(path, roadPaint)
        // The two curbs.
        linePaint.strokeWidth = 2.4f * density
        linePaint.color = tone
        path.reset()
        path.moveTo(x(.02f), y(1f))
        path.lineTo(x(.367f), y(.284f))
        path.cubicTo(x(.43f), y(.137f), x(.508f), y(.084f), x(.625f), y(.084f))
        path.lineTo(x(1f), y(.084f))
        canvas.drawPath(path, linePaint)
        path.reset()
        path.moveTo(x(.98f), y(1f))
        path.lineTo(x(.605f), y(.57f))
        path.cubicTo(x(.6f), y(.47f), x(.63f), y(.4f), x(.696f), y(.4f))
        path.lineTo(x(1f), y(.4f))
        canvas.drawPath(path, linePaint)
        // The arrow, from the car into the turn.
        path.reset()
        path.moveTo(x(.483f), y(.663f))
        path.lineTo(x(.492f), y(.421f))
        path.cubicTo(x(.496f), y(.295f), x(.542f), y(.242f), x(.625f), y(.242f))
        path.lineTo(x(.775f), y(.242f))
        path.lineTo(x(.775f), y(.147f))
        path.lineTo(x(.883f), y(.295f))
        path.lineTo(x(.775f), y(.442f))
        path.lineTo(x(.775f), y(.347f))
        path.lineTo(x(.625f), y(.347f))
        path.cubicTo(x(.567f), y(.347f), x(.5375f), y(.379f), x(.533f), y(.463f))
        path.lineTo(x(.5375f), y(.663f))
        path.close()
        drawLitArrow(canvas, path, y(.147f), y(.663f))
        // Chevrons of light running to the arrow's head, fading in and out.
        for (index in 0 until 3) {
            val t = (index + flowPhase) / 3f
            val f = .585f + t * .17f
            val fade = (minOf(t / .2f, 1f) * minOf((1f - t) / .25f, 1f)).coerceIn(0f, 1f)
            arrowPaint.color = ColorUtils.setAlphaComponent(Color.WHITE, (fade * 230).toInt())
            part.reset()
            part.moveTo(x(f), y(.262f))
            part.lineTo(x(f + .024f), y(.295f))
            part.lineTo(x(f), y(.328f))
            part.lineTo(x(f + .008f), y(.295f))
            part.close()
            canvas.drawPath(part, arrowPaint)
        }
        canvas.restore()
    }

    /**
     * A road that branches off at an angle (keep to a side, a fork, a slip road): the road going on straight, the
     * branch leaving it up to the right (mirrored for the left), and the arrow from the car into the branch.
     */
    private val shaft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }

    private fun drawFork(canvas: Canvas, w: Float, horizon: Float, road: Float, tone: Int, left: Boolean) {
        fun x(f: Float) = w * f
        fun y(f: Float) = horizon + road * f
        canvas.save()
        if (left) canvas.scale(-1f, 1f, w / 2f, 0f)
        path.reset()
        path.moveTo(x(.02f), y(1f))
        path.lineTo(x(.40f), y(0f))
        path.lineTo(x(.56f), y(0f))
        path.lineTo(x(.62f), y(.30f))
        path.lineTo(x(.84f), y(0f))
        path.lineTo(x(1f), y(0f))
        path.lineTo(x(1f), y(.26f))
        path.cubicTo(x(.88f), y(.40f), x(.80f), y(.55f), x(.80f), y(.66f))
        path.lineTo(x(.98f), y(1f))
        path.close()
        roadPaint.shader = null
        roadPaint.color = 0xF01C2535.toInt()
        canvas.drawPath(path, roadPaint)
        roadPaint.color = ColorUtils.setAlphaComponent(tone, 0x22)
        canvas.drawPath(path, roadPaint)
        // The curbs: the left one, the point between the two roads, the branch's outer one.
        linePaint.strokeWidth = 2.4f * density
        linePaint.color = tone
        canvas.drawLine(x(.02f), y(1f), x(.40f), y(0f), linePaint)
        path.reset()
        path.moveTo(x(.56f), y(0f))
        path.lineTo(x(.62f), y(.30f))
        path.lineTo(x(.84f), y(0f))
        canvas.drawPath(path, linePaint)
        path.reset()
        path.moveTo(x(.98f), y(1f))
        path.lineTo(x(.80f), y(.66f))
        path.cubicTo(x(.80f), y(.55f), x(.88f), y(.40f), x(1f), y(.26f))
        canvas.drawPath(path, linePaint)
        // The arrow: up from the car, then off at an angle into the branch.
        shaft.strokeWidth = w * .055f
        part.reset()
        part.moveTo(x(.51f), y(.66f))
        part.lineTo(x(.515f), y(.50f))
        part.quadTo(x(.52f), y(.40f), x(.60f), y(.33f))
        part.lineTo(x(.72f), y(.225f))
        path.reset()
        shaft.getFillPath(part, path)
        // The head, square to the branch's direction.
        val dx = x(.72f) - x(.60f)
        val dy = y(.225f) - y(.33f)
        val length = kotlin.math.hypot(dx, dy)
        val ux = dx / length
        val uy = dy / length
        val baseX = x(.72f) - ux * w * .01f
        val baseY = y(.225f) - uy * w * .01f
        val half = w * .065f
        val reach = w * .11f
        part.reset()
        part.moveTo(baseX + ux * reach, baseY + uy * reach)
        part.lineTo(baseX - uy * half, baseY + ux * half)
        part.lineTo(baseX + uy * half, baseY - ux * half)
        part.close()
        path.op(part, Path.Op.UNION)
        drawLitArrow(canvas, path, baseY + uy * reach, y(.66f))
        canvas.restore()
    }

    /**
     * A roundabout that is close: the ring, the roads joining it and the arrow going round (anticlockwise, as where
     * traffic keeps right) to the exit the instruction counts: first to the right, second straight on, third to the
     * left; when it gives no number, the arrow leaves up and to the right.
     */
    private fun drawRoundabout(canvas: Canvas, w: Float, horizon: Float, road: Float, tone: Int, exit: Int?) {
        val cx = w / 2f
        val cy = horizon + road * .27f
        val r = min(road * .3f, w * .2f)
        roadPaint.shader = null
        roadPaint.color = 0xF01C2535.toInt()
        // The road the car is on, and the three others.
        path.reset()
        path.moveTo(cx - w * .09f, horizon + road)
        path.lineTo(cx - r * .32f, cy + r * .8f)
        path.lineTo(cx + r * .32f, cy + r * .8f)
        path.lineTo(cx + w * .09f, horizon + road)
        path.close()
        canvas.drawPath(path, roadPaint)
        canvas.drawRect(0f, cy - r * .3f, cx - r * .8f, cy + r * .3f, roadPaint)
        canvas.drawRect(cx + r * .8f, cy - r * .3f, w, cy + r * .3f, roadPaint)
        canvas.drawRect(cx - r * .26f, horizon - r * .1f, cx + r * .26f, cy - r * .8f, roadPaint)
        canvas.drawCircle(cx, cy, r, roadPaint)
        linePaint.color = tone
        linePaint.strokeWidth = 2.4f * density
        canvas.drawCircle(cx, cy, r, linePaint)
        roadPaint.color = 0xFF0F1A2C.toInt()
        canvas.drawCircle(cx, cy, r * .42f, roadPaint)
        linePaint.strokeWidth = 1.8f * density
        canvas.drawCircle(cx, cy, r * .42f, linePaint)
        // The arrow: in at the bottom, round the ring, out at the exit.
        val out = when (exit) { 1 -> 0f; 2 -> -90f; 3 -> -180f; null -> -45f; else -> -225f }
        val ring = r * .71f
        rect.set(cx - ring, cy - ring, cx + ring, cy + ring)
        path.reset()
        path.moveTo(cx, horizon + road * .62f)
        path.lineTo(cx, cy + ring)
        path.arcTo(rect, 90f, out - 90f)
        val angle = Math.toRadians(out.toDouble())
        val dx = Math.cos(angle).toFloat()
        val dy = Math.sin(angle).toFloat()
        val endX = cx + dx * r * 1.2f
        val endY = cy + dy * r * 1.2f
        path.lineTo(endX, endY)
        linePaint.color = ColorUtils.setAlphaComponent(guideColor, 0x38)
        linePaint.strokeWidth = w * .034f + 7 * density
        canvas.drawPath(path, linePaint)
        linePaint.shader = linear(0f, cy - r, 0f, horizon + road * .62f, 0xFF7CC0FF.toInt(), 0xFF2468E0.toInt())
        linePaint.color = guideColor
        linePaint.strokeWidth = w * .034f
        canvas.drawPath(path, linePaint)
        linePaint.shader = null
        val head = w * .055f
        path.reset()
        path.moveTo(endX + dx * head, endY + dy * head)
        path.lineTo(endX - dy * head * .8f, endY + dx * head * .8f)
        path.lineTo(endX + dy * head * .8f, endY - dx * head * .8f)
        path.close()
        arrowPaint.shader = null
        arrowPaint.color = guideColor
        canvas.drawPath(path, arrowPaint)
        if (exit != null) {
            // The exit's number beside the arrow's head, clear of the figures above.
            val bx = endX - dy * head * 1.7f + dx * head * .3f
            val by = endY + kotlin.math.abs(dx) * head * 1.7f + dy * head * .3f
            canvas.drawCircle(bx, by, 9 * density, arrowPaint)
            textPaint.color = Color.WHITE
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.typeface = Fonts.get(700)
            textPaint.textSize = 11 * density
            canvas.drawText(exit.toString(), bx, by + 4 * density, textPaint)
        }
    }

    /** A U-turn: up the lane, round to the left and back down. */
    private fun drawUTurn(canvas: Canvas, cx: Float, horizon: Float, road: Float, w: Float) {
        val right = cx + w * .03f
        val left = cx - w * .12f
        val top = horizon + road * .16f
        path.reset()
        path.moveTo(right, horizon + road * .58f)
        path.lineTo(right, top + road * .12f)
        rect.set(left, top, right, top + road * .24f)
        path.arcTo(rect, 0f, -180f)
        path.lineTo(left, horizon + road * .44f)
        linePaint.color = ColorUtils.setAlphaComponent(guideColor, 0x38)
        linePaint.strokeWidth = w * .036f + 7 * density
        canvas.drawPath(path, linePaint)
        linePaint.shader = linear(0f, top, 0f, horizon + road * .58f, 0xFF7CC0FF.toInt(), 0xFF2468E0.toInt())
        linePaint.color = guideColor
        linePaint.strokeWidth = w * .036f
        canvas.drawPath(path, linePaint)
        linePaint.shader = null
        val head = w * .055f
        path.reset()
        path.moveTo(left, horizon + road * .44f + head)
        path.lineTo(left - head * .8f, horizon + road * .44f)
        path.lineTo(left + head * .8f, horizon + road * .44f)
        path.close()
        arrowPaint.shader = null
        arrowPaint.color = guideColor
        canvas.drawPath(path, arrowPaint)
    }

    /** The destination: a green flag standing on the road ahead. */
    private fun drawFlag(canvas: Canvas, cx: Float, horizon: Float, road: Float) {
        val foot = horizon + road * .14f
        val tall = 30 * density
        linePaint.color = Color.WHITE
        linePaint.strokeWidth = 2.2f * density
        canvas.drawLine(cx, foot, cx, foot - tall, linePaint)
        path.reset()
        path.moveTo(cx, foot - tall)
        path.lineTo(cx + 22 * density, foot - tall + 7 * density)
        path.lineTo(cx, foot - tall + 14 * density)
        path.close()
        arrowPaint.shader = null
        arrowPaint.color = arriveColor
        canvas.drawPath(path, arrowPaint)
        canvas.drawCircle(cx, foot, 5 * density, arrowPaint)
        linePaint.strokeWidth = 1.6f * density
        canvas.drawCircle(cx, foot, 5 * density, linePaint)
    }

    /** The speed camera on the right verge and its limit on the left, nearer as the car approaches; a red zone on the road. */
    private fun drawCamera(canvas: Canvas, cx: Float, w: Float, h: Float, horizon: Float) {
        val metres = cameraMeters ?: return
        val t = (1f - metres.coerceAtMost(FAR_M) / FAR_M.toFloat()).coerceIn(0f, 1f)
        val road = h - horizon
        val y = horizon + road * (.1f + .42f * t)
        val half = w * .035f + (w * .78f - w * .035f) * ((y - horizon) / road)
        val scale = .55f + .65f * t
        // The zone before the camera, in red on the roadway.
        path.reset()
        val y0 = y - road * .07f
        val half0 = w * .035f + (w * .78f - w * .035f) * ((y0 - horizon) / road)
        path.moveTo(cx - half0, y0)
        path.lineTo(cx + half0, y0)
        path.lineTo(cx + half, y)
        path.lineTo(cx - half, y)
        path.close()
        arrowPaint.shader = null
        arrowPaint.color = 0x59FF2B2B
        canvas.drawPath(path, arrowPaint)
        // The camera on its pole.
        val x = cx + half + 8 * density * scale
        val pole = 22 * density * scale
        linePaint.color = 0xFFC9CDD3.toInt()
        linePaint.strokeWidth = 2 * density * scale
        canvas.drawLine(x, y, x, y - pole, linePaint)
        val bw = 26 * density * scale
        val bh = 18 * density * scale
        rect.set(x - bw / 2, y - pole - bh, x + bw / 2, y - pole)
        arrowPaint.color = Color.WHITE
        canvas.drawRoundRect(rect, 4 * density * scale, 4 * density * scale, arrowPaint)
        rect.inset(1.6f * density * scale, 1.6f * density * scale)
        arrowPaint.color = 0xFFE5262E.toInt()
        canvas.drawRoundRect(rect, 3 * density * scale, 3 * density * scale, arrowPaint)
        arrowPaint.color = Color.WHITE
        rect.set(x - bw * .3f, y - pole - bh * .7f, x + bw * .08f, y - pole - bh * .3f)
        canvas.drawRoundRect(rect, density, density, arrowPaint)
        canvas.drawCircle(x + bw * .24f, y - pole - bh * .5f, bh * .12f, arrowPaint)
        // Its limit as a road sign on the other verge.
        val limit = cameraLimit ?: return
        val lx = cx - half - 8 * density * scale
        canvas.drawLine(lx, y, lx, y - pole, linePaint)
        val radius = 11 * density * scale
        arrowPaint.color = Color.WHITE
        canvas.drawCircle(lx, y - pole - radius, radius, arrowPaint)
        linePaint.color = 0xFFE5262E.toInt()
        linePaint.strokeWidth = 3 * density * scale
        canvas.drawCircle(lx, y - pole - radius, radius - 1.5f * density * scale, linePaint)
        textPaint.color = 0xFF222222.toInt()
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 10 * density * scale
        canvas.drawText(limit.toString(), lx, y - pole - radius + 3.6f * density * scale, textPaint)
    }

    /** The street to take, white on green like a road sign, over the far end of the turn. */
    private fun drawStreetSign(canvas: Canvas, w: Float, horizon: Float, road: Float, street: String, left: Boolean) {
        textPaint.typeface = Fonts.get(700)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 11 * density
        val name = if (street.length > 20) street.take(19) + "…" else street
        val label = if (left) "← $name" else "$name →"
        val wide = min(textPaint.measureText(label) + 14 * density, w * .5f)
        val bottom = horizon + road * .084f - 5 * density
        val centre = if (left) w * .04f + wide / 2 else w * .96f - wide / 2
        rect.set(centre - wide / 2, bottom - 20 * density, centre + wide / 2, bottom)
        arrowPaint.shader = null
        arrowPaint.color = Color.WHITE
        canvas.drawRoundRect(rect, 4 * density, 4 * density, arrowPaint)
        rect.inset(1.2f * density, 1.2f * density)
        arrowPaint.color = 0xFF0B6B3A.toInt()
        canvas.drawRoundRect(rect, 3 * density, 3 * density, arrowPaint)
        textPaint.color = Color.WHITE
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawText(label, centre, bottom - 6.5f * density, textPaint)
        canvas.restore()
    }

    /**
     * The traffic ahead in a small pill in its colour: under the guidance pill while guiding, else centred on the road
     * just under the horizon.
     */
    private fun drawTraffic(canvas: Canvas, label: String, w: Float, top: Float, centred: Boolean) {
        val colour = flow?.color ?: Flow.SLOW.color
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 11 * density
        val dot = 3.5f * density
        val wide = min(textPaint.measureText(label) + dot * 2 + 22 * density, w - 16 * density)
        val left = if (centred) (w - wide) / 2 else 8 * density
        rect.set(left, top, left + wide, top + 22 * density)
        arrowPaint.shader = null
        arrowPaint.color = 0xE60B1018.toInt()
        canvas.drawRoundRect(rect, 11 * density, 11 * density, arrowPaint)
        linePaint.color = colour
        linePaint.strokeWidth = 1.4f * density
        canvas.drawRoundRect(rect, 11 * density, 11 * density, linePaint)
        arrowPaint.color = colour
        canvas.drawCircle(left + 10 * density, top + 11 * density, dot, arrowPaint)
        textPaint.color = Color.WHITE
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawText(label, left + 10 * density + dot + 6 * density, top + 15 * density, textPaint)
        canvas.restore()
    }

    /** Top left: the navigation app's own arrow, the distance, and in a word what comes (or the camera). */
    private fun drawPill(canvas: Canvas, turn: Maneuver?, arriving: Boolean) {
        val camera = cameraFirst
        val title = if (camera) "${(cameraMeters!! / 10) * 10} m" else liveStep()?.let { if (it == "maintenant") "ici" else it } ?: stepText ?: "Guidage"
        val detail = when {
            camera -> listOfNotNull("Radar", cameraLimit?.toString()).joinToString(" · ")
            turn == null -> ""
            else -> when (turn.turn) {
                Turn.LEFT -> if (turn.slight) "serrez à gauche" else "à gauche"
                Turn.RIGHT -> if (turn.slight) "serrez à droite" else "à droite"
                Turn.ROUNDABOUT -> turn.exit?.let { "sortie $it" } ?: "rond-point"
                Turn.UTURN -> "demi-tour"
                Turn.ARRIVE -> "arrivée"
                Turn.STRAIGHT -> "tout droit"
            }
        }
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 17 * density
        val titleWidth = textPaint.measureText(title)
        textPaint.typeface = Fonts.get(400)
        textPaint.textSize = 10 * density
        val detailWidth = textPaint.measureText(detail)
        val icon = 26 * density
        val left = 8 * density
        val top = 8 * density
        val wide = min(icon + 20 * density + maxOf(titleWidth, detailWidth), width * .5f)
        rect.set(left, top, left + wide, top + 40 * density)
        arrowPaint.shader = null
        arrowPaint.color = when { camera -> 0xF05A1418.toInt(); arriving -> 0xF00B4A37.toInt(); else -> 0xF0102A5C.toInt() }
        canvas.drawRoundRect(rect, 12 * density, 12 * density, arrowPaint)
        if (camera) {
            linePaint.color = 0xFFE5262E.toInt()
            linePaint.strokeWidth = 1.4f * density
            canvas.drawRoundRect(rect, 12 * density, 12 * density, linePaint)
        }
        val ix = left + 7 * density
        val iy = top + 7 * density
        val drawable = turnIcon
        if (!camera && drawable != null) {
            drawable.setBounds(ix.toInt(), iy.toInt(), (ix + icon).toInt(), (iy + icon).toInt())
            drawable.draw(canvas)
        } else {
            // A small camera, or a plain arrow when the app sent no icon.
            arrowPaint.color = Color.WHITE
            if (camera) {
                rect.set(ix + 2 * density, iy + 7 * density, ix + 17 * density, iy + 19 * density)
                canvas.drawRoundRect(rect, 2 * density, 2 * density, arrowPaint)
                canvas.drawCircle(ix + 22 * density, iy + 13 * density, 3 * density, arrowPaint)
            } else {
                path.reset()
                path.moveTo(ix + icon / 2, iy + 3 * density)
                path.lineTo(ix + icon - 4 * density, iy + icon - 5 * density)
                path.lineTo(ix + icon / 2, iy + icon - 9 * density)
                path.lineTo(ix + 4 * density, iy + icon - 5 * density)
                path.close()
                canvas.drawPath(path, arrowPaint)
            }
        }
        val tx = ix + icon + 6 * density
        canvas.save()
        canvas.clipRect(left, top, left + wide - 4 * density, top + 40 * density)
        textPaint.color = Color.WHITE
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 17 * density
        canvas.drawText(title, tx, top + 19 * density, textPaint)
        textPaint.typeface = Fonts.get(400)
        textPaint.textSize = 10 * density
        textPaint.color = 0xE6FFFFFF.toInt()
        canvas.drawText(detail, tx, top + 32 * density, textPaint)
        canvas.restore()
    }

    /** Cabine: the card's own soft wash, pale blue by day, deep blue-grey by night. */
    private fun drawVehicleWash(canvas: Canvas, w: Float, h: Float) {
        // A little translucent, like the Cabine's other cards over its backdrop.
        roadPaint.shader = if (dark) linear(0f, 0f, 0f, h, 0xD91E2636.toInt(), 0xD912161F.toInt())
            else linear(0f, 0f, 0f, h, 0xE0F6F8FC.toInt(), 0xE0DCE5F1.toInt())
        canvas.drawRect(0f, 0f, w, h, roadPaint)
        roadPaint.shader = null
    }

    /** A high sun in a clear sky (over 35°, clear or a few clouds), when the screen fights the glare. */
    private val glare get() = !dark && elevation > 35f &&
        (weather == com.autodrive.radiomaroc.WeatherCondition.CLEAR || weather == com.autodrive.radiomaroc.WeatherCondition.PARTLY_CLOUDY)

    private val stoppedFade: Float get() = if (stoppedSince == 0L) 0f
        else ((android.os.SystemClock.elapsedRealtime() - stoppedSince - 5_000) / 800f).coerceIn(0f, 1f)

    // The bend drawn this frame, -1 left to 1 right: a close turn of the guidance, else the car's own turning.
    private var roadCurve = 0f


    /**
     * Cabine: the road as an assisted-driving screen shows it. Three lanes in perspective on a pale ground, the car
     * from behind in the middle one, and a carpet of light ahead of it in its lane: blue, or the traffic's colours
     * stretch by stretch. The marks run at the car's real speed, and the road bends far ahead with the car's turning
     * or towards a close turn of the guidance. The turn's arrow, the limit and the camera sit on the road at their
     * distance; 50 and 100 metres are marked beside it.
     */
    private fun drawAssist(canvas: Canvas, w: Float, h: Float, bend: Float) {
        // A close junction of the guidance: a square turn opens a side road at its distance, a roundabout lies across
        // the road; only a slight turn (a fork, a slip road) still bends the road itself.
        // Drawn nearer than it really is, as assisted-driving screens do: a junction 200 m away would otherwise be a
        // hair-thin line at the horizon. The distance written beside it stays the real one.
        val junction = maneuver?.takeIf { liveMeters in 0..JUNCTION_METERS && stoppedFade < 1f &&
            (it.turn == Turn.ROUNDABOUT || ((it.turn == Turn.LEFT || it.turn == Turn.RIGHT) && !it.slight)) }
        val junctionMeters = junction?.let { liveMeters!! * JUNCTION_SCALE + if (it.turn == Turn.ROUNDABOUT) 10f else 5f }
        roadCurve = if (bend != 0f && junction == null) bend * .8f else steer
        val cx = w / 2f
        val horizon = h * .27f
        val nearHalf = w * .8f
        val farHalf = w * .025f
        fun share(y: Float) = ((y - horizon) / (h - horizon)).coerceIn(0f, 1f)
        fun mid(y: Float): Float { val far = 1f - share(y); return cx + roadCurve * w * .5f * far * far }
        fun half(y: Float) = farHalf + (nearHalf - farHalf) * share(y)
        // Metres ahead of the car to a height on the card: half way up at 12 m, near the horizon at 150 m.
        fun at(meters: Float): Float = horizon + (carBottom - horizon) * 12f / (12f + meters.coerceAtLeast(-6f))
        carX = mid(carBottom)
        // The ground, fading into the card towards the horizon.
        path.reset()
        val steps = 24
        for (i in 0..steps) { val y = horizon + (h - horizon) * i / steps; if (i == 0) path.moveTo(mid(y) - half(y), y) else path.lineTo(mid(y) - half(y), y) }
        for (i in steps downTo 0) { val y = horizon + (h - horizon) * i / steps; path.lineTo(mid(y) + half(y), y) }
        path.close()
        roadPaint.shader = if (dark) linear(0f, horizon, 0f, h, 0x00283040, 0xFF283040.toInt())
            // By day, an asphalt dark enough for the white lines to read in full sun; darker still in a high clear sun.
            else if (glare) linear(0f, horizon, 0f, h, 0x4D7E8A9C, 0xFF6F7B8D.toInt())
            else linear(0f, horizon, 0f, h, 0x339AA6B6, 0xFF8E9AAB.toInt())
        canvas.drawPath(path, roadPaint)
        roadPaint.shader = null
        // The carpet ahead in the car's lane: blue, or the traffic's colours by distance.
        // The path ahead as an assisted-driving screen draws it: a soft glow the width of the lane, and a narrower
        // bright band in its middle, both fading into the distance.
        fun band(y0: Float, y1: Float, width: Float, color: Int, near: Int, far: Int) {
            path.reset()
            val n = 10
            for (i in 0..n) { val y = y0 + (y1 - y0) * i / n; val x = mid(y) - half(y) / 3f * width; if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
            for (i in n downTo 0) { val y = y0 + (y1 - y0) * i / n; path.lineTo(mid(y) + half(y) / 3f * width, y) }
            path.close()
            roadPaint.shader = linear(0f, at(0f), 0f, at(160f), ColorUtils.setAlphaComponent(color, near), ColorUtils.setAlphaComponent(color, far))
            canvas.drawPath(path, roadPaint)
            roadPaint.shader = null
        }
        fun carpet(from: Float, to: Float, color: Int) {
            val y0 = at(from)
            val y1 = at(to)
            if (y0 - y1 < .5f) return
            band(y0, y1, .85f, color, 0x40, 0x00)
            band(y0, y1, .5f, color, 0xF2, 0x26)
        }
        // With a junction ahead the carpet runs to it, then turns with the route (drawn further down).
        val carpetEnd = if (junction != null) (junctionMeters!! - 3f).coerceAtLeast(0f).coerceAtMost(160f) else 160f
        val stretches = aheadFlow.ifEmpty { flow?.let { listOf(FlowStretch(0, 400, it)) } ?: emptyList() }
        if (stretches.isEmpty()) carpet(0f, carpetEnd, guideColor)
        else {
            var shownTo = 0f
            for ((from, to, stretchFlow) in stretches) {
                if (from > carpetEnd) break
                if (from > shownTo) carpet(shownTo, from.toFloat(), guideColor)
                carpet(from.toFloat(), to.toFloat().coerceAtMost(carpetEnd), stretchFlow.color)
                shownTo = to.toFloat()
            }
            if (shownTo < carpetEnd) carpet(shownTo, carpetEnd, guideColor)
        }
        val routeColor = stretches.lastOrNull { it.from <= carpetEnd }?.flow?.color ?: guideColor
        // The side roads of the junction, on the same asphalt as the road.
        var gapSide = 0f
        var gapNear = 0f
        var gapFar = 0f
        val asphalt = if (dark) linear(0f, horizon, 0f, h, 0x00283040, 0xFF283040.toInt())
            else if (glare) linear(0f, horizon, 0f, h, 0x4D7E8A9C, 0xFF6F7B8D.toInt())
            else linear(0f, horizon, 0f, h, 0x339AA6B6, 0xFF8E9AAB.toInt())
        fun sideRoad(side: Float, centre: Float) {
            val near = at(centre - SIDE_ROAD_HALF)
            val far = at(centre + SIDE_ROAD_HALF)
            val end = if (side > 0) w + 4 * density else -4 * density
            path.reset()
            path.moveTo(mid(near) + side * half(near), near)
            path.lineTo(end, near + (near - far) * .15f)
            path.lineTo(end, far)
            path.lineTo(mid(far) + side * half(far), far)
            path.close()
            roadPaint.shader = asphalt
            canvas.drawPath(path, roadPaint)
            roadPaint.shader = null
        }
        if (junction != null) {
            val m = junctionMeters!!
            when (junction.turn) {
                Turn.LEFT, Turn.RIGHT -> {
                    gapSide = if (junction.turn == Turn.LEFT) -1f else 1f
                    gapNear = at(m - SIDE_ROAD_HALF)
                    gapFar = at(m + SIDE_ROAD_HALF)
                    sideRoad(gapSide, m)
                }
                else -> { sideRoad(-1f, m + RING_METERS); sideRoad(1f, m + RING_METERS) }
            }
        }
        // Chevrons of light running forward along the path, quicker with the car.
        linePaint.strokeCap = Paint.Cap.ROUND
        for (k in 0 until 6) {
            val d = 6f + (k + flowPhase) * 22f
            if (junction != null && d > carpetEnd) continue
            val y = at(d)
            val hw = half(y) / 3f * .3f
            val fade = (1f - d / 140f).coerceIn(0f, 1f)
            linePaint.color = ColorUtils.setAlphaComponent(Color.WHITE, (fade * 0xCC).toInt())
            linePaint.strokeWidth = maxOf(1f, hw * .28f)
            path.reset()
            path.moveTo(mid(y) - hw, y + hw * .55f)
            path.lineTo(mid(y), y)
            path.lineTo(mid(y) + hw, y + hw * .55f)
            canvas.drawPath(path, linePaint)
        }
        // The lane lines: solid at the edges, dashed between the lanes, running down with the car.
        val line = if (dark) 0xB3FFFFFF.toInt() else Color.WHITE
        fun stroke(f: Float, y0: Float, y1: Float, n: Int = 6) {
            for (i in 0 until n) {
                val ya = y0 + (y1 - y0) * i / n
                val yb = y0 + (y1 - y0) * (i + 1) / n
                // The edge opens where the side road joins.
                if (gapSide != 0f && f == gapSide && (ya + yb) / 2f in gapFar..gapNear) continue
                markPaint.color = ColorUtils.setAlphaComponent(line, (Color.alpha(line) * (.35f + .65f * share(ya))).toInt())
                markPaint.strokeWidth = (.9f + 3.2f * share(ya)) * density * if (glare) 1.3f else 1f
                canvas.drawLine(mid(ya) + f * half(ya), ya, mid(yb) + f * half(yb), yb, markPaint)
            }
        }
        markPaint.strokeCap = Paint.Cap.BUTT
        stroke(-1f, h, horizon, 40)
        stroke(1f, h, horizon, 40)
        // The side road's own edges, running out to the side of the card.
        if (gapSide != 0f) {
            markPaint.color = line
            for (y in floatArrayOf(gapNear, gapFar)) {
                markPaint.strokeWidth = (.9f + 3.2f * share(y)) * density * if (glare) 1.3f else 1f
                val x = mid(y) + gapSide * half(y)
                canvas.drawLine(x, y, if (gapSide > 0) w else 0f, y + if (y == gapNear) (gapNear - gapFar) * .15f else 0f, markPaint)
            }
        }
        val period = 12f
        val dash = 5f
        var d = -(rolled % period) - period
        while (d < 160f) {
            if (d + dash > -6f) for (f in floatArrayOf(-1f / 3f, 1f / 3f)) stroke(f, at(d), at(d + dash))
            d += period
        }
        markPaint.strokeCap = Paint.Cap.ROUND
        // While stopped a few seconds, the road fades back into the card.
        val fade = stoppedFade
        if (fade > 0f) {
            roadPaint.color = ColorUtils.setAlphaComponent(if (dark) 0xFF161B25.toInt() else 0xFFEEF2F8.toInt(), (fade * 150).toInt())
            canvas.drawRect(0f, horizon - 4 * density, w, h, roadPaint)
        }
        if (fade >= 1f) return
        // The safe following distance, two seconds at the present speed (50 m at 90 km/h): a bar across the lane,
        // « 2 s » beside it. A car ahead should stay beyond it. Hidden below 20 km/h.
        if (shown >= 20f) {
            val gap = (shown / 3.6f * 2f).coerceAtMost(150f)
            val y = at(gap)
            val lane = half(y) / 3f
            linePaint.color = ColorUtils.setAlphaComponent(if (over) alert else 0xFF5FD8B6.toInt(), 0xD9)
            linePaint.strokeWidth = maxOf(2f * density, lane * .1f)
            val cap = linePaint.strokeCap
            linePaint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(mid(y) - lane * .85f, y, mid(y) + lane * .85f, y, linePaint)
            linePaint.strokeCap = cap
            textPaint.typeface = Fonts.get(700)
            textPaint.textSize = 10 * density
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = ColorUtils.setAlphaComponent(ink, 0xE6)
            canvas.drawText("2 s · ${gap.roundToInt()} m", minOf(mid(y) + lane + 6 * density, w - 62 * density), y + 3.5f * density, textPaint)
        }
        // The limit painted on the lane, like a marking.
        limit?.let { value ->
            val y = at(22f)
            textPaint.typeface = Fonts.get(800)
            textPaint.textSize = half(y) / 3f * .9f
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = if (dark) 0x66FFFFFF else 0xCCFFFFFF.toInt()
            canvas.save()
            canvas.scale(1f, .55f, mid(y), y)
            canvas.drawText(value.toString(), mid(y), y, textPaint)
            canvas.restore()
        }
        // The speed camera ahead, beside the road at its distance.
        cameraMeters?.let { metres ->
            val y = at(metres.toFloat().coerceAtMost(150f))
            drawCameraMark(canvas, minOf(mid(y) + half(y) + 10 * density, w - 52 * density), y, metres)
        }
        // The next turn of the guidance, at its distance on the road.
        val turn = maneuver ?: return
        val meters = liveMeters ?: return
        if (meters > JUNCTION_METERS) return
        if (junction != null) {
            if (junction.turn == Turn.ROUNDABOUT) drawAssistRoundabout(canvas, w, junctionMeters!!, meters, junction.exit ?: 2, routeColor, ::at, ::mid, ::half)
            else drawAssistTurn(canvas, w, junctionMeters!!, meters, if (junction.turn == Turn.LEFT) -1f else 1f, routeColor, ::at, ::mid, ::half)
            return
        }
        if (meters > 300) return
        val side = when (turn.turn) { Turn.LEFT -> -1f; Turn.RIGHT -> 1f; else -> 0f }
        val near = at(8f)
        val far = at(maxOf(meters.toFloat(), 24f).coerceAtMost(60f))
        linePaint.color = if (dark) 0xF2FFFFFF.toInt() else Color.WHITE
        linePaint.strokeWidth = half(near) / 3f * .22f
        path.reset()
        path.moveTo(mid(near), near)
        path.lineTo(mid(far), far)
        val headX = mid(far) + side * half(far) / 3f * 1.1f
        val headY = far - (near - far) * (if (side == 0f) .25f else .05f)
        if (side == 0f) path.lineTo(mid(far), headY) else path.quadTo(mid(far), headY, headX, headY)
        canvas.drawPath(path, linePaint)
        val size = linePaint.strokeWidth * 1.6f
        arrowPaint.shader = null
        arrowPaint.color = linePaint.color
        path.reset()
        if (side == 0f) {
            val x = mid(far)
            path.moveTo(x, headY - size); path.lineTo(x - size, headY + size * .3f); path.lineTo(x + size, headY + size * .3f)
        } else {
            path.moveTo(headX + side * size, headY); path.lineTo(headX - side * size * .3f, headY - size); path.lineTo(headX - side * size * .3f, headY + size)
        }
        path.close()
        canvas.drawPath(path, arrowPaint)
        textPaint.typeface = Fonts.get(800)
        textPaint.textSize = 12 * density
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = guideColor
        canvas.drawText(if (meters < 15) "ici" else "${(meters / 10) * 10} m", mid(far), headY - size - 6 * density, textPaint)
    }

    /** The route as a band of light through [points] (x, y pairs), its width following the depth of each point. */
    private fun drawRouteBand(canvas: Canvas, points: List<Pair<Float, Float>>, width: (Float) -> Float, color: Int) {
        if (points.size < 2) return
        linePaint.strokeCap = Paint.Cap.ROUND
        linePaint.shader = null
        for (pass in 0..1) {
            for (i in 0 until points.size - 1) {
                val (x0, y0) = points[i]
                val (x1, y1) = points[i + 1]
                val wide = width((y0 + y1) / 2f)
                linePaint.color = ColorUtils.setAlphaComponent(color, if (pass == 0) 0x40 else 0xE6)
                linePaint.strokeWidth = if (pass == 0) wide * 1.7f else wide
                canvas.drawLine(x0, y0, x1, y1, linePaint)
            }
        }
    }

    /** An arrow head at the end of the route, pointing from (fromX, fromY) to (x, y). */
    private fun drawRouteHead(canvas: Canvas, fromX: Float, fromY: Float, x: Float, y: Float, size: Float) {
        val dx = x - fromX
        val dy = y - fromY
        val length = kotlin.math.hypot(dx, dy).takeIf { it > 0f } ?: return
        val ux = dx / length
        val uy = dy / length
        arrowPaint.shader = null
        arrowPaint.color = Color.WHITE
        path.reset()
        path.moveTo(x + ux * size, y + uy * size)
        path.lineTo(x - uy * size * .8f, y + ux * size * .8f)
        path.lineTo(x + uy * size * .8f, y - ux * size * .8f)
        path.close()
        canvas.drawPath(path, arrowPaint)
    }

    private fun drawJunctionLabel(canvas: Canvas, x: Float, y: Float, meters: Int) {
        textPaint.typeface = Fonts.get(800)
        textPaint.textSize = 12 * density
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = guideColor
        val m = meters
        canvas.drawText(if (m < 15) "ici" else "${(m / 10) * 10} m", x, y, textPaint)
    }

    /**
     * Cabine: a square turn [meters] ahead, to [side] (-1 left, 1 right): the route runs up the car's lane, turns in a
     * curve into the side road and leaves the card along it, with its arrow and the distance.
     */
    private fun drawAssistTurn(canvas: Canvas, w: Float, meters: Float, real: Int, side: Float, color: Int,
                               at: (Float) -> Float, mid: (Float) -> Float, half: (Float) -> Float) {
        val start = (meters - 3f).coerceAtLeast(0f)
        val y0 = at(start)
        val yc = at(meters)
        val roadDepth = (at(meters - SIDE_ROAD_HALF) - at(meters + SIDE_ROAD_HALF))
        val outX = if (side > 0) w - 22 * density else 22 * density
        // A curve from the lane into the middle of the side road, then straight out.
        val points = ArrayList<Pair<Float, Float>>()
        val cornerX = mid(yc) + side * half(yc) * .2f
        val endX = mid(yc) + side * (half(yc) + roadDepth * 1.4f)
        for (i in 0..12) {
            val t = i / 12f
            val u = 1 - t
            points += (u * u * mid(y0) + 2 * u * t * cornerX + t * t * endX) to (u * u * y0 + 2 * u * t * yc + t * t * yc)
        }
        points += outX to yc
        drawRouteBand(canvas, points, { y -> minOf(half(y) / 3f * .55f, roadDepth * .55f).coerceAtLeast(2f * density) }, color)
        // Chevrons along the side road, pointing out.
        linePaint.color = 0xCCFFFFFF.toInt()
        linePaint.strokeWidth = maxOf(1.5f * density, roadDepth * .08f)
        val step = roadDepth * 1.1f
        var x = endX + side * step * .4f
        while ((outX - x) * side > step * .5f) {
            val c = roadDepth * .22f
            canvas.drawLine(x - side * c, yc - c, x, yc, linePaint)
            canvas.drawLine(x - side * c, yc + c, x, yc, linePaint)
            x += side * step
        }
        drawRouteHead(canvas, outX - side * roadDepth, yc, outX, yc, maxOf(5f * density, roadDepth * .45f))
        drawJunctionLabel(canvas, mid(yc) + side * half(yc) * .5f, yc - roadDepth * .9f - 4 * density, real)
    }

    /**
     * Cabine: a roundabout [meters] ahead, drawn in perspective: the ring of asphalt with its lines, the island in the
     * middle, the roads leaving it on both sides and ahead. The route enters at the bottom and goes round the right way
     * (anticlockwise, driving on the right) to its [exit]: 1 the first road on the right, 2 straight on, 3 the left,
     * 4 back the way it came.
     */
    private fun drawAssistRoundabout(canvas: Canvas, w: Float, meters: Float, real: Int, exit: Int, color: Int,
                                     at: (Float) -> Float, mid: (Float) -> Float, half: (Float) -> Float) {
        val entry = meters
        val cy = at(entry + RING_METERS)
        val cx = mid(cy)
        val ry = (at(entry) - at(entry + RING_METERS * 2)) / 2f
        val rx = half(cy) * 1.25f
        // The ring of asphalt, its outer edge line, and the island.
        val asphalt = if (dark) 0xFF2E3747.toInt() else if (glare) 0xFF76828F.toInt() else 0xFF8693A4.toInt()
        roadPaint.shader = null
        roadPaint.color = asphalt
        rect.set(cx - rx * 1.12f, cy - ry * 1.12f, cx + rx * 1.12f, cy + ry * 1.12f)
        canvas.drawOval(rect, roadPaint)
        val line = if (dark) 0xB3FFFFFF.toInt() else Color.WHITE
        markPaint.color = line
        markPaint.strokeWidth = 2f * density
        markPaint.style = Paint.Style.STROKE
        canvas.drawOval(rect, markPaint)
        // The lane line inside the ring, dashed.
        markPaint.strokeWidth = 1.2f * density
        markPaint.pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * density, 6 * density), 0f)
        rect.set(cx - rx * .78f, cy - ry * .78f, cx + rx * .78f, cy + ry * .78f)
        canvas.drawOval(rect, markPaint)
        markPaint.pathEffect = null
        markPaint.style = Paint.Style.FILL_AND_STROKE
        // The island: grass with a kerb.
        roadPaint.color = if (dark) 0xFF1F3A2C.toInt() else 0xFF8CC79A.toInt()
        rect.set(cx - rx * .5f, cy - ry * .5f, cx + rx * .5f, cy + ry * .5f)
        canvas.drawOval(rect, roadPaint)
        markPaint.style = Paint.Style.STROKE
        markPaint.strokeWidth = 2f * density
        markPaint.color = if (dark) 0xFF5A6476.toInt() else Color.WHITE
        canvas.drawOval(rect, markPaint)
        markPaint.style = Paint.Style.FILL_AND_STROKE
        // The route: up the lane, round the ring at its middle, out along the exit.
        fun ring(angle: Double, scale: Float = .78f) =
            (cx + rx * scale * kotlin.math.cos(angle).toFloat()) to (cy - ry * scale * kotlin.math.sin(angle).toFloat())
        val exitAngle = 1.5 * Math.PI + exit.coerceIn(1, 4) * Math.PI / 2
        val points = ArrayList<Pair<Float, Float>>()
        val start = (entry - 3f).coerceAtLeast(0f)
        points += mid(at(start)) to at(start)
        points += ring(1.5 * Math.PI, 1.12f).let { (x, y) -> (x + rx * .1f) to y }
        var a = 1.5 * Math.PI + .25
        while (a < exitAngle) { points += ring(a); a += .12 }
        points += ring(exitAngle)
        val out = ring(exitAngle, 1.9f)
        points += out
        drawRouteBand(canvas, points, { y -> minOf(half(y) / 3f * .5f, ry * .32f).coerceAtLeast(1.5f * density) }, color)
        val before = points[points.size - 2]
        drawRouteHead(canvas, before.first, before.second, out.first, out.second, maxOf(5f * density, ry * .2f))
        // The exit's number in the island, and the distance under the ring.
        textPaint.typeface = Fonts.get(800)
        textPaint.textSize = maxOf(11f * density, ry * .42f).coerceAtMost(18f * density)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = if (dark) Color.WHITE else 0xFF1C3A26.toInt()
        canvas.drawText(exit.toString(), cx, cy + textPaint.textSize * .35f, textPaint)
        drawJunctionLabel(canvas, cx, cy - ry * 1.12f - 5 * density, real)
    }

    /** A speed camera beside the road: a red disc with its distance. */
    private fun drawCameraMark(canvas: Canvas, x: Float, y: Float, metres: Int) {
        arrowPaint.shader = null
        arrowPaint.color = 0xFFE5262E.toInt()
        canvas.drawCircle(x, y, 7 * density, arrowPaint)
        arrowPaint.color = Color.WHITE
        rect.set(x - 3.5f * density, y - 2.5f * density, x + 3.5f * density, y + 2.5f * density)
        canvas.drawRoundRect(rect, density, density, arrowPaint)
        textPaint.typeface = Fonts.get(700)
        textPaint.textSize = 9 * density
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = 0xFFE5262E.toInt()
        canvas.drawText("${(metres / 10) * 10} m", x + 10 * density, y + 3 * density, textPaint)
    }

    /**
     * Cabine: the speed as on a Tesla's screen: one large plain figure with nothing around it, « km/h » small and grey
     * under it, and the road's limit as its sign beside it. Red past the limit. In the middle of the card, or on the
     * right while the instruction holds the left.
     */
    private fun drawPlainSpeed(canvas: Canvas, figure: String, w: Float, over: Boolean, guiding: Boolean) {
        val x = if (guiding) w * .74f else w / 2f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Fonts.get(600)
        textPaint.letterSpacing = -.04f
        textPaint.textSize = (if (guiding) 48 else 66) * density
        // By day the pale red would wash out on the white card.
        textPaint.color = if (!over) ink else if (dark) alert else 0xFFD81E27.toInt()
        canvas.drawText(figure, x, (if (guiding) 46 else 60) * density, textPaint)
        textPaint.letterSpacing = 0f
        textPaint.textSize = 12 * density
        textPaint.color = ColorUtils.setAlphaComponent(ink, 0x99)
        canvas.drawText("km/h", x, (if (guiding) 62 else 77) * density, textPaint)
        limit?.let { value ->
            val r = 17 * density
            val sx = if (guiding) 8 * density + r else w - 10 * density - r
            val sy = if (guiding) 56 * density + r else 38 * density
            arrowPaint.shader = null
            arrowPaint.color = Color.WHITE
            canvas.drawCircle(sx, sy, r, arrowPaint)
            linePaint.color = 0xFFE5262E.toInt()
            linePaint.strokeWidth = r * .2f
            canvas.drawCircle(sx, sy, r * .9f, linePaint)
            textPaint.typeface = Fonts.get(800)
            textPaint.textSize = r * (if (value >= 100) .78f else .95f)
            textPaint.color = 0xFF111111.toInt()
            canvas.drawText(value.toString(), sx, sy + textPaint.textSize * .36f, textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
    }

    /** Cabine: « À l'arrêt » under the speed once stopped a few seconds, with the minutes after the first. */
    private fun drawStopped(canvas: Canvas, w: Float) {
        val fade = stoppedFade
        if (fade <= 0f || traffic != null) return
        val minutes = ((android.os.SystemClock.elapsedRealtime() - stoppedSince) / 60_000L).toInt()
        textPaint.typeface = Fonts.get(600)
        textPaint.textSize = 12 * density
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = ColorUtils.setAlphaComponent(ink, (0x99 * fade).toInt())
        canvas.drawText(if (minutes >= 1) "À l’arrêt · $minutes min" else "À l’arrêt", w / 2f, 98 * density, textPaint)
        textPaint.textAlign = Paint.Align.LEFT
    }

    /**
     * Studio: the car seen from above, nose up towards the route line: a blue body narrowing to the nose, the
     * windscreen, one long glass roof and the rear window, the mirrors, thin light bars front and back. The mirror on
     * the side of a close turn blinks amber.
     */
    private fun drawCarAbove(canvas: Canvas, cx: Float, bottom: Float, carW: Float, blink: Int = 0) {
        val half = carW / 2f
        val length = carW * 2.05f
        val top = bottom - length
        fun y(f: Float) = top + length * f
        // A soft shadow under the car.
        rect.set(cx - half * 1.25f, top + length * .02f, cx + half * 1.25f, bottom + length * .05f)
        carPaint.shader = radial(cx, top + length * .55f, length * .62f, if (dark) 0x66000000 else 0x30203A60, 0)
        canvas.drawOval(rect, carPaint)
        // The body: wider at the shoulders, the nose and the tail rounded.
        path.reset()
        path.moveTo(cx, y(0f))
        path.cubicTo(cx + half * .8f, y(0f), cx + half * .96f, y(.05f), cx + half * .97f, y(.16f))
        path.cubicTo(cx + half * 1.02f, y(.4f), cx + half * 1.02f, y(.7f), cx + half * .96f, y(.9f))
        path.cubicTo(cx + half * .92f, y(.99f), cx + half * .6f, y(1f), cx, y(1f))
        path.cubicTo(cx - half * .6f, y(1f), cx - half * .92f, y(.99f), cx - half * .96f, y(.9f))
        path.cubicTo(cx - half * 1.02f, y(.7f), cx - half * 1.02f, y(.4f), cx - half * .97f, y(.16f))
        path.cubicTo(cx - half * .96f, y(.05f), cx - half * .8f, y(0f), cx, y(0f))
        path.close()
        carPaint.shader = linear(cx - half, 0f, cx + half, 0f, 0xFF1F5FD6.toInt(), 0xFF1A49B0.toInt())
        canvas.drawPath(path, carPaint)
        // Light on the bonnet and along the spine.
        carPaint.shader = radial(cx - half * .2f, y(.2f), length * .35f, 0x55FFFFFF, 0x00FFFFFF)
        canvas.drawPath(path, carPaint)
        carPaint.shader = null
        // The glass: windscreen, the long roof, the rear window, dark and slightly blue.
        val glass = 0xFF0E1A2E.toInt()
        carPaint.color = glass
        path.reset()
        path.moveTo(cx - half * .74f, y(.34f))
        path.quadTo(cx, y(.25f), cx + half * .74f, y(.34f))
        path.lineTo(cx + half * .68f, y(.44f))
        path.quadTo(cx, y(.40f), cx - half * .68f, y(.44f))
        path.close()
        canvas.drawPath(path, carPaint)
        carPaint.color = 0xFF16294A.toInt()
        rect.set(cx - half * .64f, y(.46f), cx + half * .64f, y(.74f))
        canvas.drawRoundRect(rect, half * .3f, half * .3f, carPaint)
        carPaint.color = glass
        path.reset()
        path.moveTo(cx - half * .64f, y(.77f))
        path.quadTo(cx, y(.75f), cx + half * .64f, y(.77f))
        path.lineTo(cx + half * .7f, y(.85f))
        path.quadTo(cx, y(.88f), cx - half * .7f, y(.85f))
        path.close()
        canvas.drawPath(path, carPaint)
        // A sheen across the glass roof.
        carPaint.shader = linear(0f, y(.46f), 0f, y(.74f), 0x40FFFFFF, 0x00FFFFFF)
        rect.set(cx - half * .64f, y(.46f), cx + half * .64f, y(.74f))
        canvas.drawRoundRect(rect, half * .3f, half * .3f, carPaint)
        carPaint.shader = null
        // The mirrors, the one on the side of the turn blinking.
        for (side in intArrayOf(-1, 1)) {
            carPaint.color = if (blink == side) 0xFFFFB020.toInt() else 0xFF1A49B0.toInt()
            rect.set(cx + side * half * .96f - half * .18f, y(.33f), cx + side * half * .96f + half * .18f, y(.38f))
            canvas.drawOval(rect, carPaint)
        }
        // At night in the Cabine, the headlights' beams on the road ahead.
        if (vehicle && dark) {
            carPaint.shader = linear(0f, y(0f) - length * .9f, 0f, y(0f), 0x00FFF4D6, 0x40FFF4D6)
            path.reset()
            path.moveTo(cx - half * .7f, y(.02f))
            path.lineTo(cx - half * 1.5f, y(0f) - length * .9f)
            path.lineTo(cx + half * 1.5f, y(0f) - length * .9f)
            path.lineTo(cx + half * .7f, y(.02f))
            path.close()
            canvas.drawPath(path, carPaint)
            carPaint.shader = null
        }
        // Braking: a red glow behind the tail.
        if (vehicle && braking && shown > 3f) {
            carPaint.shader = radial(cx, y(1f), half * 1.4f, 0x88FF2020.toInt(), 0x00FF2020)
            rect.set(cx - half * 1.4f, y(1f) - half * .6f, cx + half * 1.4f, y(1f) + half * .9f)
            canvas.drawOval(rect, carPaint)
            carPaint.shader = null
        }
        // Thin light bars: white at the nose, red at the tail.
        carPaint.color = if (dark) 0xFFFFFFFF.toInt() else 0xE6FFFFFF.toInt()
        rect.set(cx - half * .7f, y(.035f), cx + half * .7f, y(.035f) + 1.6f * density)
        canvas.drawRoundRect(rect, density, density, carPaint)
        carPaint.color = if (vehicle && braking && shown > 3f) 0xFFFF1A1A.toInt() else 0xFFFF3B3B.toInt()
        val tail = if (vehicle && braking && shown > 3f) 3f * density else 1.6f * density
        rect.set(cx - half * .78f, y(.965f) - tail, cx + half * .78f, y(.965f))
        canvas.drawRoundRect(rect, density, density, carPaint)
    }

    /**
     * Cabine: the car from behind and a little above, low and wide like a recent electric saloon: glass roof and rear
     * window in one dark sweep, a short boot, broad hips over the wheels, one thin light bar across the whole tail
     * (brighter when braking, amber at the end on the side of a turn), and a dark diffuser. No badge.
     */
    private fun drawCarRear(canvas: Canvas, cx: Float, bottom: Float, carW: Float, blink: Int = 0) {
        val u = carW
        fun x(f: Float) = cx + u * f
        fun y(f: Float) = bottom - u * f
        // At night, the headlights on the road ahead.
        if (dark) {
            carPaint.shader = linear(0f, y(1.6f), 0f, y(.7f), 0x00FFF4D6, 0x33FFF4D6)
            path.reset()
            path.moveTo(x(-.3f), y(.62f)); path.lineTo(x(-.55f), y(1.6f)); path.lineTo(x(.55f), y(1.6f)); path.lineTo(x(.3f), y(.62f))
            path.close()
            canvas.drawPath(path, carPaint)
        }
        // The shadow, then the tyres showing under the hips.
        carPaint.shader = radial(cx, bottom, u * .7f, 0x99000000.toInt(), 0)
        rect.set(x(-.62f), y(.08f), x(.62f), y(-.1f))
        canvas.drawOval(rect, carPaint)
        carPaint.shader = null
        carPaint.color = 0xFF0B0E13.toInt()
        for (side in floatArrayOf(-1f, 1f)) {
            rect.set(x(side * .44f - .075f), y(.13f), x(side * .44f + .075f), y(0f))
            canvas.drawRoundRect(rect, u * .03f, u * .03f, carPaint)
        }
        // The body: wide at the hips, narrowing to the shoulders.
        val body = bodyColor
        // Low and wide: the hips swell over the wheels, the boot deck narrows to the glass.
        path.reset()
        path.moveTo(x(-.46f), y(.05f))
        path.cubicTo(x(-.55f), y(.1f), x(-.55f), y(.28f), x(-.49f), y(.34f))
        path.cubicTo(x(-.44f), y(.4f), x(-.4f), y(.42f), x(-.36f), y(.43f))
        path.lineTo(x(.36f), y(.43f))
        path.cubicTo(x(.4f), y(.42f), x(.44f), y(.4f), x(.49f), y(.34f))
        path.cubicTo(x(.55f), y(.28f), x(.55f), y(.1f), x(.46f), y(.05f))
        path.close()
        carPaint.shader = linear(0f, y(.43f), 0f, y(.04f), shadeKeep(body, .22f), shadeKeep(body, -.32f))
        canvas.drawPath(path, carPaint)
        // The light along the shoulders, where the boot deck turns down to the tail.
        carPaint.shader = linear(0f, y(.43f), 0f, y(.34f), 0x59FFFFFF, 0x00FFFFFF)
        rect.set(x(-.44f), y(.43f), x(.44f), y(.35f))
        canvas.drawRoundRect(rect, u * .06f, u * .06f, carPaint)
        carPaint.shader = null
        // The glass: a low dome, the rear window running into the glass roof.
        path.reset()
        path.moveTo(x(-.37f), y(.425f))
        path.cubicTo(x(-.35f), y(.54f), x(-.27f), y(.63f), x(-.15f), y(.65f))
        path.lineTo(x(.15f), y(.65f))
        path.cubicTo(x(.27f), y(.63f), x(.35f), y(.54f), x(.37f), y(.425f))
        path.close()
        carPaint.shader = linear(0f, y(.65f), 0f, y(.43f), 0xFF33405A.toInt(), 0xFF090C14.toInt())
        canvas.drawPath(path, carPaint)
        // A reflection sweeping across the glass.
        carPaint.shader = linear(x(-.3f), 0f, x(.25f), 0f, 0x00FFFFFF, 0x38FFFFFF)
        path.reset()
        path.moveTo(x(-.24f), y(.6f)); path.lineTo(x(.1f), y(.62f)); path.lineTo(x(.02f), y(.57f)); path.lineTo(x(-.28f), y(.55f))
        path.close()
        canvas.drawPath(path, carPaint)
        carPaint.shader = null
        // The light bar across the whole tail, with its glow.
        val braking = this.braking && shown > 3f
        val bar = if (braking) 0xFFFF2A2A.toInt() else 0xFFE0323A.toInt()
        carPaint.shader = linear(0f, y(.42f), 0f, y(.3f), ColorUtils.setAlphaComponent(bar, if (braking) 0x88 else 0x44), 0)
        rect.set(x(-.52f), y(.36f), x(.52f), y(.24f))
        canvas.drawRect(rect, carPaint)
        carPaint.shader = null
        carPaint.color = bar
        rect.set(x(-.48f), y(.32f), x(.48f), y(.32f) + (if (braking) 3.2f else 2.2f) * density)
        canvas.drawRoundRect(rect, density, density, carPaint)
        if (blink != 0) {
            carPaint.color = 0xFFFFB020.toInt()
            val from = if (blink < 0) -.48f else .32f
            rect.set(x(from), y(.32f), x(from + .16f), y(.32f) + 2.6f * density)
            canvas.drawRoundRect(rect, density, density, carPaint)
        }
        // The diffuser between the wheels.
        carPaint.color = 0xE6101318.toInt()
        rect.set(x(-.3f), y(.11f), x(.3f), y(.05f))
        canvas.drawRoundRect(rect, u * .02f, u * .02f, carPaint)
    }

    /** [color] lighter (positive [amount]) or darker (negative), keeping its alpha. */
    private fun shadeKeep(color: Int, amount: Float): Int =
        if (amount >= 0) ColorUtils.blendARGB(color, Color.WHITE, amount) else ColorUtils.blendARGB(color, Color.BLACK, -amount)

    /**
     * The car from behind, drawn low and wide like a recent saloon: a glass roof flowing into the rear window, broad
     * shoulders, one thin light bar across the whole tail with the driver's emblem under it, a clean boot, and a dark
     * diffuser with two reflectors. The light bar brightens on braking; its end blinks amber on the side of a turn.
     */
    private fun drawCar(canvas: Canvas, cx: Float, bottom: Float, carW: Float, blink: Int = 0) {
        val u = carW
        val v = carW * .56f
        val top = bottom - v
        fun x(f: Float) = cx + u * f
        fun y(f: Float) = top + v * f
        // At night, the headlights' beam on the road ahead.
        if (dark) {
            carPaint.shader = linear(0f, top - v * .9f, 0f, top + v * .3f, 0x00FFF4D6, 0x38FFF4D6)
            path.reset()
            path.moveTo(cx - u * .34f, top + v * .3f)
            path.lineTo(cx - u * .62f, top - v * .9f)
            path.lineTo(cx + u * .62f, top - v * .9f)
            path.lineTo(cx + u * .34f, top + v * .3f)
            path.close()
            canvas.drawPath(path, carPaint)
        }
        // A soft shadow on the road, then the tyres.
        carPaint.shader = radial(cx, bottom, u * .78f, 0xB0000000.toInt(), 0)
        rect.set(x(-.78f), bottom - v * .2f, x(.78f), bottom + v * .2f)
        canvas.drawOval(rect, carPaint)
        carPaint.shader = null
        carPaint.color = 0xFF05070A.toInt()
        rect.set(x(-.49f), y(.76f), x(-.34f), bottom + v * .03f)
        canvas.drawRoundRect(rect, v * .06f, v * .06f, carPaint)
        rect.set(x(.34f), y(.76f), x(.49f), bottom + v * .03f)
        canvas.drawRoundRect(rect, v * .06f, v * .06f, carPaint)
        // Slim door mirrors.
        carPaint.color = ColorUtils.blendARGB(bodyColor, Color.BLACK, .45f)
        rect.set(x(-.555f), y(.34f), x(-.455f), y(.41f))
        canvas.drawRoundRect(rect, v * .03f, v * .03f, carPaint)
        rect.set(x(.455f), y(.34f), x(.555f), y(.41f))
        canvas.drawRoundRect(rect, v * .03f, v * .03f, carPaint)
        // The cabin: one dark glass shape from the roof down to the boot, with a thin body-colour pillar line.
        carPaint.color = Color.WHITE
        val body = linear(0f, top, 0f, bottom, ColorUtils.blendARGB(bodyColor, Color.WHITE, .18f),
            ColorUtils.blendARGB(bodyColor, Color.BLACK, .3f))
        carPaint.shader = body
        path.reset()
        path.moveTo(x(-.43f), y(.44f))
        path.cubicTo(x(-.38f), y(.16f), x(-.3f), y(.01f), x(-.2f), y(0f))
        path.lineTo(x(.2f), y(0f))
        path.cubicTo(x(.3f), y(.01f), x(.38f), y(.16f), x(.43f), y(.44f))
        path.close()
        canvas.drawPath(path, carPaint)
        carPaint.shader = linear(0f, y(.03f), 0f, y(.42f), 0xFF3A4860.toInt(), 0xFF080C14.toInt())
        path.reset()
        path.moveTo(x(-.385f), y(.41f))
        path.cubicTo(x(-.34f), y(.17f), x(-.28f), y(.05f), x(-.19f), y(.04f))
        path.lineTo(x(.19f), y(.04f))
        path.cubicTo(x(.28f), y(.05f), x(.34f), y(.17f), x(.385f), y(.41f))
        path.close()
        canvas.drawPath(path, carPaint)
        // A streak of light across the glass.
        carPaint.shader = null
        carPaint.color = 0x24FFFFFF
        path.reset()
        path.moveTo(x(-.3f), y(.13f))
        path.lineTo(x(-.12f), y(.07f))
        path.lineTo(x(.02f), y(.07f))
        path.lineTo(x(-.2f), y(.2f))
        path.close()
        canvas.drawPath(path, carPaint)
        // The body: broad shoulders, tucked in towards the road.
        carPaint.color = Color.WHITE // full opacity again after the translucent streak
        carPaint.shader = body
        path.reset()
        path.moveTo(x(-.46f), y(.4f))
        path.quadTo(x(-.53f), y(.42f), x(-.53f), y(.54f))
        path.lineTo(x(-.5f), y(.84f))
        path.quadTo(x(-.49f), y(.92f), x(-.41f), y(.92f))
        path.lineTo(x(.41f), y(.92f))
        path.quadTo(x(.49f), y(.92f), x(.5f), y(.84f))
        path.lineTo(x(.53f), y(.54f))
        path.quadTo(x(.53f), y(.42f), x(.46f), y(.4f))
        path.close()
        canvas.drawPath(path, carPaint)
        carPaint.shader = null
        // A highlight along the shoulder line.
        stroke(0x59FFFFFF, 1f)
        canvas.drawLine(x(-.44f), y(.425f), x(.44f), y(.425f), outline)
        // The light bar: a glow behind it, then one thin line across the tail, thicker at its ends.
        val braked = braking
        carPaint.color = if (braked) 0x80FF1E1E.toInt() else 0x2EFF1E1E
        rect.set(x(-.56f), y(.475f), x(.56f), y(.6f))
        canvas.drawRoundRect(rect, v * .1f, v * .1f, carPaint)
        val red = if (braked) 0xFFFF3030.toInt() else 0xFFDA2A32.toInt()
        carPaint.color = red
        rect.set(x(-.5f), y(.515f), x(.5f), y(.555f))
        canvas.drawRoundRect(rect, v * .02f, v * .02f, carPaint)
        for (side in SIDES) {
            carPaint.color = if (blink != 0 && side == blink.toFloat()) 0xFFFFB020.toInt() else red
            path.reset()
            path.moveTo(x(side * .525f), y(.47f))
            path.lineTo(x(side * .3f), y(.515f))
            path.lineTo(x(side * .3f), y(.555f))
            path.lineTo(x(side * .52f), y(.6f))
            path.close()
            canvas.drawPath(path, carPaint)
        }
        // A bright core along the bar.
        stroke(if (braked) 0xFFFFE0E0.toInt() else 0xB3FFB0B0.toInt(), .8f)
        canvas.drawLine(x(-.47f), y(.535f), x(.47f), y(.535f), outline)
        // The plate, set low, then the diffuser with its reflectors.
        carPaint.color = 0xFFEDF0F4.toInt()
        rect.set(x(-.12f), y(.68f), x(.12f), y(.775f))
        canvas.drawRoundRect(rect, v * .02f, v * .02f, carPaint)
        carPaint.color = 0xFF12161C.toInt()
        path.reset()
        path.moveTo(x(-.47f), y(.82f))
        path.lineTo(x(.47f), y(.82f))
        path.lineTo(x(.43f), y(.95f))
        path.lineTo(x(-.43f), y(.95f))
        path.close()
        canvas.drawPath(path, carPaint)
        carPaint.color = 0xFFB0222A.toInt()
        rect.set(x(-.41f), y(.845f), x(-.31f), y(.87f))
        canvas.drawRoundRect(rect, v * .01f, v * .01f, carPaint)
        rect.set(x(.31f), y(.845f), x(.41f), y(.87f))
        canvas.drawRoundRect(rect, v * .01f, v * .01f, carPaint)
        // The driver's emblem on the boot, under the light bar.
        badge?.let { original ->
            val logo = fitted(original, v * .11f, u * .14f)
            val wide = logo.width.toFloat()
            val tall = logo.height.toFloat()
            rect.set(cx - wide / 2, y(.575f), cx + wide / 2, y(.575f) + tall)
            canvas.drawBitmap(logo, null, rect, badgePaint)
        }
    }

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private fun stroke(color: Int, widthDp: Float) {
        outline.color = color
        outline.strokeWidth = widthDp * density
    }

    // Each badge shrunk once to the size it is drawn at, so its edges stay clean.
    private val fittedCache = HashMap<android.graphics.Bitmap, android.graphics.Bitmap>()

    private fun fitted(source: android.graphics.Bitmap, maxHeight: Float, maxWidth: Float): android.graphics.Bitmap {
        val height = minOf(maxHeight, maxWidth * source.height / source.width.coerceAtLeast(1)).roundToInt().coerceAtLeast(1)
        fittedCache[source]?.takeIf { it.height == height }?.let { return it }
        return CarLogo.fit(source, height).also { fittedCache[source] = it }
    }

    private companion object {
        /** How far ahead a junction is drawn on the Cabine's road: it slides down towards the car as it comes. */
        const val JUNCTION_METERS = 200
        /** Half the width of a side road, in metres along the road. */
        const val SIDE_ROAD_HALF = 5f
        /** How much nearer than real a junction is drawn. */
        const val JUNCTION_SCALE = .3f
        /** From the entry of a roundabout to its middle, in metres. */
        const val RING_METERS = 16f
        // A turn is drawn on the road within this distance; the countdown bar fills over the second one.
        const val FADE_S = .45f
        const val NEAR_M = 400
        const val FAR_M = 500
        val LANES = floatArrayOf(-1f / 3f, 1f / 3f)
        val SIDES = floatArrayOf(-1f, 1f)
        val DISTANCE_MARKS = listOf(1000 to "1 km", 2000 to "2 km", 3000 to "3 km")
    }
}

/**
 * The trip from A (where the guidance started) to B, kept outside the view and in the preferences: the home screen
 * rebuilt on the way back from Maps, or the app restarted by Android, carries on the same line instead of starting
 * it again where the car is. The longest distance left seen is the route's length.
 */
internal object TripRoute {
    private const val PREFS = "trip_route"
    /** Without news of the guidance for this long, the next one is a new trip. */
    private const val FORGET_MS = 20 * 60_000L
    /** A distance left this much longer than the route: a new destination. */
    private const val LONGER_M = 300

    var meters = 0
        private set
    /** Where along the route (0 at A, 1 at B) each traffic colour of Google Maps began; null = no colour given. */
    val stretches = ArrayList<Pair<Float, Flow?>>()
    private var lastSeen = 0L
    private var restored = false

    fun seen(context: Context, left: Int, flow: Flow?, now: Long = System.currentTimeMillis()) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!restored) {
            restored = true
            meters = prefs.getInt("meters", 0)
            lastSeen = prefs.getLong("seen", 0L)
        }
        val fresh = now - lastSeen < FORGET_MS
        if (!fresh || left > meters + LONGER_M) { meters = left; stretches.clear() }
        else if (left > meters) meters = left
        lastSeen = now
        // Each change of Google Maps' traffic colour starts a new stretch of the bar where the car is now, so
        // the part already driven keeps the colours Maps gave along the way.
        val at = if (meters > 0) 1f - left / meters.toFloat() else 0f
        if (stretches.isEmpty() || stretches.last().second != flow) stretches += at to flow
        prefs.edit().putInt("meters", meters).putLong("seen", now).apply()
    }

    /** The guidance stopped: the next one starts a new line from A. */
    fun end(context: Context) {
        restored = true
        meters = 0
        lastSeen = 0L
        stretches.clear()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
