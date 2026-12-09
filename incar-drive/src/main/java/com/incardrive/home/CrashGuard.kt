package com.incardrive.home

import android.content.Context
import android.os.SystemClock
import java.io.File

/**
 * Keeps the last crash of Incar Drive in its own files (nothing is sent anywhere), so that Réglages › Système can
 * show it, and tells the next start when the previous one crashed early: the home screen then starts without the
 * optional parts (the hosted widgets) instead of crashing again at every start.
 */
internal object CrashGuard {
    private const val FILE = "last-crash.txt"
    private const val EARLY_MS = 60_000L
    private var startedAt = 0L

    fun install(context: Context, version: String) {
        startedAt = SystemClock.elapsedRealtime()
        val file = File(context.filesDir, FILE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val early = SystemClock.elapsedRealtime() - startedAt < EARLY_MS
                file.writeText(buildString {
                    append(if (early) "early\n" else "late\n")
                    append(java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(java.util.Date()))
                    append(" · version ").append(version).append('\n')
                    append(error.stackTraceToString().take(6000))
                })
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The last crash, for the settings, or null. */
    fun last(context: Context): String? = runCatching {
        File(context.filesDir, FILE).takeIf { it.exists() }?.readText()?.substringAfter('\n')
    }.getOrNull()

    /** True once when the previous run crashed within its first minute; that mark is then cleared. */
    fun crashedEarly(context: Context): Boolean = runCatching {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return false
        val text = file.readText()
        if (!text.startsWith("early\n")) return false
        file.writeText("seen\n" + text.substringAfter('\n'))
        true
    }.getOrDefault(false)

    fun clear(context: Context) { runCatching { File(context.filesDir, FILE).delete() } }
}
