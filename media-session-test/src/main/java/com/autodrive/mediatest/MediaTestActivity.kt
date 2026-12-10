package com.autodrive.mediatest

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.service.media.MediaBrowserService
import android.util.Log
import android.widget.TextView

/**
 * Publishes one media session shaped like a real app's, chosen with `--es profile youtube|ytmusic|spotify`:
 * YouTube (a video, no like key), YouTube Music (a song, a « J'aime » key), Spotify (a song, « Add to Liked Songs »).
 * Play, pause, next and previous work; every command is logged under « MediaTest » for the checks.
 */
class MediaTestActivity : Activity() {
    private data class Track(val title: String, val artist: String, val seconds: Long, val color: Int)

    private lateinit var session: MediaSession
    private var profile = "youtube"
    private var index = 0
    private var playing = true
    private var position = 0L
    private var liked = false

    private val tracks get() = when (profile) {
        "ytmusic" -> listOf(Track("Chanson A", "Artiste YT Music", 214, 0xFFE53935.toInt()), Track("Chanson B", "Artiste YT Music", 187, 0xFF8E24AA.toInt()))
        "spotify" -> listOf(Track("Titre Spotify 1", "Artiste Spotify", 201, 0xFF1DB954.toInt()), Track("Titre Spotify 2", "Artiste Spotify", 243, 0xFF0D47A1.toInt()))
        else -> listOf(Track("Vidéo de test", "Chaîne YouTube", 612, 0xFFFF0000.toInt()), Track("Deuxième vidéo", "Chaîne YouTube", 3725, 0xFF212121.toInt()))
    }

    private val likeName get() = when (profile) {
        "ytmusic" -> "J'aime"
        "spotify" -> "Add to Liked Songs"
        else -> null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = intent.getStringExtra("profile") ?: "youtube"
        setContentView(TextView(this).apply { text = "Test médias : $profile"; textSize = 24f })
        session = MediaSession(this, "MediaTest-$profile").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { log("play"); playing = true; publish() }
                override fun onPause() { log("pause"); position = current(); playing = false; publish() }
                override fun onSkipToNext() { log("next"); index = (index + 1) % tracks.size; position = 0; publish() }
                override fun onSkipToPrevious() { log("previous"); index = (index + tracks.size - 1) % tracks.size; position = 0; publish() }
                override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
                    log("playFromMediaId $mediaId"); index = mediaId?.removePrefix("track-")?.toIntOrNull() ?: 0; position = 0; playing = true; publish()
                }
                override fun onSeekTo(pos: Long) { log("seek $pos"); position = pos; publish() }
                override fun onCustomAction(action: String, extras: Bundle?) { log("custom $action"); liked = !liked; publish() }
            })
            isActive = true
        }
        publish()
    }

    private var startedAt = SystemClock.elapsedRealtime()
    private fun current() = if (playing) position + (SystemClock.elapsedRealtime() - startedAt) else position

    private fun publish() {
        startedAt = SystemClock.elapsedRealtime()
        val track = tracks[index]
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "track-$index")
            .putString(MediaMetadata.METADATA_KEY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, track.artist)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, track.title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, track.artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, track.seconds * 1000)
            .putBitmap(MediaMetadata.METADATA_KEY_ART, cover(track))
            .build())
        val state = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or
                (if (profile == "youtube") PlaybackState.ACTION_SEEK_TO else 0L))
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, position, if (playing) 1f else 0f)
        likeName?.let { state.addCustomAction(PlaybackState.CustomAction.Builder("like", if (liked) "$it ✓" else it, android.R.drawable.star_off).build()) }
        session.setPlaybackState(state.build())
    }

    // YouTube's pictures are wide (16:9), the music apps' covers square.
    private fun cover(track: Track): Bitmap = Bitmap.createBitmap(if (profile == "youtube") 480 else 300, 300.let { if (profile == "youtube") 270 else it }, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(track.color)
        canvas.drawText(track.title, 20f, 160f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f })
    }

    private fun log(what: String) = Log.i("MediaTest", "$profile: $what")

    override fun onDestroy() {
        session.release()
        super.onDestroy()
    }
}

/** An empty music library: only so Android lists this app among the media apps, as it lists Spotify or YouTube Music. */
class TestBrowserService : MediaBrowserService() {
    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?) = BrowserRoot("root", null)
    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) = result.sendResult(mutableListOf())
}
