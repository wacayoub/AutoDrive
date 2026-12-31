package com.incardrive.home

import android.app.Service
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.util.SizeF
import android.view.ContextThemeWrapper
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.widget.FrameLayout

/**
 * Hosts Google Maps' own Android widget in a process of its own (« :mapwidget ») and lends its picture to the home
 * screen through the public SurfaceControlViewHost API. Google draws this widget: should it fail, as it did when the
 * home screen held it directly (1.0.53), only this process stops, never the speed, the alerts or the radio.
 */
class MapWidgetService : Service() {
    private lateinit var host: AppWidgetHost
    private var shown: SurfaceControlViewHost? = null
    private var root: FrameLayout? = null
    private var widgetId = -1
    private var client: Messenger? = null
    private val renewals = Handler(Looper.getMainLooper())
    private var width = 0
    private var height = 0

    /** Telling the widget its size is the public way to have Google Maps look at it again; it may still decide not to. */
    private val renew = object : Runnable {
        override fun run() {
            if (shown == null) return
            tellSize(width, height)
            renewals.postDelayed(this, RENEW_MS)
        }
    }

    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            SHOW -> {
                client = message.replyTo
                show(message.data)
            }
            RESIZE -> {
                width = message.arg1
                height = message.arg2
                shown?.relayout(width, height)
                tellSize(width, height)
            }
            // The home screen's window is the one touched; the widget gets the same gestures (its zoom keys, its tap).
            TOUCH -> {
                @Suppress("DEPRECATION")
                message.data.apply { classLoader = MotionEvent::class.java.classLoader }.getParcelable<MotionEvent>(EVENT)?.let {
                    root?.dispatchTouchEvent(it)
                    it.recycle()
                }
            }
            LISTEN -> {
                runCatching { if (message.arg1 == 1) host.startListening() else host.stopListening() }
                renewals.removeCallbacks(renew)
                // At once when the home screen comes back: the permission may have just been given.
                if (message.arg1 == 1) renew.run()
            }
        }
        true
    })

    override fun onCreate() {
        super.onCreate()
        host = AppWidgetHost(this, HOST_ID)
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onUnbind(intent: Intent): Boolean {
        close()
        return false
    }

    override fun onDestroy() {
        close()
        super.onDestroy()
    }

    private fun close() {
        renewals.removeCallbacks(renew)
        runCatching { host.stopListening() }
        shown?.release()
        shown = null
        root = null
        client = null
    }

    private fun show(data: Bundle) {
        shown?.release()
        shown = null
        val token = data.getBinder(TOKEN) ?: return
        val display = getSystemService(DisplayManager::class.java).getDisplay(data.getInt(DISPLAY)) ?: return
        widgetId = data.getInt(WIDGET, -1)
        val width = data.getInt(WIDTH)
        val height = data.getInt(HEIGHT)
        val info = AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)
        if (info == null || width <= 0 || height <= 0) return answer(null)
        // A widget that cannot even be created is a crash of this process, counted by the home screen.
        val context: Context = ContextThemeWrapper(createDisplayContext(display), android.R.style.Theme_DeviceDefault_DayNight)
        val view: AppWidgetHostView = host.createView(context, widgetId, info).apply { setPadding(0, 0, 0, 0) }
        val frame = FrameLayout(context).apply {
            setBackgroundColor(data.getInt(COLOR))
            addView(view, FrameLayout.LayoutParams(-1, -1))
        }
        val surface = SurfaceControlViewHost(context, display, token)
        surface.setView(frame, width, height)
        root = frame
        shown = surface
        host.startListening()
        this.width = width
        this.height = height
        renewals.removeCallbacks(renew)
        renew.run()
        answer(surface.surfacePackage)
    }

    private fun answer(surface: SurfaceControlViewHost.SurfacePackage?) {
        runCatching {
            client?.send(Message.obtain(null, SHOWN).apply {
                this.data = Bundle().apply { putParcelable(SURFACE, surface) }
            })
        }.onFailure { Log.w("IncarDrive", "The home screen left before its widget was ready", it) }
    }

    /** The widget chooses its layout, and Maps the picture it draws, from the real size in dp. */
    private fun tellSize(widthPx: Int, heightPx: Int) {
        val density = resources.displayMetrics.density
        val w = (widthPx / density).toInt()
        val h = (heightPx / density).toInt()
        runCatching {
            AppWidgetManager.getInstance(this).updateAppWidgetOptions(widgetId, Bundle().apply {
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h)
                putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(w.toFloat(), h.toFloat())))
                }
            })
        }
    }

    internal companion object {
        /** Its own number: the widgets of the second page belong to the home screen's process. */
        const val HOST_ID = 2027
        private const val RENEW_MS = 120_000L
        const val SHOW = 1
        const val RESIZE = 2
        const val LISTEN = 3
        const val SHOWN = 4
        const val TOUCH = 5
        const val EVENT = "event"
        const val TOKEN = "token"
        const val DISPLAY = "display"
        const val WIDGET = "widget"
        const val WIDTH = "width"
        const val HEIGHT = "height"
        const val COLOR = "color"
        const val SURFACE = "surface"
    }
}
