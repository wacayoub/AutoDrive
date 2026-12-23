package com.incardrive.home

import android.app.Notification
import android.app.PendingIntent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * The notification access the listener grants for the media card. It also watches for call notifications, such
 * as the Incarlink Bluetooth phone app's « incoming call » with its Answer and Decline buttons, so the home screen
 * can show the call large and press those same buttons, and for Google Maps' guidance notification, to show the time
 * left and the arrival on the Maps card. Nothing else is read or kept.
 */
class MediaAccessService : NotificationListenerService() {

    private val bubble by lazy { NavBubble(this) }

    // The screen going off and on: the head unit asleep with the contact off, then the car starting again.
    private val screen = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val prefs = getSharedPreferences(NavBubble.PREFS, MODE_PRIVATE)
            val now = android.os.SystemClock.elapsedRealtime()
            when (intent.action) {
                android.content.Intent.ACTION_SCREEN_OFF -> prefs.edit().putLong("screen_off_at", now).apply()
                android.content.Intent.ACTION_SCREEN_ON -> {
                    val offAt = prefs.getLong("screen_off_at", 0L)
                    if (offAt in 1..now && now - offAt >= MediaResume.SLEEP_MS) {
                        MediaResume.get(context).onDriveStart("wake:$offAt")
                    }
                }
            }
        }
    }
    private var watchingScreen = false

    override fun onListenerConnected() {
        Fonts.init(this)
        // Android binds this listener at boot, whichever app is in front: the car has started.
        MediaResume.get(this).onDriveStart()
        if (!watchingScreen) {
            registerReceiver(screen, android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_SCREEN_OFF)
                addAction(android.content.Intent.ACTION_SCREEN_ON)
            })
            watchingScreen = true
        }
        HomeVisibility.changed = { overlays() }
        refresh(current())
    }

    override fun onDestroy() {
        if (watchingScreen) runCatching { unregisterReceiver(screen) }
        watchingScreen = false
        super.onDestroy()
    }

    /** The guidance bubble over the other apps (no bar at their foot: it got in the way of Maps and YouTube). */
    private fun overlays() {
        bubble.render(NavWatch.nav.value, NavWatch.source)
    }

    override fun onListenerDisconnected() {
        CallWatch.clear()
        NavWatch.clear()
        bubble.hide()
        HomeVisibility.changed = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // The guidance changes every few metres: its own notification is read at once, without asking Android for
        // the whole list again each time.
        if (NavWatch.post(sbn, this)) {
            overlays()
            returnAfterPick()
            return
        }
        refresh(current() ?: listOf(sbn))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = refresh(current().orEmpty().filter { it.key != sbn.key })

    private fun current() = runCatching { activeNotifications?.toList() }.getOrNull()

    private fun refresh(active: List<StatusBarNotification>?) {
        CallWatch.refresh(active.orEmpty(), this)
        NavWatch.refresh(active.orEmpty(), this)
        overlays()
        returnAfterPick()
    }

    /**
     * A destination picked on the home screen (Maison, Travail, a place): the navigation app has to open to start
     * guiding, but the driver asked to stay on the home screen, so it comes back as soon as the guidance is seen
     * (at least 2.5 s after the tap), with either app. Android lets an app holding « display over other apps » bring its own screen forward.
     * True when a return was scheduled.
     */
    private fun returnAfterPick(): Boolean {
        val picked = HomeVisibility.destinationPickedAt
        if (picked == 0L || NavWatch.nav.value == null) return false
        HomeVisibility.destinationPickedAt = 0L
        val since = android.os.SystemClock.elapsedRealtime() - picked
        if (since > PICK_WINDOW_MS) return false
        NavWatch.ownTrip = true
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            if (NavWatch.nav.value != null && !HomeVisibility.shown && android.provider.Settings.canDrawOverlays(this)) {
                runCatching {
                    startActivity(android.content.Intent(this, HomeActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        // A guidance already running before the tap gives Maps time to take the new destination first.
        }, maxOf(RETURN_DELAY_MS, MIN_AFTER_PICK_MS - since))
        return true
    }

    private companion object {
        // How long after the tap a guidance start still counts as that destination's.
        const val PICK_WINDOW_MS = 90_000L
        // Just long enough for Maps to settle on its guidance before the home screen comes back over it.
        const val RETURN_DELAY_MS = 600L
        const val MIN_AFTER_PICK_MS = 2_500L
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

}

internal enum class CallButton { ANSWER, DECLINE, OTHER }

internal data class CallAction(val title: String, val kind: CallButton, val intent: PendingIntent)

internal data class CallAlert(
    val key: String,
    val caller: String,
    val detail: String?,
    val actions: List<CallAction>,
    val open: PendingIntent?,
    /** The contact's picture, when the phone app puts one in its notification. */
    val photo: android.graphics.drawable.Icon? = null,
    /** Shown by the Incarlink's own phone app, which draws its grey call bar over the top of every screen. */
    val incarlink: Boolean = false,
) {
    /**
     * An answered call shows only a hang-up button. A notification with no button at all is a call already under way
     * (or being placed): there is nothing to answer.
     */
    val ongoing get() = actions.isEmpty() ||
        actions.none { it.kind == CallButton.ANSWER } && actions.any { it.kind == CallButton.DECLINE }
}

/** The call notification currently shown, if any. */
internal object CallWatch {
    private val state = MutableStateFlow<CallAlert?>(null)
    val call: StateFlow<CallAlert?> = state

    // Apps that handle calls on Android head units and phones.
    private val phoneApps = setOf("com.carsyso.bluetooth", "com.android.dialer", "com.google.android.dialer",
        "com.android.incallui", "com.android.server.telecom")

    /** The Incarlink's Bluetooth phone app, and any other app of the same maker. */
    fun isIncarlink(packageName: String) = packageName.startsWith("com.carsyso.")

    fun isPhoneApp(packageName: String) = packageName in phoneApps || isIncarlink(packageName)

    // Words a phone app writes in a call notification: « Calling... », « Appel en cours », « 通话中 ».
    private val callWords = listOf("call", "appel", "incoming", "outgoing", "dialing", "dialling", "en ligne",
        "来电", "通话", "去电", "呼叫", "拨号", "مكالمة", "اتصال")

    fun mentionsCall(texts: List<String>) = texts.any { text ->
        val lower = text.lowercase(Locale.ROOT)
        callWords.any { lower.contains(it) }
    }

    private val answerWords = listOf("answer", "accept", "pick up", "répondre", "repondre", "décrocher", "decrocher",
        "接听", "接通", "接受", "رد")
    private val declineWords = listOf("decline", "reject", "refuse", "hang up", "end call", "rejeter", "raccrocher",
        "terminer", "挂断", "拒接", "拒绝", "结束", "إنهاء", "رفض")

    fun classify(title: String): CallButton {
        val text = title.lowercase(Locale.ROOT).trim()
        return when {
            answerWords.any { text.contains(it) } -> CallButton.ANSWER
            text == "end" || declineWords.any { text.contains(it) } -> CallButton.DECLINE
            else -> CallButton.OTHER
        }
    }

    /**
     * A notification is a call when Android marks it as one, or when a phone app shows one with an answer or
     * hang-up button. Some head-unit phone apps put no button in it: then a phone app's ongoing notification, or one
     * that speaks of a call, is one too.
     */
    fun isCall(packageName: String, category: String?, actionTitles: List<String>, ongoing: Boolean = false,
               mentionsCall: Boolean = false): Boolean {
        if (category == Notification.CATEGORY_CALL) return actionTitles.isNotEmpty() || ongoing
        if (!isPhoneApp(packageName)) return false
        if (actionTitles.map(::classify).any { it != CallButton.OTHER }) return true
        return mentionsCall && (ongoing || actionTitles.isEmpty())
    }

    /** The words of a notification: title, text, sub-text and ticker. */
    fun words(notification: Notification): List<String> {
        val extras = notification.extras
        return listOfNotNull(extras?.getCharSequence(Notification.EXTRA_TITLE), extras?.getCharSequence(Notification.EXTRA_TEXT),
            extras?.getCharSequence(Notification.EXTRA_SUB_TEXT), extras?.getCharSequence(Notification.EXTRA_BIG_TEXT),
            notification.tickerText).map { it.toString() }.filter { it.isNotBlank() }
    }

    fun refresh(active: List<StatusBarNotification>, context: android.content.Context? = null) {
        state.value = active.asSequence().mapNotNull { read(it) ?: test(it, context) }.firstOrNull()
    }

    /**
     * Debug builds only: `cmd notification post -t '<name>' call-test '<number>'` shows a ringing call, and a tag ending in
     * `-on` (`call-test-on`) an answered one, so the call screen can be tried without a phone. Their buttons do nothing.
     */
    private fun test(sbn: StatusBarNotification, context: android.content.Context?): CallAlert? {
        if (context == null || sbn.packageName != "com.android.shell" || sbn.tag?.startsWith("call-test") != true ||
            context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val nothing = PendingIntent.getBroadcast(context, 0, android.content.Intent("com.incardrive.home.TEST_CALL")
            .setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
        val extras = sbn.notification.extras
        val answered = sbn.tag?.endsWith("-on") == true
        val actions = listOfNotNull(CallAction("Raccrocher", CallButton.DECLINE, nothing),
            if (answered) null else CallAction("Répondre", CallButton.ANSWER, nothing))
        return CallAlert(sbn.key, extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "Appel",
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(), actions, null)
    }

    fun clear() {
        state.value = null
    }

    private fun read(sbn: StatusBarNotification): CallAlert? {
        val notification = sbn.notification ?: return null
        val actions = notification.actions.orEmpty().mapNotNull { action ->
            val title = action.title?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CallAction(title, classify(title), action.actionIntent ?: return@mapNotNull null)
        }
        if (!isCall(sbn.packageName, notification.category, actions.map { it.title }, sbn.isOngoing,
                mentionsCall(words(notification)))) return null
        val extras = notification.extras
        val caller = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() } ?: "Appel"
        val detail = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        return CallAlert(sbn.key, caller, detail, actions, notification.contentIntent, notification.getLargeIcon(),
            isIncarlink(sbn.packageName))
    }
}

/** What Google Maps (or Waze) shows while guiding: time left, distance left, arrival time and the next step. */
internal data class NavInfo(
    val remaining: String?, val distance: String?, val arrival: String?, val instruction: String?,
    /** Distance to the next turn, when the instruction gives it (« 300 m »). */
    val step: String? = null,
    /** The turn arrow Maps draws in its notification. */
    val arrow: android.graphics.drawable.Drawable? = null,
    /** The traffic as Google Maps itself colours it in its notification; null when it gives no colour. */
    val flow: Flow? = null,
    /** Which way that arrow points, read from its shape: all there is when the notification has no words. */
    val turn: Turn? = null,
    /** True when that arrow leans off at an angle (keep, fork, exit) rather than turning square. */
    val slight: Boolean = false,
)

private fun bare(value: String) = value.filterNot { it.isWhitespace() }.lowercase()

/** The next turn on one line; Maps often repeats the distance in the instruction, which is then said once. */
internal fun NavInfo.turnLine(): String? {
    val turn = step?.takeIf { it.isNotBlank() }
    val words = instruction?.takeIf { it.isNotBlank() }
    return when {
        turn == null -> words?.take(36)
        words == null -> turn
        bare(words).contains(bare(turn)) -> words.take(36)
        else -> "$turn · ${words.take(28)}"
    }
}

/** The time and distance left, as far as the navigation app gives them. */
internal fun NavInfo.summary(): String = listOfNotNull(remaining, distance).joinToString(" · ").ifEmpty { "Guidage en cours" }

/** The guidance notification of the navigation app, read like the call notification. */
internal object NavWatch {
    private val state = MutableStateFlow<NavInfo?>(null)
    val nav: StateFlow<NavInfo?> = state
    /** The app that guides, to bring it back from the bubble. */
    var source: String? = null
        private set
    private val navigationApps = setOf("com.google.android.apps.maps", "com.waze")

    /**
     * What the last guidance notification held, for Réglages › Diagnostic du guidage: its texts and every colour found
     * in them and in its drawn layout. Kept in memory only, shown only on the head unit.
     */
    val lastDump: String get() = lastRead?.let { (sbn, context, found) ->
        runCatching { dump(sbn, context, found) }.getOrElse { "Lecture impossible : $it" }
    }.orEmpty()
    // Described only when the driver asks: building its layouts at each update would slow the guidance.
    @Volatile private var lastRead: Triple<StatusBarNotification, android.content.Context?, Flow?>? = null

    /** The guidance goes to the destination picked on the home screen, not to one chosen in the navigation app itself. */
    @Volatile var ownTrip = false
    private var guidedUntil = 0L

    private fun noteStart(wasGuiding: Boolean, guides: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (wasGuiding && !guides) guidedUntil = now
        if (wasGuiding || !guides) return
        // The notification may go and come back during one trip; a new pick is noted by the service.
        ownTrip = ownTrip && now - guidedUntil < 60_000L
    }

    private fun colours(text: CharSequence?): String {
        val spanned = text as? android.text.Spanned ?: return ""
        val spans = spanned.getSpans(0, spanned.length, Any::class.java).map { span ->
            val colour = when (span) {
                is android.text.style.ForegroundColorSpan -> span.foregroundColor
                is android.text.style.TextAppearanceSpan -> span.textColor?.defaultColor
                else -> null
            }
            val part = spanned.subSequence(spanned.getSpanStart(span), spanned.getSpanEnd(span))
            span.javaClass.simpleName + (colour?.let { " #%08X".format(it) } ?: "") + " « $part »"
        }
        return if (spans.isEmpty()) "" else spans.joinToString(" ; ", " [", "]")
    }

    private fun dump(sbn: StatusBarNotification, context: android.content.Context?, found: Flow?): String {
        val notification = sbn.notification
        val extras = notification.extras
        val lines = mutableListOf("${sbn.packageName} · catégorie ${notification.category} · couleur #%08X · colorisé %s"
            .format(notification.color, extras.getBoolean(Notification.EXTRA_COLORIZED)),
            "style ${extras.getString(Notification.EXTRA_TEMPLATE)?.substringAfterLast('$')}",
            "couleur lue : ${found ?: "aucune"}")
        for (key in extras.keySet().sorted()) {
            val value = extras.get(key) as? CharSequence ?: continue
            lines += "$key = $value${colours(value)}"
        }
        val layouts = listOf("big" to notification.bigContentView, "content" to notification.contentView,
            "headsUp" to notification.headsUpContentView)
        for ((name, layout) in layouts) {
            if (layout == null) continue
            val root = context?.let { runCatching { layout.apply(it, android.widget.FrameLayout(it)) }.getOrElse { error ->
                lines += "$name : échec ${error.javaClass.simpleName}"; null } } ?: continue
            fun walk(view: android.view.View) {
                if (view is android.widget.TextView && !view.text.isNullOrBlank())
                    lines += "$name « ${view.text} » #%08X${colours(view.text)}".format(view.currentTextColor)
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(root)
        }
        return lines.joinToString("\n")
    }

    /** An update of the guidance already being followed: true when [sbn] was one and has been taken. */
    fun post(sbn: StatusBarNotification, context: android.content.Context): Boolean {
        if (state.value == null || sbn.packageName != source) return false
        val info = read(sbn, context) ?: return false
        state.value = info
        // The guidance notification may itself word an alert; one it carried before goes when it no longer does.
        val found = RoadAlerts.find(texts(sbn))
        if (found != null) { alertState.value = found; alertFromGuidance = true }
        else if (alertFromGuidance) { alertState.value = null; alertFromGuidance = false }
        return true
    }

    private val alertState = MutableStateFlow<RoadAlert?>(null)
    /** An accident, a slowdown, works… as the navigation app words it in one of its notifications; null when none. */
    val alert: StateFlow<RoadAlert?> = alertState
    private var alertFromGuidance = false

    private fun fromNavigation(sbn: StatusBarNotification, context: android.content.Context?) = sbn.packageName in navigationApps ||
        (sbn.packageName == "com.android.shell" && sbn.tag?.startsWith("nav-test") == true && context != null &&
            context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)

    private fun texts(sbn: StatusBarNotification): List<String> {
        val extras = sbn.notification?.extras ?: return emptyList()
        return listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_INFO_TEXT)
            .mapNotNull { extras.getCharSequence(it)?.toString()?.trim()?.takeIf(String::isNotEmpty) }
    }

    private val duration = Regex("""(?i)\b(\d{1,2}\s*h(?:\s*\d{1,2}\s*min)?|\d{1,3}\s*min)\b""")
    private val distance = Regex("""(?i)\b(\d+(?:[.,]\d+)?\s*(?:km|m))\b""")
    private val clock = Regex("""\b([01]?\d|2[0-3])[:h]([0-5]\d)\b""")

    fun refresh(active: List<StatusBarNotification>, context: android.content.Context? = null) {
        val found = active.asSequence().mapNotNull { sbn -> read(sbn, context)?.let { it to sbn.packageName } }.firstOrNull()
        source = found?.second
        noteStart(state.value != null, found != null)
        state.value = found?.first
        // Any notification of the navigation app may carry the alert: the guidance one, or one of its own.
        val alerting = active.firstOrNull { fromNavigation(it, context) && RoadAlerts.find(texts(it)) != null }
        alertState.value = alerting?.let { RoadAlerts.find(texts(it)) }
        alertFromGuidance = alerting != null && read(alerting, context) != null
    }

    fun clear() {
        state.value = null
        alertState.value = null
    }

    /**
     * The traffic colour of the time left as Maps draws it in its own notification layout: the layout is built with
     * the documented [android.widget.RemoteViews.apply], the way the status bar builds it, and the text showing the
     * time left gives its colour. Null when there is no such layout or it is not coloured.
     */
    private fun drawnColour(notification: Notification, context: android.content.Context): Flow? {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) return null
        val layouts = listOfNotNull(notification.bigContentView, notification.contentView, notification.headsUpContentView)
        for (layout in layouts) {
            val root = runCatching { layout.apply(context, android.widget.FrameLayout(context)) }.getOrNull() ?: continue
            colourOfTime(root)?.let { return it }
        }
        return null
    }

    private fun colourOfTime(view: android.view.View): Flow? {
        if (view is android.widget.TextView) {
            val text = view.text ?: return null
            if (!duration.containsMatchIn(text)) return null
            (text as? android.text.Spanned)?.let { spanned ->
                spanned.getSpans(0, spanned.length, android.text.style.ForegroundColorSpan::class.java)
                    .firstNotNullOfOrNull { Traffic.ofColor(it.foregroundColor) }?.let { return it }
            }
            return Traffic.ofColor(view.currentTextColor)
        }
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) colourOfTime(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun read(sbn: StatusBarNotification, context: android.content.Context?): NavInfo? {
        // Debug builds also take « adb shell cmd notification post nav-test… », to try the bubble without Maps.
        val test = sbn.packageName == "com.android.shell" && sbn.tag?.startsWith("nav-test") == true &&
            context != null && context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (sbn.packageName !in navigationApps && !test) return null
        val notification = sbn.notification ?: return null
        val guiding = notification.category == Notification.CATEGORY_NAVIGATION || sbn.isOngoing || test
        if (!guiding) return null
        val extras = notification.extras
        val texts = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_BIG_TEXT, Notification.EXTRA_INFO_TEXT)
            .mapNotNull { extras.getCharSequence(it)?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        val arrow = context?.let { runCatching { notification.getLargeIcon()?.loadDrawable(it) }.getOrNull() }
        // Maps colours its time left green, orange or red with the traffic: that colour, when the notification carries it.
        val coloured = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_BIG_TEXT)
            .mapNotNull { extras.getCharSequence(it) as? android.text.Spanned }
            .flatMap { text ->
                // Maps may colour with a plain colour span or with a text appearance carrying the colour.
                text.getSpans(0, text.length, android.text.style.ForegroundColorSpan::class.java).map { it.foregroundColor } +
                    text.getSpans(0, text.length, android.text.style.TextAppearanceSpan::class.java).mapNotNull { it.textColor?.defaultColor }
            }
            .firstNotNullOfOrNull { Traffic.ofColor(it) }
            // Maps draws its own notification layout: the time left is coloured there, not in the text extras.
            ?: context?.let { drawnColour(notification, it) }
        // Debug builds only: a test notification may name a colour (« [vert] », « [orange] », « [rouge] »).
        val named = if (!test) null else texts.firstNotNullOfOrNull { line ->
            when { "[vert]" in line -> Flow.FLUID; "[orange]" in line -> Flow.SLOW; "[rouge]" in line -> Flow.JAM; else -> null }
        }
        lastRead = Triple(sbn, context?.applicationContext, coloured ?: named)
        return parse(texts)?.let {
            val shape = ArrowShape.shape(arrow)
            it.copy(arrow = arrow, flow = coloured ?: named, turn = shape?.first, slight = shape?.second == true)
        }
    }

    /**
     * Finds the trip summary among the notification's lines: the line with a duration gives the time left, and the
     * distance and arrival time next to it; the first other line is the next instruction.
     */
    fun parse(texts: List<String>): NavInfo? {
        val summary = texts.firstOrNull { duration.containsMatchIn(it) } ?: return null
        val remaining = duration.find(summary)?.value?.replace(Regex("""\s+"""), " ")
        val left = distance.find(summary)?.value?.replace(Regex("""\s+"""), " ")
        val arrival = (clock.find(summary) ?: texts.firstNotNullOfOrNull { clock.find(it) })
            ?.let { "${it.groupValues[1].padStart(2, '0')}:${it.groupValues[2]}" }
        val instruction = texts.firstOrNull { it != summary && !duration.containsMatchIn(it) }
        val step = instruction?.let { line -> distance.find(line)?.value?.replace(Regex("""\s+"""), " ") }
        return NavInfo(remaining, left, arrival, instruction, step)
    }
}
