package com.incardrive.home

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock

internal data class MediaState(
    val title: String? = null,
    val subtitle: String? = null,
    val artwork: Bitmap? = null,
    val status: String,
    val actions: Long = 0,
    val playing: Boolean = false,
    val durationMs: Long = 0,
    val positionMs: Long = -1,
    val favorites: List<Pair<String, String>> = emptyList(),
    /** Package of the app that plays, so the home screen can open it. */
    val source: String? = null,
    /** The app's own id for what plays (Radio Maroc & Coran: the station), to ask for it again. */
    val mediaId: String? = null,
    /** What the station airs now, as Radio Maroc & Coran shares it: the programme, its hours and where it comes from. */
    val programme: String? = null,
    val programmeHours: String? = null,
    val programmeSource: String? = null,
) {
    fun supports(action: Long) = actions and action != 0L
}

internal class MediaSessions(context: Context, private val changed: () -> Unit) {
    private val manager = context.getSystemService(MediaSessionManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val listenerComponent = ComponentName(context, MediaAccessService::class.java)
    private var controller: MediaController? = null
    private var available: List<MediaController> = emptyList()
    private var packageName: String? = null
    private var observing = false
    /** Follow whichever app plays now (the home screen) instead of the one chosen with [select]. */
    var followActive = false
    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = changed()
        override fun onMetadataChanged(metadata: MediaMetadata?) = changed()
        override fun onExtrasChanged(extras: android.os.Bundle?) = changed()
        override fun onSessionDestroyed() {
            available = available.filterNot { it.sessionToken == controller?.sessionToken }
            connect()
            changed()
        }
    }
    private val listener = MediaSessionManager.OnActiveSessionsChangedListener {
        available = it.orEmpty()
        connect()
        changed()
    }

    /** Every media session Android lists now, for resuming one app's playback. */
    fun live(): List<MediaController> = available

    fun hasAccess() = notifications.isNotificationListenerAccessGranted(listenerComponent)

    fun start() {
        if (observing || !hasAccess()) return
        try {
            manager.addOnActiveSessionsChangedListener(listener, listenerComponent)
            observing = true
            available = manager.getActiveSessions(listenerComponent)
            connect()
        } catch (_: SecurityException) {
            stop()
        }
    }

    fun stop() {
        if (observing) manager.removeOnActiveSessionsChangedListener(listener)
        observing = false
        available = emptyList()
        connect()
    }

    fun select(name: String?) {
        packageName = name
        connect()
    }

    private fun connect() {
        // Android lists the most recently active session first.
        val next = if (followActive) {
            available.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: available.firstOrNull()
        } else available.firstOrNull { it.packageName == packageName }
        if (controller?.sessionToken == next?.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = next
        next?.registerCallback(callback)
    }

    fun snapshot(): MediaState {
        if (!hasAccess()) return MediaState(status = "Media access is off")
        val current = controller ?: return MediaState(status = "No active media session")
        val metadata = current.metadata
        val playback = current.playbackState
        val playing = playback?.state == PlaybackState.STATE_PLAYING
        val duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val position = playback?.position ?: -1L
        val updatedAt = playback?.lastPositionUpdateTime ?: 0L
        val elapsed = (SystemClock.elapsedRealtime() - updatedAt).coerceAtLeast(0L)
        val progress = if (playing && position >= 0 && updatedAt > 0) {
            position + (elapsed * playback!!.playbackSpeed).toLong()
        } else position
        val status = when (playback?.state) {
            PlaybackState.STATE_PLAYING -> "Playing"
            PlaybackState.STATE_PAUSED -> "Paused"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "Buffering"
            PlaybackState.STATE_ERROR -> "Playback error · Check the player"
            PlaybackState.STATE_STOPPED -> "Stopped"
            else -> "Playback status unavailable"
        }
        val favorites = playback?.customActions.orEmpty().filter {
            // Render only actions the provider explicitly labels as favorites.
            val label = it.name.toString()
            FAVORITE_WORDS.any { word -> label.contains(word, ignoreCase = true) } &&
                NOT_FAVORITE_WORDS.none { word -> label.contains(word, ignoreCase = true) }
        }.map { it.action to it.name.toString() }
        // Radio Maroc & Coran's programme guide, from its session extras (only for its own session).
        val extras = if (current.packageName == RADIO) runCatching { current.extras }.getOrNull() else null
        val programme = extras?.getString("$RADIO.STREAM_TITLE")?.trim()?.takeIf { it.isNotEmpty() }
        return MediaState(
            metadata?.description?.title?.toString(),
            metadata?.description?.subtitle?.toString(),
            metadata?.description?.iconBitmap,
            status, playback?.actions ?: 0, playing, duration,
            if (duration > 0 && progress >= 0) progress.coerceIn(0, duration) else -1,
            favorites,
            current.packageName,
            metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() },
            programme,
            extras?.getString("$RADIO.PROGRAMME_HOURS")?.takeIf { programme != null && it.isNotBlank() },
            extras?.getString("$RADIO.PROGRAMME_SOURCE")?.takeIf { programme != null && it.isNotBlank() },
        )
    }

    private companion object {
        const val RADIO = "com.autodrive.radiomaroc"
        /** The words of a « favourite » key: Spotify's « Add to Liked Songs », YouTube Music's « J'aime » / « Like ». */
        val FAVORITE_WORDS = listOf("favorite", "favourite", "favori", "like", "j'aime", "j’aime", "liked", "heart")
        /** Their opposites, never shown as the heart: « Dislike », « Je n'aime pas », « Thumbs down ». */
        val NOT_FAVORITE_WORDS = listOf("dislike", "n'aime", "n’aime", "thumbs down", "unlike")
    }

    fun command(action: Long): Boolean {
        val session = controller ?: return false
        val state = session.playbackState ?: return false
        if (!hasAccess() || state.actions and action == 0L) return false
        return runCatching {
            val controls = session.transportControls
            when (action) {
                PlaybackState.ACTION_PLAY -> controls.play()
                PlaybackState.ACTION_PAUSE -> controls.pause()
                PlaybackState.ACTION_PLAY_PAUSE ->
                    if (state.state == PlaybackState.STATE_PLAYING) controls.pause() else controls.play()
                PlaybackState.ACTION_SKIP_TO_NEXT -> controls.skipToNext()
                PlaybackState.ACTION_SKIP_TO_PREVIOUS -> controls.skipToPrevious()
                else -> return false
            }
        }.isSuccess
    }

    /** Asks [source]'s running session to play [mediaId] (a radio station); false when it is not running. */
    fun playId(source: String, mediaId: String): Boolean {
        if (!hasAccess()) return false
        val session = available.firstOrNull { it.packageName == source } ?: return false
        return runCatching { session.transportControls.playFromMediaId(mediaId, null) }.isSuccess
    }

    fun favorite(action: String): Boolean {
        val session = controller ?: return false
        val item = session.playbackState?.customActions?.firstOrNull { it.action == action } ?: return false
        if (!hasAccess()) return false
        return runCatching { session.transportControls.sendCustomAction(item, null) }.isSuccess
    }
}
