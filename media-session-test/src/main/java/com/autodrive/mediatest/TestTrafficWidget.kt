package com.autodrive.mediatest

import android.app.AppOpsManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.widget.RemoteViews

/** Stands for Google Maps' « Nearby traffic » on emulators without Google Maps: a picture, its size, a tap that opens an app. */
class TestTrafficWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ids.forEach { draw(context, manager, it) }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) = draw(context, manager, id)

    private fun draw(context: Context, manager: AppWidgetManager, id: Int) {
        val options = manager.getAppWidgetOptions(id)
        val w = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).coerceIn(100, 800)
        val h = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).coerceIn(100, 480)
        // As for Google Maps: may this widget, seen on the home screen, use the position right now?
        val position = if (context.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_FINE_LOCATION, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED) "oui" else "non"
        Log.i("TrafficTest", "position: $position")
        val picture = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(picture).apply {
            drawColor(0xFFE8F0E4.toInt())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 12f }
            listOf(0xFF2BA84A, 0xFFF29900, 0xFFD93025).forEachIndexed { i, color ->
                paint.color = color.toInt()
                drawLine(0f, h * (.3f + i * .2f), w.toFloat(), h * (.2f + i * .25f), paint)
            }
        }
        manager.updateAppWidget(id, RemoteViews(context.packageName, R.layout.test_traffic_widget).apply {
            setImageViewBitmap(R.id.picture, picture)
            setTextViewText(R.id.size, "Trafic test $w × $h\nPosition : $position")
            setOnClickPendingIntent(android.R.id.background, PendingIntent.getActivity(context, 0,
                Intent(context, MediaTestActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        })
    }
}
