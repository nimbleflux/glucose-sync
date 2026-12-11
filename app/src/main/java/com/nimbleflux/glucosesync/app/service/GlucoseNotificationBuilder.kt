package com.nimbleflux.glucosesync.app.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.widget.RemoteViews
import com.nimbleflux.glucosesync.app.R
import com.nimbleflux.glucosesync.app.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object GlucoseNotificationBuilder {

    fun build(
        context: Context,
        channelId: String,
        glucose: Double?,
        trend: String,
        delta: Double?,
        unit: String,
        batteryPercent: Double?,
        timestamp: Long
    ): Notification {
        val glucoseVal = glucose?.takeIf { it > 0.0 } ?: return buildDefault(context, channelId)

        val display = notificationDisplay(glucoseVal, delta, unit)

        val timeText = formatTime(timestamp)
        val batteryText = if (batteryPercent != null) {
            " ${context.getString(R.string.notification_battery_format, (batteryPercent * 100).toInt())}"
        } else ""

        val color = Color.parseColor(display.glucoseColor)

        val collapsedView = RemoteViews(context.packageName, R.layout.notification_glucose_collapsed).apply {
            setTextViewText(R.id.notification_glucose, display.glucoseText)
            setTextViewText(R.id.notification_trend, trend)
            setTextViewText(R.id.notification_unit, display.unit)
            setTextViewText(R.id.notification_delta, display.deltaText)
            setTextViewText(R.id.notification_battery, batteryText)
            setTextColor(R.id.notification_glucose, color)
        }

        val expandedView = RemoteViews(context.packageName, R.layout.notification_glucose_expanded).apply {
            setTextViewText(R.id.notification_glucose, display.glucoseText)
            setTextViewText(R.id.notification_trend, trend)
            setTextViewText(R.id.notification_unit, display.unit)
            setTextViewText(R.id.notification_delta, display.deltaText)
            setTextViewText(R.id.notification_time, timeText)
            setTextViewText(R.id.notification_battery, batteryText)
            setTextColor(R.id.notification_glucose, color)
        }

        val tapIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(context, channelId)
            .setCustomContentView(collapsedView)
            .setCustomBigContentView(expandedView)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun buildDefault(context: Context, channelId: String): Notification {
        val tapIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notification_monitoring_glucose))
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .build()
    }

    private fun formatTime(timestamp: Long): String {
        val diffSec = System.currentTimeMillis() / 1000 - timestamp
        return when {
            diffSec < 60 -> "Updated just now"
            diffSec < 3600 -> "Updated ${diffSec / 60}m ago"
            else -> {
                val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
                "Updated at ${sdf.format(Date(timestamp * 1000))}"
            }
        }
    }
}

/**
 * What the ongoing notification shows for one reading. [GlucoseNotificationBuilder.build]
 * needs RemoteViews, which unit tests can't construct, so the unit handling
 * lives here as a pure function.
 *
 * [glucoseMmol] and [deltaMmol] are in mmol/L, the unit readings are passed
 * around in; [unit] is the unit the user picked to see them in.
 */
internal data class NotificationDisplay(
    val glucoseText: String,
    val deltaText: String,
    /** Colour of the glucose value, e.g. "#EF5350". */
    val glucoseColor: String,
    val unit: String
)

internal fun notificationDisplay(glucoseMmol: Double, deltaMmol: Double?, unit: String): NotificationDisplay {
    // Same conversion as the in-app dashboard (GlucoseScreen).
    val displayGlucose = if (unit == "mmol/L") glucoseMmol else glucoseMmol * 18
    val displayDelta = deltaMmol?.let { if (unit == "mmol/L") it else it * 18 }

    return NotificationDisplay(
        glucoseText = String.format("%.1f", displayGlucose),
        deltaText = if (displayDelta != null) {
            " (${if (displayDelta >= 0) "+" else ""}${String.format("%.1f", displayDelta)})"
        } else "",
        glucoseColor = glucoseColor(glucoseMmol),
        unit = unit
    )
}

private fun glucoseColor(glucoseMmol: Double): String = when {
    glucoseMmol < 3.9 -> "#EF5350"
    glucoseMmol > 10.0 -> "#EF5350"
    glucoseMmol < 4.4 || glucoseMmol > 9.0 -> "#FFA726"
    else -> "#66BB6A"
}
