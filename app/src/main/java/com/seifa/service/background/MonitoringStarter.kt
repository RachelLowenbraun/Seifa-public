package com.seifa.service.background

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.seifa.R
import com.seifa.motion.PowerLog
import com.seifa.safety.data.isMonitoringEnabled
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "MonitoringStarter"
private const val WATCHDOG_WORK = "seifa_watchdog"
private const val WATCHDOG_KICK_WORK = "seifa_watchdog_kick"
private const val OFF_NOTIFICATION_ID = 4711
private const val STOP_REFUSED_NOTIFICATION_ID = 4712
private const val PREFS = "seifa_starter"
private const val KEY_LAST_ALIVE = "last_alive_ms"

/**
 * Keeps Seifa running on its own, without the driver ever pressing Start.
 *
 * Seifa is brought (back) up from every place Android gives an app a
 * chance to run:
 * - the app's process starting for any reason ([com.seifa.App]),
 * - opening the app ([com.seifa.MainActivity]),
 * - the phone finishing booting, and the app being updated ([BootReceiver]),
 * - the app being swiped away from recent apps ([DriveMonitoringService.onTaskRemoved]),
 * - and a watchdog that WorkManager runs every 15 minutes for as long as
 *   the app is installed ([WatchdogWorker]).
 *
 * Every one of these calls [ensureRunning], which is safe to call any
 * number of times: an already-running service just carries on.
 *
 * What no app can get around: Android won't run an app that has never
 * been opened since it was installed, or that the user force-stopped,
 * until it is opened again; and it needs location permission to watch
 * for drives at all. Those are shown on the home screen.
 */
object MonitoringStarter {

    /**
     * Why Seifa isn't running yet, in plain words, for the home screen.
     * Null once monitoring is up (or nothing has been tried).
     */
    val problem = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** True while [DriveMonitoringService] is up in this process (set by the service). */
    @Volatile var serviceRunning = false

    @Volatile private var lastLogged: String? = null

    /** Adds a line to the Developer & testing log, skipping exact repeats (the watchdog runs every 15 min). */
    private fun log(context: Context, message: String) {
        if (message == lastLogged) return
        lastLogged = message
        runCatching { PowerLog.add(context, message) }
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Records that monitoring was up just now, so a later restart can say how long it was down. */
    fun markAlive(context: Context) {
        runCatching { prefs(context).edit().putLong(KEY_LAST_ALIVE, System.currentTimeMillis()).apply() }
    }

    private fun lastAliveText(context: Context): String {
        val at = prefs(context).getLong(KEY_LAST_ALIVE, 0L)
        if (at == 0L) return ""
        return "; last seen running " + SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(at))
    }

    /** Logs a service/app event (stopped, swiped away, phone restarted…). */
    fun event(context: Context, message: String) {
        lastLogged = null
        runCatching { PowerLog.add(context, message) }
    }

