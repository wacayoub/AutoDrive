package com.incardrive.home

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.Toast

/**
 * Google Maps' own widget (« Trafic à proximité ») in the map's place, chosen in Réglages › Navigation. It is what
 * Google gives other home screens without a key or an account: a picture of the traffic around the car that Google
 * Maps renews when it wants, and a tap opens Google Maps. [MapWidgetService] holds it in another process.
 */
internal class MapWidgetCard(private val home: HomeActivity) {
    private val manager = AppWidgetManager.getInstance(home)
    private val host = AppWidgetHost(home, MapWidgetService.HOST_ID)
    private var pending: Int? = null
    private var stops = 0
    private var stoppedAt = 0L
    private var link: Link? = null

    private fun id(): Int? = home.prefs.getInt(ID, -1).takeIf { it >= 0 && manager.getAppWidgetInfo(it) != null }

    /** Chosen, allowed by Android and still installed. */
    fun active() = home.prefs.getBoolean(CHOSEN, false) && id() != null

    /** After an early stop of Incar Drive: its own map at this start, the widget one touch away in the settings. */
    fun standDown() = home.prefs.edit().putBoolean(CHOSEN, false).apply()

    private fun source() =
        // Debug builds only: another application's widget, where the emulator has no Google Maps.
        home.prefs.getString("debug_map_widget", null)?.takeIf { home.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
            ?: "com.google.android.apps.maps"

    fun offered(): List<AppWidgetProviderInfo> = runCatching {
        manager.installedProviders.filter { it.provider.packageName == source() }
    }.getOrDefault(emptyList())

    @SuppressLint("ClickableViewAccessibility")
    fun view(): View = with(home) {
        FrameLayout(this).apply {
            background = glass()
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) =
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
            }
            addView(label("Google Maps prépare son widget…", 13, muted, 600).apply { gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(-1, -1))
            val surface = SurfaceView(context)
            addView(surface, FrameLayout.LayoutParams(-1, -1))
            surface.contentDescription = "Trafic à proximité, par Google Maps"
            surface.setOnTouchListener { _, event -> link?.touch(event); true }
            surface.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    link?.close()
                    link = Link(surface).also { it.open() }
                }

                override fun onViewDetachedFromWindow(view: View) {
                    link?.close()
                    link = null
                }
            })
            surface.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                if (r - l != or - ol || b - t != ob - ot) link?.resized()
            }
            // Google's own words do not say which permission is missing: this does, and opens the right screen.
            warning = label("", 12, 0xFFFFFFFF.toInt(), 700).apply {
                gravity = Gravity.CENTER
                maxLines = 3
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = pressable(android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(0xF0B3261E.toInt())
                }, 12)
                setOnClickListener { openPermission() }
            }
            addView(warning, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(10), 0, dp(10), dp(10)) })
            showWarning()
        }
    }

    /** The home screen is in front: Google Maps renews the picture only then. */
    fun listen(on: Boolean) {
        link?.listen(on)
        if (on) showWarning()
    }

    private var warning: android.widget.TextView? = null

    private fun showWarning() {
        val bar = warning ?: return
        val missing = missing()
        bar.text = missing?.let { "$it Touche ici pour régler" }.orEmpty()
        bar.visibility = if (missing == null) View.GONE else View.VISIBLE
    }

    /** Some versions of Google Maps do not offer « all the time » at all: nobody should be sent looking for it. */
    fun offersAlways() = runCatching {
        @Suppress("DEPRECATION")
        home.packageManager.getPackageInfo(source(), PackageManager.GET_PERMISSIONS).requestedPermissions
            ?.contains(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == true
    }.getOrDefault(false)

    /** What the driver can still give Google Maps for its widget, or null. */
    fun missing(): String? {
        fun has(permission: String) = home.packageManager.checkPermission(permission, source()) == PackageManager.PERMISSION_GRANTED
        return when {
            !home.getSystemService(android.location.LocationManager::class.java).isLocationEnabled -> "La position du boîtier est coupée."
            !has(Manifest.permission.ACCESS_FINE_LOCATION) && !has(Manifest.permission.ACCESS_COARSE_LOCATION) -> "Google Maps n’a pas la position."
            offersAlways() && !has(Manifest.permission.ACCESS_BACKGROUND_LOCATION) -> "Google Maps a la position seulement quand il est ouvert."
            !has(Manifest.permission.ACCESS_FINE_LOCATION) -> "Google Maps n’a pas la position exacte."
            else -> null
        }
    }

    fun openPermission() = home.startSafely(
        if (!home.getSystemService(android.location.LocationManager::class.java).isLocationEnabled) Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${source()}")))

    /** The connection between the card and the widget's process. */
    private inner class Link(private val surface: SurfaceView) : ServiceConnection {
        private var service: Messenger? = null
        private var asked = false
        private var bound = false
        private val answers = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == MapWidgetService.SHOWN && link === this) {
                message.data.classLoader = SurfaceControlViewHost::class.java.classLoader
                @Suppress("DEPRECATION")
                val picture = message.data.getParcelable<SurfaceControlViewHost.SurfacePackage>(MapWidgetService.SURFACE)
                if (picture != null) surface.setChildSurfacePackage(picture)
            }
            true
        })

        fun open() {
            bound = home.bindService(Intent(home, MapWidgetService::class.java), this, Context.BIND_AUTO_CREATE)
        }

        fun close() {
            service = null
            if (bound) runCatching { home.unbindService(this) }
            bound = false
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = Messenger(binder)
            asked = false
            // Laid out by now, or resized() asks when it is.
            resized()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            val now = SystemClock.elapsedRealtime()
            stops = if (now - stoppedAt < 120_000) stops + 1 else 1
            stoppedAt = now
            Log.w("IncarDrive", "The map widget's process stopped ($stops)")
            // Android starts it again by itself; a second stop in two minutes brings Incar Drive's own map back.
            if (stops >= 2) {
                home.prefs.edit().putBoolean(CHOSEN, false).apply()
                Toast.makeText(home, "Le widget Google Maps s’est arrêté : la carte Incar Drive revient.", Toast.LENGTH_LONG).show()
                home.recreate()
            }
        }

        fun resized() {
            val target = service ?: return
            if (surface.width <= 0 || surface.height <= 0) return
            val message = if (asked) Message.obtain(null, MapWidgetService.RESIZE, surface.width, surface.height)
            else Message.obtain(null, MapWidgetService.SHOW).apply {
                replyTo = answers
                data = Bundle().apply {
                    putBinder(MapWidgetService.TOKEN, surface.hostToken)
                    putInt(MapWidgetService.DISPLAY, surface.display?.displayId ?: 0)
                    putInt(MapWidgetService.WIDGET, id() ?: -1)
                    putInt(MapWidgetService.WIDTH, surface.width)
                    putInt(MapWidgetService.HEIGHT, surface.height)
                    putInt(MapWidgetService.COLOR, if (home.night) 0xFF1A2331.toInt() else 0xFFF1F3F5.toInt())
                }
            }
            asked = true
            runCatching { target.send(message) }
        }

        fun touch(event: MotionEvent) {
            runCatching {
                service?.send(Message.obtain(null, MapWidgetService.TOUCH).apply {
                    data = Bundle().apply { putParcelable(MapWidgetService.EVENT, event) }
                })
            }
        }

        fun listen(on: Boolean) {
            runCatching { service?.send(Message.obtain(null, MapWidgetService.LISTEN, if (on) 1 else 0, 0)) }
        }
    }

    /** Puts Google Maps' widget in the map's place; Android asks the driver once to allow it. */
    fun choose() {
        val offers = offered()
        // The traffic one, unless this version of Google Maps names it otherwise: then the driver chooses.
        val traffic = offers.filter { offer -> TRAFFIC.containsMatchIn(offer.loadLabel(home.packageManager) + offer.provider.className) }
        when {
            offers.isEmpty() -> Toast.makeText(home, "Google Maps ne propose pas de widget sur ce boîtier.", Toast.LENGTH_LONG).show()
            traffic.size == 1 -> add(traffic[0])
            else -> AlertDialog.Builder(home).setTitle("Widget de Google Maps")
                .setItems(offers.map { it.loadLabel(home.packageManager) }.toTypedArray()) { _, index -> add(offers[index]) }
                .setNegativeButton("Annuler", null).show()
        }
    }

    /** Back to Incar Drive's own map; the widget is given back to Android. */
    fun leave() {
        id()?.let { runCatching { host.deleteAppWidgetId(it) } }
        home.prefs.edit().remove(ID).putBoolean(CHOSEN, false).apply()
        home.recreate()
    }

    private fun refused() {
        cancel()
        Toast.makeText(home, "Android ne permet pas d’ajouter ce widget ici.", Toast.LENGTH_LONG).show()
    }

    private fun add(info: AppWidgetProviderInfo) {
        cancel()
        val id = runCatching { host.allocateAppWidgetId() }.getOrElse { return refused() }
        pending = id
        if (runCatching { manager.bindAppWidgetIdIfAllowed(id, info.profile, info.provider, null) }.getOrDefault(false)) return configure(id)
        runCatching {
            @Suppress("DEPRECATION")
            home.startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.profile), REQUEST_BIND)
        }.onFailure { refused() }
    }

    private fun configure(id: Int) {
        val info = manager.getAppWidgetInfo(id) ?: return refused()
        if (info.configure == null) return finish(id)
        // Some widgets cannot be set up by another home screen; they still work with their defaults.
        runCatching { host.startAppWidgetConfigureActivityForResult(home, id, 0, REQUEST_CONFIGURE, null) }.onFailure { finish(id) }
    }

    private fun finish(id: Int) {
        pending = null
        id()?.takeIf { it != id }?.let { old -> runCatching { host.deleteAppWidgetId(old) } }
        stops = 0
        home.prefs.edit().putInt(ID, id).putBoolean(CHOSEN, true).apply()
        home.recreate()
    }

    private fun cancel() {
        pending?.let { runCatching { host.deleteAppWidgetId(it) } }
        pending = null
    }

    /** Called from the activity's onActivityResult. */
    fun onResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST_BIND && requestCode != REQUEST_CONFIGURE) return false
        val id = pending ?: return true
        when {
            resultCode != Activity.RESULT_OK -> cancel()
            requestCode == REQUEST_BIND -> configure(id)
            else -> finish(id)
        }
        return true
    }

    private companion object {
        const val CHOSEN = "google_widget"
        const val ID = "google_widget_id"
        const val REQUEST_BIND = 43
        const val REQUEST_CONFIGURE = 44
        val TRAFFIC = Regex("traffic|trafic|circulation", RegexOption.IGNORE_CASE)
    }
}
