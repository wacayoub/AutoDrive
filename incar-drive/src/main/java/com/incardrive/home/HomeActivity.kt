package com.incardrive.home

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.text.InputType
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import com.autodrive.radiomaroc.EqualizerBars
import com.autodrive.radiomaroc.LocalInfoFeed
import com.autodrive.radiomaroc.RadioCity
import com.autodrive.radiomaroc.RadioLocalInfo
import com.autodrive.radiomaroc.RadioMotion
import com.autodrive.radiomaroc.SystemNight
import com.autodrive.radiomaroc.WeatherIcon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Incar Drive, the home screen for the Incarlink head unit, styled like a dashboard: graphite by night, silver by
 * day, one accent colour the driver picks (amber, cyan or red), a road grid on the horizon, a graduated speed dial,
 * the media playing in any app, a Maps card and favourite apps tinted with their icons. Maps opens full screen: showing it inside this screen is blocked on the Incarlink
 * firmware (NATIVE-PANELS-AUDIT.md).
 */
class HomeActivity : Activity() {
    private enum class Appearance(val label: String, val night: Int?) {
        SYSTEM("Système", null), DAY("Jour", Configuration.UI_MODE_NIGHT_NO), NIGHT("Nuit", Configuration.UI_MODE_NIGHT_YES),
        /** Night from sunset to sunrise in the driver's city, worked out from the sun's position. */
        SUN("Soleil", null);

        companion object {
            fun restore(prefs: SharedPreferences) = entries.firstOrNull { it.name == prefs.getString(APPEARANCE, null) } ?: SYSTEM
        }
    }

    internal enum class Page { HOME, APPS, SETTINGS, QUICK, WIDGETS, TRIP, DIALER }

    /** The two saved destinations: one tap starts Google Maps guidance there. */
    private enum class Place(val label: String, val icon: Int, val key: String) {
        HOME("Maison", R.drawable.ic_home_home, "place_home"), WORK("Travail", R.drawable.ic_home_work, "place_work")
    }

    /**
     * The dashboard light: one colour for the speed arc, the play button, the dock and the labels. « Neutre », the
     * default, is white on graphite at night and graphite on silver by day, with no tint from logos or icons.
     */
    private enum class Accent(val label: String, val night: Int, val day: Int) {
        NEUTRAL("Neutre", 0xFFE4E8EE.toInt(), 0xFF1E242D.toInt()),
        AMBER("Ambre", 0xFFFFB020.toInt(), 0xFFF29A0E.toInt()),
        CYAN("Cyan", 0xFF3DD6F5.toInt(), 0xFF1BA8CC.toInt()),
        RED("Rouge", 0xFFFF4D5E.toInt(), 0xFFE5394F.toInt()),
        BLUE("Bleu", 0xFF5B9BFF.toInt(), 0xFF2563EB.toInt()),
        GREEN("Vert", 0xFF3DDC97.toInt(), 0xFF0E9F6E.toInt()),
        VIOLET("Violet", 0xFFB197FC.toInt(), 0xFF7C3AED.toInt()),
        PINK("Rose", 0xFFFF7EB6.toInt(), 0xFFDB2777.toInt()),
        GOLD("Or", 0xFFE8C872.toInt(), 0xFFB8860B.toInt());

        companion object {
            fun restore(prefs: SharedPreferences) = entries.firstOrNull { it.name == prefs.getString(ACCENT, null) } ?: NEUTRAL
        }
    }

    internal lateinit var prefs: SharedPreferences
    internal lateinit var links: AppLinks
    private lateinit var media: MediaSessions
    private lateinit var gps: GpsMonitor
    private lateinit var info: LocalInfoFeed
    private var scope: CoroutineScope? = null
    private val handler = Handler(Looper.getMainLooper())

    internal val text by lazy { getColor(R.color.home_text) }
    internal val muted by lazy { getColor(R.color.home_muted) }
    private val accentChoice by lazy { Accent.restore(prefs) }
    internal val accent by lazy { if (night) accentChoice.night else accentChoice.day }
    internal val onAccent by lazy { if (Color.luminance(accent) > .3f) 0xFF0B0D12.toInt() else Color.WHITE }
    private val neutral get() = accentChoice == Accent.NEUTRAL
    // Each part of the screen keeps its own colour, whatever the dashboard colour: navigation blue, phone green,
    // weather amber, prayer teal, apps violet. Brighter by night, deeper by day.
    internal val navColor by lazy { if (night) 0xFF5B9BFF.toInt() else 0xFF2563EB.toInt() }
    internal val phoneColor by lazy { if (night) 0xFF3DDC97.toInt() else 0xFF0E9F6E.toInt() }
    internal val weatherColor by lazy { if (night) 0xFFFFB020.toInt() else 0xFFD97706.toInt() }
    internal val prayerColor by lazy { if (night) 0xFF2DD4BF.toInt() else 0xFF0D9488.toInt() }
    internal val appsColor by lazy { if (night) 0xFFB197FC.toInt() else 0xFF7C3AED.toInt() }

    /** [color] at [alpha], for the light washes behind coloured icons and selected items. */
    internal fun tint(color: Int, alpha: Int) = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    internal val night get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /**
     * The « Studio » look, chosen in Réglages: a plain light background, white cards with large corners and a soft
     * shadow, the road on the left, the map in the middle, the media and the favourite apps on the right, and a dock
     * of icons with a small player. Dark grey cards with the « Nuit » theme.
     */
    /** « Cabine »: the vehicle card, the map with its search bar, the large player and a thin dock. */
    internal val cabin by lazy { prefs.getString(LOOK, null) == CABIN }
    /** Cabine over the driver's Android wallpaper rather than its own soft gradient. */
    private val cabinWallpaper by lazy { cabin && prefs.getString(CABIN_BACK, null) == WALLPAPER }
    /** Cabine over the Classique's sky (the default), which follows the sun and the weather. */
    private val cabinSky by lazy { cabin && prefs.getString(CABIN_BACK, null).let { it == null || it == SKY || it == SOFT } }
    // Cabine shares the Studio's frame (opaque cards, thin top bar); what differs asks for [cabin].
    internal val studio by lazy { prefs.getString(LOOK, null) == STUDIO || cabin }
    /** The Studio's one accent, a clear blue like the reference cabin's. */
    private val studioBlue = 0xFF2F7BF6.toInt()
    private val studioCard get() = if (night) 0xFF1B2029.toInt() else Color.WHITE

    private lateinit var greeting: TextView
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var weatherIcon: WeatherIcon
    private lateinit var weatherText: TextView
    private lateinit var weatherDetail: TextView
    private lateinit var prayerText: TextView
    private lateinit var prayerDetail: TextView
    private lateinit var mediaArt: ImageView
    private lateinit var mediaInitial: TextView
    private lateinit var mediaApp: TextView
    private lateinit var mediaBars: EqualizerBars
    private lateinit var mediaTitle: TextView
    private lateinit var mediaSubtitle: TextView
    private lateinit var mediaControls: LinearLayout
    private lateinit var mediaAction: TextView
    private lateinit var playButton: ImageButton
    private lateinit var mediaWash: GradientDrawable
    private var mediaColor = Color.TRANSPARENT
    private var washFade: ValueAnimator? = null
    private var mediaSource: String? = null
    private lateinit var gauge: SpeedDial
    private lateinit var speedStatus: TextView
    private lateinit var favoritesGrid: LinearLayout
    private lateinit var panelHost: FrameLayout
    private val dockItems = mutableMapOf<Page, View>()
    private lateinit var dockApps: LinearLayout
    private lateinit var dockBar: LinearLayout
    private lateinit var island: LinearLayout
    private lateinit var islandDot: View
    private lateinit var islandText: TextView
    // What the live island may show, most urgent first: over the limit, a speed camera, the next turn (when the
    // navigation card is out of sight), a prayer within a quarter of an hour.
    private var islandOver: String? = null
    private var islandCamera: String? = null
    private var islandTurn: String? = null
    private var islandPrayer: String? = null
    /** After two hours at the wheel, a break suggested in the island for a few minutes (a tap finds a rest stop). */
    private var islandFatigue: String? = null
    private var fatigueUntil = 0L
    /** At the start, the unfinished trip to take up again. */
    private var islandResume: String? = null
    private var islandShown: String? = null
    // An accident, a slowdown, works… as Google Maps or Waze word it in their notification.
    private var islandAlert: RoadAlert? = null
    private var quiet: QuietMode? = null
    // The « Route » speed card, which also draws the guidance and the speed cameras; null with the other styles.
    private var roadGauge: RoadGauge? = null
    private lateinit var dockDivider: View
    private var guiding = false
    private lateinit var quick: QuickSettings
    internal lateinit var dialer: Dialer
    private lateinit var navigation: Navigation
    private lateinit var carLogo: CarLogo
    /** Whether the head unit shares its connection, for the quick settings. */
    internal val sharingConnection get() = ::status.isInitialized && status.sharingNow
    private lateinit var ownMap: OwnMap
    private lateinit var mapWidget: MapWidgetCard
    private lateinit var mediaResume: MediaResume
    private lateinit var widgets: WidgetBoard
    private lateinit var phone: PhoneLink
    private lateinit var trip: TripMeter
    private lateinit var pager: SwipePager
    private lateinit var dots: List<View>
    private lateinit var altitudeText: TextView
    private var shownPage = Page.HOME
    private lateinit var callBanner: FrameLayout
    private var callScreen: CallScreen? = null
    private lateinit var tripLog: TripLog
    private val profiles by lazy { Profiles(prefs) }
    private lateinit var screenRoot: FrameLayout
    private var shownSky: Sky? = null
    private var alerted = false
    private val roadLimits get() = RoadWatch.limits(this)
    // Its own thread: a fetch carries on (and ends) even when the home screen goes behind Maps meanwhile.
    private var roadLimit: Int? = null
    private lateinit var limitSign: LimitSign
    private var lastTripSave = 0L
    private val iconColors = HashMap<ComponentName, Int?>()

