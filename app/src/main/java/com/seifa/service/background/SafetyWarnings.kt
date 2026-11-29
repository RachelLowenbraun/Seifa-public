package com.seifa.service.background

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.seifa.R
import com.seifa.journey.JourneyPhase

private const val PREFS = "seifa_warnings"
private const val KEY_BATTERY_DAY = "battery_warned_day"
private const val KEY_PHASE = "last_phase"
private const val KEY_PHASE_AT = "last_phase_at"
private const val LOW_BATTERY_NOTIFICATION_ID = 4713
private const val RESTARTED_NOTIFICATION_ID = 4714

/** Below this charge (%), and not charging, the driver is warned once a day. */
internal val LOW_BATTERY_PERCENT: Int get() = com.seifa.rules.SeifaRules.DEFAULT.warnings.lowBatteryPercent

/** A drive recorded longer ago than this before a restart is too old to warn about. */
private val RESTART_WARNING_WINDOW_MS: Long get() = com.seifa.rules.SeifaRules.DEFAULT.warnings.restartWarningWindowHours * 3_600_000L

/**
 * Warnings about Seifa itself not being able to protect a drive:
 * - **Low battery:** a dead phone can't alert anyone. Under
 *   [LOW_BATTERY_PERCENT] and not charging, once a day.
 * - **Phone restarted mid-drive:** the last journey phase is saved as it
 *   changes; if the phone comes back up and the last thing Seifa knew was
 *   "driving" or "stopped, check open", the driver is asked to make sure
 *   everyone is out of the car — Seifa may have missed the end of that trip.
 */
object SafetyWarnings {

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Called from the monitoring loop. Cheap: reads a sticky broadcast. */
    fun checkBattery(context: Context, nowMs: Long) {
        val status = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return
        val percent = level * 100 / scale
        val plugged = status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        if (percent >= LOW_BATTERY_PERCENT || plugged) return
        val day = nowMs / (24 * 60 * 60_000L)
        val p = prefs(context)
        if (p.getLong(KEY_BATTERY_DAY, -1L) == day) return
        p.edit().putLong(KEY_BATTERY_DAY, day).apply()
        MonitoringStarter.event(context, "Low battery warning: $percent%")
        notify(
            context, LOW_BATTERY_NOTIFICATION_ID,
            context.getString(R.string.warn_battery_title, percent),
            context.getString(R.string.warn_battery_body)
        )
    }

    /** Saves the journey phase as it changes, for [onPhoneRestarted]. */
    fun recordPhase(context: Context, phase: JourneyPhase, checkOpen: Boolean, nowMs: Long) {
        val value = if (checkOpen) "CHECK" else phase.name
        prefs(context).edit().putString(KEY_PHASE, value).putLong(KEY_PHASE_AT, nowMs).apply()
    }

    /** From [BootReceiver]: warn if the phone went off during a drive. */
    fun onPhoneRestarted(context: Context, nowMs: Long) {
        val p = prefs(context)
        val phase = p.getString(KEY_PHASE, null)
        val at = p.getLong(KEY_PHASE_AT, 0L)
        p.edit().remove(KEY_PHASE).remove(KEY_PHASE_AT).apply()
        if (phase == null || phase == JourneyPhase.IDLE.name) return
        if (nowMs - at > RESTART_WARNING_WINDOW_MS) return
        MonitoringStarter.event(context, "Phone restarted during a drive (last state $phase)")
        notify(
            context, RESTARTED_NOTIFICATION_ID,
            context.getString(R.string.warn_restarted_title),
            context.getString(R.string.warn_restarted_body)
        )
    }

    @SuppressLint("MissingPermission") // guarded by runCatching; no permission just means no warning
    private fun notify(context: Context, id: Int, title: String, body: String) {
        runCatching {
            com.seifa.safety.notify.DriverAlertNotifier.createChannels(context)
            val open = PendingIntent.getActivity(
                context, id,
                Intent(context, com.seifa.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(context, com.seifa.safety.notify.CHECK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seifa)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(id, n)
        }
    }
}
