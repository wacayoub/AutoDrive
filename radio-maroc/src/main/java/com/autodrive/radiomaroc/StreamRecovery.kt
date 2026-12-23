package com.autodrive.radiomaroc

import androidx.media3.common.PlaybackException

/** What to do when a stream breaks, kept free of the player so each case can be tested. */
internal object StreamRecovery {
    enum class Action {
        /** The next surah: this one does not exist on the server. */
        SKIP,
        /** Back to the live edge at once. */
        REJOIN,
        /** The same place again, after [delayMs]. */
        RETRY,
        /** Android says there is no network: its return starts the stream again. */
        WAIT,
        STOP,
    }

    // About ten minutes of attempts for a station that never played; one that did is tried on every minute.
    const val MAX_ATTEMPTS = 24
    private const val FIRST_DELAY_MS = 2_000L
    private const val MAX_DELAY_MS = 30_000L
    private const val LATE_DELAY_MS = 60_000L

    fun decide(errorCode: Int, httpStatus: Int?, hasNext: Boolean, offline: Boolean, attempt: Int, played: Boolean): Action = when {
        hasNext && (errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND || httpStatus == 404 || httpStatus == 410) -> Action.SKIP
        errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> Action.REJOIN
        offline -> Action.WAIT
        !isRetryable(errorCode) || (attempt >= MAX_ATTEMPTS && !played) -> Action.STOP
        else -> Action.RETRY
    }

    fun delayMs(attempt: Int): Long = if (attempt >= MAX_ATTEMPTS) LATE_DELAY_MS
        else (FIRST_DELAY_MS shl attempt.coerceAtMost(4)).coerceAtMost(MAX_DELAY_MS)

    // While offline, HLS segments surface as generic IO errors, not only connection ones.
    fun isRetryable(errorCode: Int): Boolean = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_UNSPECIFIED -> true
        else -> false
    }
}
