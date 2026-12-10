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
 * played by its own app (the regional ones on its regional page, picked from its own logo carousel). The SNRT only hands its stream access to that player, so the app does not fetch the stream:
 * it opens the station's page on snrtlive.ma and starts, pauses or stops the page's own player. Nothing is imitated
 * and no address is taken out of the page. The page's own player asks Android for the audio focus.
 */
internal class SnrtWebPlayer(private val context: Context, private val onState: (State) -> Unit) {
    enum class State { IDLE, CONNECTING, PLAYING, PAUSED, FAILED }

    companion object {
        private const val HOST = "snrtlive.ma"
        private const val START_TIMEOUT_MS = 45_000L
        private const val REGIONAL_PAGE = "https://$HOST/fr/radio-regionale"
        // The order of the regional page's logo carousel when it was checked (December 2026). Only a first guess:
        // the page is told the station is right only once it loads that station's own stream.
        private val regionalOrder = listOf("radio_dakhla", "radio_agadir", "radio_houceima", "radio_tetouan",
            "radio_tanger", "radio_fes", "radio_marrakech", "radio_casablanca", "radio_oujda", "radio_meknes",
            "radio_laayoune")

        /**
         * The official page of a station in the SNRT Live web player: its own page for a national radio, the
         * regional page (with the station's stream directory after #) for a regional one.
         */
        fun pageOf(stationId: String?): String? {
            val uri = stationId?.let(Uri::parse) ?: return null
            if (uri.scheme != "https") return null
            if (uri.host == HOST && uri.pathSegments.size == 2 && uri.pathSegments[0] == "fr" &&
                uri.pathSegments[1] != "radio-regionale") return stationId
            if (uri.host == Stations.SNRT_STREAM_HOST && Stations.snrt.any { it.url == stationId }) {
                val mount = uri.pathSegments.getOrNull(1)?.takeIf { it in regionalOrder } ?: return null
                return "$REGIONAL_PAGE#$mount"
            }
            return null
        }

        /**
         * Picks a regional station on the page by touching the carousel's logos, sound off, until the page loads that
         * station's stream; then the sound comes back. __adOk: 1 found, -1 not found.
         */
        private fun chooseRegional(mount: String): String {
            val first = regionalOrder.indexOf(mount)
            return """(async function(){
                if(window.__adSel)return;window.__adSel=1;window.__adOk=0;
                var sleep=function(t){return new Promise(function(r){setTimeout(r,t)})};
                var want='/live/$mount/';
                for(var w=0;w<60&&!document.querySelector('li.hooper-slide');w++)await sleep(250);
                var slides=[].slice.call(document.querySelectorAll('li.hooper-slide'));
                var order=[$first];for(var i=0;i<slides.length;i++)if(i!=$first)order.push(i);
                for(var n=0;n<order.length;n++){var s=slides[order[n]];if(!s)continue;
                  var start=performance.now();var m=document.querySelector('video,audio');if(m)m.muted=true;
                  var inner=s.querySelector('img,div');if(inner)inner.click();s.click();
                  for(var k=0;k<20;k++){await sleep(250);
                    if(performance.getEntriesByType('resource').some(function(e){return e.name.indexOf(want)>=0&&e.startTime>=start})){
                      var v=document.querySelector('video,audio');if(v){v.muted=false;v.play().catch(function(){})}
                      window.__adOk=1;return}}}
                window.__adOk=-1})()"""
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
            // The page's own <video>: is it playing, and does its clock move? A regional station counts once chosen.
            val mount = page?.substringAfter('#', "")?.takeIf { it.isNotEmpty() }
            if (mount != null) view.evaluateJavascript(chooseRegional(mount), null)
            view.evaluateJavascript(
                "(function(){var m=document.querySelector('video,audio');" +
                    "if(!m)return 'none';" +
                    // Nothing is shown: without a picture to keep in step, the page's player follows its sound.
                    "if(m.style.display!=='none')m.style.display='none';" +
                    (if (mount != null) "if(window.__adOk!==1)m.muted=true;" else "") +
                    "if(" + (if (wanted && state == State.CONNECTING) "m.paused" else "false") + ")m.play().catch(function(){});" +
                    "return (m.paused?'p':'r')+':'+m.currentTime+':'+(m.error?m.error.code:0)+':'+" +
                    (if (mount != null) "(window.__adOk||0)" else "1") + ";})()",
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
        val chosen = parts.getOrNull(3)?.toIntOrNull() ?: 1
        if (chosen < 0) return fail()
        val moving = chosen == 1 && parts[0] == "r" && time > lastTime && lastTime >= 0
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
            // A fresh page each time: two regional stations share one page, only the part after # differs.
            web?.destroy()
            web = null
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