    override fun attachBaseContext(newBase: Context) {
        val saved = newBase.getSharedPreferences(PREFS, MODE_PRIVATE)
        // The « iPhone » look existed in 1.0.64 only: whoever chose it goes back to the Cabine it was built on.
        if (saved.getString(LOOK, null) == "iphone") saved.edit().putString(LOOK, CABIN).apply()
        val night = if (nightFor(newBase, saved)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val type = newBase.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        super.attachBaseContext(newBase.createConfigurationContext(Configuration().apply { uiMode = type or night }))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        CrashGuard.install(this, runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty())
        mapWidget = MapWidgetCard(this)
        safeStart()
        Fonts.init(this)
        links = AppLinks(this)
        media = MediaSessions(this, ::renderMedia).apply {
            luxeSkip = { direction -> skipFromLuxe(direction); true }
        }
        gps = GpsMonitor(this, ::renderSpeed)
        trip = TripMeter(Trip.decode(prefs.getString(TRIP, null)))
        tripLog = TripLog(prefs.getString(TripLog.KEY, null))
        trip.onFinished = { if (tripLog.add(it)) prefs.edit().putString(TripLog.KEY, tripLog.encode()).apply() }
        // The head unit starts with the car: a trip from before this start is over; the new one starts when the car
        // first moves, so its time counts the drive and not the minutes parked.
        val bootAt = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
        if (trip.trip.startedAt != 0L && trip.trip.lastMoveAt < bootAt) {
            trip.reset(0)
            prefs.edit().putString(TRIP, trip.trip.encode()).apply()
        }
        gps.onFix = { fix, kmh ->
            info.usePosition(fix.latitude, fix.longitude)
            locatePlace(fix.latitude, fix.longitude)
            if (mapGuess) { mapGuess = false; ownMap.street(null) }
            if (System.currentTimeMillis() - lastPositionSave > 60_000) {
                lastPositionSave = System.currentTimeMillis()
                prefs.edit().putString(LAST_POSITION, String.format(Locale.US, "%.5f,%.5f", fix.latitude, fix.longitude)).apply()
            }
            ownMap.position(fix.latitude, fix.longitude, fix.bearing.takeIf { fix.hasBearing() && (kmh ?: 0) >= 5 }, kmh)
            followRoad(fix, kmh)
            followDrive(fix, kmh)
            followRoute(fix.latitude, fix.longitude)
        }
        // The trip and the time at the wheel go on while Maps or another app is in front.
        RoadWatch.background = backgroundDrive
        quick = QuickSettings(this)
        dialer = Dialer(this)
        navigation = Navigation(this, prefs)
        carLogo = CarLogo(this)
        ownMap = OwnMap(this) { if (NavWatch.nav.value != null) { if (!navigation.resume()) navMissing() } else if (!navigation.open()) navMissing() }
        mediaResume = MediaResume.get(this)
        widgets = WidgetBoard(this)
        phone = PhoneLink(this)
        updatesUi = IncarUpdates(this)
        status = StatusIcons(this)
        clicks = ClickSound(this).apply { enabled = prefs.getBoolean(CLICKS, true) }
        // The chosen equaliser profile stays on as long as the home screen runs.
        if (soundProfile() != SoundProfile.NORMAL && !SoundEffects.apply(soundProfile())) {
            prefs.edit().putString(SOUND_PROFILE, SoundProfile.NORMAL.name).apply()
        }
        info = LocalInfoFeed(RadioCity.restore(prefs.getString(CITY, null)))
        window.setDecorFitsSystemWindows(false)
        if (cabinWallpaper) {
            // Cabine: the cards float over the driver's own Android wallpaper, as a launcher may show it.
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        setContentView(screen())
        showWelcome()
        // A choice in the settings rebuilds the screen: back to the settings, where the driver was.
        if (reopenSettings) {
            reopenSettings = false
            screenRoot.post { showSettings() }
        }
        window.insetsController?.setSystemBarsAppearance(
            if (night) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        hideStatusBar()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
        }
    }

    /**
     * Android's status bar is hidden so the home screen uses the whole display; Incar Drive shows the time, Wi-Fi,
     * mobile and Bluetooth itself. A swipe down from the top edge still shows Android's bar for a moment.
     */
    private fun hideStatusBar() {
        window.insetsController?.apply {
            hide(WindowInsets.Type.statusBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private lateinit var clicks: ClickSound

    private fun soundProfile() = SoundProfile.entries.firstOrNull { it.name == prefs.getString(SOUND_PROFILE, null) }
        ?: SoundProfile.NORMAL

    // Radio Maroc & Coran's click on every tap, when « Clics de l’interface » is on.
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (::clicks.isInitialized) clicks.onTouch(window.decorView, event)
        return super.dispatchTouchEvent(event)
    }

    override fun onDestroy() {
        reopenSettings = isChangingConfigurations && shownPage == Page.SETTINGS
        TrafficAhead.changed = null
        if (::clicks.isInitialized) clicks.release()
        radioBrowser.release()
        if (RoadWatch.background === backgroundDrive) RoadWatch.background = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideStatusBar()
    }

    private lateinit var updatesUi: IncarUpdates
    private lateinit var status: StatusIcons

    // Before Android 13, Back reaches the activity here; a home screen never closes itself.
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        goBack()
    }

    // Home pressed while Incar Drive is already in front, or coming back to it: show the first page, like other launchers.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            closePanel()
            if (::pager.isInitialized) pager.show(0, animate = hasWindowFocus())
        }
    }

    /** Back closes the open page, then returns to the first home page. */
    private fun goBack() {
        if (shownPage != Page.HOME) closePanel() else if (::pager.isInitialized) pager.show(0)
    }

    private fun saveTrip() {
        lastTripSave = System.currentTimeMillis()
        prefs.edit().putString(TRIP, trip.trip.encode()).apply()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_HOME_ROLE) {
            renderHomeBadge()
            if (!isDefaultHome()) startSafely(Intent(Settings.ACTION_HOME_SETTINGS))
            return
        }
        if (carLogo.onResult(requestCode, resultCode, data)) return
        if (requestCode == REQUEST_VOICE) {
            val said = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
            if (resultCode == RESULT_OK && !said.isNullOrEmpty()) { if (navigation.goTo(said)) rememberDestination(said) else navMissing() }
            return
        }
        if (!mapWidget.onResult(requestCode, resultCode) && !widgets.onResult(requestCode, resultCode)) {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    /** Whether Home opens Incar Drive. */
    private fun isDefaultHome(): Boolean {
        val roles = getSystemService(RoleManager::class.java)
        if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME)) return roles.isRoleHeld(RoleManager.ROLE_HOME)
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)
        return home?.activityInfo?.packageName == packageName
    }

    /**
     * Android's own question « make Incar Drive the default home app? » (RoleManager), or the default-apps screen
     * when this head unit does not offer it.
     */
    private fun askDefaultHome() {
        val roles = getSystemService(RoleManager::class.java)
        if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) && !roles.isRoleHeld(RoleManager.ROLE_HOME)) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_HOME), REQUEST_HOME_ROLE)
                return
            } catch (_: ActivityNotFoundException) {
            }
        }
        startSafely(Intent(Settings.ACTION_HOME_SETTINGS))
    }

    private lateinit var homeBadge: TextView

    /** A button in the top bar until Incar Drive is the default home screen. */
    private fun renderHomeBadge() {
        if (::homeBadge.isInitialized) homeBadge.visibility = if (isDefaultHome()) View.GONE else View.VISIBLE
    }

    override fun onStart() {
        super.onStart()
        HomeVisibility.shown = true
        HomeVisibility.changed?.invoke()
        media.start()
        // When the car (and the head unit) starts: play the last app again, without a tap.
        mediaResume.onDriveStart()
        offerTripAgain()
        TrafficAhead.changed = { renderFlow() }
        if (gps.permitted()) gps.start()
        // Cameras and limits go on while Maps or another app is in front.
        RoadWatch.limitSetting = alertSetting()
        DriveWatch.start(this)
        // Weather where the car is, from the last known position until the GPS answers; the chosen city otherwise.
        currentPosition()?.split(',')?.let { (lat, lon) ->
            info.usePosition(lat.toDouble(), lon.toDouble())
            locatePlace(lat.toDouble(), lon.toDouble())
        }
        showMapGuess()
        // No position allowed (a fresh install, or after the app's data was cleared): ask once per start, after the
        // welcome, rather than waiting for a tap on the road card.
        if (!gps.permitted() && !askedLocation) {
            askedLocation = true
            handler.postDelayed({
                if (!gps.permitted() && !isFinishing) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            }, 2_500)
        }
        val tasks = MainScope()
        scope = tasks
        tasks.launch { info.city.collect { city -> info.refreshWeather(city) } }
        tasks.launch { info.refreshPrayerCalendars() }
        tasks.launch { info.weather.collect { renderWeather() } }
        tasks.launch { info.prayerCalendars.collect { renderPrayer() } }
        tasks.launch { CallWatch.call.collect { renderCall(it) } }
        tasks.launch { NavWatch.nav.collect { renderNav(it) } }
        tasks.launch {
            NavWatch.alert.collect { alert ->
                // One short tone when a new alert comes in, like for a speed camera.
                if (alert != null && alert.text != islandAlert?.text) {
                    runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80).startTone(ToneGenerator.TONE_PROP_BEEP, 300) }
                }
                islandAlert = alert
                renderIsland()
            }
        }
        updatesUi.follow(tasks)
        widgets.start()
        mapWidget.listen(true)
        phone.start()
        tick.run()
        renderMedia()
        renderSpeed()
        renderFavorites()
        renderDockApps()
        status.start()
    }

    override fun onStop() {
        status.stop()
        HomeVisibility.shown = false
        HomeVisibility.changed?.invoke()
        handler.removeCallbacks(tick)
        scope?.cancel()
        scope = null
        media.stop()
        gps.stop()
        widgets.stop()
        mapWidget.listen(false)
        phone.stop()
        saveTrip()
        super.onStop()
    }

    // Radio Maroc & Coran hides its floating bubble while this home screen, which already shows the radio, is in front.
    override fun onResume() {
        super.onResume()
        homeInFront = true
        tellRadio(visible = true)
        renderHomeBadge()
        status.render()
        scope?.let(updatesUi::onResume)
        // Ask once, on the first start, to become the screen Home opens.
        if (!prefs.getBoolean(ASKED_HOME, false) && !isDefaultHome()) {
            prefs.edit().putBoolean(ASKED_HOME, true).apply()
            askDefaultHome()
        }
        // Back from an Android settings screen: show the new Wi-Fi, Bluetooth and brightness states.
        if (shownPage == Page.QUICK) quick.show()
        phone.render()
        startTurnSensor()
        renderProgress()
    }

    override fun onPause() {
        stopTurnSensor()
        handler.removeCallbacks(cabinTick)
        handler.removeCallbacks(progressTick)
        homeInFront = false
        tellRadio(visible = false)
        super.onPause()
    }

    private var homeInFront = false

    // Cabine: the head unit's gyroscope, when it has one, turns the road view as the car turns, between GPS fixes.
    private val gravity = FloatArray(3)
    private var turnListener: android.hardware.SensorEventListener? = null

    private fun startTurnSensor() {
        // Only the « Route » view turns with the car.
        if (!cabin || roadGauge == null || turnListener != null) return
        val sensors = getSystemService(android.hardware.SensorManager::class.java) ?: return
        val gyro = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE) ?: return
        val down = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)
            ?: sensors.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
        turnListener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(event: android.hardware.SensorEvent) {
                if (event.sensor.type == android.hardware.Sensor.TYPE_GYROSCOPE) {
                    val norm = kotlin.math.sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2])
                    if (norm < 5f) return
                    // The turning about the vertical, whatever way the screen is mounted: the rotation along « up »
                    // (the gravity sensor points up), counter-clockwise positive; the heading turns clockwise.
                    val up = (event.values[0] * gravity[0] + event.values[1] * gravity[1] + event.values[2] * gravity[2]) / norm
                    val sign = if (prefs.getBoolean(INVERT_TURNS, false)) -1f else 1f
                    roadGauge?.turnRate(-sign * Math.toDegrees(up.toDouble()).toFloat())
                } else for (i in 0..2) gravity[i] += (event.values[i] - gravity[i]) * .1f
            }
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
        }.also {
            sensors.registerListener(it, down, android.hardware.SensorManager.SENSOR_DELAY_UI)
            sensors.registerListener(it, gyro, android.hardware.SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun stopTurnSensor() {
        val listener = turnListener ?: return
        getSystemService(android.hardware.SensorManager::class.java)?.unregisterListener(listener)
        turnListener = null
    }

    private fun tellRadio(visible: Boolean) {
        sendBroadcast(Intent(RADIO_HOME_VISIBLE).setPackage(RADIO_PACKAGE).putExtra("visible", visible))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (gps.permitted()) gps.start()
        renderSpeed()
        if (requestCode == REQUEST_BLUETOOTH) phone.start()
        status.render()
        phone.render()
    }

    /**
     * With the « Système » theme, day or night is worked out from the clock when the screen is built. A head unit
     * often boots with a wrong clock and corrects it a moment later (network, GPS), and the hour passes sunset while
     * driving: so the answer is checked again every tick and the screen rebuilt when it has changed. Panels are left
     * alone while open; the switch then happens when they close.
     */
    private fun followSystemTheme() {
        val appearance = Appearance.restore(prefs)
        if (cabin && prefs.getBoolean(CABIN_DARK, false)) return
        if ((appearance != Appearance.SYSTEM && appearance != Appearance.SUN) || shownPage != Page.HOME || isFinishing || isDestroyed) return
        val wanted = (if (appearance == Appearance.SUN) sunNight(prefs) else systemNight(applicationContext)) ?: return
        // Not over the quiet screen, nor under a dialog the driver is filling in: at the next tick after it.
        if (quiet != null || (homeInFront && !hasWindowFocus())) return
        if (wanted != night) recreate()
    }

    /**
     * Night by the clock, or null while the clock cannot be believed: a head unit starts with the date it had when it
     * was built (or 1970) until the network or the GPS sets it, which read as night for a moment. Until then: day,
     * and the screen turns to night by itself as soon as the clock is set and says so.
     */
    /** Night while the sun is below the horizon in the driver's city; day while the clock cannot be believed yet. */
    private val tick = object : Runnable {
        override fun run() {
            val now = LocalDateTime.now()
            clock.text = now.format(DateTimeFormatter.ofPattern("HH:mm"))
            date.text = now.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.FRENCH))
                .replaceFirstChar { it.titlecase(Locale.FRENCH) }
            greeting.text = (when (now.hour) {
                in 5..11 -> "Bonjour"
                in 12..17 -> "Bon après-midi"
                in 18..21 -> "Bonsoir"
                else -> "Bonne nuit"
            }) + (driverName()?.let { ", $it" } ?: "")
            renderPrayer()
            renderSky()
            status.render()
            quiet?.tick()
            followSystemTheme()
            handler.postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L)
        }
    }

    // ——— Building blocks ———

    internal fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    internal fun label(value: String, size: Int, color: Int, weight: Int = 400, condensed: Boolean = false) = TextView(this).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        typeface = Fonts.get(weight)
        // Manrope is wide: big numbers and titles are set a little tighter.
        if (condensed) letterSpacing = -.02f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    /** A dashboard caption: small, spaced capitals in the accent colour. */
    internal fun caps(value: String, color: Int = accent) = label(value, 11, color, 700).apply {
        isAllCaps = true
        letterSpacing = .14f
    }

    internal fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    internal fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    internal fun wrap() = LinearLayout.LayoutParams(-2, -2)

    /** A dashboard panel: near opaque, square-ish corners, a hairline edge. */
    internal fun glass(radius: Int = 16): GradientDrawable = GradientDrawable().apply {
        if (studio) {
            // Studio: opaque, rounder, no edge by day; the shadow comes from the card's elevation.
            cornerRadius = dp(if (radius >= 16) (if (cabin) radius + 2 else radius + 8) else radius + 2).toFloat()
            // Cabine: a little of the backdrop shows through, like frosted glass.
            setColor(if (cabin) (if (night) 0xE6161D2B.toInt() else 0xE0FFFFFF.toInt()) else studioCard)
            if (night) setStroke(dp(1), 0x14FFFFFF)
            return@apply
        }
        cornerRadius = dp(radius).toFloat()
        // Like glass lit from above: a touch lighter at the top edge, the card's own colour below.
        val card = getColor(R.color.home_card)
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        colors = intArrayOf(shadeKeepingAlpha(card, .09f), card, card)
        setStroke(dp(1), getColor(R.color.home_card_border))
    }

    internal fun pressable(base: Drawable?, radius: Int = 16) = RippleDrawable(
        ColorStateList.valueOf(getColor(R.color.home_ripple)), base,
        GradientDrawable().apply { cornerRadius = dp(radius).toFloat(); setColor(Color.WHITE) })

    internal fun round(icon: Int, description: String, primary: Boolean = false, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(if (primary) onAccent else text)
        // Rounded squares like hardware keys, not the radio's round buttons.
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(if (primary) accent else getColor(R.color.home_chip))
            if (!primary) setStroke(dp(1), getColor(R.color.home_card_border))
        }, 14)
        if (primary) elevation = dp(6).toFloat()
        contentDescription = description
        setOnClickListener { action() }
        RadioMotion.pressScale(this, .9f)
    }

    private fun roundedClip(view: View, radius: Int) {
        view.clipToOutline = true
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) =
                outline.setRoundRect(0, 0, target.width, target.height, dp(radius).toFloat())
        }
    }

    // ——— Screen ———

    private fun screen(): View {
        val backdrop = skyBackdrop()
        val content = column().apply {
            addView(topBar(), LinearLayout.LayoutParams(-1, dp(if (cabin) 42 else if (studio) 30 else 54)))
            pager = SwipePager(context) { page -> markDots(page); renderTurnIsland(); renderSuggestions(); renderDockPlayer() }.apply {
                clipChildren = true
                addPage(row().apply {
                    gravity = Gravity.FILL
                    // The map takes the favourites' place when chosen; they move to page 2.
                    fun map() = if (mapOnHome() && mapWidget.active()) mapWidget.view() else if (mapOnHome()) ownMap.view(if (studio) 68 else 8) else favoritesCard()
                    if (cabin) {
                        // Cabine: three flat cards side by side, nearly touching: the car, the map, the player.
                        addView(speedCard(), LinearLayout.LayoutParams(0, -1, 1f))
                        addView(if (mapOnHome()) withSearch(map()) else map(),
                            LinearLayout.LayoutParams(0, -1, 1.1f).apply { marginStart = dp(5); marginEnd = dp(5) })
                        addView(mediaCard(), LinearLayout.LayoutParams(0, -1, 1f))
                    } else if (studio) {
                        // Studio: the road on the left, the map in the middle, the media on the right, each card lifted.
                        val lift = dp(3).toFloat()
                        addView(speedCard().apply { elevation = lift }, LinearLayout.LayoutParams(0, -1, 1f))
                        addView((if (mapOnHome()) withBanner(map()) else map()).apply { elevation = lift },
                            LinearLayout.LayoutParams(0, -1, 1.04f).apply { marginStart = dp(7); marginEnd = dp(7) })
                        addView(mediaCard().apply { elevation = lift }, LinearLayout.LayoutParams(0, -1, 1f))
                    } else {
                        addView(mediaCard(), LinearLayout.LayoutParams(0, -1, 1.4f))
                        // One card for driving: the speed, the road and the guidance, with the destinations at its foot.
                        addView(speedCard(), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(10); marginEnd = dp(10) })
                        addView(map(), LinearLayout.LayoutParams(0, -1, 1.05f))
                    }
                })
                // Second page: the connected phone and the driver's Android widgets; in the Cabine, suggestion cards.
                if (cabin) addPage(cabinSuggestions()) else addPage(row().apply {
                    gravity = Gravity.FILL
                    addView(phone.view(), LinearLayout.LayoutParams(0, -1, 1f))
                    if (mapOnHome()) addView(favoritesCard(), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(10) })
                    addView(widgets.view(), LinearLayout.LayoutParams(0, -1, if (mapOnHome()) 1.45f else 2.45f)
                        .apply { marginStart = dp(10) })
                })
            }
            addView(pager, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(if (studio) 4 else 6) })
            addView(row().apply {
                gravity = Gravity.CENTER
                dots = List(2) { index ->
                    View(context).also { dot ->
                        addView(dot, LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginStart = dp(4); marginEnd = dp(4) })
                        dot.setOnClickListener { pager.show(index) }
                    }
                }
                markDots(0)
            }, LinearLayout.LayoutParams(-1, dp(if (cabin) 9 else if (studio) 10 else 14)))
            addView(dock(), LinearLayout.LayoutParams(-1, dp(if (cabin) 50 else if (studio) 44 else 46)))
        }
        panelHost = FrameLayout(this).apply { visibility = View.GONE }
        callBanner = FrameLayout(this).apply { visibility = View.GONE }
        callScreen = null
        return FrameLayout(this).apply {
            screenRoot = this
            background = if (cabin) cabinBackdrop() else if (studio) studioBackdrop() else backdrop
            addView(content, FrameLayout.LayoutParams(-1, -1))
            addView(panelHost, FrameLayout.LayoutParams(-1, -1))
            addView(callBanner, FrameLayout.LayoutParams(-1, -1))
            setOnApplyWindowInsetsListener { _, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val side = dp(if (cabin) 6 else if (studio) 8 else 14)
                content.setPadding(bars.left + side, bars.top + dp(if (studio) 4 else 8), bars.right + side, bars.bottom + dp(if (studio) 4 else 10))
                panelHost.setPadding(bars.left + dp(14), bars.top + dp(8), bars.right + dp(14), bars.bottom + dp(if (cabin) 68 else 62))
                callBanner.setPadding(bars.left + dp(14), bars.top + dp(8), bars.right + dp(14), bars.bottom + dp(10))
                insets
            }
        }
    }

    /**
     * The live island: one pill in the middle of the top bar for what matters right now, in place of the car's logo,
     * which comes back when nothing does. Red for the limit and cameras, blue for the turn, teal for the prayer.
     */
    private fun renderIsland() {
        if (!::island.isInitialized) return
        val (message, color) = when {
            islandOver != null -> islandOver to 0xFFE5262E.toInt()
            islandCamera != null -> islandCamera to 0xFFE5262E.toInt()
            islandAlert != null -> islandAlert!!.text to (if (islandAlert!!.serious) 0xFFE5262E.toInt() else 0xFFFF9F1A.toInt())
            islandFatigue != null -> islandFatigue to 0xFFFF9F1A.toInt()
            islandResume != null -> islandResume to navColor
            islandTurn != null -> islandTurn to navColor
            islandPrayer != null -> islandPrayer to prayerColor
            else -> null to 0
        }
        if (message == islandShown) return
        islandShown = message
        if (message == null) {
            island.animate().alpha(0f).setDuration(180).withEndAction { island.visibility = View.GONE }.start()
            return
        }
        islandText.text = message
        // A long message takes two smaller lines, which fit the pill whole.
        islandText.textSize = if (message.length > 24) 11f else 13f
        islandDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        island.background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(0xF0121A26.toInt())
            setStroke(dp(1), color)
        }
        if (island.visibility != View.VISIBLE) {
            island.visibility = View.VISIBLE
            island.alpha = 0f
            island.scaleX = .85f
            island.animate().alpha(1f).scaleX(1f).setDuration(220).start()
        }
    }

    /** Two small marks under the pages; the current one is a longer bar in the accent colour. */
    private fun markDots(page: Int) {
        if (!::dots.isInitialized) return
        dots.forEachIndexed { index, dot ->
            val active = index == page
            dot.background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(if (active) accent else muted)
            }
            dot.alpha = if (active) 1f else .5f
            dot.layoutParams = (dot.layoutParams as LinearLayout.LayoutParams).apply { width = dp(if (active) 18 else 6) }
        }
    }

    /** Quiet mode: a black screen with the clock, the speed and the next turn; a touch ends it. */
    internal fun enterQuiet() {
        if (quiet != null || !::screenRoot.isInitialized) return
        closePanel()
        val mode = QuietMode(this) { quiet = null; followSystemTheme() }
        quiet = mode
        mode.show(screenRoot)
        mode.speed(gps.snapshot().speed.kmh, false)
        mode.turn(NavWatch.nav.value)
    }

    /** The head unit's voice assistant (Google Assistant when installed), for « navigue vers… » or « appelle… ». */
    internal fun openAssistant() {
        val voice = Intent(Intent.ACTION_VOICE_COMMAND).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val assist = Intent(Intent.ACTION_ASSIST).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = listOf(voice, assist).any { intent -> runCatching { startActivity(intent) }.isSuccess }
        if (!opened) Toast.makeText(this, "Aucun assistant vocal n’est installé sur ce boîtier.", Toast.LENGTH_LONG).show()
    }

    /**
     * The welcome scene, once per start of the head unit: the car's logo (when one is chosen) and the greeting over
     * the sky, fading into the home screen.
     */
    private fun showWelcome() {
        if (welcomed || !::screenRoot.isInitialized) return
        welcomed = true
        val hour = LocalDateTime.now().hour
        val hello = when (hour) { in 5..11 -> "Bonjour"; in 12..17 -> "Bon après-midi"; in 18..21 -> "Bonsoir"; else -> "Bonne nuit" }
        val scene = FrameLayout(this).apply {
            setBackgroundColor(if (night) 0xFF070B12.toInt() else 0xFFEFF2F6.toInt())
            isClickable = true
            addView(column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                carLogo.bitmap()?.let { logo ->
                    addView(ImageView(context).apply { setImageBitmap(CarLogo.fit(logo, dp(84))) }, LinearLayout.LayoutParams(-2, dp(84)))
                }
                addView(label(hello + (driverName()?.let { ", $it" } ?: ""), 30, text, 300, condensed = true).apply { gravity = Gravity.CENTER },
                    wrap().apply { topMargin = dp(18) })
                addView(label("Incar Drive", 12, muted, 600).apply { letterSpacing = .2f; gravity = Gravity.CENTER },
                    wrap().apply { topMargin = dp(6) })
            }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        screenRoot.addView(scene, FrameLayout.LayoutParams(-1, -1))
        scene.getChildAt(0).apply {
            alpha = 0f
            scaleX = .92f
            scaleY = .92f
            animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(500).start()
        }
        scene.postDelayed({
            scene.animate().alpha(0f).setDuration(450).withEndAction { screenRoot.removeView(scene) }.start()
        }, 1_700)
    }

    internal fun toggleNight() {
        prefs.edit().putString(APPEARANCE, if (night) Appearance.DAY.name else Appearance.NIGHT.name).apply()
        recreate()
    }

    /** The middle of the top bar, where the live island appears. */
    private fun islandHolder() = row().apply {
        gravity = Gravity.CENTER
        island = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(14), dp(6))
            islandDot = View(context)
            addView(islandDot, LinearLayout.LayoutParams(dp(8), dp(8)))
            islandText = label("", 13, Color.WHITE, 700).apply { maxLines = 2 }
            addView(islandText, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            visibility = View.GONE
            // The break and the prayer each lead somewhere: a rest stop, the nearest mosque.
            setOnClickListener {
                if (islandShown != null && islandShown == islandResume) {
                    islandResume = null
                    renderIsland()
                    if (!navigation.resumeTrip()) navMissing()
                    return@setOnClickListener
                }
                val query = when (islandShown) {
                    null -> null
                    islandFatigue -> "aire de repos"
                    islandPrayer -> QuickSearch.MOSQUE.query
                    else -> null
                } ?: return@setOnClickListener
                if (!navigation.search(query)) navMissing()
            }
        }
        addView(island, wrap())
    }

    /**
     * The car starts again with a trip left unfinished (guided within the last 3 hours, started from Incar Drive, not
     * arrived): « Reprendre : Maison › » in the island for 3 minutes, once per start; a tap starts the guidance again.
     */
    private fun offerTripAgain() {
        val key = mediaResume.bootKey()
        if (prefs.getString(TRIP_OFFERED, null) == key) return
        val now = System.currentTimeMillis()
        val bootAt = now - android.os.SystemClock.elapsedRealtime()
        val guidedAt = prefs.getLong(TRIP_GUIDED_AT, 0L)
        val target = navigation.lastTrip() ?: return
        if (NavWatch.nav.value != null || guidedAt == 0L || guidedAt > bootAt || now - guidedAt > 3 * 3_600_000L) return
        prefs.edit().putString(TRIP_OFFERED, key).apply()
        islandResume = "Reprendre : $target ›"
        renderIsland()
        handler.postDelayed({ if (islandResume != null) { islandResume = null; renderIsland() } }, 3 * 60_000L)
    }

    private var routeAt = 0L
    private var routeAsking = false
    private var routeShown = false

    /**
     * While Maps or Waze guides to a destination picked here, TomTom's route to it in its traffic colours on the
     * home map (with the driver's TomTom key), asked again every three minutes. Nothing without the key.
     */
    private fun followRoute(latitude: Double, longitude: Double) {
        val key = prefs.getString(OwnMap.TRAFFIC_KEY, null)?.trim()?.takeIf { it.isNotEmpty() }
        // Only when the guidance is the one started from here, not another destination chosen in Maps itself.
        val target = navigation.lastTripTarget().takeIf { NavWatch.ownTrip }
        if (key == null || target == null || NavWatch.nav.value == null || OwnMap.useGoogle(this)) {
            if (routeShown) { ownMap.route(emptyList()); routeShown = false }
            return
        }
        val now = System.currentTimeMillis()
        if (routeAsking || now - routeAt < 3 * 60_000L) return
        routeAsking = true
        routeAt = now
        Thread {
            val pieces = runCatching { TomTomRoute.fetch(key, latitude to longitude, target) }.getOrNull()
            runOnUiThread {
                routeAsking = false
                if (pieces != null && NavWatch.nav.value != null) { ownMap.route(pieces); routeShown = true }
            }
        }.start()
    }

    /** Every fix, from this screen or from [DriveWatch] behind another app: the trip and the time at the wheel. */
    private fun followDrive(fix: android.location.Location, kmh: Int?) {
        RoadWatch.speed(kmh)
        trip.accept(System.currentTimeMillis(), fix.latitude, fix.longitude, fix.accuracy.takeIf { fix.hasAccuracy() }, kmh)
        watchFatigue(kmh)
        if (System.currentTimeMillis() - lastTripSave > 30_000) saveTrip()
    }

    private val backgroundDrive: (android.location.Location, Int?) -> Unit = ::followDrive

    /** Two hours driving without a 15-minute stop: an orange « pause » in the island and one beep, every half hour. */
    private fun watchFatigue(kmh: Int?) {
        val now = System.currentTimeMillis()
        val fatigue = RoadWatch.fatigue
        if (fatigue.check(now, kmh)) {
            val hours = fatigue.drivingMs(now) / 3_600_000L
            val minutes = (fatigue.drivingMs(now) / 60_000L) % 60
            islandFatigue = "$hours h ${minutes.toString().padStart(2, '0')} de route · une pause ?"
            fatigueUntil = now + 3 * 60_000L
            RoadWatch.beep(300)
            renderIsland()
        } else if (islandFatigue != null && now > fatigueUntil) {
            islandFatigue = null
            renderIsland()
        }
    }

    private fun homeBadgeView() = label("Définir par défaut", 13, onAccent, 700).apply {
        homeBadge = this
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(accent)
        }, 14)
        contentDescription = "Faire d’Incar Drive l’écran d’accueil par défaut"
        setOnClickListener { askDefaultHome() }
        visibility = View.GONE
    }

    /**
     * The Studio top bar: one thin line, the greeting on the left, the island in the middle, the phone's icons, the
     * quick settings and the time on the right. Weather and prayer move to the dock.
     */
    private fun studioTopBar() = row().apply {
        greeting = caps("", muted).apply { setOnClickListener { askDriver() } }
        // Cabine: the speed is in the road card, large in its upper right corner, not up here.
        addView(greeting, wrap().apply { marginStart = dp(6) })
        addView(islandHolder(), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        addView(homeBadgeView().apply { textSize = 11f }, LinearLayout.LayoutParams(-2, dp(26)).apply { marginEnd = dp(10) })
        addView(status.view(), wrap())
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_home_tune)
            imageTintList = ColorStateList.valueOf(text)
            background = pressable(null, 10)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            contentDescription = "Réglages rapides"
            setOnClickListener { quick.show() }
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(10) })
        clock = label("--:--", 15, text, 700)
        addView(clock, wrap().apply { marginStart = dp(10); marginEnd = dp(6) })
        date = label("", 12, muted).apply { visibility = View.GONE }
        addView(date)
    }

    /**
     * Cabine: the time large with the date beside it on the left, readable at a glance like the Classique's; the
     * alerts in the middle; the weather (degrees and sky), the phone's state and the quick settings on the right.
     */
    private fun cabinTopBar() = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        // The greeting is not shown in the Cabine (the driver changes in Réglages › Conducteur).
        greeting = caps("", muted).apply { setOnClickListener { askDriver() } }
        addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            clock = label("--:--", 28, text, 700, condensed = true)
            addView(clock)
            date = label("", 15, text, 600)
            addView(date, wrap().apply { marginStart = dp(10) })
        }, wrap().apply { marginStart = dp(6) })
        addView(islandHolder(), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        addView(homeBadgeView().apply { textSize = 11f }, LinearLayout.LayoutParams(-2, dp(26)).apply { marginEnd = dp(8) })
        addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            weatherIcon = WeatherIcon(context, weatherColor)
            addView(weatherIcon, LinearLayout.LayoutParams(dp(24), dp(24)))
            weatherText = label("—", 18, text, 700)
            addView(weatherText, wrap().apply { marginStart = dp(6) })
            weatherDetail = label("", 13, muted, 500).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(230)
            }
            addView(weatherDetail, wrap().apply { marginStart = dp(6) })
            contentDescription = "Météo"
        }, wrap().apply { marginEnd = dp(12) })
        addView(status.view(), wrap())
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_home_tune)
            imageTintList = ColorStateList.valueOf(text)
            background = pressable(null, 10)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            contentDescription = "Réglages rapides"
            setOnClickListener { quick.show() }
        }, LinearLayout.LayoutParams(dp(44), dp(42)).apply { marginStart = dp(4) })
    }

    private fun topBar() = if (cabin) cabinTopBar() else if (studio) studioTopBar() else row().apply {
        addView(column().apply {
            greeting = caps("").apply { setOnClickListener { askDriver() } }
            addView(row().apply {
                addView(greeting)
                addView(status.view(), wrap().apply { marginStart = dp(14) })
            }, wrap()) // as wide as its icons, not as the clock's row below: no icon is cut off
            addView(row().apply {
                gravity = Gravity.BOTTOM
                clock = label("--:--", if (studio) 28 else 32, text, if (studio) 600 else 300, condensed = true)
                addView(clock)
                date = label("", 14, muted, 500)
                addView(date, wrap().apply { marginStart = dp(12); bottomMargin = dp(6) })
            }, wrap().apply { topMargin = dp(2) })
        }, LinearLayout.LayoutParams(-2, -2))
        // The middle of the bar belongs to the notifications (the island): alerts, the next turn, the prayer. The
        // car's logo no longer sits here; it stays on the car of the « Route » card and in the welcome scene.
        addView(islandHolder(), LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(8); marginEnd = dp(8) })
        fun chip(content: LinearLayout.() -> Unit) = row().apply {
            background = glass(14)
            setPadding(dp(14), 0, dp(16), 0)
            content()
        }
        addView(homeBadgeView(), LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(8) })
        addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_home_tune)
            imageTintList = ColorStateList.valueOf(text)
            background = pressable(glass(14), 14)
            contentDescription = "Réglages rapides"
            setOnClickListener { quick.show() }
            RadioMotion.pressScale(this, .92f)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(8) })
        addView(chip {
            weatherIcon = WeatherIcon(context, weatherColor)
            addView(weatherIcon, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(column().apply {
                weatherText = label("—", 17, text, 700)
                weatherDetail = label("Météo", 11, muted)
                addView(weatherText, wrap())
                addView(weatherDetail, wrap().apply { topMargin = dp(2) })
            }, wrap().apply { marginStart = dp(10) })
            contentDescription = "Météo"
        }, LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(8) })
        addView(chip {
            addView(column().apply {
                prayerText = label("Salat", 16, text, 700)
                prayerDetail = caps("", prayerColor)
                addView(prayerText, wrap())
                addView(prayerDetail, wrap().apply { topMargin = dp(2) })
            })
        }, LinearLayout.LayoutParams(-2, dp(44)))
    }

    private fun mediaCard(): View {
        mediaWash = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT)).apply {
            cornerRadius = dp(16).toFloat()
        }
        radioCard = RadioCard(this) { action ->
            media.command(action) || (action == PlaybackState.ACTION_PLAY_PAUSE && media.command(PlaybackState.ACTION_PLAY))
        }
        // Cabine shows the Classique's media card since 1.0.54; its tabbed player stays in the code, unused.
        if (cabin && !CABIN_CLASSIC_MEDIA) radioCard.apply {
            recents = { recent.items.filter { it.source == RADIO_PACKAGE } }
            cover = { recent.cover(it) }
            playRecent = { item -> mediaResume.play(item.source, media.live(), item.mediaId) }
            browse = { pickingStation = true; renderMedia(); showCabinPage(CABIN_RADIO) }
            tabs = { radioAside = true; renderMedia(); showCabinPage(CABIN_HOME) }
        }
        // Cabine: the last radios as logos in the radio card, one tap to play one again.
        if (cabin && CABIN_CLASSIC_MEDIA) radioCard.apply {
            showRecents = true
            recents = { recent.items.filter { it.source == RADIO_PACKAGE } }
            cover = { recent.cover(it) }
            playRecent = { item -> mediaResume.play(item.source, media.live(), item.mediaId) }
        }
        radioBody = radioCard.view().apply { visibility = View.GONE }
        if (cabin && CABIN_CLASSIC_MEDIA) radioCard.renderRecents()
        mediaBody = column()
        return FrameLayout(this).apply {
            background = pressable(LayerDrawable(arrayOf(glass(), mediaWash)))
            if (studio) setPadding(dp(14), dp(14), dp(14), dp(8)) else setPadding(dp(16), dp(16), dp(16), dp(14))
            setOnClickListener { openMediaSource() }
            addView(mediaBody, FrameLayout.LayoutParams(-1, -1))
            addView(radioBody, FrameLayout.LayoutParams(-1, -1))
        }.also { if (cabin && !CABIN_CLASSIC_MEDIA) cabinMediaBody() else if (studio && !cabin) studioMediaBody() else buildMediaBody() }
    }

    private lateinit var radioCard: RadioCard
    /** The card holds the Classique's player (Classique, and the Cabine). */
    private val classicMedia get() = !studio || (cabin && CABIN_CLASSIC_MEDIA)
    /** Cabine: « Toutes » on the radio player shows the stations until one is picked or another tab chosen. */
    private var pickingStation = false
    /** Cabine: the driver went back to the tabs from the radio player; the Lecteur tab or a new station brings it back. */
    private var radioAside = false

    /** The radio app itself. */
    internal fun openRadio() {
        packageManager.getLaunchIntentForPackage(RADIO_PACKAGE)?.let(::startSafely)
    }
    private lateinit var radioBody: View
    private lateinit var mediaBody: LinearLayout

    /** The card for any other player: artwork, app, title and the three transport buttons. */
    private fun buildMediaBody() {
        mediaBody.apply {
            addView(row().apply {
                gravity = Gravity.TOP
                val art = FrameLayout(context).apply {
                    roundedClip(this, 12)
                    background = GradientDrawable().apply { setColor(getColor(R.color.home_chip)) }
                    elevation = dp(8).toFloat()
                    mediaInitial = label("♪", 38, text, 700).apply { gravity = Gravity.CENTER }
                    addView(mediaInitial, FrameLayout.LayoutParams(-1, -1))
                    mediaArt = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    addView(mediaArt, FrameLayout.LayoutParams(-1, -1))
                }
                mediaSquare = art
                addView(art, LinearLayout.LayoutParams(dp(112), dp(112)))
                addView(column().apply {
                    mediaText = this
                    addView(row().apply {
                        mediaApp = caps("Média")
                        addView(mediaApp, LinearLayout.LayoutParams(0, -2, 1f))
                        mediaBars = EqualizerBars(context, accent)
                        addView(mediaBars, LinearLayout.LayoutParams(dp(16), dp(12)))
                    })
                    mediaTitle = label("Rien en lecture", 23, text, 700, condensed = true).apply { maxLines = 2 }
                    mediaSubtitle = label("", 13, muted).apply { maxLines = 2 }
                    addView(mediaTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                    addView(mediaSubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14); topMargin = dp(4) })
            })
            // A video's picture (YouTube's 16:9) large between the title and the keys, never cut; empty for a cover.
            addView(FrameLayout(context).apply {
                mediaWide = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    visibility = View.GONE
                    contentDescription = "Image de la vidéo"
                }
                addView(object : FrameLayout(context) {
                    // As wide as the card allows, in the picture's own proportions.
                    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                        val art = (mediaWide.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                        val ratio = if (art != null && art.height > 0) art.width.toFloat() / art.height else 16f / 9
                        val maxW = MeasureSpec.getSize(widthSpec)
                        val maxH = MeasureSpec.getSize(heightSpec)
                        var w = maxW
                        var h = (w / ratio).toInt()
                        if (maxH in 1 until h) { h = maxH; w = (h * ratio).toInt() }
                        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
                    }
                }.apply {
                    roundedClip(this, 12)
                    addView(mediaWide, FrameLayout.LayoutParams(-1, -1))
                    // The moving picture itself plays only in its own app: a tap opens it there, when parked.
                    mediaWatch = label("▶  Voir la vidéo", 13, Color.WHITE, 700).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(12), 0, dp(12), 0)
                        background = GradientDrawable().apply {
                            cornerRadius = dp(14).toFloat()
                            setColor(0x99000000.toInt())
                        }
                        visibility = View.GONE
                    }
                    addView(mediaWatch, FrameLayout.LayoutParams(-2, dp(30), Gravity.BOTTOM or Gravity.END).apply {
                        setMargins(0, 0, dp(8), dp(8))
                    })
                    contentDescription = "Voir la vidéo dans son application"
                    setOnClickListener { watchVideo() }
                }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(6) })
            // Where it is in a video or a song: the bar (a tap moves there), the times, and 10 s back or forward.
            mediaProgress = column().apply {
                visibility = View.GONE
                mediaBar = MediaTrack(context, tint(text, if (night) 0x33 else 0x1F), accent)
                addView(FrameLayout(context).apply {
                    addView(mediaBar, FrameLayout.LayoutParams(-1, dp(4), Gravity.CENTER_VERTICAL))
                    contentDescription = "Avancer ou reculer dans la lecture"
                    setOnTouchListener { view, event ->
                        if (event.action == android.view.MotionEvent.ACTION_UP && view.width > 0) {
                            val duration = media.snapshot().durationMs
                            if (duration > 0 && media.seekTo((duration * (event.x / view.width).coerceIn(0f, 1f)).toLong()))
                                handler.postDelayed({ renderProgress() }, 300)
                        }
                        true
                    }
                }, LinearLayout.LayoutParams(-1, dp(22)))
                addView(row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    mediaElapsed = label("", 11, muted, 600)
                    addView(mediaElapsed, LinearLayout.LayoutParams(0, -2, 1f))
                    fun jump(words: String, delta: Long, description: String) = label(words, 12, text, 700).apply {
                        gravity = Gravity.CENTER
                        background = pressable(GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(getColor(R.color.home_chip))
                            setStroke(dp(1), getColor(R.color.home_card_border))
                        }, 10)
                        contentDescription = description
                        setOnClickListener { if (media.seekBy(delta)) handler.postDelayed({ renderProgress() }, 300) }
                    }
                    mediaJumps = row().apply {
                        addView(jump("−10 s", -10_000, "Reculer de 10 secondes"), LinearLayout.LayoutParams(dp(58), dp(36)))
                        addView(jump("+10 s", 10_000, "Avancer de 10 secondes"), LinearLayout.LayoutParams(dp(58), dp(36)).apply { marginStart = dp(8) })
                    }
                    addView(mediaJumps, wrap())
                    mediaTotal = label("", 11, muted, 600).apply { gravity = Gravity.END }
                    addView(mediaTotal, LinearLayout.LayoutParams(0, -2, 1f))
                }, LinearLayout.LayoutParams(-1, -2))
            }
            addView(mediaProgress, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            val small = dp(50)
            val big = dp(66)
            mediaControls = row().apply {
                gravity = Gravity.CENTER
                addView(round(R.drawable.ic_home_previous, "Précédent") { media.command(PlaybackState.ACTION_SKIP_TO_PREVIOUS) },
                    LinearLayout.LayoutParams(small, small))
                playButton = round(R.drawable.ic_home_play, "Lecture", primary = true) {
                    media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
                }
                addView(playButton, LinearLayout.LayoutParams(big, big).apply { marginStart = dp(20); marginEnd = dp(20) })
                addView(round(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                    LinearLayout.LayoutParams(small, small))
            }
            addView(mediaControls, LinearLayout.LayoutParams(-1, -2))
            mediaAction = label("", 15, onAccent, 700).apply {
                gravity = Gravity.CENTER
                background = pressable(GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(accent)
                }, 14)
                visibility = View.GONE
            }
            addView(mediaAction, LinearLayout.LayoutParams(-1, dp(52)))
        }
    }

    private var mediaSquare: View? = null
    private var mediaWatch: View? = null

    /** Opens the video's own app (YouTube, ReVanced…) to see the picture move: parked only, the sound goes on anyway. */
    private fun watchVideo() {
        if (RoadWatch.moving()) Toast.makeText(this, "La vidéo se regarde à l’arrêt. Le son continue ici.", Toast.LENGTH_LONG).show()
        else mediaSource?.let(packageManager::getLaunchIntentForPackage)?.let(::startSafely)
    }

    /** What plays is a video (a wide picture): its app opens only when parked, wherever the card is touched. */
    private var mediaIsVideo = false
    private var mediaText: View? = null
    private lateinit var mediaWide: ImageView
    private lateinit var mediaProgress: View
    private lateinit var mediaBar: MediaTrack
    private lateinit var mediaElapsed: TextView
    private lateinit var mediaTotal: TextView
    private lateinit var mediaJumps: View
    private val progressTick = Runnable { renderProgress() }
    private var progressState: MediaState? = null

    /** The progress line of the media card, ticking each second while a video or a song with a length plays. */
    private fun renderProgress(shown: MediaState = progressState ?: media.snapshot()) {
        if (!::mediaProgress.isInitialized) return
        handler.removeCallbacks(progressTick)
        // Each second only the position is asked again, not the title and the picture.
        val state = media.moved(shown)
        progressState = state
        val hasMedia = state.source != null && (state.title != null || state.playing)
        val known = hasMedia && state.durationMs > 0 && state.positionMs >= 0
        mediaProgress.visibility = if (known) View.VISIBLE else View.GONE
        dockTrack?.visibility = if (known) View.VISIBLE else View.GONE
        if (!known) return
        dockTrack?.fraction = state.positionMs.toFloat() / state.durationMs
        mediaBar.fraction = state.positionMs.toFloat() / state.durationMs
        mediaElapsed.text = clock(state.positionMs)
        mediaTotal.text = clock(state.durationMs)
        mediaJumps.visibility = if (state.supports(PlaybackState.ACTION_SEEK_TO)) View.VISIBLE else View.INVISIBLE
        if (state.playing && homeInFront) handler.postDelayed(progressTick, 1_000)
    }

    private fun clock(ms: Long): String {
        val seconds = ms / 1000
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = (seconds % 60).toString().padStart(2, '0')
        return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
    }

    private val recent by lazy { RecentMedia(this) }
    private lateinit var recentGrid: LinearLayout
    private var recentTitle: View? = null

    /**
     * The Studio media card, laid out like the reference cabin's player: the cover small at the top with the app and
     * the radio key, what plays in large letters, one line for the useful action, the last covers played in one row,
     * and the transport at the foot around a round play key.
     */
    private fun studioMediaBody() {
        mediaBody.apply {
            addView(row().apply {
                addView(FrameLayout(context).apply {
                    roundedClip(this, 10)
                    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0xFF3E5FA8.toInt(), 0xFF22345E.toInt()))
                    mediaInitial = label("♪", 18, 0x99FFFFFF.toInt(), 700).apply { gravity = Gravity.CENTER }
                    addView(mediaInitial, FrameLayout.LayoutParams(-1, -1))
                    mediaArt = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    addView(mediaArt, FrameLayout.LayoutParams(-1, -1))
                    contentDescription = "En lecture"
                    setOnClickListener { openMediaSource() }
                }, LinearLayout.LayoutParams(dp(42), dp(42)))
                addView(column().apply {
                    addView(row().apply {
                        mediaApp = caps("Média", muted)
                        addView(mediaApp, LinearLayout.LayoutParams(0, -2, 1f))
                        mediaBars = EqualizerBars(context, studioBlue)
                        addView(mediaBars, LinearLayout.LayoutParams(dp(14), dp(10)))
                    })
                    mediaSubtitle = label("", 12, muted)
                    addView(mediaSubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(9) })
                // The radio, one tap away, as a small round key.
                addView(label("Radio", 11, studioBlue, 700).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(9), 0, dp(9), 0)
                    background = pressable(GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat(); setColor(tint(studioBlue, if (night) 0x33 else 0x1F))
                    }, 14)
                    contentDescription = "Écouter Radio Maroc & Coran"
                    setOnClickListener {
                        if (!mediaResume.play(RADIO_PACKAGE, media.live()))
                            packageManager.getLaunchIntentForPackage(RADIO_PACKAGE)?.let(::startSafely) ?: showApps(editing = false)
                    }
                    RadioMotion.pressScale(this, .94f)
                }, LinearLayout.LayoutParams(-2, dp(26)).apply { marginStart = dp(6) })
            })
            // What plays, large, where the reference shows the lyrics.
            mediaTitle = label("Rien en lecture", 20, text, 700).apply {
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.05f)
            }
            addView(mediaTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            mediaAction = label("", 12, studioBlue, 700).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(4))
                background = pressable(null, 8)
            }
            addView(mediaAction, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
            recentTitle = caps("Récents", muted)
            addView(recentTitle, wrap().apply { marginStart = dp(1) })
            recentGrid = column()
            addView(recentGrid, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(6) })
            mediaControls = row().apply {
                gravity = Gravity.CENTER
                fun button(icon: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(text)
                    background = pressable(null, 18)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    contentDescription = description
                    setOnClickListener { action() }
                }
                addView(button(R.drawable.ic_home_previous, "Précédent") { media.command(PlaybackState.ACTION_SKIP_TO_PREVIOUS) },
                    LinearLayout.LayoutParams(dp(36), dp(36)))
                playButton = button(R.drawable.ic_home_play, "Lecture") {
                    media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
                }.apply {
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                    setPadding(dp(11), dp(11), dp(11), dp(11))
                    background = pressable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(studioBlue) }, 22)
                    elevation = dp(3).toFloat()
                }
                addView(playButton, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginStart = dp(22); marginEnd = dp(22) })
                addView(button(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                    LinearLayout.LayoutParams(dp(36), dp(36)))
            }
            addView(mediaControls, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(8) })
        }
        renderRecent()
    }

    /**
     * The last things played as covers; a tap plays that one again (its own station when the app is running), or
     * opens the app. Studio: four in one row. Cabine: six, three by two, each with its name, like the reference
     * cabin's playlists. Empty places stay soft squares.
     */
    private fun renderRecent() {
        if (!::recentGrid.isInitialized) return
        recentGrid.removeAllViews()
        val items = recent.items
        // Nothing heard yet: no row of empty squares, the title goes with them.
        val none = if (items.isEmpty()) View.INVISIBLE else View.VISIBLE
        recentGrid.visibility = none
        recentTitle?.visibility = none
        val count = if (cabin) 6 else 4
        val perRow = if (cabin) 3 else 4
        (0 until count).chunked(perRow).forEachIndexed { line, indexes ->
            recentGrid.addView(row().apply {
                gravity = Gravity.FILL
                indexes.forEachIndexed { column, index ->
                    val item = items.getOrNull(index)
                    val cover = FrameLayout(context).apply {
                        roundedClip(this, if (cabin) 9 else 12)
                        background = shelf()
                        val bitmap = item?.let(recent::cover)
                        if (bitmap != null) addView(ImageView(context).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setImageBitmap(bitmap)
                        }, FrameLayout.LayoutParams(-1, -1))
                        else addView(label("♪", if (cabin) 14 else 18, tint(muted, 0x99), 700).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                    }
                    val cell: View = if (!cabin) cover else column().apply {
                        // A square cover as large as the cell allows, its name under it.
                        addView(FrameLayout(context).apply {
                            addView(object : FrameLayout(context) {
                                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                                    val size = minOf(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))
                                    val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
                                    super.onMeasure(exact, exact)
                                }
                            }.apply { addView(cover, FrameLayout.LayoutParams(-1, -1)) }, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                        }, LinearLayout.LayoutParams(-1, 0, 1f))
                        addView(label(item?.title.orEmpty(), 9, muted, 600).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = Gravity.CENTER_HORIZONTAL
                        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                    }
                    if (item != null) cell.apply {
                        contentDescription = "${item.title}, ${appLabel(item.source)}"
                        setOnClickListener {
                            if (!mediaResume.play(item.source, media.live(), item.mediaId))
                                packageManager.getLaunchIntentForPackage(item.source)?.let(::startSafely)
                        }
                        RadioMotion.pressScale(this, .94f)
                    }
                    addView(cell, LinearLayout.LayoutParams(0, -1, 1f).apply { if (column < indexes.size - 1) marginEnd = dp(if (cabin) 7 else 8) })
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { if (line > 0) topMargin = dp(if (cabin) 5 else 8) })
        }
    }

    /** The media card takes the colour of what plays, fading from the old one. */
    private fun washWith(color: Int) {
        if (color == mediaColor) return
        washFade?.cancel()
        val alpha = if (night) 0x4D else 0x2E
        fun paint(value: Int) {
            mediaWash.colors = intArrayOf(Color.argb(if (Color.alpha(value) == 0) 0 else alpha,
                Color.red(value), Color.green(value), Color.blue(value)), Color.TRANSPARENT)
        }
        val start = if (mediaColor == Color.TRANSPARENT) Color.argb(0, Color.red(color), Color.green(color), Color.blue(color)) else mediaColor
        washFade = ValueAnimator.ofObject(ArgbEvaluator(), start, color).apply {
            duration = 520
            addUpdateListener { paint(it.animatedValue as Int) }
            start()
        }
        mediaColor = color
    }

    private fun speedCard() = FrameLayout(this).apply {
        background = pressable(glass())
        // The driver's style: the road ahead with the speed over it, or the graduated dial.
        val styleName = prefs.getString(SPEED_STYLE, ROAD) ?: ROAD
        val brand = BrandGauge.Style.entries.firstOrNull { it.name == styleName }
        val dial: View = when {
            brand != null -> BrandGauge(context, brand, text, muted)
            styleName == DIAL -> SpeedGauge(context, getColor(R.color.home_gauge_track), shade(accent, Color.BLACK, .25f),
                shade(accent, Color.WHITE, .3f), text, muted)
            // Ice blue on the night road; a fuller blue by day, where the pale one would wash out.
            else -> RoadGauge(context, if (night) ROAD_BLUE else 0xFF2F86E8.toInt(), text, muted, carLogo.bitmap(), carColor(), night).also {
                roadGauge = it
                it.flat = studio
                it.vehicle = cabin
                currentSky().let { sky -> it.sky(sky.top, sky.mid) }
                outsideSky(it)
                it.guide(NavWatch.nav.value)
                debugCamera()?.let { metres -> it.camera(metres, 60) }
            }
        }
        gauge = dial as SpeedDial
        gauge.limit = activeLimit()
        // The road reaches the card's edges, clipped to its rounded corners; the dials keep a margin.
        val road = dial is RoadGauge
        if (road) clipToOutline = true
        // The foot of the card belongs to the navigation: the road stops above it, a dial sits above it.
        // Studio: no foot, the card is the route line and the car alone; a tap still opens the trip.
        (dial as? RoadGauge)?.footer(if (studio) 0f else dp(DRIVE_FOOTER).toFloat(),
            if (night) 0xF00B1018.toInt() else 0xF5F2F5F8.toInt())
        addView(dial, FrameLayout.LayoutParams(-1, -1).apply {
            if (!road) setMargins(dp(4), dp(4), dp(4), dp(DRIVE_FOOTER + 4))
        })
        // Altitude in the upper left corner, the limit as a road sign in the upper right.
        addView(column().apply {
            altitudeText = label("", 11, muted, 600)
            addView(altitudeText, LinearLayout.LayoutParams(-1, -2))
            if (studio) visibility = View.GONE
        }, FrameLayout.LayoutParams(dp(90), -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(10), 0, 0) })
        limitSign = LimitSign(context).apply { drawnByGauge = cabin && road; limit = activeLimit() }
        addView(limitSign,
            // Cabine: in the upper left, where the reference cabin shows its round signs.
            FrameLayout.LayoutParams(dp(34), dp(34), Gravity.TOP or if (cabin) Gravity.START else Gravity.END)
                .apply { setMargins(dp(10), dp(8), dp(10), 0) })
        cameraBadge = label("", 12, Color.WHITE, 700).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(0xFFE5262E.toInt()) }
            setCompoundDrawablesRelativeWithIntrinsicBounds(getDrawable(R.drawable.ic_home_camera)?.mutate()?.apply {
                setTint(Color.WHITE)
                setBounds(0, 0, dp(14), dp(14))
            }, null, null, null)
            compoundDrawablePadding = dp(4)
            visibility = View.GONE
        }
        addView(cameraBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })
        // Over the road's dark band the trip line is light in both themes.
        // The trip summary is the first line of the card's foot, under the road's line.
        speedStatus = label("", 12, text, 700).apply {
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
            if (studio) {
                // Studio and Cabine: in a pill under the speed, clear of the car drawn at the card's foot.
                setPadding(dp(10), 0, dp(10), 0)
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(tint(studioCard, 0xE6)) }
            }
        }
        addView(speedStatus, if (studio) FrameLayout.LayoutParams(-2, dp(24), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(72) }
            else FrameLayout.LayoutParams(-1, dp(24), Gravity.BOTTOM).apply { bottomMargin = dp(DRIVE_FOOTER - 31) })
        addView(mapsCard().apply { if (studio) visibility = View.GONE }, FrameLayout.LayoutParams(-1, dp(DRIVE_FOOTER), Gravity.BOTTOM))
        contentDescription = "Vitesse et trajet"
        setOnClickListener {
            if (!gps.permitted()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            else showTrip()
        }
    }

    /**
     * The navigation card: « Naviguer » in the chosen app (Google Maps or Waze), then one scrolling row of places
     * (Maison, Travail, the driver's own) and quick searches around the car. While the app guides, the card shows the
     * guidance instead: the turn arrow, the distance to the turn, the instruction, the time left and the arrival.
     */
    private fun mapsCard() = column().apply {
        // The foot of the driving card: no frame of its own; the road card draws the line above it. With a dial
        // instead of the road, a hairline stands in.
        addView(View(context).apply { setBackgroundColor(if (roadGauge == null) tint(text, 0x1F) else Color.TRANSPARENT) },
            LinearLayout.LayoutParams(-1, dp(1)))
        setPadding(dp(8), dp(4), dp(8), dp(6))
        // The arrival, in cells, only while the road card guides.
        statsTop = statRow(13, 9).apply { visibility = View.GONE }
        addView(statsTop, LinearLayout.LayoutParams(-1, dp(34)))
        // The trip, in a style of its own: one slim line, small labels and bold values, so it never reads like
        // the arrival's cells.
        tripLine = row().apply {
            gravity = Gravity.CENTER
            // Time, distance, average speed: each with its own coloured icon instead of a word.
            listOf(R.drawable.ic_home_clock to navColor, R.drawable.ic_home_distance to prayerColor,
                R.drawable.ic_home_speed to appsColor).forEachIndexed { index, (icon, color) ->
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(color)
                }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { if (index > 0) marginStart = dp(12) })
                addView(label("", 12, text, 700).apply { maxLines = 1 }, wrap().apply { marginStart = dp(4) })
            }
            contentDescription = "Trajet en cours"
            setOnClickListener { if (lastNav != null) { if (!navigation.resume()) navMissing() } else showTrip() }
        }
        addView(tripLine, LinearLayout.LayoutParams(-1, dp(24)).apply { topMargin = dp(2) })
        addView(row().apply {
            navRow = this
            visibility = View.GONE
            background = pressable(null, 12)
            setPadding(dp(8), 0, dp(4), 0)
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(tint(navColor, 0x33)) }
                navIcon = ImageView(context).apply {
                    setImageResource(R.drawable.ic_home_navigation)
                    imageTintList = ColorStateList.valueOf(navColor)
                    rotation = 45f
                }
                addView(navIcon, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(column().apply {
                navTitle = label("Naviguer", 15, text, 700, condensed = true)
                navDetail = label(navigation.app().label, 13, muted, 600)
                addView(navTitle)
                addView(navDetail)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            navEta = label("", 13, navColor, 700).apply {
                gravity = Gravity.END
                maxLines = 2
                ellipsize = null
                visibility = View.GONE
            }
            addView(navEta, wrap().apply { marginStart = dp(6) })
            navChevron = ImageView(context).apply {
                setImageResource(R.drawable.ic_home_chevron)
                imageTintList = ColorStateList.valueOf(navColor)
            }
            addView(navChevron, LinearLayout.LayoutParams(dp(18), dp(18)))
            contentDescription = "Naviguer"
            setOnClickListener {
                // While guiding, back to the guidance; otherwise straight to choosing a destination.
                val opened = if (NavWatch.nav.value != null) navigation.resume() else navigation.open()
                if (!opened) Toast.makeText(context, "${navigation.app().label} n’est pas installé.", Toast.LENGTH_LONG).show()
            }
            RadioMotion.pressScale(this, .97f)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        placesRow = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row().also { placesStrip = it })
        }
        addView(placesRow, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(4) })
        renderPlaces()
    }

    private lateinit var navIcon: ImageView
    private lateinit var navRow: View
    private lateinit var statsTop: LinearLayout
    private lateinit var tripLine: LinearLayout
    private var footMessage = false

    /** Three cells side by side, each a value in bold over a small label, with hairlines between them. */
    private fun statRow(valueSize: Int, labelSize: Int) = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        repeat(3) { index ->
            if (index > 0) addView(View(context).apply { setBackgroundColor(tint(text, 0x24)) }, LinearLayout.LayoutParams(dp(1), dp(20)))
            addView(column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(label("", valueSize, text, 700, condensed = true).apply { gravity = Gravity.CENTER; includeFontPadding = false })
                addView(label("", labelSize, muted, 600).apply { gravity = Gravity.CENTER; letterSpacing = .08f; includeFontPadding = false },
                    wrap().apply { topMargin = dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    /** Fills a [statRow]: each cell's value, its label, and a colour for the value (null = the text colour). */
    private fun LinearLayout.stats(vararg cells: Triple<String, String, Int?>) {
        cells.forEachIndexed { index, (value, name, color) ->
            val cell = getChildAt(index * 2) as LinearLayout
            (cell.getChildAt(0) as TextView).apply { this.text = value; setTextColor(color ?: this@HomeActivity.text) }
            (cell.getChildAt(1) as TextView).text = name.uppercase(Locale.FRENCH)
        }
    }

    /** The trip's time, distance and average speed, beside their icons. */
    private fun renderTrip() {
        val current = trip.trip
        val elapsed = current.startedAt.takeIf { it > 0 }?.let { System.currentTimeMillis() - it }?.coerceAtLeast(0) ?: 0
        val average = current.averageKmh?.let { "$it km/h" } ?: "—"
        listOf(hours(elapsed), kilometres(current.meters), average).forEachIndexed { index, value ->
            (tripLine.getChildAt(index * 2 + 1) as TextView).text = value
        }
        tripLine.contentDescription = "Trajet ${hours(elapsed)}, ${kilometres(current.meters)}, moyenne $average"
    }

    /**
     * The foot of the driving card. Idle: the trip in three cells, then the destinations. While the « Route » card
     * guides: the arrival (in Google Maps' traffic colour), the time and the distance left, then the trip. With a
     * dial style, which cannot draw the turn, the turn's row stays under the trip.
     */
    private fun renderFoot() {
        if (!::statsTop.isInitialized) return
        val nav = lastNav
        val roadGuides = nav != null && roadGauge != null
        speedStatus.visibility = if (footMessage && !roadGuides) View.VISIBLE else View.INVISIBLE
        statsTop.visibility = if (roadGuides) View.VISIBLE else View.GONE
        if (roadGuides) statsTop.stats(Triple(nav!!.arrival ?: "—", "Arrivée", nav.flow?.color),
            Triple(nav.remaining ?: "—", "Restant", nav.flow?.color), Triple(nav.distance ?: "—", "Distance", null))
        renderTrip()
        tripLine.visibility = if (footMessage && !roadGuides) View.INVISIBLE else View.VISIBLE
        // Under the arrival's cells the trip sits in a pill; alone, it is a plain line.
        tripLine.background = if (roadGuides) pressable(GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(getColor(R.color.home_chip))
            setStroke(dp(1), getColor(R.color.home_card_border))
        }, 10) else null
        (tripLine.layoutParams as LinearLayout.LayoutParams).let {
            val height = if (roadGuides) dp(30) else dp(24)
            val top = if (roadGuides) dp(8) else dp(2)
            if (it.height != height || it.topMargin != top) { it.height = height; it.topMargin = top; tripLine.requestLayout() }
        }
        navRow.visibility = if (nav != null && roadGauge == null) View.VISIBLE else View.GONE
        placesRow.visibility = if (nav == null) View.VISIBLE else View.GONE
    }
    private lateinit var navEta: TextView
    private lateinit var navChevron: ImageView
    private lateinit var placesRow: View
    private lateinit var placesStrip: LinearLayout

    private fun chip(icon: Int, title: String, iconColor: Int, action: () -> Unit, long: (() -> Unit)? = null) = row().apply {
        gravity = Gravity.CENTER
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.home_chip))
            setStroke(dp(1), getColor(R.color.home_card_border))
        }, 12)
        setPadding(dp(10), 0, dp(12), 0)
        addView(ImageView(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(iconColor)
        }, LinearLayout.LayoutParams(dp(15), dp(15)))
        addView(label(title, 13, text, 700), wrap().apply { marginStart = dp(6) })
        contentDescription = title
        setOnClickListener { action() }
        long?.let { handler -> setOnLongClickListener { handler(); true } }
        RadioMotion.pressScale(this, .94f)
    }

    /** Maison, Travail, the driver's places, then the quick searches, in one row that scrolls sideways. */
    private fun renderPlaces() {
        if (!::placesStrip.isInitialized) return
        placesStrip.removeAllViews()
        fun add(view: View) = placesStrip.addView(view, LinearLayout.LayoutParams(-2, -1).apply {
            if (placesStrip.childCount > 0) marginStart = dp(6)
        })
        add(chip(R.drawable.ic_home_navigation, "Naviguer", Color.WHITE, { openNavigation() }).apply {
            background = pressable(GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(navColor) }, 12)
            (getChildAt(0) as ImageView).rotation = 45f
            // The icon alone, so Maison and Travail stay in view beside it.
            getChildAt(1).visibility = View.GONE
            setPadding(dp(14), 0, dp(14), 0)
            contentDescription = "Naviguer : choisir une destination"
        })
        Place.entries.forEach { place -> add(chip(place.icon, place.label, navColor, { goTo(place) }, { editPlace(place) })) }
        myPlaces().forEach { saved ->
            add(chip(R.drawable.ic_home_location, saved.name, navColor, {
                if (!navigation.goTo(saved.number)) navMissing()
            }, { editMyPlace(saved) }))
        }
        QuickSearch.entries.forEach { search ->
            add(chip(search.icon, search.label, weatherColor, { if (!navigation.search(search.query)) navMissing() }))
        }
    }

    /** Whether the live map replaces the favourites on the first page (Réglages › Navigation › Carte sur l’accueil). */
    private fun carColor() = prefs.getInt(CAR_COLOR, CAR_COLORS.getValue("Blanc"))

    private fun mapOnHome() = prefs.getBoolean(MAP_ON_HOME, true)

    private fun navMissing() = Toast.makeText(this, "${navigation.app().label} n’est pas installé.", Toast.LENGTH_LONG).show()

    // The driver's own places, stored like the saved phone numbers: a name and an address or position.
    private fun myPlaces(): List<SavedNumber> = SavedNumber.decode(prefs.getString(MY_PLACES, null))

    private fun saveMyPlaces(list: List<SavedNumber>) = prefs.edit().putString(MY_PLACES, SavedNumber.encode(list)).apply()

    /** Adds a place, or renames, moves or removes one (an empty address removes it). */
    private fun editMyPlace(existing: SavedNumber?, after: () -> Unit = {}) {
        val name = EditText(this).apply {
            hint = "Nom (Mosquée, Famille…)"
            setText(existing?.name.orEmpty())
            setSingleLine()
        }
        val address = EditText(this).apply {
            hint = "Adresse ou lieu"
            setText(existing?.number.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS
            setSingleLine()
        }
        fun store(value: String?) {
            val list = myPlaces().filter { it != existing }.toMutableList()
            val target = value?.trim().orEmpty()
            if (target.isNotEmpty()) list += SavedNumber(name.text.toString().trim().ifEmpty { target }, target)
            saveMyPlaces(list)
            renderPlaces()
            after()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(existing?.name ?: "Nouveau lieu")
            .setView(column().apply {
                setPadding(dp(20), dp(4), dp(20), 0)
                addView(name)
                addView(address)
            })
            .setPositiveButton("Enregistrer") { _, _ -> store(address.text.toString()) }
            .setNegativeButton("Annuler", null)
            .setNeutralButton(if (existing != null) "Supprimer" else "Ma position") { _, _ ->
                if (existing != null) store(null)
                else currentPosition()?.let(::store)
                    ?: Toast.makeText(this, "Position pas encore disponible.", Toast.LENGTH_LONG).show()
            }
        dialog.show()
    }

    private lateinit var navTitle: TextView
    private lateinit var navDetail: TextView

    /**
     * While the navigation app guides, the card shows its guidance: the turn arrow and the distance to the turn in
     * large, the instruction, and the time left with the arrival on the right. The places row makes way for it.
     */
    private fun renderNav(nav: NavInfo?) {
        // The trip to offer again at the next start: guided until now, forgotten once it ends near the destination.
        val now = System.currentTimeMillis()
        if (nav != null) {
            if (NavWatch.ownTrip && now - prefs.getLong(TRIP_GUIDED_AT, 0L) > 60_000) prefs.edit().putLong(TRIP_GUIDED_AT, now).apply()
            if (islandResume != null) { islandResume = null; renderIsland() }
        } else {
            if (lastNav != null && NavWatch.ownTrip && (Navigation.meters(lastNav?.distance) ?: Double.MAX_VALUE) < 800) navigation.tripArrived()
            if (routeShown) { ownMap.route(emptyList()); routeShown = false }
            routeAt = 0L
        }
        guiding = nav != null
        // The turn is shown once: on the road of the « Route » card when that style is on, else on the map.
        ownMap.guide(nav.takeIf { roadGauge == null })
        lastNav = nav
        renderFlow()
        roadGauge?.guide(nav)
        renderGuideBanner(nav)
        renderRoadCorner()
        renderTurnIsland()
        quiet?.turn(nav)
        renderFoot()
        if (!::navTitle.isInitialized) return
        navTitle.setTextColor(text)
        if (nav == null) {
            navIcon.setImageResource(R.drawable.ic_home_navigation)
            navIcon.imageTintList = ColorStateList.valueOf(navColor)
            navIcon.rotation = 45f
            navTitle.text = "Naviguer"
            navTitle.maxLines = 1
            navDetail.text = currentStreet ?: navigation.app().label
            navDetail.maxLines = 1
            navDetail.setTextColor(muted)
            navEta.visibility = View.GONE
            navChevron.visibility = View.VISIBLE
            return
        }
        // The « Route » card draws the turn on the road and its foot shows the trip in cells: nothing more here.
        if (roadGauge != null) return
        if (nav.arrow != null) {
            navIcon.setImageDrawable(nav.arrow)
            navIcon.rotation = 0f
        }
        val title = nav.step ?: nav.remaining ?: "Guidage"
        navTitle.text = title
        // A second line that adds something: the instruction, else the street, never the title again.
        // Maps writes « 8.5 km » with non-breaking or narrow spaces: compare without any kind of space.
        fun plain(value: String) = value.filterNot { it.isWhitespace() }.lowercase() // isWhitespace covers U+00A0, U+202F
        fun differs(value: String?) = value?.takeIf { it.isNotBlank() && plain(it) != plain(title) }
        navDetail.text = differs(nav.instruction)
            ?: currentStreet?.let { "Sur $it" }
            ?: differs(nav.distance)?.let { "$it restants" }
            ?: "Continuer tout droit"
        navDetail.maxLines = 2
        navDetail.setTextColor(text)
        navEta.text = listOfNotNull(nav.remaining, nav.arrival).joinToString("\n")
        navEta.setTextColor(nav.flow?.color ?: text)
        navEta.visibility = if (navEta.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        navChevron.visibility = View.GONE
    }

    /** The driver's own name, once they have given one; « Conducteur 1 » is not said in the greeting. */
    private fun driverName() = prefs.getString("${Profiles.NAME}${profiles.active}", null)?.takeIf { it.isNotBlank() }

    /** A touch on the greeting: who drives now. */
    private fun askDriver() {
        val names = (0 until profiles.count).map { profiles.name(it) }
        AlertDialog.Builder(this)
            .setTitle("Qui conduit ?")
            .setSingleChoiceItems(names.toTypedArray(), profiles.active) { dialog, index ->
                dialog.dismiss()
                if (profiles.switchTo(index)) {
                    Toast.makeText(this, "Bienvenue ${names[index]}", Toast.LENGTH_SHORT).show()
                    recreate()
                }
            }
            .setNeutralButton("Renommer") { _, _ -> renameDriver() }
            .show()
    }

    private fun renameDriver() {
        val index = profiles.active
        val field = android.widget.EditText(this).apply {
            setText(driverName().orEmpty())
            hint = "Prénom"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        AlertDialog.Builder(this)
            .setTitle("Nom de ${profiles.name(index)}")
            .setView(FrameLayout(this).apply {
                setPadding(dp(20), dp(4), dp(20), 0)
                addView(field, FrameLayout.LayoutParams(-1, -2))
            })
            .setPositiveButton("Enregistrer") { _, _ -> profiles.rename(index, field.text.toString()); recreate() }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /**
     * The driver's own Google key for the traffic along the trip (Google's Routes API): explained step by step, with
     * the app's name and signature to keep the key to Incar Drive, and the daily cap that keeps it free.
     */
    private var lastNav: NavInfo? = null

    /** The navigation app on its « where to? » screen. */
    private fun openNavigation() {
        if (!navigation.open()) navMissing()
    }

    /** Debug builds only: a camera at « debug_camera » metres, to preview it on the road without driving past one. */
    private fun debugCamera(): Int? =
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && prefs.contains("debug_camera"))
            prefs.getInt("debug_camera", 200) else null

    /**
     * On the « Route » card, guidance and cameras take the top left corner and the bottom line: the altitude steps
     * aside and the trip summary gives way to the time left and the arrival.
     */
    private fun renderRoadCorner() {
        if (roadGauge == null || !::altitudeText.isInitialized) return
        val busy = lastNav != null || islandCamera != null
        altitudeText.visibility = if (busy) View.INVISIBLE else View.VISIBLE
        // The time left and the arrival are at the card's foot, in the traffic's colour; the trip line stays above it.
    }

    /** The next turn goes to the island only where the navigation card is not on screen: page 2 or under a panel. */
    private fun renderTurnIsland() {
        val nav = lastNav
        val hidden = (::pager.isInitialized && pager.page != 0) || shownPage != Page.HOME
        islandTurn = if (nav != null && hidden) nav.turnLine() ?: nav.summary() else null
        renderIsland()
    }

    private fun destination(place: Place) = prefs.getString(place.key, null)?.takeIf { it.isNotBlank() }

    /**
     * Guidance to the address set in Incar Drive, or else to the place saved as Home or Work in the driver's Google
     * Maps account, which Maps finds by its label.
     */
    private fun goTo(place: Place) {
        val own = destination(place)
        val opened = if (own != null) navigation.goTo(own) else navigation.goToSaved(work = place == Place.WORK)
        if (!opened) navMissing()
        // The navigation app opens for a moment to start guiding; the home screen then comes back by itself.
        else if (Settings.canDrawOverlays(this)) Toast.makeText(this, "Calcul de l’itinéraire vers ${place.label}…", Toast.LENGTH_SHORT).show()
        else Toast.makeText(this, "Pour revenir seul à l’accueil : autorise la superposition (Réglages › Navigation › Bulle de guidage).",
            Toast.LENGTH_LONG).show()
    }

    private fun describe(target: String?) = when {
        target == null -> "Celle de ${navigation.app().label}"
        COORDINATES.matches(target) -> "Position enregistrée ($target)"
        else -> target
    }

    /** Type an address, or save where the car is now. An empty address removes the place. */
    private fun editPlace(place: Place, after: () -> Unit = {}) {
        val field = EditText(this).apply {
            setText(destination(place).orEmpty())
            hint = "Adresse, quartier ou lieu"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_POSTAL_ADDRESS
            setSingleLine()
            selectAll()
        }
        fun save(value: String?) {
            prefs.edit().putString(place.key, value?.trim()?.takeIf { it.isNotEmpty() }).apply()
            renderPlaces()
            after()
        }
        AlertDialog.Builder(this)
            .setTitle(place.label)
            .setMessage("Laisser vide pour utiliser l’adresse ${place.label} enregistrée dans Google Maps.")
            .setView(FrameLayout(this).apply {
                setPadding(dp(20), dp(4), dp(20), 0)
                addView(field)
            })
            .setPositiveButton("Enregistrer") { _, _ -> save(field.text.toString()) }
            .setNegativeButton("Annuler", null)
            .setNeutralButton("Ma position") { _, _ ->
                val here = currentPosition()
                if (here == null) {
                    Toast.makeText(this, if (gps.permitted()) "Position pas encore disponible : réessaie dans un instant."
                        else "Autorise la localisation pour enregistrer ta position.", Toast.LENGTH_LONG).show()
                    if (!gps.permitted()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), 1)
                } else {
                    save(here)
                    Toast.makeText(this, "${place.label} : position enregistrée", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private var askedLocation = false
    private var lastPositionSave = 0L
    /** The map shows a remembered place (no fix yet); the first fix replaces it. */
    private var mapGuess = false

    /**
     * Until the GPS answers, the map is centred on the device's last known fix, else the last position Incar Drive
     * saw, else the chosen city, instead of an empty « En attente du GPS ». The street chip says it is not live.
     */
    private fun showMapGuess() {
        if (gps.snapshot().speed.kmh != null) return
        val spot = (currentPosition() ?: prefs.getString(LAST_POSITION, null))?.split(',')
            ?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 }?.let { it[0] to it[1] }
            ?: info.city.value.let { it.latitude to it.longitude }
        ownMap.position(spot.first, spot.second, null, null)
        mapGuess = true
        ownMap.street(if (gps.permitted()) "Dernière position connue" else "Position non autorisée")
    }

    /** The freshest last known fix of the device, as « latitude,longitude ». */
    private fun currentPosition(): String? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val manager = getSystemService(LocationManager::class.java) ?: return null
        val fix = runCatching {
            manager.getProviders(true).mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time }
        }.getOrNull() ?: return null
        return String.format(Locale.US, "%.6f,%.6f", fix.latitude, fix.longitude)
    }

    private fun favoritesCard() = column().apply {
        background = glass()
        setPadding(dp(10), dp(12), dp(10), dp(10))
        addView(row().apply {
            addView(caps("Favoris"), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
            addView(label("Modifier", 12, muted, 600).apply {
                setPadding(dp(8), dp(4), dp(6), dp(4))
                setOnClickListener { showApps(editing = true) }
            })
        })
        favoritesGrid = column()
        addView(favoritesGrid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
    }

    private fun dock() = if (cabin) cabinDock() else if (studio) studioDock() else row().apply {
        dockBar = this
        background = glass(18)
        elevation = dp(6).toFloat()
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(5), dp(4), dp(5), dp(4))
        fun item(page: Page?, icon: Int, title: String, color: Int, action: () -> Unit) = row().apply {
            gravity = Gravity.CENTER
            tag = color
            setPadding(dp(10), 0, dp(12), 0)
            addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(color)
                tag = "icon"
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(label(title, 13, text, 600).apply { tag = "label" }, wrap().apply { marginStart = dp(6) })
            contentDescription = title
            setOnClickListener { action() }
            page?.let { dockItems[it] = this }
        }
        // The home screen's pages first, each as wide as its name…
        addView(item(Page.HOME, R.drawable.ic_home_home, "Accueil", accent) { closePanel(); pager.show(0) }, LinearLayout.LayoutParams(0, -1, 1f))
        addView(item(Page.DIALER, R.drawable.ic_home_phone, "Téléphone", phoneColor) { dialer.show() }, LinearLayout.LayoutParams(0, -1, 1.25f))
        addView(item(Page.APPS, R.drawable.ic_home_apps, "Applis", appsColor) { showApps(editing = false) }, LinearLayout.LayoutParams(0, -1, 1f))
        addView(item(Page.SETTINGS, R.drawable.ic_home_settings, "Réglages", muted) { showSettings() }, LinearLayout.LayoutParams(0, -1, 1.15f))
        // …then the driver's apps, as logos, like the dock of a phone.
        dockDivider = View(context).apply { setBackgroundColor(tint(text, 0x26)) }
        addView(dockDivider,
            LinearLayout.LayoutParams(dp(1), dp(24)).apply { marginStart = dp(6); marginEnd = dp(6) })
        dockApps = row().apply { gravity = Gravity.CENTER_VERTICAL }
        addView(dockApps, LinearLayout.LayoutParams(-2, -1))
        renderDockApps()
        post { markDock(Page.HOME) }
    }

    private lateinit var dockArt: ImageView
    private lateinit var dockTitle: TextView
    private var dockPlayer: View? = null
    private var dockHasMedia = false

    /**
     * The dock's small player, only while something plays and the media card is out of sight (second page, or a
     * panel open): on the home page the card already shows it.
     */
    private fun renderDockPlayer() {
        val cardInView = shownPage == Page.HOME && (!::pager.isInitialized || pager.page == 0)
        dockPlayer?.visibility = if (dockHasMedia && !cardInView) View.VISIBLE else View.GONE
    }
    private lateinit var dockPlay: ImageButton

    /**
     * The Studio dock: the four pages as icons on the left, the driver's apps in the middle, and a small player on the
     * right (artwork, title, play and next), all on one light bar.
     */
    private fun studioDock() = row().apply {
        dockBar = this
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), 0, dp(2), 0)
        // The home key alone on the left, as an icon.
        addView(FrameLayout(context).apply {
            tag = accent
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_home_home)
                imageTintList = ColorStateList.valueOf(accent)
                tag = "icon"
            }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            contentDescription = "Accueil"
            setOnClickListener { closePanel(); pager.show(0) }
            RadioMotion.pressScale(this, .9f)
            dockItems[Page.HOME] = this
        }, LinearLayout.LayoutParams(dp(42), dp(40)))
        // The weather outside, where the photo's car shows the cabin temperature.
        addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            weatherIcon = WeatherIcon(context, weatherColor)
            addView(weatherIcon, LinearLayout.LayoutParams(dp(22), dp(22)))
            weatherText = label("—", 16, text, 700)
            addView(weatherText, wrap().apply { marginStart = dp(5) })
            weatherDetail = label("", 11, muted).apply { visibility = View.GONE }
            addView(weatherDetail)
            contentDescription = "Météo"
        }, wrap().apply { marginStart = dp(6) })
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        // In the middle, soft coloured keys: the phone, the apps, the settings, then the driver's apps.
        fun key(page: Page, icon: Int, title: String, color: Int, action: () -> Unit) = FrameLayout(context).apply {
            tag = color
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply { cornerRadius = dp(11).toFloat(); setColor(tint(color, if (night) 0x33 else 0x24)) }
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(color)
                    tag = "icon"
                }, FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
            }, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER))
            contentDescription = title
            setOnClickListener { action() }
            RadioMotion.pressScale(this, .9f)
            dockItems[page] = this
        }
        listOf(key(Page.DIALER, R.drawable.ic_home_phone, "Téléphone", phoneColor) { dialer.show() },
            key(Page.APPS, R.drawable.ic_home_apps, "Applis", appsColor) { showApps(editing = false) },
            key(Page.SETTINGS, R.drawable.ic_home_settings, "Réglages", muted) { showSettings() }).forEach {
            addView(it, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        dockDivider = View(context).apply { setBackgroundColor(tint(text, 0x1F)) }
        addView(dockDivider, LinearLayout.LayoutParams(dp(1), dp(20)).apply { marginStart = dp(4); marginEnd = dp(2) })
        dockApps = row().apply { gravity = Gravity.CENTER_VERTICAL }
        addView(dockApps, LinearLayout.LayoutParams(-2, -1))
        renderDockApps()
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        // The small player: artwork, title, play and next; away while nothing plays (the media card says so already).
        addView(row().apply {
            dockPlayer = this
            gravity = Gravity.CENTER_VERTICAL
            background = pressable(null, 12)
            dockArt = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                roundedClip(this, 8)
                setImageResource(R.drawable.ic_home_play)
                imageTintList = ColorStateList.valueOf(muted)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = shelf()
            }
            addView(dockArt, LinearLayout.LayoutParams(dp(32), dp(32)))
            dockTitle = label("Rien en lecture", 12, text, 700)
            addView(dockTitle, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(7) })
            fun button(icon: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(text)
                background = pressable(null, 12)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(7), dp(7), dp(7), dp(7))
                contentDescription = description
                setOnClickListener { action() }
            }
            dockPlay = button(R.drawable.ic_home_play, "Lecture") {
                media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
            }
            addView(dockPlay, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(button(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                LinearLayout.LayoutParams(dp(30), dp(30)))
            contentDescription = "Lecteur"
            setOnClickListener { openMediaSource() }
        }, LinearLayout.LayoutParams(dp(168), -1))
        // The next prayer on the right, where the photo's car shows the passenger's temperature.
        addView(column().apply {
            gravity = Gravity.END
            prayerText = label("Salat", 13, text, 700)
            prayerDetail = label("", 10, prayerColor, 700)
            addView(prayerText, wrap())
            addView(prayerDetail, wrap())
            contentDescription = "Prochaine prière"
        }, wrap().apply { marginStart = dp(8); marginEnd = dp(6) })
        post { markDock(Page.HOME) }
    }

    /**
     * The Cabine dock: thin and plain, like the reference cabin: home and the weather on the left, the keys and the
     * driver's apps as bare icons in the middle, the player in a white pill and the next prayer on the right.
     */
    private fun cabinDock() = row().apply {
        dockBar = this
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(2), 0, dp(2), 0)
        // The home key alone on the left, as an icon.
        addView(FrameLayout(context).apply {
            tag = accent
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_home_home)
                imageTintList = ColorStateList.valueOf(accent)
                tag = "icon"
            }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            contentDescription = "Accueil"
            setOnClickListener { closePanel(); pager.show(0) }
            RadioMotion.pressScale(this, .9f)
            dockItems[Page.HOME] = this
        }, LinearLayout.LayoutParams(dp(50), dp(46)))
        // The weather is at the top of the Cabine, beside the time.
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        // In the middle, soft coloured keys: the phone, the apps, the settings, then the driver's apps.
        fun key(page: Page, icon: Int, title: String, color: Int, action: () -> Unit) = FrameLayout(context).apply {
            tag = color
            addView(FrameLayout(context).apply {
                addView(ImageView(context).apply {
                    setImageResource(icon)
                    imageTintList = ColorStateList.valueOf(color)
                    tag = "icon"
                }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
            }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
            contentDescription = title
            setOnClickListener { action() }
            RadioMotion.pressScale(this, .9f)
            dockItems[page] = this
        }
        listOf(key(Page.DIALER, R.drawable.ic_home_phone, "Téléphone", phoneColor) { dialer.show() },
            key(Page.APPS, R.drawable.ic_home_apps, "Applis", appsColor) { showApps(editing = false) },
            key(Page.SETTINGS, R.drawable.ic_home_settings, "Réglages", muted) { showSettings() }).forEach {
            addView(it, LinearLayout.LayoutParams(dp(50), dp(46)))
        }
        dockDivider = View(context).apply { setBackgroundColor(tint(text, 0x1F)) }
        addView(dockDivider, LinearLayout.LayoutParams(dp(1), dp(26)).apply { marginStart = dp(4); marginEnd = dp(2) })
        dockApps = row().apply { gravity = Gravity.CENTER_VERTICAL }
        addView(dockApps, LinearLayout.LayoutParams(-2, -1))
        renderDockApps()
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        // The small player: artwork, title, play and next; away while nothing plays (the media card says so already).
        addView(row().apply {
            dockPlayer = this
            gravity = Gravity.CENTER_VERTICAL
            background = pressable(GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(if (night) 0xFF1C2028.toInt() else Color.WHITE) }, 22)
            setPadding(dp(6), 0, dp(4), 0)
            dockArt = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                roundedClip(this, 8)
                setImageResource(R.drawable.ic_home_play)
                imageTintList = ColorStateList.valueOf(muted)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = shelf()
            }
            addView(dockArt, LinearLayout.LayoutParams(dp(36), dp(36)))
            dockTitle = label("Rien en lecture", 12, text, 700)
            // Cabine: the title with the progress line under it, as in the reference cabin's dock.
            addView(column().apply {
                addView(dockTitle)
                dockTrack = MediaTrack(context, tint(text, if (night) 0x33 else 0x1F), studioBlue)
                addView(dockTrack, LinearLayout.LayoutParams(-1, dp(2)).apply { topMargin = dp(3) })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(7) })
            fun button(icon: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(text)
                background = pressable(null, 12)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(7), dp(7), dp(7), dp(7))
                contentDescription = description
                setOnClickListener { action() }
            }
            dockPlay = button(R.drawable.ic_home_play, "Lecture") {
                media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
            }
            addView(dockPlay, LinearLayout.LayoutParams(dp(38), dp(42)))
            addView(button(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                LinearLayout.LayoutParams(dp(38), dp(42)))
            contentDescription = "Lecteur"
            setOnClickListener { openMediaSource() }
        }, LinearLayout.LayoutParams(dp(196), dp(44)))
        // The next prayer on the right, where the photo's car shows the passenger's temperature.
        addView(column().apply {
            gravity = Gravity.END
            prayerText = label("Salat", 14, text, 700)
            prayerDetail = label("", 12, prayerColor, 700)
            addView(prayerText, wrap())
            addView(prayerDetail, wrap())
            contentDescription = "Prochaine prière, voir la journée"
            // The day's five prayers are on the second page.
            setOnClickListener { closePanel(); pager.show(1) }
        }, wrap().apply { marginStart = dp(8); marginEnd = dp(6) })
        post { markDock(Page.HOME) }
    }

    /**
     * The Cabine player, like the reference cabin's: the app on top, the cover large and square in the middle, the
     * title and artist under it, the useful action, and the three transport keys at the foot.
     */
    private fun cabinMediaBody() {
        mediaBody.apply {
            addView(row().apply {
                // Tabs, like the reference cabin's music: its home, the large player, and the media apps.
                mediaApp = caps("Média", muted)
                cabinTabs = listOf(CABIN_HOME to "Accueil", CABIN_RADIO to "Radio", CABIN_PLAYER to "Lecteur", CABIN_APPS to "Applis")
                    .map { (page, name) ->
                        label(name, 12, muted, 700).apply {
                            tag = page
                            setPadding(dp(2), dp(3), dp(8), dp(3))
                            setOnClickListener { showCabinPage(page) }
                        }.also { addView(it, wrap()) }
                    }
                addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                mediaBars = EqualizerBars(context, studioBlue)
                addView(mediaBars, LinearLayout.LayoutParams(dp(14), dp(10)).apply { marginEnd = dp(4) })
            })
            // Two pages in the card, like the reference cabin's music: its home (tiles, the last radios, a small
            // player at the foot) and, from a tap on what plays, the large player.
            addView(FrameLayout(context).apply {
                cabinHome = cabinHomePage()
                addView(cabinHome, FrameLayout.LayoutParams(-1, -1))
                cabinPlayer = column().apply {
                    // The cover, as large as the card allows and always square.
                    addView(FrameLayout(context).apply {
                        addView(object : FrameLayout(context) {
                            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                                val size = minOf(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))
                                val exact = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
                                super.onMeasure(exact, exact)
                            }
                        }.apply {
                            roundedClip(this, 14)
                            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                                intArrayOf(0xFF4A6FD0.toInt(), 0xFF233B73.toInt()))
                            elevation = dp(4).toFloat()
                            mediaInitial = label("♪", 34, 0x99FFFFFF.toInt(), 700).apply { gravity = Gravity.CENTER }
                            addView(mediaInitial, FrameLayout.LayoutParams(-1, -1))
                            mediaArt = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                            addView(mediaArt, FrameLayout.LayoutParams(-1, -1))
                            contentDescription = "En lecture"
                            setOnClickListener { openMediaSource() }
                        }, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
                    }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
                    mediaTitle = label("Rien en lecture", 16, text, 700).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    addView(mediaTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10); marginStart = dp(2) })
                    mediaSubtitle = label("", 12, muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                    addView(mediaSubtitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1); marginStart = dp(2) })
                    mediaAction = label("", 11, studioBlue, 700).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(dp(2), dp(3), 0, dp(3))
                        background = pressable(null, 8)
                    }
                    addView(mediaAction, LinearLayout.LayoutParams(-1, -2))
                    mediaControls = row().apply {
                        gravity = Gravity.CENTER
                        fun button(icon: Int, description: String, size: Int, action: () -> Unit) = ImageButton(context).apply {
                            setImageResource(icon)
                            imageTintList = ColorStateList.valueOf(text)
                            background = pressable(null, 20)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setPadding(dp(size), dp(size), dp(size), dp(size))
                            contentDescription = description
                            setOnClickListener { action() }
                        }
                        // Like the reference cabin's player: the heart, previous, play, next, and the list (the app itself).
                        fun slot(view: View, size: Int) = FrameLayout(context).apply {
                            addView(view, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER))
                        }
                        cabinHeart = button(R.drawable.ic_home_heart, "Ajouter aux favoris", 10) {
                            media.snapshot().favorites.firstOrNull()?.let { (action, _) ->
                                if (media.favorite(action)) Toast.makeText(context, "Ajouté aux favoris", Toast.LENGTH_SHORT).show()
                            }
                        }
                        addView(slot(cabinHeart, 36), LinearLayout.LayoutParams(0, -1, 1f))
                        addView(slot(button(R.drawable.ic_home_previous, "Précédent", 9) { media.command(PlaybackState.ACTION_SKIP_TO_PREVIOUS) }, 38),
                            LinearLayout.LayoutParams(0, -1, 1f))
                        playButton = button(R.drawable.ic_home_play, "Lecture", 6) {
                            media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
                        }
                        addView(slot(playButton, 44), LinearLayout.LayoutParams(0, -1, 1.2f))
                        addView(slot(button(R.drawable.ic_home_next, "Suivant", 9) { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) }, 38),
                            LinearLayout.LayoutParams(0, -1, 1f))
                        addView(slot(button(R.drawable.ic_home_list, "Retour à l’accueil musique", 10) { showCabinPlayer(false) }, 36),
                            LinearLayout.LayoutParams(0, -1, 1f))
                    }
                    // The progress line with the times; for a live radio, « En direct » and the programme's hours.
                    addView(column().apply {
                        cabinTrack = MediaTrack(context, tint(text, if (night) 0x33 else 0x1F), studioBlue)
                        addView(cabinTrack, LinearLayout.LayoutParams(-1, dp(4)))
                        addView(row().apply {
                            cabinElapsed = label("", 10, muted, 600)
                            addView(cabinElapsed, LinearLayout.LayoutParams(0, -2, 1f))
                            cabinTotal = label("", 10, muted, 600)
                            addView(cabinTotal, wrap())
                        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); marginStart = dp(2); marginEnd = dp(2) })
                    addView(mediaControls, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(2) })
                }
                cabinPlayer.visibility = View.GONE
                addView(cabinPlayer, FrameLayout.LayoutParams(-1, -1))
                cabinApps = column().apply { visibility = View.GONE }
                addView(cabinApps, FrameLayout.LayoutParams(-1, -1))
                cabinRadio = cabinRadioPage().apply { visibility = View.GONE }
                addView(cabinRadio, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        }
        renderRecent()
        showCabinPage(CABIN_HOME)
    }

    private lateinit var cabinHome: View
    private lateinit var cabinApps: LinearLayout
    private var cabinTabs: List<TextView> = emptyList()
    private lateinit var cabinPlayer: View
    private lateinit var cabinTileTitle: TextView
    private lateinit var cabinTilePlay: ImageButton
    private lateinit var cabinResume: TextView
    private lateinit var cabinMiniArt: ImageView
    private lateinit var cabinMiniTitle: TextView
    private lateinit var cabinMiniSubtitle: TextView
    private lateinit var cabinMiniPlay: ImageButton

    /**
     * The name kept under a recent cover: the station for Radio Maroc & Coran, which puts the programme in the title and
     * the station in the subtitle while a programme is on; the title for any other app.
     */
    private fun recentName(state: MediaState, title: String): String =
        state.subtitle?.trim()?.takeIf { state.source == RADIO_PACKAGE && state.programme != null && it.isNotEmpty() } ?: title

    private fun showCabinPlayer(shown: Boolean) = showCabinPage(if (shown) CABIN_PLAYER else CABIN_HOME)

    /** Shows one page of the Cabine's music: its home, the large player, the media apps or the radio's stations. */
    private fun showCabinPage(page: Int) {
        if (!::cabinPlayer.isInitialized || !::cabinApps.isInitialized || !::cabinRadio.isInitialized) return
        cabinHome.visibility = if (page == CABIN_HOME) View.VISIBLE else View.GONE
        cabinPlayer.visibility = if (page == CABIN_PLAYER) View.VISIBLE else View.GONE
        cabinApps.visibility = if (page == CABIN_APPS) View.VISIBLE else View.GONE
        cabinRadio.visibility = if (page == CABIN_RADIO) View.VISIBLE else View.GONE
        if (page == CABIN_APPS) renderCabinApps()
        if (page == CABIN_PLAYER && radioAside) { radioAside = false; renderMedia() }
        if (page == CABIN_RADIO) showRadioShelf(radioShelf())
        else if (pickingStation) { pickingStation = false; renderMedia() }
        cabinTabs.forEach { tab ->
            val on = tab.tag == page
            tab.setTextColor(if (on) text else muted)
            tab.textSize = if (on) 13f else 12f
        }
    }

    // ——— The Cabine's radio page ———

    private val radioBrowser by lazy { RadioBrowser(this) }
    private lateinit var cabinRadio: View
    private lateinit var radioChips: LinearLayout
    private lateinit var radioGrid: LinearLayout
    private lateinit var radioScroll: ScrollView
    private var radioStations: List<RadioBrowser.Station> = emptyList()
    private var radioShown: String? = null
    private var radioOnAir: String? = null

    /**
     * Next / previous while Luxe Radio plays in its own app: the station beside the last one heard in the radio, in the
     * shelf shown here (the national stations when the favourites are empty), played by Radio Maroc & Coran, which
     * stops Luxe Radio itself.
     */
    private fun skipFromLuxe(direction: Int) {
        fun pick(stations: List<RadioBrowser.Station>): Boolean {
            val list = stations.filter { it.key != MediaSessions.LUXE_STATION }
            if (list.isEmpty()) return false
            val index = list.indexOfFirst { it.key == prefs.getString(LAST_RADIO, null) }
            playStation(if (index < 0) (if (direction > 0) list.first() else list.last())
                else list[Math.floorMod(index + direction, list.size)])
            return true
        }
        radioBrowser.load(radioShelf()) { stations ->
            if (isDestroyed || pick(stations)) return@load
            radioBrowser.load(RadioBrowser.SHELVES.first { it.folder == "national" }) { national ->
                if (!isDestroyed && !pick(national)) Toast.makeText(this, "La radio ne répond pas", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** The ring follows the station on air. */
    private fun markRadioOnAir(state: MediaState) {
        val onAir = RadioBrowser.key(state.mediaId).takeIf { state.source == RADIO_PACKAGE && state.playing }
        if (onAir == radioOnAir) return
        radioOnAir = onAir
        if (::cabinRadio.isInitialized && radioStations.isNotEmpty() && radioShown == prefs.getString(RADIO_SHELF, null)) renderRadioGrid()
    }

    /** The shelf last opened: the favourites when the listener keeps some, else the national stations. */
    private fun radioShelf(): RadioBrowser.Shelf =
        RadioBrowser.SHELVES.firstOrNull { it.folder == prefs.getString(RADIO_SHELF, null) } ?: RadioBrowser.SHELVES.first()

    /**
     * Radio Maroc & Coran's stations inside the card, like a car's own radio: its shelves on one line (favourites,
     * national, SNRT, regions, music, Quran) and the logos three by three with their names; a tap plays the station
     * at once without opening the radio, the one on air is ringed.
     */
    private fun cabinRadioPage() = column().apply {
        radioChips = row().apply { gravity = Gravity.CENTER_VERTICAL }
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(radioChips)
        }, LinearLayout.LayoutParams(-1, dp(28)))
        radioGrid = column()
        radioScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(radioGrid, FrameLayout.LayoutParams(-1, -2))
        }
        addView(radioScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
        RadioBrowser.SHELVES.forEach { shelf ->
            radioChips.addView(label(shelf.label, 11, text, 700).apply {
                tag = shelf.folder
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                contentDescription = "Stations : ${shelf.label}"
                setOnClickListener { showRadioShelf(shelf) }
            }, LinearLayout.LayoutParams(-2, dp(26)).apply { marginEnd = dp(5) })
        }
    }

    private fun showRadioShelf(shelf: RadioBrowser.Shelf) {
        prefs.edit().putString(RADIO_SHELF, shelf.folder).apply()
        for (index in 0 until radioChips.childCount) {
            val chip = radioChips.getChildAt(index) as TextView
            val on = chip.tag == shelf.folder
            chip.setTextColor(if (on) Color.WHITE else text)
            chip.background = pressable(GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(if (on) studioBlue else tint(text, if (night) 0x1A else 0x0F))
            }, 13)
        }
        if (!radioBrowser.installed()) return radioMessage("Radio Maroc & Coran n’est pas installée")
        if (radioShown != shelf.folder || radioStations.isEmpty()) radioMessage("Chargement…")
        radioBrowser.load(shelf) { stations ->
            if (isDestroyed || prefs.getString(RADIO_SHELF, null) != shelf.folder) return@load
            val fresh = radioShown != shelf.folder
            radioShown = shelf.folder
            radioStations = stations
            if (stations.isEmpty()) radioMessage(if (shelf.folder == RadioBrowser.FAVORITES)
                "Aucune favorite : touche ♥ dans la radio pour en ajouter" else "La radio ne répond pas, réessaie")
            else renderRadioGrid()
            if (fresh) radioScroll.scrollTo(0, 0)
        }
    }

    private fun radioMessage(message: String) {
        radioGrid.removeAllViews()
        radioGrid.addView(label(message, 12, muted, 600).apply { gravity = Gravity.CENTER; maxLines = 3; setPadding(dp(8), 0, dp(8), 0) }, LinearLayout.LayoutParams(-1, dp(80)))
    }

    /** The logos, three by three; the station on air ringed in blue. */
    private fun renderRadioGrid() {
        radioGrid.removeAllViews()
        val state = media.snapshot()
        val onAir = RadioBrowser.key(state.mediaId).takeIf { state.source == RADIO_PACKAGE && state.playing }
        radioStations.chunked(3).forEach { line ->
            radioGrid.addView(row().apply {
                line.forEachIndexed { column, station ->
                    val playing = station.key == onAir
                    addView(column().apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        val logo = ImageView(context).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            setPadding(dp(5), dp(5), dp(5), dp(5))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(10).toFloat()
                                setColor(if (night) 0xFF23262C.toInt() else Color.WHITE)
                                setStroke(dp(if (playing) 2 else 1), if (playing) studioBlue else tint(text, 0x1F))
                            }
                        }
                        val initials = label(station.name.split(' ', '·').filter { it.isNotBlank() }.take(2)
                            .joinToString("") { it.take(1).uppercase() }, 15, muted, 700).apply { gravity = Gravity.CENTER }
                        addView(FrameLayout(context).apply {
                            addView(logo, FrameLayout.LayoutParams(-1, -1))
                            addView(initials, FrameLayout.LayoutParams(-1, -1))
                        }, LinearLayout.LayoutParams(dp(54), dp(54)))
                        fun show(bitmap: android.graphics.Bitmap?) {
                            if (bitmap == null) return
                            logo.setImageBitmap(bitmap)
                            initials.visibility = View.GONE
                        }
                        show(radioBrowser.logo(station) { if (logo.isAttachedToWindow) show(it) })
                        addView(label(station.name, 9, if (playing) studioBlue else text, if (playing) 700 else 600).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = Gravity.CENTER_HORIZONTAL
                        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
                        contentDescription = if (playing) "${station.name}, en lecture" else "Écouter ${station.name}"
                        background = pressable(null, 10)
                        setOnClickListener { playStation(station) }
                        RadioMotion.pressScale(this, .94f)
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { if (column < 2) marginEnd = dp(4) })
                }
                repeat(3 - line.size) { addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)) }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun playStation(station: RadioBrowser.Station) {
        if (!mediaResume.play(RADIO_PACKAGE, media.live(), station.id)) {
            Toast.makeText(this, "La radio ne répond pas", Toast.LENGTH_SHORT).show()
            return
        }
        // Back to the radio's player, like the Classique's, with the station picked.
        radioAside = false
        if (pickingStation) { pickingStation = false; showCabinPage(CABIN_HOME) }
        renderMedia()
    }

    /**
     * The media apps on the head unit (those offering their music to cars and players, as Android lists them), three
     * by three with their names; a tap plays the app's last again, or opens it.
     */
    private fun renderCabinApps() {
        cabinApps.removeAllViews()
        val packages = runCatching {
            packageManager.queryIntentServices(Intent("android.media.browse.MediaBrowserService"), 0)
                .map { it.serviceInfo.packageName }
        }.getOrDefault(emptyList())
        // The radio, YouTube, YouTube Music and Spotify first when installed (YouTube offers no music service to
        // list), then every other media app.
        val known = listOf(RADIO_PACKAGE, "com.google.android.youtube", "com.google.android.apps.youtube.music", "com.spotify.music")
        val apps = (known + packages).distinct()
            .filter { it != packageName && packageManager.getLaunchIntentForPackage(it) != null }.take(9)
        if (apps.isEmpty()) {
            cabinApps.addView(label("Aucune appli de musique trouvée", 12, muted), wrap().apply { topMargin = dp(12) })
            return
        }
        apps.chunked(3).forEach { line ->
            cabinApps.addView(row().apply {
                gravity = Gravity.FILL
                line.forEach { app ->
                    addView(column().apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        background = pressable(null, 12)
                        setPadding(0, dp(4), 0, dp(4))
                        addView(ImageView(context).apply {
                            setImageDrawable(runCatching { packageManager.getApplicationIcon(app) }.getOrNull())
                        }, LinearLayout.LayoutParams(dp(40), dp(40)))
                        addView(label(appLabel(app), 10, text, 600).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = Gravity.CENTER_HORIZONTAL
                        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
                        contentDescription = appLabel(app)
                        setOnClickListener {
                            if (!mediaResume.play(app, media.live())) packageManager.getLaunchIntentForPackage(app)?.let(::startSafely)
                        }
                        RadioMotion.pressScale(this, .94f)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                }
                repeat(3 - line.size) { addView(View(context), LinearLayout.LayoutParams(0, 1, 1f)) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
    }

    private fun playPause() {
        media.command(PlaybackState.ACTION_PLAY_PAUSE).takeIf { it } ?: media.command(PlaybackState.ACTION_PLAY)
    }

    /**
     * The Cabine's music home, after the reference cabin: two warm tiles (the radio, and the last app again) beside a
     * large violet one for what plays, the last radios as a grid of covers with their names, and a small player.
     */
    private fun cabinHomePage() = column().apply {
        fun tile(colors: IntArray, radius: Int = 12) = pressable(GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
            .apply { cornerRadius = dp(radius).toFloat() }, radius)
        addView(row().apply {
            gravity = Gravity.FILL
            addView(column().apply {
                addView(label("Radio & Coran", 11, Color.WHITE, 700).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    maxLines = 2
                    setPadding(dp(9), 0, dp(6), dp(6))
                    background = tile(intArrayOf(0xFFFF4F5E.toInt(), 0xFFFF7B5C.toInt()))
                    contentDescription = "Choisir une station"
                    setOnClickListener { showCabinPage(CABIN_RADIO) }
                    RadioMotion.pressScale(this, .96f)
                }, LinearLayout.LayoutParams(-1, 0, 1f))
                cabinResume = label("Reprendre", 11, Color.WHITE, 700).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    maxLines = 2
                    setPadding(dp(9), 0, dp(6), dp(6))
                    background = tile(intArrayOf(0xFFFF7A2F.toInt(), 0xFFFFA94D.toInt()))
                    setOnClickListener {
                        val last = mediaResume.last ?: RADIO_PACKAGE
                        if (!mediaResume.play(last, media.live())) packageManager.getLaunchIntentForPackage(last)?.let(::startSafely)
                    }
                    RadioMotion.pressScale(this, .96f)
                }
                addView(cabinResume, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
            }, LinearLayout.LayoutParams(0, -1, 1f))
            addView(FrameLayout(context).apply {
                background = tile(intArrayOf(0xFF8B5CF6.toInt(), 0xFFD04FD8.toInt()), 14)
                addView(column().apply {
                    addView(caps("En lecture", 0xCCFFFFFF.toInt()))
                    cabinTileTitle = label("Rien en lecture", 12, Color.WHITE, 700).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    addView(cabinTileTitle, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(9), dp(8), dp(8), 0) })
                cabinTilePlay = ImageButton(context).apply {
                    setImageResource(R.drawable.ic_home_play)
                    imageTintList = ColorStateList.valueOf(0xFF8B5CF6.toInt())
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    background = pressable(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }, 16)
                    contentDescription = "Lecture"
                    setOnClickListener { playPause() }
                }
                addView(cabinTilePlay, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
                contentDescription = "Ouvrir le lecteur"
                setOnClickListener { showCabinPlayer(true) }
                RadioMotion.pressScale(this, .97f)
            }, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(6) })
        }, LinearLayout.LayoutParams(-1, dp(86)))
        recentTitle = caps("Récents  ›", text)
        addView(recentTitle, wrap().apply { topMargin = dp(9); marginStart = dp(1) })
        recentGrid = column()
        addView(recentGrid, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(5) })
        // The small player at the foot, as in the reference: a tap opens the large one.
        addView(row().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = pressable(null, 10)
            cabinMiniArt = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                roundedClip(this, 7)
            }
            addView(cabinMiniArt, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(column().apply {
                cabinMiniTitle = label("Rien en lecture", 12, text, 700).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                cabinMiniSubtitle = label("", 10, muted).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
                addView(cabinMiniTitle)
                addView(cabinMiniSubtitle)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            fun key(icon: Int, description: String, action: () -> Unit) = ImageButton(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(text)
                background = pressable(null, 14)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(7), dp(7), dp(7), dp(7))
                contentDescription = description
                setOnClickListener { action() }
            }
            cabinMiniPlay = key(R.drawable.ic_home_play, "Lecture") { playPause() }
            addView(cabinMiniPlay, LinearLayout.LayoutParams(dp(32), dp(32)))
            addView(key(R.drawable.ic_home_next, "Suivant") { media.command(PlaybackState.ACTION_SKIP_TO_NEXT) },
                LinearLayout.LayoutParams(dp(32), dp(32)))
            contentDescription = "Ouvrir le lecteur"
            setOnClickListener { showCabinPlayer(true) }
        }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(6) })
    }

    private var dockTrack: MediaTrack? = null
    private lateinit var cabinTrack: MediaTrack
    private lateinit var cabinElapsed: TextView
    private lateinit var cabinTotal: TextView
    private lateinit var cabinHeart: ImageButton

    /** The Cabine player's progress, heart and times; ticks every second while a track with a length plays. */
    private val cabinTick = Runnable { renderCabinProgress(media.snapshot()) }

    private fun renderCabinProgress(state: MediaState) {
        if (!cabin || !::cabinTrack.isInitialized) return
        markRadioOnAir(state)
        handler.removeCallbacks(cabinTick)
        val hasMedia = state.source != null && (state.title != null || state.playing)
        // The music home: the violet tile and the small player say what plays; the warm tile names the last app.
        if (::cabinTileTitle.isInitialized) {
            val title = if (hasMedia) state.title ?: appLabel(state.source) else "Rien en lecture"
            cabinTileTitle.text = title
            cabinMiniTitle.text = title
            cabinMiniSubtitle.text = if (hasMedia) state.subtitle.orEmpty() else "Touchez une radio"
            val icon = if (state.playing) R.drawable.ic_home_pause else R.drawable.ic_home_play
            cabinTilePlay.setImageResource(icon)
            cabinMiniPlay.setImageResource(icon)
            val art = state.artwork.takeIf { hasMedia }
            if (art != null) { cabinMiniArt.imageTintList = null; cabinMiniArt.setPadding(0, 0, 0, 0); cabinMiniArt.background = null; cabinMiniArt.setImageBitmap(art) }
            else {
                cabinMiniArt.setImageResource(R.drawable.ic_home_play)
                cabinMiniArt.imageTintList = ColorStateList.valueOf(muted)
                cabinMiniArt.setPadding(dp(8), dp(8), dp(8), dp(8))
                cabinMiniArt.background = shelf()
            }
            cabinResume.text = "Reprendre\n" + appLabel(mediaResume.last ?: RADIO_PACKAGE)
        }
        cabinHeart.visibility = if (hasMedia && state.favorites.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        when {
            !hasMedia -> {
                cabinTrack.fraction = 0f
                dockTrack?.fraction = 0f
                cabinElapsed.text = ""
                cabinTotal.text = ""
            }
            state.durationMs > 0 && state.positionMs >= 0 -> {
                cabinTrack.fraction = state.positionMs.toFloat() / state.durationMs
                dockTrack?.fraction = cabinTrack.fraction
                cabinElapsed.setTextColor(muted)
                cabinElapsed.text = MediaTrack.time(state.positionMs)
                cabinTotal.text = MediaTrack.time(state.durationMs)
                if (state.playing) handler.postDelayed(cabinTick, 1000L - state.positionMs % 1000L)
            }
            else -> {
                // A live stream: the line full, « En direct » in red, the programme's hours when the radio gives them.
                cabinTrack.fraction = if (state.playing) 1f else 0f
                dockTrack?.fraction = cabinTrack.fraction
                cabinElapsed.setTextColor(0xFFE5262E.toInt())
                cabinElapsed.text = if (state.playing) "● EN DIRECT" else "EN DIRECT"
                cabinTotal.text = state.programmeHours.orEmpty()
            }
        }
    }

    /** The apps in the dock: up to [DOCK_SIZE] logos, then a faint « + » while there is room. */
    private fun renderDockApps() {
        if (!::dockApps.isInitialized) return
        dockApps.removeAllViews()
        val list = dockAppList()
        list.forEach { app ->
            dockApps.addView(ImageView(this).apply {
                setImageDrawable(links.icon(app))
                setPadding(dp(4), dp(3), dp(4), dp(3))
                background = pressable(null, 12)
                contentDescription = app.label
                setOnClickListener { links.open(app) }
                setOnLongClickListener { anchor ->
                    PopupMenu(this@HomeActivity, anchor).apply {
                        menu.add("Retirer de la barre")
                        menu.add("Changer les applis de la barre")
                        setOnMenuItemClickListener { item ->
                            if (item.title == "Retirer de la barre") toggleDockApp(app) else showApps(editing = true, dock = true)
                            true
                        }
                    }.show()
                    true
                }
                RadioMotion.pressScale(this, .9f)
            }, LinearLayout.LayoutParams(dp(if (cabin) 50 else 42), dp(if (cabin) 46 else 36)).apply { marginStart = dp(2) })
        }
        if (list.size < DOCK_SIZE) dockApps.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_home_add)
            imageTintList = ColorStateList.valueOf(muted)
            alpha = .6f
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = pressable(null, 12)
            contentDescription = "Ajouter une appli à la barre"
            setOnClickListener { showApps(editing = true, dock = true) }
        }, LinearLayout.LayoutParams(dp(if (cabin) 42 else 36), dp(if (cabin) 42 else 36)).apply { marginStart = dp(2) })
    }

    private fun dockAppList(): List<Launchable> {
        val apps = links.apps()
        val keys = prefs.getString(DOCK_APPS, null)?.split('\n')?.filter { it.isNotBlank() }
            ?: DEFAULT_DOCK.mapNotNull { pkg -> apps.firstOrNull { it.component.packageName == pkg }?.component?.flattenToString() }
        return keys.mapNotNull { key -> apps.firstOrNull { it.component.flattenToString() == key } }.take(DOCK_SIZE)
    }

    private fun toggleDockApp(app: Launchable) {
        val current = dockAppList().toMutableList()
        if (current.any { it.component == app.component }) current.removeAll { it.component == app.component }
        else if (current.size >= DOCK_SIZE) {
            Toast.makeText(this, "$DOCK_SIZE applis au maximum dans la barre : retire d’abord une appli.", Toast.LENGTH_LONG).show()
            return
        } else current += app
        prefs.edit().putString(DOCK_APPS, current.joinToString("\n") { it.component.flattenToString() }).apply()
        renderDockApps()
    }

    /**
     * Each dock item keeps its own colour on its icon. The current page sits in a see-through pill of that colour,
     * with its name in the colour too.
     */
    private fun markDock(current: Page) {
        dockItems.forEach { (page, view) ->
            val active = page == current
            val color = view.tag as? Int ?: accent
            view.background = pressable(GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (active) tint(color, if (night) 0x33 else 0x24) else Color.TRANSPARENT)
                if (active) setStroke(dp(1), tint(color, 0x73))
            }, 12)
            (view.findViewWithTag<ImageView>("icon"))?.imageTintList = ColorStateList.valueOf(color)
            (view.findViewWithTag<TextView>("label"))?.setTextColor(if (active) color else text)
        }
    }

    // ——— Live content ———

    /** The background for this season and the weather outside, behind the cards. */
    /**
     * The sky behind the road of the driving card: the real one outside, from the sun's place at this hour and
     * today's weather, in day colours while the sun is up and night colours after, whichever theme the screen uses.
     */
    private fun outsideSky(gauge: RoadGauge) {
        val city = info.city.value
        val debug = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val time = if (debug) prefs.getString("debug_sky_time", null)?.let { runCatching { Instant.parse(it) }.getOrNull() } else null
        val condition = (if (debug) prefs.getString("debug_weather", null)?.let { name ->
            com.autodrive.radiomaroc.WeatherCondition.entries.firstOrNull { it.name == name } } else null)
            ?: info.weather.value?.condition
        val sun = SunPosition.at(time ?: Instant.now(), city.latitude, city.longitude)
        val dark = sun.elevation < -4
        gauge.outside(SkyPalette.of(condition, LocalDate.now().month, dark, sun), sun.elevation.toFloat(), condition)
    }

    private fun currentSky(): Sky {
        val city = info.city.value
        // Debug builds only: a fixed time to preview the sky (« debug_sky_time », an ISO instant in the preferences).
        val debugTime = if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            prefs.getString("debug_sky_time", null)?.let { runCatching { Instant.parse(it) }.getOrNull() } else null
        val sun = SunPosition.at(debugTime ?: Instant.now(), city.latitude, city.longitude)
        return SkyPalette.of(info.weather.value?.condition, LocalDate.now().month, night, sun)
    }

    private fun skyBackdrop(): CockpitBackdrop {
        val sky = currentSky()
        shownSky = sky
        roadGauge?.sky(sky.top, sky.mid)
        roadGauge?.let { outsideSky(it) }
        return CockpitBackdrop(sky.top, sky.mid, sky.bottom, accent, getColor(R.color.home_grid), if (night) 0x26 else 0x30,
            sky.glow, sky.sunX, sky.sunY, sky.sunSize, sky.stars)
    }

    /** Studio: no sky behind the cards, a plain pale (or graphite) wash. */
    private fun studioBackdrop() = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        if (night) intArrayOf(0xFF0B0E13.toInt(), 0xFF151A22.toInt()) else intArrayOf(0xFFE6EDF6.toInt(), 0xFFF3F5F9.toInt()))

    /**
     * Cabine: the wallpaper shows through; only a light veil over it, paler by day and darker by night, so the top bar
     * and the dock stay readable on any picture.
     */
    private fun cabinBackdrop(): Drawable = if (cabinSky) skyBackdrop() else if (!cabinWallpaper) SoftBlobBackdrop(night) else GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        if (night) intArrayOf(0x8C000000.toInt(), 0x40000000, 0x8C000000.toInt())
        else intArrayOf(0x99FFFFFF.toInt(), 0x33FFFFFF, 0x99FFFFFF.toInt()))

    /**
     * Cabine: the map with a search bar floating at its top, like the reference cabin. A tap asks for a destination
     * (or opens the navigation app when no Google key is set).
     */
    /** The time and distance left and the arrival over the map while Maps or Waze guides; a tap goes back to it. */
    private fun guideBanner() = row().apply {
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(if (night) 0xF02A303A.toInt() else 0xF7FFFFFF.toInt())
        }, 16)
        elevation = dp(4).toFloat()
        setPadding(dp(12), dp(6), dp(10), dp(6))
        visibility = View.GONE
        addView(column().apply {
            // Like Google Maps' trip sheet: the time left large in the traffic colour, then « 12 km · 09:31 ».
            bannerTrip = label("", 20, text, 700).apply { maxLines = 1; includeFontPadding = false }
            addView(bannerTrip)
            bannerArrival = label("", 13, muted, 500).apply { maxLines = 1; includeFontPadding = false }
            addView(bannerArrival)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(label("${navigation.app().label.removePrefix("Google ")}  ›", 12, studioBlue, 700))
        contentDescription = "Revenir au guidage"
        setOnClickListener { if (!navigation.resume()) navMissing() }
        guideBannerView = this
    }

    private var guideBannerView: View? = null
    private var bannerTrip: TextView? = null
    private var bannerArrival: TextView? = null
    // The search bar and the Maison / Travail keys, which the banner replaces during a trip.
    private var searchViews: List<View> = emptyList()

    private fun renderGuideBanner(nav: NavInfo?) {
        val banner = guideBannerView ?: return
        banner.visibility = if (nav == null) View.GONE else View.VISIBLE
        searchViews.forEach { it.visibility = if (nav == null) View.VISIBLE else View.GONE }
        if (nav == null) return
        bannerTrip?.text = nav.remaining ?: nav.distance ?: "Guidage en cours"
        bannerTrip?.setTextColor(googleTrafficColor(nav.flow))
        bannerArrival?.text = listOfNotNull(nav.distance.takeIf { nav.remaining != null }, nav.arrival)
            .joinToString(" · ").ifEmpty { "Toucher pour revenir au guidage" }
    }

    /** Google Maps' own greens, oranges and reds for the time left; plain text when Maps gives no colour (no guess). */
    private fun googleTrafficColor(flow: Flow?): Int = when (flow) {
        Flow.JAM -> if (night) 0xFFF28B82.toInt() else 0xFFC5221F.toInt()
        Flow.SLOW -> if (night) 0xFFFDD663.toInt() else 0xFFE37400.toInt()
        Flow.FLUID -> if (night) 0xFF81C995.toInt() else 0xFF188038.toInt()
        null -> text
    }

    private fun withBanner(map: View) = FrameLayout(this).apply {
        searchViews = emptyList()
        addView(map, FrameLayout.LayoutParams(-1, -1))
        addView(guideBanner(), FrameLayout.LayoutParams(-1, dp(54), Gravity.TOP).apply { setMargins(dp(8), dp(8), dp(8), 0) })
    }

    private fun withSearch(map: View) = FrameLayout(this).apply {
        addView(map, FrameLayout.LayoutParams(-1, -1))
        val search = row().apply {
            background = pressable(GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(if (night) 0xF02A303A.toInt() else 0xF7FFFFFF.toInt())
            }, 18)
            elevation = dp(4).toFloat()
            setPadding(dp(12), 0, dp(6), 0)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_home_location)
                imageTintList = ColorStateList.valueOf(muted)
            }, LinearLayout.LayoutParams(dp(16), dp(16)))
            addView(label("Rechercher une destination", 12, muted, 600).apply { maxLines = 1 },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_home_mic)
                imageTintList = ColorStateList.valueOf(text)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                background = pressable(null, 19)
                contentDescription = "Dicter une destination"
                setOnClickListener { dictateDestination() }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            contentDescription = "Rechercher une destination"
            setOnClickListener { openNavigation() }
        }
        addView(search, FrameLayout.LayoutParams(-1, dp(40), Gravity.TOP).apply { setMargins(dp(8), dp(8), dp(8), 0) })
        // Home and work one tap away, under the bar: the address set in Réglages, else the place saved as Home or Work
        // in the driver's Google Maps (or Waze) account.
        val places = row().apply {
            Place.entries.forEach { place ->
                addView(row().apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(9), 0, dp(10), 0)
                    background = pressable(GradientDrawable().apply {
                        cornerRadius = dp(13).toFloat()
                        setColor(if (night) 0xF02A303A.toInt() else 0xF7FFFFFF.toInt())
                    }, 13)
                    elevation = dp(3).toFloat()
                    addView(ImageView(context).apply {
                        setImageResource(place.icon)
                        imageTintList = ColorStateList.valueOf(studioBlue)
                    }, LinearLayout.LayoutParams(dp(14), dp(14)))
                    addView(label(place.label, 13, text, 700), wrap().apply { marginStart = dp(5) })
                    contentDescription = "Aller à ${place.label}"
                    setOnClickListener { goTo(place) }
                }, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
            }
        }
        addView(places, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(54), 0, 0) })
        searchViews = listOf(search, places)
        addView(guideBanner(), FrameLayout.LayoutParams(-1, dp(54), Gravity.TOP).apply { setMargins(dp(8), dp(8), dp(8), 0) })
    }

    /** Android's own speech input for a destination; then the navigation app guides there. */
    @Suppress("DEPRECATION")
    private fun dictateDestination() {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "fr-FR")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Où allez-vous ?")
        if (intent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, "Pas de dictée sur ce boîtier : tape l’adresse", Toast.LENGTH_SHORT).show()
            openNavigation()
            return
        }
        runCatching { startActivityForResult(intent, REQUEST_VOICE) }.onFailure { openNavigation() }
    }

    // ——— Cabine, second page: suggestions ———

    private var suggestPrayer: TextView? = null
    private var suggestPrayerTime: TextView? = null
    private var suggestPrayerIn: TextView? = null
    private var suggestDay: LinearLayout? = null
    private var suggestWeatherTitle: TextView? = null
    private var suggestWeatherIcon: WeatherIcon? = null
    private var suggestWeather: TextView? = null
    private var suggestWeatherDetail: TextView? = null
    private var suggestToday: TextView? = null
    private var suggestTodayDetail: TextView? = null
    private var suggestPlaces: LinearLayout? = null

    /** The last destinations typed or said here, newest first, for the « Aller à » card. */
    private fun recentDestinations(): List<String> =
        prefs.getString(RECENT_DESTINATIONS, null).orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun rememberDestination(target: String) {
        val list = (listOf(target.trim()) + recentDestinations().filterNot { it.equals(target.trim(), ignoreCase = true) }).take(3)
        prefs.edit().putString(RECENT_DESTINATIONS, list.joinToString("\n")).apply()
        renderSuggestions()
    }

    /**
     * The Cabine's second page, like the suggestion cards of the reference cabin: the next prayer and the weather on
     * the left, where to go in the middle (home, work, the last destinations, places around), and today's driving with
     * the connected phone on the right.
     */
    private fun cabinSuggestions() = row().apply {
        gravity = Gravity.FILL
        fun card(content: LinearLayout.() -> Unit) = column().apply {
            background = pressable(glass())
            setPadding(dp(14), dp(12), dp(14), dp(12))
            content()
        }
        addView(column().apply {
            addView(card {
                addView(caps("Prochaine prière", muted))
                addView(row().apply {
                    gravity = Gravity.BOTTOM
                    suggestPrayer = label("Salat", 24, text, 800)
                    addView(suggestPrayer)
                    suggestPrayerTime = label("", 15, muted, 700)
                    addView(suggestPrayerTime, wrap().apply { marginStart = dp(8); bottomMargin = dp(3) })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                suggestPrayerIn = label("", 13, prayerColor, 700)
                addView(suggestPrayerIn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
                addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
                // The day's five prayers, the next one in colour.
                suggestDay = row()
                addView(suggestDay, LinearLayout.LayoutParams(-1, -2))
                addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
                addView(label("Mosquée la plus proche  ›", 13, studioBlue, 700))
                contentDescription = "Chercher une mosquée proche"
                setOnClickListener { if (!navigation.search(QuickSearch.MOSQUE.query)) navMissing() }
            }, LinearLayout.LayoutParams(-1, 0, 1.45f))
            addView(card {
                suggestWeatherTitle = caps("", muted)
                addView(suggestWeatherTitle)
                addView(row().apply {
                    suggestWeatherIcon = WeatherIcon(context, weatherColor)
                    addView(suggestWeatherIcon, LinearLayout.LayoutParams(dp(34), dp(34)))
                    suggestWeather = label("—", 26, text, 800)
                    addView(suggestWeather, wrap().apply { marginStart = dp(8) })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                suggestWeatherDetail = label("", 12, muted, 600).apply { maxLines = 2 }
                addView(suggestWeatherDetail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
        }, LinearLayout.LayoutParams(0, -1, 1f))
        addView(card {
            addView(caps("Aller à", muted))
            suggestPlaces = column()
            addView(ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                addView(suggestPlaces)
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(4) })
            addView(caps("Autour de moi", muted), wrap().apply { topMargin = dp(6) })
            QuickSearch.entries.chunked(2).forEach { pair ->
                addView(row().apply {
                    pair.forEachIndexed { i, search ->
                        addView(row().apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), 0, dp(6), 0)
                            background = pressable(shelf(), 14)
                            addView(ImageView(context).apply {
                                setImageResource(search.icon)
                                imageTintList = ColorStateList.valueOf(studioBlue)
                            }, LinearLayout.LayoutParams(dp(20), dp(20)))
                            addView(label(search.label, 14, text, 700), wrap().apply { marginStart = dp(6) })
                            contentDescription = search.label
                            setOnClickListener { if (!navigation.search(search.query)) navMissing() }
                        }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { if (i == 0) marginEnd = dp(6) })
                    }
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            }
        }, LinearLayout.LayoutParams(0, -1, 1.1f).apply { marginStart = dp(5); marginEnd = dp(5) })
        addView(column().apply {
            addView(card {
                addView(caps("Aujourd’hui", muted))
                suggestToday = label("0 km", 24, text, 800)
                addView(suggestToday, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
                suggestTodayDetail = label("", 12, muted, 600)
                addView(suggestTodayDetail)
                addView(View(context), LinearLayout.LayoutParams(-1, 0, 1f))
                addView(label("Carnet de bord  ›", 12, studioBlue, 700))
                contentDescription = "Ouvrir le carnet de bord"
                setOnClickListener { showTripLog() }
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(phone.view(), LinearLayout.LayoutParams(-1, 0, 1.25f).apply { topMargin = dp(6) })
        }, LinearLayout.LayoutParams(0, -1, 1f))
        post { renderSuggestions() }
    }

    /** Fills the suggestion cards: prayer, weather, where to go, today's driving. Called each minute and on news. */
    private fun renderSuggestions() {
        val prayerView = suggestPrayer ?: return
        val next = runCatching {
            val now = LocalDateTime.now()
            val city = info.city.value
            val today = now.toLocalDate()
            RadioLocalInfo.prayerStatus(now, info.prayerTimes(city, today.minusDays(1)), info.prayerTimes(city, today),
                info.prayerTimes(city, today.plusDays(1))).next
        }.getOrNull()
        prayerView.text = next?.prayer?.label ?: "Salat"
        suggestPrayerTime?.text = next?.dateTime?.toLocalTime()?.toString().orEmpty()
        suggestDay?.let { line ->
            line.removeAllViews()
            val day = runCatching { info.prayerTimes(info.city.value, (next?.dateTime ?: LocalDateTime.now()).toLocalDate()) }.getOrDefault(emptyList())
            day.forEach { moment ->
                val mark = moment.prayer == next?.prayer
                line.addView(column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(label(moment.prayer.label, 10, if (mark) prayerColor else muted, 700).apply { maxLines = 1 })
                    addView(label(moment.dateTime.toLocalTime().toString(), 13, if (mark) prayerColor else text, 700))
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        suggestPrayerIn?.text = next?.let {
            val minutes = Duration.between(LocalDateTime.now(), it.dateTime).toMinutes()
            when {
                minutes <= 0 -> "maintenant"
                minutes < 60 -> "dans $minutes min"
                else -> "dans ${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')}"
            }
        }.orEmpty()
        val weather = info.weather.value
        suggestWeatherIcon?.bind(weather)
        suggestWeatherTitle?.text = "Météo · ${placeLabel()}"
        suggestWeather?.text = weather?.let { "${it.degrees}°" } ?: "—"
        suggestWeatherDetail?.text = weather?.let { w ->
            listOfNotNull(w.condition.label, if (w.low != null && w.high != null) "${w.low}° / ${w.high}°" else null).joinToString(" · ")
        } ?: "Météo pas encore reçue"
        val (today, _, _) = tripLog.totals(trip.trip, System.currentTimeMillis())
        suggestToday?.text = String.format(Locale.FRANCE, "%.1f km", today.meters / 1000.0)
        val minutes = today.movingMs / 60_000
        suggestTodayDetail?.text = if (today.trips == 0 && today.meters < 1) "Pas encore roulé aujourd’hui"
            else "${today.trips} trajet${if (today.trips > 1) "s" else ""} · ${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')} de route"
        suggestPlaces?.let { list ->
            list.removeAllViews()
            fun place(icon: Int, title: String, detail: String, action: () -> Unit) = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                background = pressable(null, 10)
                setPadding(0, dp(5), 0, dp(5))
                addView(FrameLayout(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tint(studioBlue, if (night) 0x33 else 0x1F)) }
                    addView(ImageView(context).apply {
                        setImageResource(icon)
                        imageTintList = ColorStateList.valueOf(studioBlue)
                    }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
                }, LinearLayout.LayoutParams(dp(34), dp(34)))
                addView(column().apply {
                    addView(label(title, 15, text, 700).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    addView(label(detail, 11, muted).apply { maxLines = 1 })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(9) })
                contentDescription = "Aller à $title"
                setOnClickListener { action() }
            }
            Place.entries.forEach { p ->
                val own = destination(p)
                list.addView(place(p.icon, p.label, own?.let(::describe) ?: "Enregistré dans ${navigation.app().label}") { goTo(p) })
            }
            val mine = myPlaces()
            mine.forEach { saved ->
                list.addView(place(R.drawable.ic_home_location, saved.name, describe(saved.number)) {
                    if (!navigation.goTo(saved.number)) navMissing()
                })
            }
            recentDestinations().filter { target -> mine.none { it.number == target } }.forEach { target ->
                list.addView(place(R.drawable.ic_home_location, target, "Récemment") {
                    if (navigation.goTo(target)) rememberDestination(target) else navMissing()
                })
            }
        }
    }

    /** Called every minute and on new weather: the sun moves, so the sky follows it. */
    private fun renderSky() {
        if (studio && !cabinSky) return
        if (::screenRoot.isInitialized && currentSky() != shownSky) screenRoot.background = skyBackdrop()
    }

    private fun renderWeather() {
        val weather = info.weather.value
        renderSky()
        weatherIcon.bind(weather)
        weatherText.text = weather?.let { "${it.degrees}°" } ?: "—"
        weatherDetail.text = if (cabin) listOfNotNull(placeLabel(), weather?.condition?.label).joinToString(" · ")
            else weather?.condition?.label ?: info.city.value.label
        renderSuggestions()
    }

    // The town where the car is, beside the weather taken there; looked up again once the car has moved 5 km.
    @Volatile private var placeName: String? = null
    private var placeAt: Pair<Double, Double>? = null
    private var placeAsked = false
    private var placeRetryAt = 0L

    /** The town of the weather: where the car is when known, else the city chosen in Réglages. */
    private fun placeLabel(): String = placeName ?: info.city.value.label

    /**
     * Names the town at the car's position with Android's documented Geocoder (Google's service on the head unit),
     * else the nearest city of the list within 40 km. Only the position is sent, as for the weather.
     */
    private fun locatePlace(latitude: Double, longitude: Double) {
        if (!cabin) return // The only style that shows the town.
        val last = placeAt?.takeIf { placeRetryAt == 0L || android.os.SystemClock.elapsedRealtime() < placeRetryAt }
        if (last != null && distanceKm(last.first, last.second, latitude, longitude) < 5) return
        if (placeAsked) return
        placeAt = latitude to longitude
        placeAsked = true
        Thread {
            val town = runCatching {
                if (!android.location.Geocoder.isPresent()) null
                else @Suppress("DEPRECATION") android.location.Geocoder(this, Locale.FRENCH)
                    .getFromLocation(latitude, longitude, 1)?.firstOrNull()
                    ?.let { it.locality ?: it.subAdminArea }?.takeIf { it.isNotBlank() }
            }.getOrNull()
            // No answer (often no network yet at the start): the nearest city meanwhile, and asked again in five minutes.
            val near = town ?: RadioCity.entries.minByOrNull { distanceKm(it.latitude, it.longitude, latitude, longitude) }
                ?.takeIf { distanceKm(it.latitude, it.longitude, latitude, longitude) <= 40 }?.label
            runOnUiThread {
                placeAsked = false
                placeRetryAt = if (town == null) android.os.SystemClock.elapsedRealtime() + 5 * 60_000L else 0L
                placeName = near
                if (!isFinishing && ::weatherDetail.isInitialized) renderWeather()
            }
        }.start()
    }

    private fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = (lat2 - lat1) * 111.2
        val dLon = (lon2 - lon1) * 111.2 * kotlin.math.cos(Math.toRadians(lat2))
        return kotlin.math.sqrt(dLat * dLat + dLon * dLon)
    }

    private fun renderPrayer() {
        if (!::prayerText.isInitialized) return
        // The next prayer by the head unit's own clock, the one shown on screen, so « dans 25 min » always agrees with it.
        val next = runCatching {
            val now = LocalDateTime.now()
            val city = info.city.value
            val today = now.toLocalDate()
            RadioLocalInfo.prayerStatus(now, info.prayerTimes(city, today.minusDays(1)), info.prayerTimes(city, today),
                info.prayerTimes(city, today.plusDays(1))).next
        }.getOrNull()
        prayerText.text = next?.let { "${it.prayer.label}  ${it.dateTime.toLocalTime()}" } ?: "Salat"
        prayerDetail.text = next?.let {
            // Habous times are Moroccan wall-clock times, like the head unit's own clock.
            val minutes = Duration.between(LocalDateTime.now(), it.dateTime).toMinutes()
            // On the road (guided or moving), the prayer pill offers the nearest mosque: one tap searches it.
            val driving = NavWatch.nav.value != null || (gps.snapshot().speed.kmh ?: 0) >= TripMeter.MOVING_KMH
            // The next prayer is always at the foot of the screen: the island repeats it only on the road, with the
            // nearest mosque one tap away.
            islandPrayer = if (driving && minutes in 0..20) "${it.prayer.label} " +
                (if (minutes <= 0) "maintenant" else "$minutes min") + (if (driving) " · Mosquée ›" else "") else null
            when {
                minutes <= 0 -> "maintenant"
                minutes < 60 -> "dans $minutes min"
                else -> "dans ${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')}"
            }
        }.orEmpty()
        if (next == null) islandPrayer = null
        renderIsland()
        renderSuggestions()
    }

    private var hadFix = false

    private fun renderSpeed() {
        if (!::gauge.isInitialized) return
        if (!gps.permitted()) {
            gauge.setSpeed(null)
            speedStatus.text = "Toucher pour activer le GPS"
            footMessage = true
            renderFoot()
            return
        }
        val state = gps.snapshot()
        gauge.setSpeed(state.speed.kmh)
        roadGauge?.heading(state.bearing)
        altitudeText.text = state.altitude?.let { "≈ $it m" }.orEmpty()
        val message = when (state.status) {
            "Precise location off" -> "Localisation précise désactivée"
            "GPS unavailable" -> "GPS indisponible"
            "GPS disabled" -> "GPS désactivé"
            "Waiting for GPS" -> "Recherche du GPS…"
            "Mock location ignored" -> "Position simulée ignorée"
            else -> null
        }
        speedStatus.text = message.orEmpty()
        // Lost after having had it, not while it is first looked for.
        if (state.status == "Waiting for GPS") ownMap.gpsLost(hadFix) else { hadFix = true; ownMap.gpsLost(false) }
        footMessage = message != null
        renderFoot()
        renderRoadCorner()
        // One beep each time the speed passes the chosen limit, again only after dropping 3 km/h below it.
        val limit = gauge.limit
        val kmh = state.speed.kmh ?: 0
        if (limit != null && kmh > limit && !alerted) {
            alerted = true
            RoadWatch.beep(400)
        } else if (limit == null || kmh <= limit - 3) alerted = false
        // The Cabine's large red figure beside the sign says it already, while it is in view.
        val shownLarge = cabin && roadGauge != null && shownPage == Page.HOME && ::pager.isInitialized && pager.page == 0
        islandOver = if (limit != null && kmh > limit && !shownLarge) "$kmh km/h · limite $limit" else null
        renderIsland()
        quiet?.speed(state.speed.kmh, limit != null && kmh > limit)
        if (shownPage == Page.TRIP) tripValues?.invoke()
    }

    /**
     * A call shown by the phone app's notification, large over the top of the screen, with that notification's own
     * buttons: Answer in green, Decline or Hang up in red. Tapping the caller opens the phone app.
     */
    private fun renderCall(call: CallAlert?) {
        if (!::callBanner.isInitialized) return
        if (callScreen == null) callScreen = CallScreen(this, callBanner)
        callScreen?.render(call)
    }

    /** The alert setting: [ROAD_LIMIT] follows the road's legal limit (the default), 0 is off, else a fixed speed. */
    private fun alertSetting() = prefs.getInt(SPEED_LIMIT, ROAD_LIMIT)

    private fun roadMode() = alertSetting() == ROAD_LIMIT

    /** The limit the dial and the beep use now. */
    private fun activeLimit(): Int? = if (roadMode()) roadLimit else alertSetting().takeIf { it > 0 }

    // The last heading while moving, for the traffic ahead once stopped.
    private var heldBearing: Int? = null
    private var heldBearingAt = 0L

    /** Matches each GPS fix to the road under the car; reads or fetches the map squares around it as it goes. */
    private fun followRoad(fix: android.location.Location, kmh: Int?) {
        val now = System.currentTimeMillis()
        RoadWatch.follow(this, fix.latitude, fix.longitude) {
            if (!isDestroyed) ownMap.cameras(roadLimits.cameraList(), roadLimits.cameraZones())
        }
        val bearing = RoadWatch.bearing(fix, kmh)
        if (bearing != null) { heldBearing = bearing; heldBearingAt = now }
        val road = roadLimits.limitAt(fix.latitude, fix.longitude, bearing)
        // The street under the car, shown on the navigation card when not guiding.
        if (road?.name != currentStreet) {
            currentStreet = road?.name
            ownMap.street(currentStreet)
            if (NavWatch.nav.value == null) renderNav(null)
        }
        renderCamera(roadLimits.cameraAhead(fix.latitude, fix.longitude, bearing), kmh)
        if (roadGauge != null) {
            // Stopped in a jam the GPS gives no heading: the last one while moving still says which way is ahead.
            val heading = bearing ?: heldBearing.takeIf { now - heldBearingAt < 10 * 60_000L }
            // While Maps guides, only as far as its next turn: past it the road followed is not the route any more.
            val turnAt = NavWatch.nav.value?.let { nav -> Maneuver.meters(nav.step) }
            val ahead = TrafficAhead.AHEAD_METERS.filter { turnAt == null || it <= turnAt }.mapNotNull { meters ->
                roadLimits.pointAhead(fix.latitude, fix.longitude, heading, meters.toDouble())?.let { it to meters }
            }
            // TomTom's traffic with the driver's own free key (Réglages › Navigation › Trafic TomTom); nothing without.
            TrafficAhead.follow(prefs.getString(OwnMap.TRAFFIC_KEY, null), fix.latitude to fix.longitude, ahead)
            TrafficAhead.drive(kmh, road?.limit)
        }
        val limit = road?.limit.takeIf { roadMode() }
        if (limit != roadLimit) {
            roadLimit = limit
            if (::gauge.isInitialized) gauge.limit = limit
            if (::limitSign.isInitialized) limitSign.limit = limit
        }
    }

    /**
     * The road's colour, the worse of TomTom's traffic on the road ahead (with the driver's key), what the car's own
     * speed says, and the colour Google Maps gives its time left: red when Maps says the trip is slowed, even where
     * the road under the car is clear. Google Maps keeps the red of its route line to itself.
     */
    private fun renderFlow() {
        val maps = lastNav?.flow
        val shown = TrafficAhead.shown
        roadGauge?.flow = TrafficAhead.worst(listOf(shown?.flow, maps))
        roadGauge?.aheadFlow = TrafficAhead.flowStretches
        roadGauge?.traffic = TrafficAhead.label(shown, TrafficAhead.refused)
            ?: "Trafic dense sur le trajet".takeIf { maps == Flow.JAM }
    }

    /** The traffic layer needs the driver's own free TomTom key: explained and typed by the driver, kept on the head unit. */
    private fun askTrafficKey() {
        val field = EditText(this).apply {
            setText(prefs.getString(OwnMap.TRAFFIC_KEY, null).orEmpty())
            hint = "Clé TomTom"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        AlertDialog.Builder(this)
            .setTitle("Trafic TomTom")
            .setMessage("Les bouchons en couleurs sur la carte et sur la route de la vue conduite viennent de TomTom, gratuit " +
                "jusqu’à 2 500 demandes par jour, sans carte bancaire.\n\n1. Sur un téléphone ou un PC : developer.tomtom.com, " +
                "crée un compte gratuit.\n2. Copie ta clé (« API key »).\n3. Tape-la ici.\n\nLaisse vide pour retirer le trafic.")
            .setView(FrameLayout(this).apply {
                setPadding(dp(20), dp(4), dp(20), 0)
                addView(field, FrameLayout.LayoutParams(-1, -2))
            })
            .setPositiveButton("Enregistrer") { _, _ ->
                val key = field.text.toString().trim()
                prefs.edit().apply { if (key.isEmpty()) remove(OwnMap.TRAFFIC_KEY) else putString(OwnMap.TRAFFIC_KEY, key) }.apply()
                TrafficAhead.reset()
                recreate()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private var currentStreet: String? = null
    private lateinit var cameraBadge: TextView

    /** A red « Radar 350 m » badge on the speed card, with one double beep per camera, while one is ahead. */
    private fun renderCamera(ahead: Pair<Camera, Int>?, kmh: Int?) {
        if (!::cameraBadge.isInitialized) return
        if (ahead == null || (kmh ?: 0) < 10) {
            cameraBadge.visibility = View.GONE
            if (ahead == null) RoadWatch.warnedCamera = null
            islandCamera = null
            roadGauge?.camera(debugCamera(), debugCamera()?.let { 60 })
            renderRoadCorner()
            renderIsland()
            return
        }
        val (camera, meters) = ahead
        cameraBadge.text = listOfNotNull("Radar ${(meters / 10) * 10} m", camera.limit?.let { "$it" }).joinToString(" · ")
        islandCamera = cameraBadge.text.toString()
        // The « Route » card draws the camera on the roadside itself: no badge over it.
        roadGauge?.camera(meters, camera.limit)
        cameraBadge.visibility = if (roadGauge == null) View.VISIBLE else View.GONE
        renderRoadCorner()
        renderIsland()
        if (RoadWatch.warnedCamera != camera) {
            RoadWatch.warnedCamera = camera
            RoadWatch.beep(600)
        }
    }

    private fun kilometres(meters: Double) = if (meters < 10_000) String.format(Locale.FRENCH, "%.1f km", meters / 1000)
        else "${(meters / 1000).toInt()} km"

    private fun hours(ms: Long): String {
        val minutes = ms / 60_000
        return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${(minutes % 60).toString().padStart(2, '0')}"
    }

    private var tripValues: (() -> Unit)? = null

    /** The trip in big numbers, its reset, and the speed alert. */
    private fun showTrip() {
        val values = mutableMapOf<String, TextView>()
        fun stat(name: String) = column().apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.home_chip))
                setStroke(dp(1), getColor(R.color.home_card_border))
            }
            val value = label("—", 24, text, 700, condensed = true).apply { gravity = Gravity.CENTER }
            values[name] = value
            addView(value, LinearLayout.LayoutParams(-1, -2))
            addView(caps(name, muted).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        fun statRow(vararg names: String) = row().apply {
            gravity = Gravity.FILL
            names.forEachIndexed { index, name ->
                addView(stat(name), LinearLayout.LayoutParams(0, -1, 1f).apply { if (index > 0) marginStart = dp(8) })
            }
        }
        openPanel(Page.TRIP, column().apply {
            background = sheet()
            setPadding(dp(18), dp(12), dp(18), dp(12))
            addView(panelHeader("Trajet", null).apply {
                addView(label("Remettre à zéro", 13, text, 700).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(14), 0, dp(14), 0)
                    background = pressable(GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(getColor(R.color.home_chip))
                    }, 12)
                    setOnClickListener { trip.reset(System.currentTimeMillis()); saveTrip(); tripValues?.invoke(); renderSpeed() }
                }, 1, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(10) })
                addView(headerButton("Carnet") { showTripLog() }, 1, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(10) })
            })
            addView(statRow("Distance", "Temps de conduite", "Moyenne", "Maximum"),
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
            addView(statRow("Départ", "Durée du trajet", "Carburant estimé", "Altitude"),
                LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
            addView(caps("Alerte de vitesse · Route = limite lue sur la carte"), wrap().apply { topMargin = dp(12) })
            val limits = listOf(ROAD_LIMIT, 0, 60, 80, 100, 120)
            addView(choices(limits, alertSetting(), { when (it) { ROAD_LIMIT -> "Route"; 0 -> "Non"; else -> "$it" } }, { null }) {
                prefs.edit().putInt(SPEED_LIMIT, it).apply()
                RoadWatch.limitSetting = it
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        })
        tripValues = {
            val current = trip.trip
            val state = gps.snapshot()
            values["Distance"]?.text = kilometres(current.meters)
            values["Temps de conduite"]?.text = hours(current.movingMs)
            values["Moyenne"]?.text = current.averageKmh?.let { "$it km/h" } ?: "—"
            values["Maximum"]?.text = if (current.maxKmh > 0) "${current.maxKmh} km/h" else "—"
            values["Départ"]?.text = current.startedAt.takeIf { it > 0 }?.let {
                Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
            } ?: "—"
            values["Durée du trajet"]?.text = current.startedAt.takeIf { it > 0 }
                ?.let { hours((System.currentTimeMillis() - it).coerceAtLeast(0)) } ?: "—"
            values["Altitude"]?.text = state.altitude?.let { "≈ $it m" } ?: "—"
            values["Carburant estimé"]?.text = fuelText(Fuel.litres(current, usualL100()))
        }
        tripValues?.invoke()
    }

    private fun headerButton(word: String, click: () -> Unit) = label(word, 13, text, 700).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), 0, dp(14), 0)
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.home_chip))
        }, 12)
        setOnClickListener { click() }
    }

    /** The car's usual consumption, in L/100 km, as the driver gave it. */
    private fun usualL100() = prefs.getFloat(FUEL_L100, Fuel.DEFAULT_L100)

    /** « ≈ 0,8 L », and its cost when the driver gave the price of a litre. */
    private fun fuelText(litres: Double): String {
        if (litres <= 0) return "—"
        val price = prefs.getFloat(FUEL_PRICE, 0f)
        val amount = String.format(Locale.FRENCH, if (litres < 10) "≈ %.1f L" else "≈ %.0f L", litres)
        return if (price > 0) amount + String.format(Locale.FRENCH, " · %.0f DH", litres * price) else amount
    }

    /** The car's usual consumption and the price of a litre, for the fuel estimates. */
    private fun askFuel(then: () -> Unit) {
        fun field(value: String, hint: String) = android.widget.EditText(this).apply {
            setText(value)
            this.hint = hint
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val price = prefs.getFloat(FUEL_PRICE, 0f)
        val usual = field(String.format(Locale.FRENCH, "%.1f", usualL100()), "Consommation moyenne, L/100 km")
        val litre = field(if (price > 0) String.format(Locale.FRENCH, "%.2f", price) else "", "Prix du litre, DH (facultatif)")
        AlertDialog.Builder(this)
            .setTitle("Carburant")
            .setMessage("Incar Drive ne lit pas la voiture : il estime le carburant de chaque trajet avec sa distance et sa " +
                "vitesse moyenne, à partir de la consommation moyenne que donne l’écran de ta voiture.")
            .setView(column().apply {
                setPadding(dp(20), dp(4), dp(20), 0)
                addView(label("Consommation moyenne (L/100 km)", 13, 0xFFB8BEC8.toInt()), wrap())
                addView(usual, LinearLayout.LayoutParams(-1, -2))
                addView(label("Prix du litre (DH)", 13, 0xFFB8BEC8.toInt()), wrap().apply { topMargin = dp(8) })
                addView(litre, LinearLayout.LayoutParams(-1, -2))
            })
            .setPositiveButton("Enregistrer") { _, _ ->
                fun number(text: CharSequence) = text.toString().trim().replace(',', '.').toFloatOrNull()
                prefs.edit().apply {
                    number(usual.text)?.takeIf { it in 1f..30f }?.let { putFloat(FUEL_L100, it) }
                    val given = number(litre.text)
                    if (given != null && given in .5f..100f) putFloat(FUEL_PRICE, given) else if (litre.text.isBlank()) remove(FUEL_PRICE)
                }.apply()
                then()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /**
     * The trips driven: totals for today, the week and the month, then the days, newest first, each with its
     * kilometres, time and fuel, and its trips under it.
     */
    private fun showTripLog() {
        tripValues = null
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val usual = usualL100()
        val (today, week, month) = tripLog.totals(trip.trip, now, zone, usual)
        fun total(name: String, total: TripTotal, color: Int) = column().apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(getColor(R.color.home_chip))
                setStroke(dp(1), getColor(R.color.home_card_border))
            }
            addView(caps(name, color))
            addView(label(kilometres(total.meters), 22, text, 700, condensed = true), wrap().apply { topMargin = dp(3) })
            addView(label(listOf(hours(total.movingMs), if (total.trips == 1) "1 trajet" else "${total.trips} trajets")
                .joinToString(" · "), 12, muted), wrap().apply { topMargin = dp(2) })
            addView(row().apply {
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_home_fuel)
                    imageTintList = ColorStateList.valueOf(color)
                }, LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginEnd = dp(5) })
                addView(label(fuelText(total.litres), 12, text, 600))
            }, wrap().apply { topMargin = dp(3) })
        }
        val dayName = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.FRENCH)
        val clock = DateTimeFormatter.ofPattern("HH:mm")
        openPanel(Page.TRIP, column().apply {
            background = sheet()
            setPadding(dp(18), dp(12), dp(18), dp(12))
            addView(panelHeader("Carnet de trajets", "Gardé sur le boîtier · carburant estimé").apply {
                addView(headerButton("Carburant") { askFuel { showTripLog() } }, 1,
                    LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(10) })
                addView(headerButton("Trajet en cours") { showTrip() }, 2, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(10) })
            })
            addView(row().apply {
                addView(total("Aujourd’hui", today, accent), LinearLayout.LayoutParams(0, -2, 1f))
                addView(total("Cette semaine", week, navColor), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
                addView(total("Ce mois", month, prayerColor), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            val list = column()
            val current = trip.trip.takeIf { it.startedAt > 0 && it.meters > 0 }
            val shown = listOfNotNull(current) + tripLog.trips.filter { it.startedAt != trip.trip.startedAt }
            if (shown.isEmpty()) list.addView(label("Les trajets apparaîtront ici après la première route.", 14, muted),
                wrap().apply { topMargin = dp(14) })
            TripLog.byDay(shown, zone).forEach { (day, trips) ->
                val sum = TripLog.total(trips, usual)
                // The day: its name, then what was driven that day.
                list.addView(row().apply {
                    setPadding(dp(4), 0, dp(4), 0)
                    addView(label(day.format(dayName).replaceFirstChar { it.uppercase() }, 15, text, 700), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label(listOf(kilometres(sum.meters), hours(sum.movingMs), fuelText(sum.litres)).joinToString("  ·  "),
                        13, accent, 700))
                }, LinearLayout.LayoutParams(-1, dp(30)).apply { topMargin = dp(8) })
                trips.forEach { item ->
                    val start = Instant.ofEpochMilli(item.startedAt).atZone(zone)
                    val end = item.lastMoveAt.takeIf { it > item.startedAt }?.let { Instant.ofEpochMilli(it).atZone(zone) }
                    list.addView(row().apply {
                        setPadding(dp(12), 0, dp(12), 0)
                        background = GradientDrawable().apply {
                            cornerRadius = dp(10).toFloat()
                            setColor(getColor(R.color.home_chip))
                        }
                        addView(label(if (item === current) "En cours" else
                            start.format(clock) + (end?.let { " → " + it.format(clock) } ?: ""), 14, text, 600),
                            LinearLayout.LayoutParams(0, -2, 1.3f))
                        addView(label(kilometres(item.meters), 16, text, 700, condensed = true), LinearLayout.LayoutParams(0, -2, 1f))
                        addView(label(hours(item.movingMs), 13, text, 500), LinearLayout.LayoutParams(0, -2, .9f))
                        addView(label(item.averageKmh?.let { "moy. $it km/h" } ?: "—", 13, muted, 500), LinearLayout.LayoutParams(0, -2, 1.1f))
                        addView(label(fuelText(Fuel.litres(item, usual)), 13, text, 600), LinearLayout.LayoutParams(0, -2, 1.2f))
                    }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })
                }
            }
            addView(android.widget.ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(list, FrameLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(4) })
        })
    }

    private fun renderMedia() {
        if (!::mediaTitle.isInitialized) return
        val state = media.snapshot()
        // The radio started after the home screen (at boot, by the resume): tell it the home is in front, or it would
        // show its floating bubble over the home screen.
        if (state.source == RADIO_PACKAGE && mediaSource != RADIO_PACKAGE && homeInFront) {
            tellRadio(visible = true)
            handler.postDelayed({ if (homeInFront) tellRadio(visible = true) }, 2_000)
        }
        mediaSource = state.source
        // The last station heard in the radio itself, for next / previous from Luxe Radio.
        RadioBrowser.key(state.mediaId).takeIf { state.source == RADIO_PACKAGE && state.playing && it.isNotEmpty() &&
            it != MediaSessions.LUXE_STATION && it != prefs.getString(LAST_RADIO, null) }
            ?.let { prefs.edit().putString(LAST_RADIO, it).apply() }
        val hasMedia = state.source != null && (state.title != null || state.playing)
        // Radio Maroc & Coran gets its own player look; every other app the common card.
        // Classique and Cabine (in its own narrower layout); the Cabine shows its tabs while a station is picked.
        val radio = hasMedia && state.source == RADIO_PACKAGE && (!studio || cabin) && !pickingStation && !radioAside
        radioBody.visibility = if (radio) View.VISIBLE else View.GONE
        mediaBody.visibility = if (radio) View.GONE else View.VISIBLE
        if (radio) radioCard.bind(state)
        if (state.playing) state.source?.takeIf { it != packageName }?.let(mediaResume::remember)
        mediaControls.visibility = if (hasMedia) View.VISIBLE else View.GONE
        mediaAction.visibility = if (hasMedia) View.GONE else View.VISIBLE
        when {
            !media.hasAccess() -> {
                mediaApp.text = "MÉDIA"
                mediaTitle.text = "Voir ce qui joue"
                mediaSubtitle.text = "Autorise l’accès aux médias pour afficher et piloter la radio, YouTube ou Spotify"
                mediaAction.text = "Autoriser l’accès"
                mediaAction.setOnClickListener { openMediaAccess() }
            }
            !hasMedia -> {
                mediaApp.text = "MÉDIA"
                mediaTitle.text = "Rien en lecture"
                mediaSubtitle.text = "Lance une radio ou une vidéo"
                // One tap plays the last app again (the radio at first), straight away, without opening it.
                val last = mediaResume.last?.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                    ?: RADIO_PACKAGE.takeIf { packageManager.getLaunchIntentForPackage(it) != null }
                mediaAction.text = last?.let { "Écouter ${appLabel(it)}" } ?: "Ouvrir les applis"
                mediaAction.setOnClickListener {
                    if (last == null) showApps(editing = false)
                    else if (!mediaResume.play(last, media.live())) packageManager.getLaunchIntentForPackage(last)?.let(::startSafely)
                }
            }
            else -> {
                mediaApp.text = appLabel(state.source).uppercase(Locale.FRENCH)
                mediaTitle.text = state.title ?: appLabel(state.source)
                mediaSubtitle.text = state.subtitle.orEmpty()
            }
        }
        if (cabin && classicMedia) {
            val source = state.source
            val title = state.title
            val artwork = state.artwork
            if (hasMedia && source != null && title != null && artwork != null &&
                recent.add(source, recentName(state, title), artwork, state.mediaId)) radioCard.renderRecents()
        }
        if (studio && !classicMedia) {
            // Studio: the controls stay at the card's foot, the green tile always says what one tap does.
            mediaControls.visibility = View.VISIBLE
            mediaAction.visibility = View.VISIBLE
            if (hasMedia && media.hasAccess()) {
                mediaAction.text = "Ouvrir ${appLabel(state.source)}"
                mediaAction.setOnClickListener { openMediaSource() }
            }
            val source = state.source
            val title = state.title
            val artwork = state.artwork
            if (hasMedia && source != null && title != null && artwork != null && recent.add(source, recentName(state, title), artwork, state.mediaId)) { renderRecent(); if (cabin) radioCard.renderRecents() }
            // Cabine: while something plays, the list key opens its app; the line under the title stays for the radio's
            // programme or nothing.
            if (cabin && hasMedia) {
                val programme = state.programme?.takeIf { it != state.title && it != state.subtitle }
                mediaAction.visibility = if (programme != null) View.VISIBLE else View.GONE
                mediaAction.text = programme.orEmpty()
            }
            renderCabinProgress(state)
        }
        val art = state.artwork.takeIf { hasMedia }
        mediaArt.setImageBitmap(art)
        if (::mediaWide.isInitialized) {
            // A wide picture (a video) goes large under the title; a square cover stays beside it.
            val wide = art != null && art.width > art.height * 1.2f
            mediaIsVideo = wide && state.source != RADIO_PACKAGE
            mediaWide.setImageBitmap(if (wide) art else null)
            mediaWide.visibility = if (wide) View.VISIBLE else View.GONE
            mediaWatch?.visibility = if (wide && mediaSource != null) View.VISIBLE else View.GONE
            mediaSquare?.visibility = if (wide) View.GONE else View.VISIBLE
            (mediaText?.layoutParams as? LinearLayout.LayoutParams)?.let { it.marginStart = if (wide) 0 else dp(14); mediaText?.layoutParams = it }
            renderProgress(state)
        }
        // The whole cover or station logo, square and never cut, straight on the card: the coloured placeholder behind
        // it (and its shadow) only while there is none.
        mediaArt.setBackgroundColor(Color.TRANSPARENT)
        if (studio && !classicMedia) (mediaArt.parent as? View)?.let { frame ->
            if (frame.getTag(R.id.home_art_placeholder) == null) {
                frame.setTag(R.id.home_art_placeholder, frame.background ?: ColorDrawable(Color.TRANSPARENT))
                frame.setTag(R.id.home_art_elevation, frame.elevation)
            }
            frame.background = if (art != null) null else frame.getTag(R.id.home_art_placeholder) as Drawable
            frame.elevation = if (art != null) 0f else frame.getTag(R.id.home_art_elevation) as Float
        }
        mediaArt.visibility = if (art != null) View.VISIBLE else View.INVISIBLE
        mediaInitial.text = state.title?.trim()?.take(1)?.takeIf { hasMedia } ?: "♪"
        // The radio card always glows in the station's colour, like the radio's player.
        washWith(if (neutral && !radio) Color.TRANSPARENT else art?.let(RadioMotion::logoColor) ?: if (hasMedia) accent else Color.TRANSPARENT)
        mediaBars.visibility = if (hasMedia && state.playing) View.VISIBLE else View.INVISIBLE
        mediaBars.playing = hasMedia && state.playing
        playButton.setImageResource(if (state.playing) R.drawable.ic_home_pause else R.drawable.ic_home_play)
        playButton.contentDescription = if (state.playing) "Pause" else "Lecture"
        if (::dockTitle.isInitialized) {
            dockTitle.text = if (hasMedia) state.title ?: appLabel(state.source) else "Rien en lecture"
            dockHasMedia = hasMedia
            renderDockPlayer()
            if (art != null) {
                dockArt.imageTintList = null
                dockArt.setPadding(0, 0, 0, 0)
                dockArt.setImageBitmap(art)
                dockArt.background = null
            } else {
                dockArt.background = shelf()
                dockArt.setImageResource(R.drawable.ic_home_play)
                dockArt.imageTintList = ColorStateList.valueOf(muted)
                dockArt.setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            dockPlay.setImageResource(if (state.playing) R.drawable.ic_home_pause else R.drawable.ic_home_play)
            dockPlay.contentDescription = if (state.playing) "Pause" else "Lecture"
        }
    }

    private fun appLabel(packageName: String?): String = packageName?.let {
        runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(it, 0)).toString() }.getOrNull()
    } ?: "Média"

    private fun openMediaSource() {
        if (mediaIsVideo) return watchVideo()
        packageManager.getLaunchIntentForPackage(mediaSource ?: return)?.let(::startSafely)
    }

    private fun openMediaAccess() {
        startSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MediaAccessService::class.java).flattenToString()))
    }

    internal fun startSafely(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            HomeVisibility.front = intent.component?.packageName ?: intent.`package`
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Cette application n’a pas pu s’ouvrir.", Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(this, "Cette application n’a pas pu s’ouvrir.", Toast.LENGTH_LONG).show()
        }
    }

    // ——— Favourites and apps ———

    private fun favorites(): List<Launchable> {
        val apps = links.apps()
        val saved = prefs.getString(FAVORITES, null)
        val keys = saved?.split('\n')?.filter { it.isNotBlank() }
            ?: DEFAULT_FAVORITES.mapNotNull { pkg -> apps.firstOrNull { it.component.packageName == pkg }?.component?.flattenToString() }
        return keys.mapNotNull { key -> apps.firstOrNull { it.component.flattenToString() == key } }.take(6)
    }

    private fun saveFavorites(list: List<Launchable>) {
        prefs.edit().putString(FAVORITES, list.joinToString("\n") { it.component.flattenToString() }).apply()
    }

    private fun toggleFavorite(app: Launchable) {
        val current = favorites().toMutableList()
        if (current.any { it.component == app.component }) {
            current.removeAll { it.component == app.component }
            Toast.makeText(this, "${app.label} retiré des favoris", Toast.LENGTH_SHORT).show()
        } else if (current.size >= 6) {
            Toast.makeText(this, "6 favoris au maximum : retire d’abord une appli.", Toast.LENGTH_LONG).show()
            return
        } else {
            current += app
            Toast.makeText(this, "${app.label} ajouté aux favoris", Toast.LENGTH_SHORT).show()
        }
        saveFavorites(current)
        renderFavorites()
    }

    /** The dominant colour of an app's icon, measured once, to tint its tile. */
    private fun iconColor(app: Launchable, icon: Drawable?): Int? = iconColors.getOrPut(app.component) {
        icon ?: return@getOrPut null
        runCatching {
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, 48, 48)
            icon.draw(Canvas(bitmap))
            RadioMotion.logoColor(bitmap).also { bitmap.recycle() }
        }.getOrNull()
    }

    /** A favourite on a tinted tile, or, in the apps list ([plain]), just the app's logo and name. */
    private fun appTile(app: Launchable, compact: Boolean, plain: Boolean = false, onLong: (View) -> Unit) = column().apply {
        gravity = Gravity.CENTER
        val icon = links.icon(app)
        val tint = iconColor(app, icon) ?: accent
        background = if (plain) pressable(null, 14) else pressable(GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (neutral) {
                setColor(getColor(R.color.home_chip))
                setStroke(dp(1), getColor(R.color.home_card_border))
            } else setColor(Color.argb(if (night) 0x2E else 0x26, Color.red(tint), Color.green(tint), Color.blue(tint)))
        }, 12)
        setPadding(dp(4), dp(6), dp(4), dp(6))
        val size = dp(when { plain && compact -> 44; plain -> 54; compact -> 38; else -> 48 })
        addView(ImageView(context).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(size, size))
        addView(label(app.label, 11, text, 500).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        contentDescription = app.label
        setOnClickListener { links.open(app) }
        setOnLongClickListener { onLong(it); true }
        RadioMotion.pressScale(this, .94f)
    }

    /** The Studio shelf behind a tile: a soft rounded square. */
    private fun shelf() = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(if (night) 0xFF242A34.toInt() else 0xFFF0F3F8.toInt())
    }

    private fun addTile() = column().apply {
        gravity = Gravity.CENTER
        // A free place: just a faint « + », no frame, like the logos around it.
        background = pressable(null, 14)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_home_add)
            imageTintList = ColorStateList.valueOf(muted)
            alpha = .6f
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        contentDescription = "Ajouter un favori"
        setOnClickListener { showApps(editing = true) }
    }

    private fun renderFavorites() {
        if (!::favoritesGrid.isInitialized) return
        favoritesGrid.removeAllViews()
        val list = favorites()
        // Always three rows of two: the favourites, then « + » tiles for the free places.
        val slots = list.map<Launchable, Launchable?> { it } + List(6 - list.size) { null }
        slots.chunked(2).forEachIndexed { index, pair ->
            favoritesGrid.addView(row().apply {
                gravity = Gravity.FILL
                pair.forEachIndexed { column, app ->
                    val tile = if (app == null) addTile() else appTile(app, compact = true, plain = true) { anchor ->
                        PopupMenu(this@HomeActivity, anchor).apply {
                            menu.add("Retirer des favoris")
                            setOnMenuItemClickListener { toggleFavorite(app); true }
                        }.show()
                    }
                    addView(tile, LinearLayout.LayoutParams(0, -1, 1f).apply { if (column == 0) marginEnd = dp(8) })
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { if (index > 0) topMargin = dp(8) })
        }
    }

    // ——— Pages over the home screen ———

    internal fun sheet(): Drawable = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(getColor(R.color.home_sheet))
        setStroke(dp(1), getColor(R.color.home_card_border))
    }

    internal fun openPanel(page: Page, content: View) {
        panelHost.removeAllViews()
        // A touch between the panel's keys stays in the panel: it must not reach the map or the player behind it.
        @Suppress("ClickableViewAccessibility")
        content.setOnTouchListener { _, _ -> true }
        panelHost.addView(content, FrameLayout.LayoutParams(-1, -1))
        panelHost.visibility = View.VISIBLE
        panelHost.alpha = 0f
        panelHost.translationY = dp(16).toFloat()
        panelHost.animate().alpha(1f).translationY(0f).setDuration(180).start()
        // The greeting would peek out at the panel's rounded corner.
        if (::greeting.isInitialized) greeting.visibility = View.INVISIBLE
        shownPage = page
        renderTurnIsland()
        markDock(page)
        renderDockPlayer()
    }

    internal fun closePanel() {
        if (!::panelHost.isInitialized) return
        markDock(Page.HOME)
        shownPage = Page.HOME
        renderDockPlayer()
        tripValues = null
        if (::updatesUi.isInitialized) updatesUi.observe(null)
        // Cabine keeps its greeting hidden: the speed has that corner.
        if (::greeting.isInitialized && !cabin) greeting.visibility = View.VISIBLE
        renderTurnIsland()
        if (panelHost.visibility != View.VISIBLE) return
        panelHost.animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(150).withEndAction {
            panelHost.visibility = View.GONE
            panelHost.removeAllViews()
        }.start()
    }

    internal fun panelHeader(title: String, subtitle: String?) = row().apply {
        addView(column().apply {
            addView(label(title, 22, text, 700, condensed = true))
            subtitle?.let { addView(label(it, 12, muted), wrap().apply { topMargin = dp(4) }) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(round(R.drawable.ic_home_close, "Fermer") { closePanel() }, LinearLayout.LayoutParams(dp(44), dp(44)))
    }

    /** Every app of the head unit; in edit mode a tap adds or removes a favourite instead of opening it. */
    private fun showApps(editing: Boolean, dock: Boolean = false) {
        val apps = links.apps()
        // Read once and after each change: every read lists all the head unit's apps.
        fun read() = (if (dock) dockAppList() else favorites()).map { it.component }.toSet()
        var chosen = if (editing) read() else emptySet()
        // With the map in the middle, the Cabine shows no favourites card.
        val favourites = !(cabin && mapOnHome())
        openPanel(Page.APPS, column().apply {
            background = sheet()
            setPadding(dp(16), dp(12), dp(16), dp(10))
            addView(panelHeader(when { dock -> "Applis de la barre"; editing -> "Choisir les favoris"; else -> "Applications" },
                when {
                    dock -> "Touche une appli pour l’ajouter à la barre du bas ou l’en retirer · $DOCK_SIZE au maximum"
                    editing -> "Touche une appli pour l’ajouter ou la retirer · 6 au maximum"
                    favourites -> "Garde le doigt sur une appli pour l’ajouter aux favoris ou à la barre du bas"
                    else -> "Garde le doigt sur une appli pour l’ajouter à la barre du bas"
                }))
            addView(GridView(context).apply {
                numColumns = if (resources.configuration.screenWidthDp >= 700) 6 else 4
                verticalSpacing = dp(8)
                horizontalSpacing = dp(8)
                selector = GradientDrawable()
                adapter = object : BaseAdapter() {
                    override fun getCount() = apps.size
                    override fun getItem(position: Int) = apps[position]
                    override fun getItemId(position: Int) = position.toLong()
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        val app = apps[position]
                        val toggle = { if (dock) toggleDockApp(app) else toggleFavorite(app); chosen = read(); notifyDataSetChanged() }
                        return appTile(app, compact = false, plain = true) { anchor ->
                            if (editing) toggle() else PopupMenu(this@HomeActivity, anchor).apply {
                                val favorite = favorites().any { it.component == app.component }
                                val docked = dockAppList().any { it.component == app.component }
                                if (favourites) menu.add(if (favorite) "Retirer des favoris" else "Ajouter aux favoris")
                                menu.add(if (docked) "Retirer de la barre du bas" else "Ajouter à la barre du bas")
                                setOnMenuItemClickListener { item ->
                                    if (item.title.toString().contains("favoris")) toggleFavorite(app) else toggleDockApp(app)
                                    notifyDataSetChanged()
                                    true
                                }
                            }.show()
                        }.apply {
                            if (editing) {
                                setOnClickListener { toggle() }
                                alpha = if (app.component in chosen) 1f else .5f
                            }
                            layoutParams = ViewGroup.LayoutParams(-1, dp(98))
                        }
                    }
                }
            }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        })
    }

    /** The settings, in five tabs so that nothing is more than a short scroll away. */
    private enum class SettingsTab(val label: String) {
        SCREEN("Écran"), NAVIGATION("Navigation"), SOUND("Média et son"), DRIVER("Conducteur"), SYSTEM("Système")
    }

    private fun showSettings() {
        val body = column()
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }
        val tabs = mutableMapOf<SettingsTab, TextView>()
        fun open(tab: SettingsTab) {
            settingsTab = tab.ordinal
            tabs.forEach { (key, view) ->
                val selected = key == tab
                view.setTextColor(if (selected) onAccent else text)
                view.background = pressable(GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (selected) accent else getColor(R.color.home_chip))
                    if (!selected) setStroke(dp(1), getColor(R.color.home_card_border))
                }, 12)
            }
            if (::updatesUi.isInitialized) updatesUi.observe(null)
            body.removeAllViews()
            when (tab) {
                SettingsTab.SCREEN -> body.screenSettings()
                SettingsTab.NAVIGATION -> body.navigationSettings()
                SettingsTab.SOUND -> body.soundSettings()
                SettingsTab.DRIVER -> body.driverSettings()
                SettingsTab.SYSTEM -> body.systemSettings()
            }
            scroll.scrollTo(0, 0)
        }
        openPanel(Page.SETTINGS, column().apply {
            background = sheet()
            setPadding(dp(18), dp(12), dp(18), dp(10))
            addView(panelHeader("Réglages", null))
            addView(row().apply {
                SettingsTab.entries.forEachIndexed { index, tab ->
                    val view = label(tab.label, 14, text, 700).apply {
                        gravity = Gravity.CENTER
                        maxLines = 1
                        setOnClickListener { open(tab) }
                    }
                    tabs[tab] = view
                    addView(view, LinearLayout.LayoutParams(0, dp(42), 1f).apply { if (index > 0) marginStart = dp(6) })
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(4) })
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        open(SettingsTab.entries[settingsTab])
    }

    private fun LinearLayout.section(title: String) = addView(caps(title), wrap().apply { topMargin = dp(12) })

    private fun LinearLayout.hint(words: String) = addView(label(words, 12, muted).apply { maxLines = 2 },
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

    private fun <T> LinearLayout.pick(all: List<T>, current: T, name: (T) -> String, swatch: (T) -> Int?, picked: (T) -> Unit) =
        addView(choices(all, current, name, swatch, picked), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

    private fun settingCard() = row().apply {
        background = pressable(GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(getColor(R.color.home_chip))
            setStroke(dp(1), getColor(R.color.home_card_border))
        }, 12)
        setPadding(dp(14), 0, dp(14), 0)
    }

    /** A row with a title, a word of explanation and its state (ON, OFF, ›) on the right. */
    private fun LinearLayout.setting(title: String, detail: String, value: String, action: (TextView) -> Unit) =
        addView(settingCard().apply {
            val state = label(value, 14, accent, 700)
            addView(column().apply {
                addView(label(title, 15, text, 700))
                addView(label(detail, 11, muted).apply { maxLines = 2 }, wrap().apply { topMargin = dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(state, wrap().apply { marginStart = dp(12) })
            setOnClickListener { action(state) }
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(8) })

    private fun LinearLayout.screenSettings() {
        section("Style de l’écran")
        pick(listOf(CLASSIC, STUDIO, CABIN), if (cabin) CABIN else if (studio) STUDIO else CLASSIC,
            { when (it) { STUDIO -> "Studio"; CABIN -> "Cabine"; else -> "Classique" } }, { null }) {
            prefs.edit().putString(LOOK, it).apply()
        }
        section("Thème")
        pick(Appearance.entries, Appearance.restore(prefs), { it.label }, { null }) {
            prefs.edit().putString(APPEARANCE, it.name).apply()
        }
        if (cabin) {
            section("Cabine toujours sombre (comme le SU7)")
            pick(listOf(false, true), prefs.getBoolean(CABIN_DARK, false), { if (it) "Oui" else "Non, suivre le thème" }, { null }) {
                prefs.edit().putBoolean(CABIN_DARK, it).apply()
            }
            section("Fond de la Cabine")
            pick(listOf(SKY, BLOBS, WALLPAPER), if (cabinSky) SKY else if (cabinWallpaper) WALLPAPER else BLOBS,
                { when (it) { WALLPAPER -> "Fond d’écran Android"; BLOBS -> "Dégradé doux"; else -> "Ciel (comme Classique)" } }, { null }) {
                prefs.edit().putString(CABIN_BACK, it).apply()
            }
        }
        section(if (studio) "Au milieu de l’accueil" else "À droite de l’accueil")
        pick(listOf(MAP_PLACE_MAP, MAP_PLACE_FAVOURITES), if (mapOnHome()) MAP_PLACE_MAP else MAP_PLACE_FAVOURITES,
            { if (it == MAP_PLACE_FAVOURITES) "Favoris" else "Carte" }, { null }) {
            prefs.edit().putBoolean(MAP_ON_HOME, it != MAP_PLACE_FAVOURITES).apply()
        }
        section("Couleur du tableau de bord")
        addView(accentPicker(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        section("Compteur de vitesse")
        val speedStyle = prefs.getString(SPEED_STYLE, ROAD) ?: ROAD
        val styleNames = mapOf(ROAD to if (cabin) "Conduite assistée" else "Route", DIAL to "Cadran",
            BrandGauge.Style.ELECTRIC.name to "Électrique", BrandGauge.Style.FACET.name to "Angulaire",
            BrandGauge.Style.VIRTUAL.name to "Virtuel", BrandGauge.Style.ELEGANT.name to "Élégant")
        styleNames.keys.chunked(3).forEach { group ->
            pick(group, speedStyle, { styleNames.getValue(it) }, { null }) { prefs.edit().putString(SPEED_STYLE, it).apply() }
        }
        section("Couleur de la voiture")
        pick(CAR_COLORS.keys.toList(), CAR_COLORS.entries.firstOrNull { it.value == carColor() }?.key ?: "Blanc",
            { it }, { CAR_COLORS[it] }) {
            prefs.edit().putInt(CAR_COLOR, CAR_COLORS.getValue(it)).apply()
        }
        setting(if (carLogo.chosen) "Changer le logo de la voiture" else "Logo sur la voiture",
            "Une image du boîtier, posée sur la voiture du compteur", "›") { carLogo.pick() }
        if (carLogo.chosen) setting("Retirer le logo", "La voiture sans image", "›") { carLogo.remove(); recreate() }
        if (cabin) {
            section("Virages de la route (gyroscope)")
            pick(listOf(false, true), prefs.getBoolean(INVERT_TURNS, false), { if (it) "Inversés" else "Normaux" }, { null }) {
                prefs.edit().putBoolean(INVERT_TURNS, it).apply()
            }
            hint("Si la route de gauche se courbe du mauvais côté dans les virages, choisis « Inversés ».")
        }
    }

    private fun LinearLayout.navigationSettings() {
        // First in the tab, where the driver looks for it: the key is typed once and kept on the head unit.
        section("Trafic TomTom")
        val hasTraffic = !prefs.getString(OwnMap.TRAFFIC_KEY, null).isNullOrBlank()
        setting("Clé API TomTom", when {
            TrafficAhead.refused -> "Clé refusée par TomTom : vérifie-la"
            hasTraffic -> "Enregistrée : bouchons sur la carte OpenStreetMap, la route de la vue conduite et le trajet"
            else -> "Ajoute ta clé gratuite pour les bouchons en couleurs"
        }, if (hasTraffic) "Clé ✓" else "Ajouter ›") { askTrafficKey() }
        section("Appli de navigation")
        addView(row().apply {
            val current = navigation.app()
            NavApp.entries.forEachIndexed { index, app ->
                val selected = app == current
                addView(label(app.label, 15, if (selected) onAccent else text, 700).apply {
                    gravity = Gravity.CENTER
                    background = pressable(GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(if (selected) accent else getColor(R.color.home_chip))
                        if (!selected) setStroke(dp(1), getColor(R.color.home_card_border))
                    }, 12)
                    setOnClickListener {
                        if (packageManager.getLaunchIntentForPackage(app.packageName) == null) {
                            Toast.makeText(this@HomeActivity, "${app.label} n’est pas installé.", Toast.LENGTH_LONG).show()
                        } else {
                            navigation.choose(app)
                            renderNav(NavWatch.nav.value)
                            renderPlaces()
                            showSettings()
                        }
                    }
                }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { if (index > 0) marginStart = dp(8) })
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val bubbleOn = prefs.getBoolean(NavBubble.ENABLED, true) && Settings.canDrawOverlays(this@HomeActivity)
        setting("Bulle de guidage", "Flèche, distance et arrivée au-dessus des autres applis pendant un itinéraire, quand la barre du bas partout est coupée",
            if (bubbleOn) "ON" else "OFF") {
            if (!Settings.canDrawOverlays(this@HomeActivity)) {
                // Android's « display over other apps » for Incar Drive; the bubble starts once it is allowed.
                prefs.edit().putBoolean(NavBubble.ENABLED, true).apply()
                startSafely(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
            } else {
                prefs.edit().putBoolean(NavBubble.ENABLED, !bubbleOn).apply()
                showSettings()
            }
        }
        section("Carte")
        val googleMap = OwnMap.useGoogle(this@HomeActivity)
        val widgetOn = mapWidget.active()
        setting("Widget Google Maps", if (widgetOn) "À la place de la carte : trafic autour de toi, par Google. Toucher pour remettre la carte Incar Drive"
            else "Essai : le trafic de Google à la place de la carte, sans compte. Il ne suit pas la voiture en continu",
            if (widgetOn) "ON" else "OFF") {
            if (widgetOn) mapWidget.leave() else {
                prefs.edit().putBoolean(MAP_ON_HOME, true).apply()
                mapWidget.choose()
            }
        }
        if (widgetOn) {
            val missing = mapWidget.missing()
            if (missing != null) setting("Position pour Google Maps", "$missing Autorisations › Position" + if (mapWidget.offersAlways()) " › Toujours autoriser" else "", "Régler ›") {
                mapWidget.openPermission()
            } else setting("Widget bloqué sur un message ?",
                if (mapWidget.offersAlways()) "Google Maps a bien la position « Toujours ». Toucher pour refaire le widget à neuf"
                else "Ouvre Google Maps puis reviens : il n’a la position qu’ouvert ou pendant un guidage. Sinon, refais le widget", "Refaire") {
                mapWidget.choose()
            }
        }
        if (!widgetOn) setting("Carte de l’accueil", when {
            !BuildConfig.HAS_MAPS_KEY -> "Carte Incar Drive, gratuite et sans compte (OpenFreeMap, OpenStreetMap)"
            !OwnMap.googlePossible(this@HomeActivity) -> "Google Maps : services Google absents, OpenStreetMap affichée"
            googleMap -> "Google Maps, avec le trafic de Google"
            else -> "Carte Incar Drive (gratuite, trafic TomTom si clé)"
        }, if (googleMap) "Google" else "OSM") {
            if (!OwnMap.googlePossible(this@HomeActivity)) {
                Toast.makeText(this@HomeActivity, "La carte Google n’est pas disponible sur cette version.", Toast.LENGTH_LONG).show()
            } else {
                prefs.edit().putString(OwnMap.MAP_SOURCE, if (googleMap) "osm" else "google").apply()
                recreate()
            }
        }
        section("Destinations")
        Place.entries.forEach { place ->
            addView(settingCard().apply {
                addView(ImageView(context).apply {
                    setImageResource(place.icon)
                    imageTintList = ColorStateList.valueOf(text)
                }, LinearLayout.LayoutParams(dp(20), dp(20)))
                addView(label(place.label, 15, text, 700), wrap().apply { marginStart = dp(12) })
                addView(label(describe(destination(place)) + "  ›", 14, muted, 500).apply { gravity = Gravity.END },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
                setOnClickListener { editPlace(place) { showSettings() } }
            }, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(8) })
        }
        (myPlaces() + listOf<SavedNumber?>(null)).forEach { saved ->
            addView(settingCard().apply {
                addView(ImageView(context).apply {
                    setImageResource(if (saved == null) R.drawable.ic_home_add else R.drawable.ic_home_location)
                    imageTintList = ColorStateList.valueOf(text)
                }, LinearLayout.LayoutParams(dp(20), dp(20)))
                addView(label(saved?.name ?: "Ajouter un lieu", 15, text, 700), wrap().apply { marginStart = dp(12) })
                addView(label((saved?.let { describe(it.number) } ?: "Mosquée, famille, salle de sport…") + "  ›", 14, muted, 500)
                    .apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
                setOnClickListener { editMyPlace(saved) { showSettings() } }
            }, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(8) })
        }
        section("Ville (météo et salat)")
        addView(label(info.city.value.label + "  ›", 17, text, 700).apply {
            setPadding(0, dp(10), 0, dp(10))
            setOnClickListener { anchor ->
                PopupMenu(this@HomeActivity, anchor).apply {
                    RadioCity.entries.forEach { city -> menu.add(city.label) }
                    setOnMenuItemClickListener { item ->
                        RadioCity.entries.firstOrNull { it.label == item.title }?.let { city ->
                            prefs.edit().putString(CITY, city.name).apply()
                            info.choose(city)
                            (anchor as TextView).text = city.label + "  ›"
                            renderPrayer()
                        }
                        true
                    }
                }.show()
            }
        })
    }

    private fun LinearLayout.soundSettings() {
        section("Média")
        setting("Reprise au démarrage", "Relance la dernière appli écoutée (${mediaResume.last?.let(::appLabel) ?: "Radio Maroc"}) " +
            "quand le boîtier démarre, sans appuyer sur Lecture", if (mediaResume.enabled) "ON" else "OFF") { state ->
            mediaResume.enabled = !mediaResume.enabled
            state.text = if (mediaResume.enabled) "ON" else "OFF"
        }
        setting("Clics de l’interface", "Son discret à chaque appui, comme Radio Maroc", if (clicks.enabled) "ON" else "OFF") { state ->
            val enabled = !clicks.enabled
            clicks.enabled = enabled
            prefs.edit().putBoolean(CLICKS, enabled).apply()
            state.text = if (enabled) "ON" else "OFF"
        }
        // ÉGALISEUR: the radio's three profiles, for all the head unit's sound.
        section("Égaliseur")
        val soundStatus = label("Normal, Basses ou Voix, comme dans Radio Maroc", 11, muted)
        val views = mutableMapOf<SoundProfile, TextView>()
        fun markProfiles(current: SoundProfile) = views.forEach { (profile, view) ->
            val selected = profile == current
            view.setTextColor(if (selected) onAccent else text)
            view.background = pressable(GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (selected) accent else getColor(R.color.home_chip))
                if (!selected) setStroke(dp(1), getColor(R.color.home_card_border))
            }, 12)
        }
        addView(row().apply {
            SoundProfile.entries.forEachIndexed { index, profile ->
                val view = label(profile.label, 15, text, 700).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        val applied = SoundEffects.apply(profile)
                        if (applied) prefs.edit().putString(SOUND_PROFILE, profile.name).apply()
                        markProfiles(if (applied) profile else SoundProfile.NORMAL)
                        soundStatus.text = if (applied) "Appliqué à tout le son du boîtier"
                            else "Ce boîtier n’autorise pas l’égaliseur pour tout le son"
                    }
                }
                views[profile] = view
                addView(view, LinearLayout.LayoutParams(0, dp(46), 1f).apply { if (index > 0) marginStart = dp(8) })
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        markProfiles(soundProfile())
        addView(soundStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    private fun LinearLayout.driverSettings() {
        section("Qui conduit")
        addView(row().apply {
            addView(choices((0 until profiles.count).toList(), profiles.active, { profiles.name(it) }, { null }) { index ->
                if (profiles.switchTo(index)) Toast.makeText(this@HomeActivity, "Bienvenue ${profiles.name(index)}", Toast.LENGTH_SHORT).show()
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(headerButton("Renommer") { renameDriver() }, LinearLayout.LayoutParams(-2, dp(46)))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        hint("Chaque conducteur garde son compteur, ses couleurs, Maison, Travail, sa barre d’applis et son alerte de vitesse.")
    }

    /**
     * The previous start crashed within a minute: start without the widget in the map's place (the style chosen stays
     * as it is). The driver is told, and the error waits in Réglages › Système.
     */
    private fun safeStart() {
        if (!CrashGuard.crashedEarly(this)) return
        mapWidget.standDown()
        handler.postDelayed({
            Toast.makeText(this, "Incar Drive s’était arrêté. L’erreur est dans Réglages › Système.", Toast.LENGTH_LONG).show()
        }, 1_500)
    }

    private fun LinearLayout.systemSettings() {
        CrashGuard.last(this@HomeActivity)?.let { crash ->
            section("Dernière erreur d’Incar Drive")
            addView(label(crash.lines().take(14).joinToString("\n"), 11, muted).apply {
                maxLines = 14
                ellipsize = null
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(getColor(R.color.home_chip)) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            setting("Effacer l’erreur", "Prends-la en photo avant, pour la corriger", "›") {
                CrashGuard.clear(this@HomeActivity); recreate()
            }
        }
        section("Mises à jour")
        addView(row().apply {
            val message = label("", 14, text, 600).apply { maxLines = 2 }
            val action = label("", 14, onAccent, 700).apply {
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                background = pressable(GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(accent)
                }, 12)
                setOnClickListener { scope?.let(updatesUi::primaryAction) }
            }
            addView(column().apply {
                addView(message)
                addView(label("Version installée ${updatesUi.installedVersion} · vérifiée et signée, via GitHub", 11, muted),
                    wrap().apply { topMargin = dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(action, LinearLayout.LayoutParams(-2, dp(40)).apply { marginStart = dp(10) })
            updatesUi.observe { state ->
                message.text = state.message
                action.text = updatesUi.actionLabel(state)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        section("Démarrage")
        setting(if (isDefaultHome()) "Écran d’accueil par défaut" else "Définir Incar Drive par défaut",
            "Ce que le bouton Accueil ouvre", if (isDefaultHome()) "ON" else "›") { if (!isDefaultHome()) askDefaultHome() }
        section("Boîtier")
        setting("Réglages Android", "Wi-Fi, Bluetooth, applications, autorisations", "›") {
            startSafely(Intent(Settings.ACTION_SETTINGS))
        }
        setting("Réglages Incarlink", "L’appli de réglages du fabricant", "›") { openOemSettings() }
        section("Diagnostic")
        setting("Diagnostic du guidage", "Ce que la notification de Maps donne à Incar Drive (textes et couleurs), à photographier pendant un trajet", "Voir") {
            val dump = NavWatch.lastDump.ifEmpty { "Aucune notification de guidage lue pour l’instant. Lance un trajet dans Maps, puis reviens ici." }
            AlertDialog.Builder(this@HomeActivity)
                .setTitle("Diagnostic du guidage")
                .setMessage(dump)
                .setPositiveButton("Fermer", null)
                .show()
                .findViewById<TextView>(android.R.id.message)?.apply { textSize = 11f; setTextIsSelectable(true) }
        }
    }

    /**
     * The Incarlink's own settings app: `com.suding.settings` from the box's firmware, or, on another head unit, the
     * one installed app whose name says settings. Never a list of every app.
     */
    internal fun openOemSettings(@Suppress("UNUSED_PARAMETER") choose: Boolean = false) {
        if (links.openOemSettings()) return
        val candidates = links.oemSettingsCandidates()
        when (candidates.size) {
            0 -> Toast.makeText(this, "Les réglages Incarlink ne sont pas sur cet appareil.", Toast.LENGTH_LONG).show()
            1 -> links.open(candidates.single())
            else -> AlertDialog.Builder(this)
                .setTitle("Réglages Incarlink")
                .setItems(candidates.map { it.label }.toTypedArray()) { _, index -> links.open(candidates[index]) }
                .setNegativeButton("Annuler", null)
                .show()
        }
    }

    /** Every dashboard colour as a round swatch with its name; the chosen one is ringed. */
    private fun accentPicker() = row().apply {
        gravity = Gravity.FILL
        Accent.entries.forEach { choice ->
            val color = if (night) choice.night else choice.day
            val selected = choice == accentChoice
            addView(column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                background = pressable(null, 12)
                setPadding(0, dp(4), 0, dp(4))
                addView(View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        setStroke(dp(if (selected) 4 else 1), if (selected) text else getColor(R.color.home_card_border))
                    }
                }, LinearLayout.LayoutParams(dp(if (selected) 40 else 36), dp(if (selected) 40 else 36)))
                addView(label(choice.label, 12, if (selected) text else muted, if (selected) 700 else 500).apply {
                    gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
                contentDescription = "Couleur ${choice.label}"
                setOnClickListener {
                    prefs.edit().putString(ACCENT, choice.name).apply()
                    recreate()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    /** A row of segmented choices; picking one saves it and redraws the screen in it. */
    internal fun <T> choices(all: List<T>, current: T, name: (T) -> String, swatch: (T) -> Int?, pick: (T) -> Unit) = row().apply {
        all.forEach { choice ->
            val selected = choice == current
            addView(row().apply {
                gravity = Gravity.CENTER
                background = pressable(GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(if (selected) accent else getColor(R.color.home_chip))
                    if (!selected) setStroke(dp(1), getColor(R.color.home_card_border))
                }, 12)
                swatch(choice)?.let { color ->
                    addView(View(context).apply {
                        background = GradientDrawable().apply {
                            cornerRadius = dp(5).toFloat()
                            setColor(color)
                            if (selected) setStroke(dp(2), onAccent)
                        }
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
                }
                addView(label(name(choice), 15, if (selected) onAccent else text, 700))
                setOnClickListener { pick(choice); recreate() }
            }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) })
        }
    }

    internal fun shade(color: Int, toward: Int, amount: Float) = ArgbEvaluator().evaluate(amount, color, toward) as Int

    /** [color] moved towards white by [amount], its transparency unchanged. */
    private fun shadeKeepingAlpha(color: Int, amount: Float) = Color.argb(Color.alpha(color),
        (Color.red(color) + (255 - Color.red(color)) * amount).toInt(),
        (Color.green(color) + (255 - Color.green(color)) * amount).toInt(),
        (Color.blue(color) + (255 - Color.blue(color)) * amount).toInt())

    internal companion object {
        /**
         * Whether the home screen shows its night colours now, as the driver set it (system, day, night, the sun, or
         * Cabine « toujours sombre »): also read by the bar kept over the other apps.
         */
        fun nightFor(context: Context, saved: SharedPreferences = context.getSharedPreferences(PREFS, MODE_PRIVATE)): Boolean {
            // Cabine « toujours sombre », like the reference cabin's black screen, whatever the theme says.
            if (saved.getString(LOOK, null) == CABIN && saved.getBoolean(CABIN_DARK, false)) return true
            val appearance = Appearance.restore(saved)
            appearance.night?.let { return it == Configuration.UI_MODE_NIGHT_YES }
            return (if (appearance == Appearance.SUN) sunNight(saved) else systemNight(context)) ?: false
        }

        private fun sunNight(saved: SharedPreferences): Boolean {
            if (System.currentTimeMillis() < CLOCK_FLOOR) return false
            val city = RadioCity.restore(saved.getString(CITY, null))
            return SunPosition.at(Instant.now(), city.latitude, city.longitude).elevation < -0.8
        }

        private fun systemNight(context: Context): Boolean? {
            val installed = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
            if (System.currentTimeMillis() < maxOf(installed, CLOCK_FLOOR)) return false
            return runCatching { SystemNight.isNight(context) }.getOrNull()
        }

        const val REQUEST_BLUETOOTH = 5
        const val CALL_GREEN = 0xFF1FA35B.toInt()
        const val CALL_RED = 0xFFE5394F.toInt()
        const val REQUEST_CONTACTS = 6
        const val TRIP = "trip"
        const val FUEL_L100 = "fuel_l100"
        const val FUEL_PRICE = "fuel_price"
        const val SPEED_LIMIT = "speed_limit"
        const val ROAD_LIMIT = -1
        const val ASKED_HOME = "asked_home"
        const val REQUEST_HOME_ROLE = 7
        const val REQUEST_PHONE_STATE = 8
        const val CLICKS = "interface_clicks"
        const val SOUND_PROFILE = "sound_profile"
        const val MY_PLACES = "my_places"
        const val MAP_ON_HOME = "map_on_home"
        const val MAP_PLACE_MAP = "map"
        const val MAP_PLACE_FAVOURITES = "favourites"
        private var reopenSettings = false
        private var settingsTab = 0
        // The welcome scene plays once per start of the app's process, not at every theme change.
        private var welcomed = false
        const val PREFS = "incar_drive_home"
        const val APPEARANCE = "appearance"
        /** 1 November 2026: a clock before this has not been set yet. */
        const val CLOCK_FLOOR = 1_793_491_200_000L
        const val ACCENT = "accent"
        val COORDINATES = Regex("""-?\d+(\.\d+)?,-?\d+(\.\d+)?""")
        const val CITY = "city"
        const val FAVORITES = "favorites"
        const val DOCK_APPS = "dock_apps"
        const val SPEED_STYLE = "speed_style"
        const val LOOK = "look"
        const val CLASSIC = "classic"
        const val STUDIO = "studio"
        const val CABIN = "cabin"
        const val CABIN_BACK = "cabin_back"
        const val INVERT_TURNS = "invert_turns"
        const val CABIN_DARK = "cabin_dark"
        const val LAST_POSITION = "last_position"
        const val RECENT_DESTINATIONS = "recent_destinations"
        const val TRIP_GUIDED_AT = "trip_guided_at"
        const val TRIP_OFFERED = "trip_offered"
        const val LAST_RADIO = "last_radio_station"
        const val RADIO_SHELF = "radio_shelf"
        // The Cabine music card's pages.
        const val CABIN_CLASSIC_MEDIA = true
        const val CABIN_HOME = 0
        const val CABIN_PLAYER = 1
        const val CABIN_APPS = 2
        const val CABIN_RADIO = 3
        const val REQUEST_VOICE = 4711
        /** Before 1.0.53 « soft » was the default gradient: it now means the sky, as the default. */
        const val SOFT = "soft"
        const val SKY = "sky"
        const val BLOBS = "blobs"
        const val WALLPAPER = "wallpaper"
        // Height of the navigation foot of the driving card, in dp.
        const val DRIVE_FOOTER = 88
        const val CAR_COLOR = "car_color"
        val CAR_COLORS = linkedMapOf("Blanc" to 0xFFF2F5F9.toInt(), "Gris" to 0xFF9AA3AE.toInt(), "Noir" to 0xFF2A2F38.toInt(),
            "Rouge" to 0xFFC0272D.toInt(), "Bleu" to 0xFF2C5FA8.toInt())
        const val ROAD = "road"
        // The ice blue of the lane lines on recent Japanese digital dashboards, like the driver's Toyota.
        const val ROAD_BLUE = 0xFF8FD8FF.toInt()
        const val DIAL = "dial"
        const val DOCK_SIZE = 5
        // First apps of the bottom bar: navigation, video and music, those that are installed.
        val DEFAULT_DOCK = listOf("com.google.android.apps.maps", "com.waze", "com.google.android.youtube",
            RADIO_PACKAGE, "com.spotify.music")
        const val RADIO_PACKAGE = "com.autodrive.radiomaroc"
        const val RADIO_HOME_VISIBLE = "com.autodrive.radiomaroc.HOME_VISIBLE"
        // First favourites when the listener has not chosen any: the radio, video and navigation apps of the car.
        val DEFAULT_FAVORITES = listOf(RADIO_PACKAGE, "com.google.android.youtube", "com.waze",
            "com.spotify.music", "com.google.android.apps.youtube.music", "com.android.chrome")
    }
}
