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
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The home screen's bottom bar, kept at the foot of the screen while another app is in front (Maps, YouTube, the
 * radio…): the home key, the driver's apps of the bar, the guidance while Maps or Waze guides, what plays with play /
 * pause and next, and the time, in the home screen's day or night colours. While an app shows a video in full screen
 * and over Maps or Waze (whose own panels sit at the foot of the screen)
 * it shrinks to a small handle, which a tap opens again for a few seconds. The arrow at its end lowers it into the same
 * handle, to reach the app's own tabs underneath, until the handle is tapped or another app comes to the front. Drawn with Android's documented « display
 * over other apps » permission, like the guidance bubble, from the notification service that stays on. It steps aside
 * while the home screen, which has its own bar, is shown.
 */
internal class DockOverlay(private val context: Context) {
    private class Palette(val night: Boolean) {
        val background = if (night) 0xF20E1117.toInt() else 0xF7F4F6FA.toInt()
        val edge = if (night) 0x1FFFFFFF else 0x1F000000
        val text = if (night) 0xFFF2F4F7.toInt() else 0xFF1B2330.toInt()
        val muted = if (night) 0xB3F2F4F7.toInt() else 0xB31B2330.toInt()
        val pill = if (night) 0xFF1C2028.toInt() else Color.WHITE
        val press = if (night) 0x33FFFFFF else 0x1F000000
        val mark = if (night) 0x2EFFFFFF else 0x1A000000
        val blue = if (night) 0xFF4C8DFF.toInt() else 0xFF2563EB.toInt()
        val handle = if (night) 0xCCFFFFFF.toInt() else 0xCC1B2330.toInt()

