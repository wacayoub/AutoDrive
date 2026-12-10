package com.autodrive.radiomaroc

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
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
            // An SNRT national radio plays in its official web player: its state is the one shown.
            if (SnrtWebPlayer.pageOf(engine.currentMediaItem?.mediaId) != null) {
                setIsLoading(false)
                when (snrt()) {
                    SnrtWebPlayer.State.PLAYING -> setPlaybackState(Player.STATE_READY).setPlayerError(null)
                    SnrtWebPlayer.State.CONNECTING -> setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
                    SnrtWebPlayer.State.PAUSED -> setPlaybackState(Player.STATE_READY).setPlayerError(null)
                    SnrtWebPlayer.State.FAILED -> setPlaybackState(Player.STATE_IDLE).setPlayerError(PlaybackException(
                        "Lecteur SNRT Live indisponible", null, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
                    SnrtWebPlayer.State.IDLE -> setPlaybackState(if (engine.playWhenReady) Player.STATE_BUFFERING
                        else Player.STATE_IDLE).setPlayerError(null)
                }
            }
        }.build()
    }

    fun refreshStationCommands() = invalidateState()

    /** The SNRT web player changed state. */
    fun refreshSnrt() = invalidateState()

    override fun handlePrepare(): ListenableFuture<*> {
        // The SNRT refuses its stream outside its own player: the engine does not fetch it, the web player plays.
        if (SnrtWebPlayer.pageOf(engine.currentMediaItem?.mediaId) != null) return Futures.immediateVoidFuture()
        return super.handlePrepare()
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
