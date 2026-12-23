package com.incardrive.home

/**
 * Time at the wheel since the last real break: a stop of [BREAK_MS] or more starts the count again. After [DRIVE_MS]
 * of driving, [check] answers true once, then again every [REPEAT_MS] while the drive goes on without a break.
 * Fed with the GPS speed only; nothing is read from the car.
 */
internal class FatigueWatch {
    private var driveStart = NONE
    private var stoppedAt = NONE
    private var lastAlert = NONE
    private var lastCheck = NONE

    /** Driving time so far, in ms (0 before the car moves). */
    fun drivingMs(now: Long): Long = if (driveStart == NONE) 0 else now - driveStart

    /** Called with each GPS speed; true when a break should be suggested now. */
    fun check(now: Long, kmh: Int?): Boolean {
        // Nothing heard for that long: the head unit slept, parked.
        if (lastCheck != NONE && now - lastCheck >= BREAK_MS) { driveStart = NONE; lastAlert = NONE; stoppedAt = NONE }
        lastCheck = now
        val moving = (kmh ?: 0) >= TripMeter.MOVING_KMH
        if (!moving) {
            if (stoppedAt == NONE) stoppedAt = now
            if (driveStart != NONE && now - stoppedAt >= BREAK_MS) { driveStart = NONE; lastAlert = NONE }
            return false
        }
        stoppedAt = NONE
        if (driveStart == NONE) driveStart = now
        if (now - driveStart < DRIVE_MS) return false
        if (lastAlert != NONE && now - lastAlert < REPEAT_MS) return false
        lastAlert = now
        return true
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        const val DRIVE_MS = 2 * 3_600_000L
        const val BREAK_MS = 15 * 60_000L
        const val REPEAT_MS = 30 * 60_000L
    }
}
