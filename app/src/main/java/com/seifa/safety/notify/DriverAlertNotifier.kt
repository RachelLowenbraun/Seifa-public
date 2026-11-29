package com.seifa.safety.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.seifa.R
import com.seifa.safety.ConfirmSource
import com.seifa.safety.DriverAlerts
import com.seifa.rules.SeifaRules
import com.seifa.rules.minutesMs
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.SafetySession
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyUiState
import com.seifa.safety.WakeHolder
import com.seifa.safety.ui.AlertActivity
import com.seifa.service.background.MONITORING_NOTIFICATION_ID
import com.seifa.service.background.buildMonitoringNotification
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "DriverAlerts"

internal const val CHECK_CHANNEL_ID = "seifa_check_v2"
internal const val ALARM_CHANNEL_ID = "seifa_alarm_v2"
internal const val ALERT_NOTIFICATION_ID = 4301
internal const val ACTION_CONFIRM_ALL_CLEAR = "com.seifa.safety.CONFIRM_ALL_CLEAR"
internal const val ACTION_ACTIVATE = "com.seifa.safety.ACTIVATE"
internal const val ACTION_CHILD_JOINED = "com.seifa.safety.CHILD_JOINED"
internal const val AFTER_SOLO_NOTIFICATION_ID = 4302

/**
 * Turns the safety state into what the driver sees and hears:
 *
 * - **Silent buffer:** only the ongoing "Seifa" notification changes, to a
 *   countdown with an "Everyone's out" button. No sound.
 * - **Countdown appears** (after the silent part): one quiet Bell A.
 * - **Gentle / urgent / final countdown:** alarm sound and vibration on
 *   the alarm stream, plus a full-screen alert that opens over the lock
 *   screen (where Android allows it — see [canUseFullScreen]): blue with
 *   Bell A, blue with the ring, then red (SeifaRules: driverAlert).
 * - **Safety Circle alerted:** stays on screen, says who was alerted.
 *
 * From the urgent stage on, the notification itself has no one-tap
 * dismiss: it opens the alert screen, where confirming takes a deliberate
 * press-and-hold. That's the "double confirmation" — a reflexive swipe or
 * tap can't close a real alert.
 */
@Singleton
class DriverAlertNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) : DriverAlerts {

    private val manager = NotificationManagerCompat.from(context)
    private var lastStage: SafetyStage? = null
    private var lastMonitoringKey: Any? = null
    private var lastAlertKey: Any? = null
    private val alarm = AlarmSounder(context)

    override fun countdownShown(session: SafetySession) = alarm.chimeOnce()

    override fun render(state: SafetyUiState) {
        // Loud looping alarm from the first driver alert until confirmed.
        alarm.update(state.session?.stage)
        renderMonitoring(state)
        renderAlert(state)
    }

    private fun renderMonitoring(state: SafetyUiState) {
        if (!state.monitoring) {
            lastMonitoringKey = null
            return
        }
        val session = state.session
        val key = listOf(state.onTrip, state.phase == com.seifa.journey.JourneyPhase.IDLE, state.solo, session?.solo, session?.stage == SafetyStage.BUFFER, session?.stageEndsAtMs,
            session?.countdownHidden(System.currentTimeMillis(), state.config))
        if (key == lastMonitoringKey) return
        lastMonitoringKey = key
        notify(MONITORING_NOTIFICATION_ID, buildMonitoringNotification(context, state))
    }

