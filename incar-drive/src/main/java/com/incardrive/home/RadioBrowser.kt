package com.incardrive.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.browse.MediaBrowser
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * Radio Maroc & Coran's stations, read from its media library: the same documented service car screens browse. Its
 * folders hold the stations (favourites, national, regional…) or more folders (the Quran's sections), which are
 * opened one level down. The logos come from the radio's own artwork provider; nothing is fetched from the web here.
 */
internal class RadioBrowser(private val context: Context) {
    data class Station(val id: String, val name: String, val detail: String?, val art: Uri?) {
        /** The stream's address, the station's id without the folder it was found in. */
        val key get() = key(id)
    }

    /** A shelf of stations: its folder in the radio's library and its name on the page. */
    data class Shelf(val folder: String, val label: String)

    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private val logos = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val loaded = HashMap<String, List<Station>>()
    private var browser: MediaBrowser? = null
    private val waiting = ArrayList<(MediaBrowser?) -> Unit>()

    fun installed() = service() != null

    private fun service(): ComponentName? = runCatching {
        context.packageManager.queryIntentServices(Intent("android.media.browse.MediaBrowserService").setPackage(PACKAGE), 0)
            .firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    /** The stations of [shelf]; from memory when already read, else from the radio, on the main thread. */
    fun load(shelf: Shelf, done: (List<Station>) -> Unit) {
        loaded[shelf.folder]?.let { done(it); return }
        connected { browser ->
            if (browser == null) { done(emptyList()); return@connected }
            children(browser, shelf.folder) { items ->
                val folders = items.filter { it.isBrowsable }
                val stations = items.filter { it.isPlayable }.map(::station)
                if (folders.isEmpty()) { finish(shelf, stations, done); return@children }
                // One level down: every section of the folder, in order.
                val parts = arrayOfNulls<List<Station>>(folders.size)
                folders.forEachIndexed { index, folder ->
                    children(browser, folder.mediaId ?: "") { inner ->
                        parts[index] = inner.filter { it.isPlayable }.map(::station)
                        if (parts.all { it != null }) finish(shelf, stations + parts.flatMap { it.orEmpty() }, done)
                    }
                }
            }
        }
    }

    private fun finish(shelf: Shelf, stations: List<Station>, done: (List<Station>) -> Unit) {
        val unique = stations.distinctBy { it.key }
        // Favourites change in the radio: read again next time.
        if (shelf.folder != FAVORITES) loaded[shelf.folder] = unique
        done(unique)
    }

    private fun station(item: MediaBrowser.MediaItem) = item.description.let {
        Station(item.mediaId.orEmpty(), it.title?.toString().orEmpty(), it.subtitle?.toString(), it.iconUri)
    }

    private fun children(browser: MediaBrowser, folder: String, done: (List<MediaBrowser.MediaItem>) -> Unit) {
        if (folder.isEmpty()) { done(emptyList()); return }
        var answered = false
        val callback = object : MediaBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                if (answered) return
                answered = true
                runCatching { browser.unsubscribe(parentId, this) }
                done(children)
            }

            override fun onError(parentId: String) {
                if (answered) return
                answered = true
                done(emptyList())
            }
        }
        runCatching { browser.subscribe(folder, callback) }.onFailure { answered = true; done(emptyList()) }
    }

    private fun connected(then: (MediaBrowser?) -> Unit) {
        browser?.takeIf { it.isConnected }?.let { then(it); return }
        waiting += then
        if (browser != null) return
        val component = service() ?: return flush(null)
        lateinit var created: MediaBrowser
        created = MediaBrowser(context, component, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() = flush(created)
            override fun onConnectionFailed() { browser = null; flush(null) }
            override fun onConnectionSuspended() { browser = null }
        }, null)
        browser = created
        runCatching { created.connect() }.onFailure { browser = null; flush(null) }
        // No answer from the radio: the page says so instead of waiting forever.
        main.postDelayed({ if (browser === created && !created.isConnected) { created.disconnect(); browser = null; flush(null) } }, 8_000)
    }

    private fun flush(browser: MediaBrowser?) {
        val calls = waiting.toList()
        waiting.clear()
        calls.forEach { it(browser) }
    }

    /** The logo of [station], at once when already read; [ready] gets it later otherwise. */
    fun logo(station: Station, ready: (Bitmap?) -> Unit): Bitmap? {
        val uri = station.art ?: return null
        logos.get(uri.toString())?.let { return it }
        if (uri.scheme != "content" && uri.scheme != "android.resource") return null
        loader.execute {
            val bitmap = runCatching {
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            if (bitmap != null) logos.put(uri.toString(), bitmap)
            main.post { ready(bitmap) }
        }
        return null
    }

    fun release() {
        runCatching { browser?.disconnect() }
        browser = null
        waiting.clear()
    }

    companion object {
        const val PACKAGE = HomeActivity.RADIO_PACKAGE
        const val FAVORITES = "favorites"

        /** The radio's own folders, as its library names them. */
        val SHELVES = listOf(
            Shelf(FAVORITES, "Favoris"),
            Shelf("national", "Nationales"),
            Shelf("snrt", "SNRT"),
            Shelf("regional", "Régions"),
            Shelf("arabic_music", "Musique"),
            Shelf("quran", "Coran"),
        )

        /** « station/<folder>/<stream> » or « <stream> » as the stream's address. */
        fun key(id: String?): String = id.orEmpty().let {
            if (it.startsWith("station/")) it.removePrefix("station/").substringAfter('/') else it
        }
    }
}
