package com.incardrive.home

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.GoogleMapOptions
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapColorScheme
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions

/**
 * Google's map on the home card (Maps SDK for Android, the documented way for an app to show it), with Google's own
 * traffic in green, orange and red on the roads. The car is Incar Drive's arrow at its GPS position, the map follows it
 * like the OpenStreetMap one (closer in town, wider on fast roads, road ahead up or north up), and the speed cameras
 * are marked. Google Maps' route line is not shown: the Maps app does not share it.
 */
@SuppressLint("ViewConstructor")
internal class GoogleLayer(context: Context, private val night: Boolean, private val carColor: Int, private val open: () -> Unit) :
    FrameLayout(context), MapLayer {
    override val view: View get() = this
    private val mapView = MapView(context, GoogleMapOptions().compassEnabled(false).mapToolbarEnabled(false)
        .zoomControlsEnabled(false).rotateGesturesEnabled(true).tiltGesturesEnabled(false))
    private var map: GoogleMap? = null
    private var car: Marker? = null
    private val cameraMarks = ArrayList<Marker>()
    private val density = resources.displayMetrics.density

    private var latitude = Double.NaN
    private var longitude = Double.NaN
    private var bearing = 0f
    private var zoom = 16.5f
    private var smoothKmh = -1f
    private var manualZoomUntil = 0L
    private var panned = false
    private var created = false

    override var headingUp = true
        set(value) { field = value; follow(false) }
    override var onPanned: ((Boolean) -> Unit)? = null
    override var onRotated: ((Float) -> Unit)? = null
    override var cameras: List<Camera> = emptyList()
        set(value) { field = value; markCameras() }
    override var zones: List<List<Pair<Double, Double>>> = emptyList()
    override var route: List<RoutePiece> = emptyList()
        set(value) { field = value; drawRoute() }
    private val routeLines = ArrayList<Polyline>()

    init {
        addView(mapView, LayoutParams(-1, -1))
        mapView.onCreate(null)
        created = true
        mapView.getMapAsync { google ->
            map = google
            google.isTrafficEnabled = true
            google.isBuildingsEnabled = true
            google.isIndoorEnabled = false
            google.mapColorScheme = if (night) MapColorScheme.DARK else MapColorScheme.LIGHT
            google.uiSettings.isMyLocationButtonEnabled = false
            google.uiSettings.isCompassEnabled = false
            google.setOnMapClickListener { open() }
            google.setOnCameraMoveStartedListener { reason ->
                if (reason == GoogleMap.OnCameraMoveStartedListener.REASON_GESTURE && !panned) {
                    panned = true
                    onPanned?.invoke(true)
                }
            }
            google.setOnCameraMoveListener { onRotated?.invoke(google.cameraPosition.bearing) }
            markCameras()
            drawRoute()
            follow(false)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!created) { mapView.onCreate(null); created = true }
        run(windowVisibility == VISIBLE)
    }

    private var running = false

    /** The map works (traffic, tiles) only while the home screen is in front, not behind Maps or YouTube. */
    private fun run(on: Boolean) {
        if (on == running || !created) return
        running = on
        if (on) { mapView.onStart(); mapView.onResume() } else { mapView.onPause(); mapView.onStop() }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isAttachedToWindow) run(visibility == VISIBLE)
    }

    override fun onDetachedFromWindow() {
        // The home screen builds a new card each time: this one is done.
        run(false)
        mapView.onDestroy()
        created = false
        super.onDetachedFromWindow()
    }

    override fun moveTo(lat: Double, lon: Double, heading: Float?, kmh: Int?) {
        val first = latitude.isNaN()
        latitude = lat
        longitude = lon
        if (heading != null) bearing = heading
        if (kmh != null) {
            smoothKmh = if (smoothKmh < 0) kmh.toFloat() else smoothKmh + (kmh - smoothKmh) * .25f
            if (System.currentTimeMillis() > manualZoomUntil) zoom = (17.4f - smoothKmh * .026f).coerceIn(13.8f, 17.4f)
        }
        follow(!first)
    }

    override fun zoomBy(step: Int) {
        zoom = (kotlin.math.round(zoom) + step).coerceIn(12f, 19f)
        manualZoomUntil = System.currentTimeMillis() + 60_000
        recentre()
    }

    override fun recentre() {
        panned = false
        onPanned?.invoke(false)
        follow(true)
    }

    /** The car's arrow at its place, and the map on it unless the driver is looking around. */
    private fun follow(animate: Boolean) {
        val google = map ?: return
        if (latitude.isNaN()) return
        val here = LatLng(latitude, longitude)
        val marker = car ?: google.addMarker(MarkerOptions().position(here).flat(true).anchor(.5f, .5f).zIndex(10f)
            .icon(BitmapDescriptorFactory.fromBitmap(arrow())))?.also { car = it }
        marker?.position = here
        marker?.rotation = bearing
        if (panned) return
        val position = CameraPosition.Builder().target(here).zoom(zoom).bearing(if (headingUp) bearing else 0f).tilt(0f).build()
        val update = CameraUpdateFactory.newCameraPosition(position)
        if (animate) google.animateCamera(update, 900, null) else google.moveCamera(update)
        onRotated?.invoke(position.bearing)
    }

    /** TomTom's route in its traffic colours, over Google's map, with a white edge. */
    private fun drawRoute() {
        val google = map ?: return
        routeLines.forEach { it.remove() }
        routeLines.clear()
        for (edge in listOf(true, false)) for (piece in route) {
            google.addPolyline(PolylineOptions().addAll(piece.points.map { LatLng(it.first, it.second) })
                .width((if (edge) 9 else 6) * density).color(if (edge) Color.WHITE else piece.flow.color)
                .zIndex(if (edge) 4f else 5f))?.let { routeLines += it }
        }
    }

    private fun markCameras() {
        val google = map ?: return
        cameraMarks.forEach { it.remove() }
        cameraMarks.clear()
        val icon = BitmapDescriptorFactory.fromBitmap(cameraIcon())
        cameras.forEach { camera ->
            google.addMarker(MarkerOptions().position(LatLng(camera.latitude, camera.longitude)).anchor(.5f, .5f)
                .title(camera.limit?.let { "Radar $it" } ?: "Radar").icon(icon))?.let { cameraMarks += it }
        }
    }

    /** The car: the same pointed arrow as on the OpenStreetMap card, white-edged, in the guidance colour. */
    private fun arrow(): Bitmap {
        val size = (34 * density).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val c = size / 2f
        paint.color = Color.WHITE
        canvas.drawCircle(c, c, size * .46f, paint)
        paint.color = carColor
        canvas.drawCircle(c, c, size * .40f, paint)
        val path = Path().apply {
            moveTo(c, size * .2f)
            lineTo(c + size * .2f, size * .72f)
            lineTo(c, size * .6f)
            lineTo(c - size * .2f, size * .72f)
            close()
        }
        paint.color = Color.WHITE
        canvas.drawPath(path, paint)
        return bitmap
    }

    /** A speed camera: a red-ringed white disc. */
    private fun cameraIcon(): Bitmap {
        val size = (18 * density).toInt()
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFFE5262E.toInt()
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(size / 2f, size / 2f, size * .3f, paint)
        return bitmap
    }
}
