package com.seifa.service.background

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.seifa.MainActivity
import com.seifa.R
import com.seifa.journey.JourneyPhase
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyUiState
import com.seifa.safety.notify.DriverAlertNotifier

/**
 * Both [DriveMonitoringService] (via `startForeground`) and
 * [DriveMonitoringWorker] (via `setForeground`, to become a long-running
 * worker — see that class's doc) post a persistent notification for what
 * is conceptually the same ongoing operation. Sharing this exact
 * [MONITORING_NOTIFICATION_ID] between both call sites means Android
 * treats the second call as updating the same notification rather than
 * posting a confusing second one.
 *
 * It is also Seifa's "active" indication: it says whether this drive is
 * protected or in Solo Drive, and while the car is stopped it shows the
 * silent-buffer countdown with an "Everyone's out" button — the fallback
 * for phones where the floating button isn't allowed.
 */
internal const val MONITORING_NOTIFICATION_ID = 4201
internal const val MONITORING_NOTIFICATION_CHANNEL_ID = "seifa_monitoring"
internal const val ACTION_STOP_MONITORING = "com.seifa.service.background.ACTION_STOP_MONITORING"

internal fun buildMonitoringNotification(context: Context, state: SafetyUiState? = null): Notification {
    val openApp = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
    val session = state?.session
    // The countdown of a real check; a Solo trip's parking shows no countdown.
    // During the silent part of the countdown the notification still reads as a trip.
    val hidden = session != null && state != null && session.countdownHidden(System.currentTimeMillis(), state.config)
    val inBuffer = session != null && !session.solo && session.stage == SafetyStage.BUFFER && !hidden
    val body = when {
        inBuffer -> context.getString(R.string.monitoring_body_stopped)
        session?.solo == true -> context.getString(R.string.monitoring_body_solo)
        hidden -> context.getString(R.string.monitoring_body_driving)
        state?.onTrip == true && state.solo -> context.getString(R.string.monitoring_body_solo)
        state?.onTrip == true -> context.getString(R.string.monitoring_body_driving)
        else -> context.getString(R.string.monitoring_notification_body)
    }

    val builder = NotificationCompat.Builder(context, MONITORING_NOTIFICATION_CHANNEL_ID)
        .setContentTitle(context.getString(R.string.monitoring_notification_title))
        .setContentText(body)
        .setSmallIcon(R.drawable.ic_stat_seifa)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT) // informational, must not interrupt the user
        .setOngoing(true) // non-dismissible while monitoring is active
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp)

    if (inBuffer) {
        session?.stageEndsAtMs?.let {
            builder.setWhen(it).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        // No one-tap confirm here: confirming takes the 3-second hold.
    }
    if (state != null && state.monitoring && state.phase == JourneyPhase.IDLE && session == null) {
        // Between drives: protect a trip that automatic detection hasn't noticed.
        builder.addAction(0, context.getString(R.string.action_activate), DriverAlertNotifier.activateIntent(context))
    }
    // No "Stop" button on the notification: switching Seifa off happens in
    // the app, where it can be refused while an alert is running.
    return builder.build()
}