    /**
     * Seifa couldn't start from the background: tell the driver instead of
     * failing silently. Tapping opens the app, which starts monitoring from
     * the foreground (always allowed).
     */
    fun notifyStopped(context: Context) {
        runCatching {
            com.seifa.safety.notify.DriverAlertNotifier.createChannels(context)
            val open = PendingIntent.getActivity(
                context, OFF_NOTIFICATION_ID,
                Intent(context, com.seifa.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val body = context.getString(R.string.monitor_off_body)
            val n = NotificationCompat.Builder(context, com.seifa.safety.notify.CHECK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seifa)
                .setContentTitle(context.getString(R.string.monitor_off_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(OFF_NOTIFICATION_ID, n)
        }.onFailure { Log.w(TAG, "Couldn't show the 'Seifa is off' notification", it) }
    }

    /**
     * The driver tried to turn Seifa off while a safety check was open:
     * explain why it is still on and what to do.
     */
    fun notifyStopRefused(context: Context) {
        runCatching {
            com.seifa.safety.notify.DriverAlertNotifier.createChannels(context)
            val open = PendingIntent.getActivity(
                context, STOP_REFUSED_NOTIFICATION_ID,
                Intent(context, com.seifa.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val body = context.getString(R.string.stop_refused_body)
            val n = NotificationCompat.Builder(context, com.seifa.safety.notify.CHECK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_seifa)
                .setContentTitle(context.getString(R.string.stop_refused_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(STOP_REFUSED_NOTIFICATION_ID, n)
        }
        event(context, "Turning Seifa off was refused: a safety check is running")
    }

    /** Monitoring is back: remove the "Seifa is off" notification. */
    fun clearStopped(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(OFF_NOTIFICATION_ID) }
    }

    private fun failed(context: Context, reason: String, why: String, fromForeground: Boolean) {
        log(context, "Couldn't start ($reason): $why")
        if (!fromForeground) notifyStopped(context)
    }

    /**
     * Starts monitoring if it should be running. Never throws. Returns true
     * if a start was requested. [fromForeground] is true only when called
     * from a visible screen.
     */
    fun ensureRunning(context: Context, reason: String, fromForeground: Boolean = false): Boolean {
        if (com.seifa.AppMode.isMember(context)) {
            // Circle member only: nothing runs in the background; alerts come by push.
            Log.i(TAG, "Not starting ($reason): circle-member mode")
            problem.value = null
            stop(context)
            return false
        }
        if (!isMonitoringEnabled(context)) {
            Log.i(TAG, "Not starting ($reason): Seifa was switched off")
            problem.value = "Seifa was switched off in an earlier version. Close and reopen the app."
            return false
        }
        val hasLocation = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasLocation) {
            // A location foreground service can't start without it.
            Log.w(TAG, "Not starting ($reason): location permission missing")
            problem.value = "Location permission is needed."
            failed(context, reason, "location permission missing", fromForeground)
            return false
        }
        if (!fromForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // From the background, Android only lets a location service run
            // with "Allow all the time". Starting it anyway would be refused
            // after the start was already requested — which crashes the app.
            Log.w(TAG, "Not starting ($reason) from the background: 'Allow all the time' location missing")
            if (problem.value == null) problem.value = "Location must be set to \"Allow all the time\"."
            failed(context, reason, "location not set to 'Allow all the time'", fromForeground)
            return false
        }
        if (serviceRunning) {
            // Already protecting drives: just note that it's alive.
            markAlive(context)
            return true
        }
        return try {
            ContextCompat.startForegroundService(context, Intent(context, DriveMonitoringService::class.java))
            Log.i(TAG, "Monitoring start requested ($reason)")
            log(context, "Starting monitoring ($reason${lastAliveText(context)})")
            if (fromForeground) problem.value = "Starting the background monitor…"
            true
        } catch (e: Exception) {
            // Android 12+ refuses foreground-service starts from the
            // background unless the app is exempt (battery "Unrestricted",
            // or showing its floating button). The watchdog keeps trying.
            Log.w(TAG, "Couldn't start monitoring from the background ($reason)", e)
            problem.value = "Android blocked Seifa from starting: ${e.javaClass.simpleName}. Set Battery to \"no restrictions\"."
            failed(context, reason, "Android blocked it (${e.javaClass.simpleName})", fromForeground)
            false
        }
    }

    /** Stops drive monitoring (circle-member mode). Safe to call when it isn't running. */
    fun stop(context: Context) {
        runCatching { context.stopService(Intent(context, DriveMonitoringService::class.java)) }
            .onFailure { Log.w(TAG, "Couldn't stop monitoring", it) }
    }

    /** Makes sure the 15-minute watchdog exists. Safe to call repeatedly. */
    fun scheduleWatchdog(context: Context) {
        try {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WATCHDOG_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't schedule the watchdog", e)
        }
    }

    /** Runs the watchdog once, soon — e.g. right after the app was swiped away. */
    fun restartSoon(context: Context) {
        try {
            WorkManager.getInstance(context).enqueueUniqueWork(
                WATCHDOG_KICK_WORK,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WatchdogWorker>().setInitialDelay(5, TimeUnit.SECONDS).build()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't schedule a restart", e)
        }
    }
}

/**
 * Runs every 15 minutes (and once after the app is swiped away) to bring
 * monitoring back if Android or the phone maker's battery manager stopped
 * it. Also re-schedules itself, so it survives even if its own schedule
 * was cleared.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        MonitoringStarter.scheduleWatchdog(applicationContext)
        MonitoringStarter.ensureRunning(applicationContext, "watchdog")
        return Result.success()
    }
}
