package com.autodrive.radiomaroc

import androidx.media3.common.PlaybackException
import com.autodrive.radiomaroc.StreamRecovery.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamRecoveryTest {
    private fun decide(code: Int, http: Int? = null, next: Boolean = false, offline: Boolean = false, attempt: Int = 0,
        played: Boolean = true) = StreamRecovery.decide(code, http, next, offline, attempt, played)

    @Test fun aWeakNetworkNeverSkipsASurah() {
        for (attempt in 0..60) {
            assertEquals(Action.RETRY, decide(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, next = true, attempt = attempt))
        }
        assertEquals(Action.RETRY, decide(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 503, next = true))
    }

    @Test fun aMissingSurahIsSkipped() {
        assertEquals(Action.SKIP, decide(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404, next = true))
        assertEquals(Action.RETRY, decide(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404))
    }

    @Test fun aStationThatPlayedIsTriedOnAndOneThatNeverDidIsNot() {
        val code = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        assertEquals(Action.RETRY, decide(code, attempt = 24))
        assertEquals(Action.STOP, decide(code, attempt = 24, played = false))
        assertEquals(Action.WAIT, decide(code, offline = true))
        assertEquals(Action.STOP, decide(PlaybackException.ERROR_CODE_DECODING_FAILED))
    }

    @Test fun delaysGrow() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (0..5).map(StreamRecovery::delayMs))
        assertEquals(60_000L, StreamRecovery.delayMs(24))
    }

    @Test fun aRecitationGoesOnWhereItWasLeft() {
        val hazza = Mushaf.recitations.first { it.missing.size > 10 }
        val number = hazza.surahs[4]
        assertEquals(4 to 61_000L, Mushaf.place(hazza, "$number;61000"))
        assertEquals(0 to 0L, Mushaf.place(hazza, "${hazza.missing.first()};61000"))
        assertEquals(0 to 0L, Mushaf.place(hazza, null))
        assertEquals(0 to 0L, Mushaf.place(hazza, "x"))
    }
}
