package com.incardrive.home

/** A stretch of the road ahead, in metres from the car, and how it flows. */
internal data class FlowStretch(val from: Int, val to: Int, val flow: Flow)

/**
 * The traffic the car itself feels: its own speed over the last minute and a half against the road's posted limit.
 * Google Maps keeps the red of its route line to itself, so this and the colour Maps gives its time left are what
 * colour the « Route » card. Nothing leaves the head unit.
 */
internal object TrafficAhead {
    /** The road drawn ahead on the « Route » card, and the stretch a crawl is shown over. */
    const val FAR_METERS = 3500
    private const val OWN_METERS = 500
    private const val OWN_WINDOW_MS = 90_000L
    private const val OWN_MIN_MS = 60_000L
    const val OWN_MIN_FREE = 70

    // Replaced by the unit tests, which play the clock.
    internal var clock: () -> Long = System::currentTimeMillis

    data class Reading(val flow: Flow, val speed: Int)

    private val samples = ArrayDeque<Pair<Long, Int>>()

    /** What the car's own speed says, null when it says nothing (too short, a town street, or moving freely). */
    var ownReading: Reading? = null
        private set

    val flowStretches: List<FlowStretch>
        get() = ownReading?.let { listOf(FlowStretch(0, OWN_METERS, it.flow)) }.orEmpty()

    /** Told on the main thread when [ownReading] changes. */
    var changed: (() -> Unit)? = null

    /**
     * Each GPS fix with the car's speed and the road's posted limit. Only on roads limited at [OWN_MIN_FREE] km/h or
     * more, where a long crawl is a jam and not a red light.
     */
    fun drive(kmh: Int?, limit: Int?) {
        val now = clock()
        if (kmh == null) {
            samples.clear()
            set(null)
            return
        }
        samples.addLast(now to kmh)
        while (samples.first().first < now - OWN_WINDOW_MS) samples.removeFirst()
        val long = now - samples.first().first >= OWN_MIN_MS && samples.size >= 20
        set(if (limit == null || limit < OWN_MIN_FREE || !long) null else {
            val average = samples.sumOf { it.second } / samples.size
            val ratio = average.toDouble() / limit
            when {
                ratio < .4 -> Reading(Flow.JAM, average)
                ratio < .75 -> Reading(Flow.SLOW, average)
                else -> null
            }
        })
    }

    private fun set(next: Reading?) {
        if (ownReading == next) return
        ownReading = next
        changed?.invoke()
    }

    /** Back to the start, for the unit tests. */
    internal fun reset() {
        samples.clear()
        ownReading = null
    }

    fun worst(flows: List<Flow?>): Flow? = flows.filterNotNull().maxByOrNull { it.ordinal }

    /** In words for the « Route » card: « Bouchon · 18 km/h »; nothing while the road is free. */
    fun label(reading: Reading?): String? = reading?.let {
        (if (it.flow == Flow.JAM) "Bouchon" else "Ralenti") + " · ${it.speed} km/h"
    }
}
