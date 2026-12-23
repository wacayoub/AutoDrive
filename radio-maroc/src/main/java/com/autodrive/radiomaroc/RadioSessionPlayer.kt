package com.autodrive.radiomaroc

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

@OptIn(UnstableApi::class)
internal class RadioSessionPlayer(
    private val engine: Player,
    private val canChangeStation: () -> Boolean,
    private val changeStation: (Int) -> Unit,
    private val snrt: () -> SnrtWebPlayer.State,
    private val resumeSnrt: () -> Unit,
    /** The stream broke and comes back by itself: shown as loading, not as an error to act on. */
    private val recovering: () -> Boolean,
) : ForwardingSimpleBasePlayer(engine) {
    private var presentation: Pair<String, MediaMetadata>? = null

    fun present(mediaId: String?, metadata: MediaMetadata?) {
        val update = if (mediaId != null && metadata != null) mediaId to metadata else null
        if (presentation == update) return
        presentation = update
        invalidateState()
    }

    override fun getState(): State {
        val state = super.getState()
        val commands = state.availableCommands.buildUpon()
        val canSkip = canChangeStation()
        for (command in stationCommands) {
            if (canSkip) commands.add(command) else commands.remove(command)
        }
        return state.buildUpon().setAvailableCommands(commands.build()).apply {
            presentation?.takeIf { it.first == engine.currentMediaItem?.mediaId }?.let {
                setPlaylist(state.timeline, state.currentTracks, it.second)
            }
            if (recovering()) setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
            // An SNRT national radio plays in its official web player: its state is the one shown.
            if (isSnrt()) {
                setIsLoading(false)
                when (snrt()) {
                    SnrtWebPlayer.State.PLAYING -> setPlaybackState(Player.STATE_READY).setPlayerError(null)
                    SnrtWebPlayer.State.CONNECTING -> setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
                    SnrtWebPlayer.State.PAUSED -> {
                        setPlaybackState(Player.STATE_READY).setPlayerError(null)
                        // Paused by the page itself: a call or another app took the sound.
                        if (engine.playWhenReady) setPlaybackSuppressionReason(
                            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS)
                    }
                    SnrtWebPlayer.State.FAILED -> setPlaybackState(Player.STATE_IDLE).setPlayerError(PlaybackException(
                        "Lecteur SNRT Live indisponible", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
                    SnrtWebPlayer.State.IDLE -> setPlaybackState(if (engine.playWhenReady) Player.STATE_BUFFERING
                        else Player.STATE_IDLE).setPlayerError(null)
                }
            }
        }.build()
    }

    /** The stations to step through, the SNRT web player or the recovery changed. */
    fun refresh() = invalidateState()

    private fun isSnrt() = SnrtWebPlayer.pageOf(engine.currentMediaItem?.mediaId) != null

    override fun handlePrepare(): ListenableFuture<*> {
        // The SNRT refuses its stream outside its own player: the engine does not fetch it, the web player plays.
        if (isSnrt()) {
            if (engine.playWhenReady) resumeSnrt()
            return Futures.immediateVoidFuture()
        }
        return super.handlePrepare()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val done = super.handleSetPlayWhenReady(playWhenReady)
        // Play again after the page gave up or was paused by a call: the engine sees no change, the page must.
        if (playWhenReady && isSnrt()) resumeSnrt()
        return done
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        // A playing engine would start fetching the SNRT stream before the web player takes over.
        if (SnrtWebPlayer.pageOf(mediaItems.firstOrNull()?.mediaId) != null) engine.stop()
        return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (seekCommand !in stationCommands) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        val previous = seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS ||
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        changeStation(if (previous) -1 else 1)
        return Futures.immediateVoidFuture()
    }

    private companion object {
        val stationCommands = intArrayOf(
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
        )
    }
}
