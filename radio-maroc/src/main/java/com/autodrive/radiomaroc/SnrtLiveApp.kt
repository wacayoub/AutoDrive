package com.autodrive.radiomaroc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.browse.MediaBrowser
import android.os.Handler
import android.os.Looper
import android.service.media.MediaBrowserService

/**
 * The official SNRT Live app (Google Play, SNRT). Luxe Radio is played here through its app's documented car media
 * service; this checks whether SNRT Live offers one too, and lists what it shows to a car, read only, so the radios
 * can be wired the same way once that list is known. Nothing is played or changed in SNRT Live.
 */
internal object SnrtLiveApp {
    const val PACKAGE = "ma.snrt.live"

    fun installed(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getApplicationInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun launch(context: Context): Intent? = context.packageManager.getLaunchIntentForPackage(PACKAGE)

    /** The car media service SNRT Live declares, if any. */
    fun carService(context: Context): ComponentName? = context.packageManager
        .queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(PACKAGE), 0)
        .firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }

    /** Lists two levels of what SNRT Live shows a car, then disconnects; [done] gets the text on the main thread. */
    fun probe(context: Context, done: (String) -> Unit) {
        val service = carService(context) ?: return done(
            if (installed(context)) "SNRT Live est installée mais ne propose pas de service pour la voiture (comme Android Auto)."
            else "SNRT Live n’est pas installée sur cet appareil.")
        val handler = Handler(Looper.getMainLooper())
        val lines = mutableListOf("Service : ${service.className}")
        var finished = false
        lateinit var browser: MediaBrowser
        fun finish(extra: String? = null) {
            if (finished) return
            finished = true
            extra?.let(lines::add)
            runCatching { browser.disconnect() }
            done(lines.take(40).joinToString("\n"))
        }
        browser = MediaBrowser(context, service, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val root = browser.root
                lines += "Racine : $root"
                browser.subscribe(root, object : MediaBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                        browser.unsubscribe(parentId)
                        val folders = children.filter { it.isBrowsable }.take(4)
                        children.take(15).forEach { lines += describe(it, "") }
                        if (folders.isEmpty()) return finish()
                        var left = folders.size
                        folders.forEach { folder ->
                            browser.subscribe(folder.mediaId!!, object : MediaBrowser.SubscriptionCallback() {
                                override fun onChildrenLoaded(id: String, items: MutableList<MediaBrowser.MediaItem>) {
                                    browser.unsubscribe(id)
                                    lines += "— ${folder.description.title} :"
                                    items.take(8).forEach { lines += describe(it, "   ") }
                                    if (--left == 0) finish()
                                }
                                override fun onError(id: String) { if (--left == 0) finish() }
                            })
                        }
                    }
                    override fun onError(parentId: String) = finish("Liste refusée par SNRT Live.")
                })
            }
            override fun onConnectionFailed() = finish("Connexion refusée par SNRT Live (service réservé à Android Auto ?).")
            override fun onConnectionSuspended() = finish("Connexion interrompue.")
        }, null)
        handler.postDelayed({ finish("Pas de réponse en 8 s.") }, 8_000)
        runCatching { browser.connect() }.onFailure { finish("Connexion impossible : ${it.javaClass.simpleName}") }
    }

    private fun describe(item: MediaBrowser.MediaItem, indent: String) =
        indent + (if (item.isPlayable) "▶ " else "▸ ") + "${item.description.title} · ${item.mediaId?.take(60)}"
}