    private fun renderAlert(state: SafetyUiState) {
        val session = state.session
        if (session == null || session.stage == SafetyStage.BUFFER) {
            if (lastStage != null && lastStage != SafetyStage.BUFFER) manager.cancel(ALERT_NOTIFICATION_ID)
            lastStage = session?.stage
            lastAlertKey = null
            return
        }
        val key = listOf(session.stage, session.stageEndsAtMs, state.circle)
        if (key == lastAlertKey) return
        lastAlertKey = key
        val newStage = session.stage != lastStage
        lastStage = session.stage
        // From the second alert on, the alert screen opens over whatever app
        // is in front (allowed because Seifa may draw over other apps; on
        // Xiaomi also needs "Display pop-up windows while in background").
        val fullScreen = session.stage.atOrAfter(state.config.driverAlert.fullScreenFrom)
        if (newStage && fullScreen) {
            runCatching { context.startActivity(AlertActivity.intent(context)) }
                .onFailure { Log.w(TAG, "Couldn't open the alert screen directly", it) }
        }

        val openAlert = PendingIntent.getActivity(
            context, 1, AlertActivity.intent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stoppedAt = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(session.stoppedAtMs))
        val (title, text) = when (session.stage) {
            SafetyStage.GENTLE -> context.getString(R.string.alert_gentle_title) to
                context.getString(R.string.alert_gentle_body, stoppedAt)
            SafetyStage.URGENT -> context.getString(R.string.alert_urgent_title) to
                context.getString(R.string.alert_urgent_body)
            SafetyStage.FINAL_COUNTDOWN -> context.getString(R.string.alert_final_title) to
                context.getString(R.string.alert_final_body)
            else -> {
                val circle = state.circle
                context.getString(R.string.alert_circle_title) to when {
                    circle == null -> context.getString(R.string.alert_circle_sending)
                    // Google Play builds: who it reached is shown on the alert screen, live.
                    circle.viaServer -> context.getString(R.string.alert_circle_body_live)
                    circle.problem != null && circle.contactsSent == 0 -> context.getString(R.string.alert_circle_failed, circle.problem)
                    else -> context.getString(R.string.alert_circle_body, circle.contactsSent, circle.contactsAttempted)
                }
            }
        }
        val urgent = fullScreen
        val builder = NotificationCompat.Builder(context, if (urgent) ALARM_CHANNEL_ID else CHECK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setColor(
                if (session.stage == SafetyStage.FINAL_COUNTDOWN || session.stage == SafetyStage.CIRCLE_ALERTED) 0xFFC62828.toInt()
                else 0xFF2563EB.toInt()
            )
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(if (urgent) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openAlert)
            .setOngoing(true) // can only be ended by the 3-second hold
            .setAutoCancel(false)
            .setOnlyAlertOnce(!newStage)
        session.stageEndsAtMs?.let {
            builder.setWhen(it).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        if (session.stage == SafetyStage.GENTLE) {
            // No one-tap confirm on the notification: confirming takes the
            // 3-second hold on the alert screen or the floating button.
        }
        if (urgent && canUseFullScreen()) builder.setFullScreenIntent(openAlert, true)
        notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    /** After a Solo Drive trip: "Did a child join you?" with a one-tap "A child is with me". */
    override fun askAfterSolo(session: SafetySession) {
        val intent = PendingIntent.getBroadcast(
            context, 4,
            Intent(context, AlertActionReceiver::class.java).setAction(ACTION_CHILD_JOINED),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = context.getString(R.string.after_solo_body)
        val builder = NotificationCompat.Builder(context, CHECK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setColor(0xFF2563EB.toInt())
            .setContentTitle(context.getString(R.string.after_solo_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setTimeoutAfter(SeifaRules.DEFAULT.solo.afterTripQuestionMinutes.minutesMs)
            .addAction(0, context.getString(R.string.action_child_with_me), intent)
        notify(AFTER_SOLO_NOTIFICATION_ID, builder.build())
        // A reminder, not a silent note: an unexpected pickup is easy to forget.
        if (SeifaRules.DEFAULT.solo.afterTripQuestionChime) alarm.chimeOnce()
    }

    override fun clearAfterSolo() {
        manager.cancel(AFTER_SOLO_NOTIFICATION_ID)
    }

    private fun canUseFullScreen(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    private fun notify(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Notification permission missing; driver alert $id not shown")
            return
        }
        manager.notify(id, notification)
    }

    companion object {
        /** "Everyone's out" button on the gentle alert and the stopped-car notification. */
        fun confirmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 2,
            Intent(context, AlertActionReceiver::class.java).setAction(ACTION_CONFIRM_ALL_CLEAR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** "Activate" button on the Seifa notification between drives. */
        fun activateIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 3,
            Intent(context, AlertActionReceiver::class.java).setAction(ACTION_ACTIVATE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Creates the two alert channels. Channel sound/vibration can't change after creation. */
        fun createChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHECK_CHANNEL_ID, context.getString(R.string.channel_check_name), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.channel_check_description)
                    // Sound and vibration come from AlarmSounder, which overrides silent mode.
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
            nm.createNotificationChannel(
                NotificationChannel(ALARM_CHANNEL_ID, context.getString(R.string.channel_alarm_name), NotificationManager.IMPORTANCE_HIGH).apply {
                    description = context.getString(R.string.channel_alarm_description)
                    setSound(null, null)
                    enableVibration(false)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }
}

/** Handles the "Everyone's out", "Activate" and "A child is with me" notification buttons. */
@AndroidEntryPoint
class AlertActionReceiver : BroadcastReceiver() {

    @Inject lateinit var coordinator: SafetyCoordinator

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CONFIRM_ALL_CLEAR && intent.action != ACTION_ACTIVATE && intent.action != ACTION_CHILD_JOINED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                coordinator.refresh() // the process may have just been restarted
                if (intent.action == ACTION_ACTIVATE) {
                    coordinator.activateManually()
                    return@launch
                }
                if (intent.action == ACTION_CHILD_JOINED) {
                    coordinator.childJoinedAfterSolo()
                    return@launch
                }
                // One tap is only enough up to the step set in the rules. If
                // escalation has moved on since, the tap is ignored: the
                // notification now opens the hold-to-confirm alert screen
                // instead (Android doesn't allow opening an activity from here).
                val stage = coordinator.uiState.value.session?.stage
                val oneTapUntil = SeifaRules.DEFAULT.driverAlert.oneTapConfirmUntil
                if (stage != null && (stage.step?.ordinal ?: Int.MAX_VALUE) <= oneTapUntil.ordinal) {
                    coordinator.confirmAllClear(ConfirmSource.NOTIFICATION)
                } else {
                    Log.i(TAG, "Ignoring notification confirm at stage $stage")
                }
            } finally {
                pending.finish()
            }
        }
    }
}

/** Partial wake lock held for the length of a safety check, so its timers run with the screen off. */
@Singleton
class AndroidWakeHolder @Inject constructor(@ApplicationContext context: Context) : WakeHolder {
    private val lock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "seifa:safety-check")
        .apply { setReferenceCounted(false) }

    override fun acquire() {
        // Bounded so a bug can never drain the battery: a check is over
        // well within the danger threshold.
        lock.acquire(SeifaRules.DEFAULT.driverAlert.keepAwakeMinutes.minutesMs)
    }

    override fun release() {
        if (lock.isHeld) lock.release()
    }
}
