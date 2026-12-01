package com.incardrive.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The home screen's bottom bar, kept at the foot of the screen while another app is in front (Maps, YouTube, the
 * radio…): the home key, the driver's apps of the bar, what plays with play / pause and next, and the time. Drawn with
 * Android's documented « display over other apps » permission, like the guidance bubble, from the notification service
 * that stays on. It steps aside while the home screen, which has its own bar, is shown.
 */
internal class DockOverlay(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences(NavBubble.PREFS, Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val main = Handler(Looper.getMainLooper())

    private var bar: LinearLayout? = null
    private lateinit var apps: LinearLayout
    private lateinit var title: TextView
    private lateinit var play: ImageButton
    private lateinit var clock: TextView
    private var shownApps: List<String> = emptyList()
    private val media = MediaSessions(context) { main.post { renderMedia() } }.apply { followActive = true }

    private val tick = object : Runnable {
        override fun run() {
            if (bar == null) return
            clock.text = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
            main.postDelayed(this, 15_000)
        }
    }

    private val enabled get() = prefs.getBoolean(ENABLED, true) && Settings.canDrawOverlays(context)

    /** Shows the bar while another app is in front, hides it on the home screen. */
    fun render() {
        if (HomeVisibility.shown || !enabled) {
            hide()
            return
        }
        val view = bar ?: build() ?: return
        renderApps()
        renderMedia()
        view.visibility = View.VISIBLE
    }

    fun hide() {
        val view = bar ?: return
        bar = null
        main.removeCallbacks(tick)
        media.stop()
        runCatching { windowManager.removeView(view) }
    }

    private fun pressable(radius: Int, fill: Int = Color.TRANSPARENT) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
        GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(fill) },
        GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(Color.WHITE) })

    private fun icon(resource: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(resource)
        imageTintList = ColorStateList.valueOf(TEXT)
        background = pressable(12)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(7), dp(7), dp(7), dp(7))
        contentDescription = description
        setOnClickListener { action() }
    }

    private fun build(): LinearLayout? {
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = GradientDrawable().apply {
                setColor(BACKGROUND)
                setStroke(dp(1), 0x1FFFFFFF)
            }
            setPadding(dp(4), 0, dp(8), 0)
            // The home key, in the accent blue, back to Incar Drive.
            addView(icon(R.drawable.ic_home_home, "Accueil") { openHome() }.apply {
                imageTintList = ColorStateList.valueOf(BLUE)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }, LinearLayout.LayoutParams(dp(42), dp(36)))
            addView(View(context).apply { setBackgroundColor(0x26FFFFFF) },
                LinearLayout.LayoutParams(dp(1), dp(20)).apply { marginStart = dp(4); marginEnd = dp(4) })
            apps = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            addView(apps, LinearLayout.LayoutParams(-2, -1))
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            // What plays: a tap opens its app, the keys play / pause and skip.
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = pressable(18, 0xFF1C2028.toInt())
                setPadding(dp(12), 0, dp(3), 0)
                title = TextView(context).apply {
                    setTextColor(TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Fonts.get(700)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                play = icon(R.drawable.ic_home_play, "Lecture") {
                    media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
                }
                addView(play, LinearLayout.LayoutParams(dp(30), dp(30)))
                addView(icon(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                    LinearLayout.LayoutParams(dp(30), dp(30)))
                contentDescription = "Lecteur"
                setOnClickListener { media.snapshot().source?.let(::openPackage) }
            }, LinearLayout.LayoutParams(dp(190), dp(34)))
            clock = TextView(context).apply {
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Fonts.get(700)
            }
            addView(clock, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, dp(HEIGHT),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM or Gravity.START }
        if (runCatching { windowManager.addView(view, params) }.isFailure) return null
        bar = view
        shownApps = emptyList()
        media.start()
        main.removeCallbacks(tick)
        tick.run()
        return view
    }

    /** The same apps as the home screen's bar, the one in front marked with a light pill. */
    private fun renderApps() {
        val keys = dockApps(context)
        val front = HomeVisibility.front
        val signature = keys.map { it + (if (ComponentName.unflattenFromString(it)?.packageName == front) "*" else "") }
        if (signature == shownApps) return
        shownApps = signature
        apps.removeAllViews()
        keys.forEach { key ->
            val component = ComponentName.unflattenFromString(key) ?: return@forEach
            val drawable = runCatching { context.packageManager.getActivityIcon(component) }.getOrNull() ?: return@forEach
            apps.addView(ImageView(context).apply {
                setImageDrawable(drawable)
                setPadding(dp(5), dp(4), dp(5), dp(4))
                background = pressable(12, if (component.packageName == front) 0x2EFFFFFF else Color.TRANSPARENT)
                contentDescription = runCatching {
                    context.packageManager.getActivityInfo(component, 0).loadLabel(context.packageManager)
                }.getOrNull()
                setOnClickListener {
                    HomeVisibility.front = component.packageName
                    runCatching {
                        context.startActivity(Intent.makeMainActivity(component)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                    }
                }
            }, LinearLayout.LayoutParams(dp(44), dp(36)).apply { marginStart = dp(2) })
        }
    }

    private fun renderMedia() {
        if (bar == null) return
        val state = media.snapshot()
        title.text = state.title?.takeIf { it.isNotBlank() } ?: "Rien en lecture"
        title.alpha = if (state.title.isNullOrBlank()) .6f else 1f
        play.setImageResource(if (state.playing) R.drawable.ic_home_pause else R.drawable.ic_home_play)
        play.contentDescription = if (state.playing) "Pause" else "Lecture"
    }

    private fun openHome() {
        HomeVisibility.front = null
        runCatching {
            context.startActivity(Intent(context, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun openPackage(packageName: String) {
        HomeVisibility.front = packageName
        context.packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let { runCatching { context.startActivity(it) } }
    }

    companion object {
        const val ENABLED = "dock_overlay"
        const val HEIGHT = 40
        private const val BACKGROUND = 0xF20E1117.toInt()
        private const val TEXT = 0xFFF2F4F7.toInt()
        private const val BLUE = 0xFF4C8DFF.toInt()

        /** The apps of the bar as the home screen keeps them (« package/activity » per line), installed ones only. */
        fun dockApps(context: Context): List<String> {
            val prefs = context.getSharedPreferences(NavBubble.PREFS, Context.MODE_PRIVATE)
            val packages = context.packageManager
            val saved = prefs.getString(HomeActivity.DOCK_APPS, null)?.split('\n')?.filter { it.isNotBlank() }
            val keys = saved ?: HomeActivity.DEFAULT_DOCK.mapNotNull { pkg ->
                packages.getLaunchIntentForPackage(pkg)?.component?.flattenToString()
            }
            return keys.filter { key ->
                ComponentName.unflattenFromString(key)?.let { runCatching { packages.getActivityInfo(it, 0) }.isSuccess } == true
            }.take(HomeActivity.DOCK_SIZE)
        }
    }
}
