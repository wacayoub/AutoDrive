package com.incardrive.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/** The thin progress line of the Cabine player: a rounded track and the part already played. */
internal class MediaTrack(context: Context, private val back: Int, private val fill: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** How much is played, 0 to 1. */
    var fraction = 0f
        set(value) { val next = value.coerceIn(0f, 1f); if (next != field) { field = next; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        paint.color = back
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, paint)
        if (fraction <= 0f) return
        paint.color = fill
        canvas.drawRoundRect(0f, 0f, maxOf(width * fraction, height.toFloat()), height.toFloat(), r, r, paint)
    }

    companion object {
        /** « 3:07 », or « 1:02:07 » past an hour. */
        fun time(ms: Long): String {
            val seconds = (ms / 1000).coerceAtLeast(0)
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            return if (h > 0) String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.ROOT, "%d:%02d", m, s)
        }
    }
}
