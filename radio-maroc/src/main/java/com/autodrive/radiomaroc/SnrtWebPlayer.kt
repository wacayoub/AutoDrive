package com.autodrive.radiomaroc

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * The SNRT national radios, played by the official SNRT Live web player itself, out of sight, like Luxe Radio is
 * played by its own app. The SNRT only hands its stream access to that player, so the app does not fetch the stream:
 * it opens the station's page on snrtlive.ma and starts, pauses or stops the page's own player. Nothing is imitated
 * and no address is taken out of the page. The page's own player asks Android for the audio focus.
 */
internal class SnrtWebPlayer(private val context: Context, private val onState: (State) -> Unit) {
    enum class State { IDLE, CONNECTING, PLAYING, PAUSED, FAILED }

    companion object {
        private const val HOST = "snrtlive.ma"
        private const val START_TIMEOUT_MS = 25_000L

        /** The official page of a station, when the SNRT Live web player has one of its own. */
        fun pageOf(stationId: String?): String? = stationId?.takeIf {
            val uri = Uri.parse(it)
            uri.scheme == "https" && uri.host == HOST && uri.pathSegments.size == 2 && uri.pathSegments[0] == "fr" &&
                uri.pathSegments[1] != "radio-regionale"
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var page: String? = null
    private var wanted = false
    private var lastTime = -1.0
    var state = State.IDLE
        private set

    private val watch = object : Runnable {
        override fun run() {
            val view = web ?: return
            // The page's own <video>: is it playing, and does its clock move?
            view.evaluateJavascript(
                "(function(){var m=document.querySelector('video,audio');" +
                    "if(!m)return 'none';" +
                    "if(" + (if (wanted && state == State.CONNECTING) "m.paused" else "false") + ")m.play().catch(function(){});" +
                    "return (m.paused?'p':'r')+':'+m.currentTime+':'+(m.error?m.error.code:0);})()",
            ) { raw -> report(raw?.trim('"').orEmpty()) }
            handler.postDelayed(this, 1_000)
        }
    }
    private val timeout = Runnable { if (state == State.CONNECTING) fail() }

    private fun report(value: String) {
        if (!wanted || value == "none" || value.isEmpty()) return
        val parts = value.split(':')
        val time = parts.getOrNull(1)?.toDoubleOrNull() ?: return
        if ((parts.getOrNull(2)?.toIntOrNull() ?: 0) != 0) return fail()
        val moving = parts[0] == "r" && time > lastTime && lastTime >= 0
        lastTime = time
        if (moving) {
            handler.removeCallbacks(timeout)
            setState(State.PLAYING)
        } else if (parts[0] == "p" && state == State.PLAYING) {
            // The page paused itself (the WebView lost the audio focus to a call or another app).
            setState(State.PAUSED)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun view(): WebView = web ?: WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        // Only the SNRT Live site is shown; links elsewhere are not followed.
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host.orEmpty()
                return !(host == HOST || host.endsWith(".$HOST"))
            }
        }
        web = this
    }

    /** Starts the station's page, or resumes it when it is already open. */
    fun play(stationPage: String) {
        wanted = true
        if (page != stationPage || web == null) {
            page = stationPage
            lastTime = -1.0
            setState(State.CONNECTING)
            view().loadUrl(stationPage)
            handler.removeCallbacks(timeout)
            handler.postDelayed(timeout, START_TIMEOUT_MS)
        } else if (state != State.PLAYING) {
            setState(State.CONNECTING)
            handler.removeCallbacks(timeout)
            handler.postDelayed(timeout, START_TIMEOUT_MS)
        }
        handler.removeCallbacks(watch)
        handler.post(watch)
    }

    fun pause() {
        if (!wanted) return
        wanted = false
        handler.removeCallbacks(timeout)
        web?.evaluateJavascript("(function(){var m=document.querySelector('video,audio');if(m)m.pause();})()", null)
        setState(State.PAUSED)
    }

    /** Closes the page: another station plays, or the service ends. */
    fun stop() {
        wanted = false
        handler.removeCallbacks(watch)
        handler.removeCallbacks(timeout)
        web?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
            it.destroy()
        }
        web = null
        page = null
        setState(State.IDLE)
    }

    private fun fail() {
        stop()
        setState(State.FAILED)
    }

    private fun setState(next: State) {
        if (state == next) return
        state = next
        onState(next)
    }
}
