package com.seifa

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.seifa.safety.notify.DriverAlertNotifier
import com.seifa.service.background.MonitoringStarter
import com.seifa.service.background.MONITORING_NOTIFICATION_CHANNEL_ID
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

private const val TAG = "Seifa"

/**
 * Application entry point. @HiltAndroidApp triggers Hilt's code generation
 * and creates the top-level dependency container that all @AndroidEntryPoint
 * activities/services (and the Phase 1 sensor collector) attach to.
 *
 * Also implements [Configuration.Provider] so WorkManager initializes with
 * [HiltWorkerFactory] instead of its default reflection-based factory —
 * required for [com.seifa.service.background.DriveMonitoringWorker]'s
 * @HiltWorker constructor injection to work at all. The matching manifest
 * change (disabling WorkManager's androidx.startup auto-initializer, which
 * would otherwise race this and crash) lives in AndroidManifest.xml.
 */
@HiltAndroidApp
class App : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var cloudSync: com.seifa.cloud.CloudSync

    @Inject
    lateinit var circleAlerts: com.seifa.cloud.CircleAlertWatcher

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        AppLanguage.applyToApp(this)
        Log.i(TAG, "Seifa application starting (debug=$isDebugBuild)")
        createMonitoringNotificationChannel()
        DriverAlertNotifier.createChannels(this)
        // Always on: whatever started this process (the user, a boot, the
        // watchdog, a notification), make sure monitoring is running.
        MonitoringStarter.scheduleWatchdog(this)
        MonitoringStarter.ensureRunning(this, "app process start")
        // Keep the Safety Circle in the cloud once the person has confirmed their number.
        runCatching { cloudSync.start() }.onFailure { Log.e(TAG, "Cloud sync didn't start", it) }
        // Circle member side: alerts from drivers whose circle this person is in.
        runCatching { circleAlerts.start() }.onFailure { Log.e(TAG, "Circle alerts didn't start", it) }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLanguage.applyToApp(this) // keep the app's language if the phone's changes
    }

    private fun createMonitoringNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return // channels don't exist before API 26

        val channel = NotificationChannel(
            MONITORING_NOTIFICATION_CHANNEL_ID,
            getString(R.string.monitoring_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT // matches PRIORITY_DEFAULT: informational, not interruptive
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private val isDebugBuild: Boolean
        get() = 0 != (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
}