        /** The time left in Google Maps' own traffic colours, as on the home screen's guidance banner. */
        fun traffic(flow: Flow?) = when (flow) {
            Flow.JAM -> if (night) 0xFFF28B82.toInt() else 0xFFC5221F.toInt()
            Flow.SLOW -> if (night) 0xFFFDD663.toInt() else 0xFFE37400.toInt()
            Flow.FLUID -> if (night) 0xFF81C995.toInt() else 0xFF188038.toInt()
            null -> text
        }
    }

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences(NavBubble.PREFS, Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val main = Handler(Looper.getMainLooper())

    private var root: FrameLayout? = null
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var palette: Palette
    private lateinit var bar: LinearLayout
    private lateinit var handle: View
    private lateinit var apps: LinearLayout
    private lateinit var spacer: View
    private lateinit var guide: LinearLayout
    private lateinit var guideArrow: ImageView
    private lateinit var guideStep: TextView
    private lateinit var guideLine: TextView
    private lateinit var guideLeft: TextView
    private lateinit var title: TextView
    private lateinit var play: ImageButton
    private lateinit var clock: TextView
    private var shownApps: List<String> = emptyList()
    private var nav: NavInfo? = null
    private var navSource: String? = null
    private var fullScreen = false
    private var seenStatusBar = false
    private var probe: View? = null
    private var openedUntil = 0L
    // Lowered by the driver to reach the app's own buttons under the bar: the handle, until it is tapped or the app changes.
    private var lowered = false
    private var loweredOver: String? = null
    private val media = MediaSessions(context) { main.post { renderMedia() } }.apply { followActive = true }

    private val tick = object : Runnable {
        override fun run() {
            if (root == null) return
            // Day becomes night (sunset, the system's mode): the bar takes the home screen's new colours.
            if (HomeActivity.nightFor(context) != palette.night) {
                rebuild()
                return
            }
            clock.text = SimpleDateFormat("HH:mm", Locale.FRANCE).format(Date())
            main.postDelayed(this, 15_000)
        }
    }
    private val collapse = Runnable { renderSize() }

    private val enabled get() = prefs.getBoolean(ENABLED, true) && Settings.canDrawOverlays(context)

    /** True while the bar is on screen, where it carries the guidance in place of the bubble. */
    val showing get() = root != null

    /** Shows the bar while another app is in front, hides it on the home screen. */
    fun render(nav: NavInfo?, source: String?) {
        this.nav = nav
        navSource = source
        if (HomeVisibility.shown || !enabled) {
            hide()
            return
        }
        if (root == null && build() == null) return
        renderApps()
        renderGuide()
        renderMedia()
        renderSize()
    }

    fun hide() {
        val view = root ?: return
        root = null
        probe?.let { line -> runCatching { windowManager.removeView(line) } }
        probe = null
        main.removeCallbacks(tick)
        main.removeCallbacks(collapse)
        lowered = false
        media.stop()
        runCatching { windowManager.removeView(view) }
    }

    private fun rebuild() {
        hide()
        render(nav, navSource)
    }

    private fun pressable(radius: Int, fill: Int = Color.TRANSPARENT) = RippleDrawable(ColorStateList.valueOf(palette.press),
        GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(fill) },
        GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(Color.WHITE) })

    private fun icon(resource: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(resource)
        imageTintList = ColorStateList.valueOf(palette.text)
        background = pressable(12)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(7), dp(7), dp(7), dp(7))
        contentDescription = description
        setOnClickListener { action() }
    }

    private fun text(size: Float, color: Int, bold: Boolean) = TextView(context).apply {
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) typeface = Fonts.get(700)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private fun build(): FrameLayout? {
        palette = Palette(HomeActivity.nightFor(context))
        bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = GradientDrawable().apply {
                setColor(palette.background)
                setStroke(dp(1), palette.edge)
            }
            setPadding(dp(4), 0, dp(8), 0)
            // The home key, in the accent blue, back to Incar Drive.
            addView(icon(R.drawable.ic_home_home, "Accueil") { openHome() }.apply {
                imageTintList = ColorStateList.valueOf(palette.blue)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }, LinearLayout.LayoutParams(dp(42), dp(36)))
            addView(View(context).apply { setBackgroundColor(palette.edge) },
                LinearLayout.LayoutParams(dp(1), dp(20)).apply { marginStart = dp(4); marginEnd = dp(4) })
            apps = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            addView(apps, LinearLayout.LayoutParams(-2, -1))
            // A tap on the bar's empty middle lowers it, like the arrow at its end.
            spacer = View(context).apply {
                contentDescription = "Baisser la barre"
                setOnClickListener { lower() }
            }
            addView(spacer, LinearLayout.LayoutParams(0, -1, 1f))
            addView(guideView(), LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
            // What plays: a tap opens its app, the keys play / pause and skip.
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = pressable(18, palette.pill)
                setPadding(dp(12), 0, dp(3), 0)
                title = text(12f, palette.text, true)
                addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                play = icon(R.drawable.ic_home_play, "Lecture") {
                    media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
                }
                addView(play, LinearLayout.LayoutParams(dp(30), dp(30)))
                addView(icon(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                    LinearLayout.LayoutParams(dp(30), dp(30)))
                contentDescription = "Lecteur"
                setOnClickListener { media.snapshot().source?.let(::openPackage) }
            }, LinearLayout.LayoutParams(dp(180), dp(34)))
            clock = text(15f, palette.text, true)
            addView(clock, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            // Lowers the bar into the handle so the app's own tabs underneath (Maps, YouTube) can be reached.
            addView(icon(R.drawable.ic_home_chevron, "Baisser la barre") { lower() }.apply {
                rotation = 90f
                alpha = .75f
            }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(4) })
        }
        // In full screen: a short line at the foot of the screen; a tap opens the bar again.
        handle = FrameLayout(context).apply {
            addView(View(context).apply {
                background = GradientDrawable().apply { cornerRadius = dp(3).toFloat(); setColor(palette.handle) }
                elevation = dp(2).toFloat()
            }, FrameLayout.LayoutParams(dp(72), dp(5), Gravity.CENTER))
            contentDescription = "Afficher la barre"
            setOnClickListener {
                if (lowered) lowered = false else openedUntil = System.currentTimeMillis() + OPEN_MS
                renderSize()
            }
            visibility = View.GONE
        }
        val view = FrameLayout(context).apply {
            addView(bar, FrameLayout.LayoutParams(-1, -1))
            addView(handle, FrameLayout.LayoutParams(-1, -1))
        }
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, dp(HEIGHT),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL }
        if (runCatching { windowManager.addView(view, params) }.isFailure) return null
        root = view
        fullScreen = false
        watchFullScreen()
        shownApps = emptyList()
        media.start()
        main.removeCallbacks(tick)
        tick.run()
        return view
    }

    /**
     * A video in full screen hides Android's bars, and the bar steps aside too. Android tells a window about its bars
     * only where they cross it, so an invisible line one pixel wide, as tall as the screen and letting every touch
     * through, follows them for the bar. A head unit that never shows them is never taken for full screen.
     */
    private fun watchFullScreen() {
        val line = View(context)
        line.setOnApplyWindowInsetsListener { _, insets ->
            val statusShown = insets.isVisible(WindowInsets.Type.statusBars())
            if (statusShown) seenStatusBar = true
            val hidden = seenStatusBar && !statusShown
            if (hidden != fullScreen) {
                fullScreen = hidden
                if (hidden) openedUntil = 0L
                main.post { renderSize() }
            }
            insets
        }
        val lineParams = WindowManager.LayoutParams(1, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSPARENT,
        ).apply {
            gravity = Gravity.START or Gravity.TOP
            // Fully see-through, so Android lets the touches under it reach the app.
            alpha = 0f
        }
        if (runCatching { windowManager.addView(line, lineParams) }.isSuccess) probe = line
    }

    /** The guidance in the bar: the turn arrow, the distance to it, the instruction, and the time left in colour. */
    private fun guideView() = LinearLayout(context).apply {
        guide = this
        gravity = Gravity.CENTER_VERTICAL
        background = pressable(17, palette.pill)
        setPadding(dp(3), 0, dp(10), 0)
        guideArrow = ImageView(context).apply {
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xFF2563EB.toInt()) }
        }
        addView(guideArrow, LinearLayout.LayoutParams(dp(28), dp(28)))
        guideStep = text(15f, palette.text, true)
        addView(guideStep, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(7) })
        guideLine = text(11f, palette.muted, false)
        addView(guideLine, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(7) })
        guideLeft = text(13f, palette.text, true)
        addView(guideLeft, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        contentDescription = "Guidage"
        setOnClickListener { navSource?.let(::openPackage) }
        visibility = View.GONE
    }

    private fun renderGuide() {
        val current = nav
        // Over the navigation app itself the bar would only repeat what it already shows.
        val front = HomeVisibility.front
        val overNavigation = front != null && (front == navSource || front in NavBubble.NAVIGATION_APPS)
        if (current == null || overNavigation) {
            guide.visibility = View.GONE
            spacer.visibility = View.VISIBLE
            return
        }
        guide.visibility = View.VISIBLE
        spacer.visibility = View.GONE
        if (current.arrow != null) guideArrow.setImageDrawable(current.arrow) else guideArrow.setImageResource(R.drawable.ic_home_navigation)
        guideArrow.rotation = if (current.arrow != null) 0f else 45f
        val step = current.step ?: current.remaining ?: "Guidage"
        guideStep.text = step
        // Only the time left from Maps: it takes the traffic colour itself.
        guideStep.setTextColor(if (current.step == null && current.remaining != null) palette.traffic(current.flow) else palette.text)
        fun plain(value: String) = value.filterNot { it.isWhitespace() }.lowercase()
        guideLine.text = current.instruction?.takeIf { it.isNotBlank() && plain(it) != plain(step) }.orEmpty()
        val left = current.remaining?.takeIf { current.step != null }
        guideLeft.text = left.orEmpty()
        guideLeft.visibility = if (left == null) View.GONE else View.VISIBLE
        guideLeft.setTextColor(palette.traffic(current.flow))
    }

    /** The whole bar, or the handle while an app shows a video in full screen or Maps / Waze is in front. */
    private fun renderSize() {
        val view = root ?: return
        main.removeCallbacks(collapse)
        val now = System.currentTimeMillis()
        // Lowered over one app: up again once another one is in front.
        if (lowered && HomeVisibility.front != loweredOver) lowered = false
        // Over Maps or Waze the bar would hide their own bottom panel (time left, end of the route, the tabs): there it
        // waits as the handle too, a tap opening it for a few seconds.
        val front = HomeVisibility.front
        val overNavigation = front != null && (front == navSource || front in NavBubble.NAVIGATION_APPS)
        val aside = fullScreen || overNavigation
        val small = lowered || (aside && now >= openedUntil)
        if (aside && !small) main.postDelayed(collapse, openedUntil - now)
        bar.visibility = if (small) View.GONE else View.VISIBLE
        handle.visibility = if (small) View.VISIBLE else View.GONE
        val width = if (small) dp(140) else WindowManager.LayoutParams.MATCH_PARENT
        val height = dp(if (small) HANDLE_HEIGHT else HEIGHT)
        if (params.width == width && params.height == height) return
        params.width = width
        params.height = height
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun lower() {
        lowered = true
        loweredOver = HomeVisibility.front
        openedUntil = 0L
        renderSize()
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
                background = pressable(12, if (component.packageName == front) palette.mark else Color.TRANSPARENT)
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
        if (root == null) return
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
        const val HANDLE_HEIGHT = 16
        /** How long a tap on the handle opens the bar over a full-screen video. */
        const val OPEN_MS = 8_000L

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
