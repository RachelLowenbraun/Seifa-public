package com.seifa.service.background

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.ui.FloatingButtonController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

private const val TAG = "DriveMonitoringService"

/**
 * A thin wrapper: (1) becomes a foreground service immediately so Android
 * doesn't kill the process before the worker gets a chance to run, (2)
 * enqueues [DriveMonitoringWorker] — which does the actual continuous
 * monitoring, see that class's doc for why a Worker rather than this
 * Service holds the fusion loop — and (3) gets restarted via
 * [Service.START_STICKY] if the system kills this process, which
 * re-enqueues the worker too. That combination (rather than the worker
 * alone) is the resilience story for "app killed": WorkManager's own
 * backoff/retry handles the worker failing, START_STICKY handles the
 * whole process being killed out from under it.
 */
@AndroidEntryPoint
class DriveMonitoringService : Service() {

    @Inject
    lateinit var workManager: WorkManager

    @Inject
    lateinit var coordinator: SafetyCoordinator

    @Inject
    lateinit var floatingButton: FloatingButtonController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null // not a bound service

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_MONITORING) {
            Log.i(TAG, "Stop Monitoring requested")
            serviceScope.launch {
                // Refused while a driver alert is running: confirm first.
                if (coordinator.stopMonitoring()) stopMonitoring()
                else {
                    Log.w(TAG, "Stop refused: a safety check is in progress")
                    MonitoringStarter.notifyStopRefused(this@DriveMonitoringService)
                }
            }
            return START_NOT_STICKY
        }

        Log.i(TAG, "Starting foreground monitoring")
        // Must be called within seconds of the service starting, before
        // anything else that could be slow — Android kills services that
        // don't promote to foreground quickly enough.
        try {
            startForeground(MONITORING_NOTIFICATION_ID, buildMonitoringNotification(this, coordinator.uiState.value))
        } catch (e: Exception) {
            MonitoringStarter.problem.value = "Android refused to start Seifa: ${e.javaClass.simpleName}."
            MonitoringStarter.event(this, "Android refused to start monitoring (${e.javaClass.simpleName})")
            MonitoringStarter.notifyStopped(this)
            // Typically location permission revoked: Android refuses a location
            // foreground service. Don't crash; the app shows what's missing.
            Log.e(TAG, "Couldn't start foreground monitoring", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!MonitoringStarter.serviceRunning) MonitoringStarter.event(this, "Monitoring is on")
        MonitoringStarter.serviceRunning = true
        MonitoringStarter.markAlive(this)
        MonitoringStarter.clearStopped(this)
        enqueueWorker()
        floatingButton.start()

        return START_STICKY
    }

    private fun enqueueWorker() {
        // No battery-not-low constraint: it used to be here, and it meant
        // Seifa silently stopped protecting drives below ~15% battery —
        // exactly when people are most rushed and distracted.
        val constraints = Constraints.Builder().build()

        val request = OneTimeWorkRequestBuilder<DriveMonitoringWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_INITIAL_DELAY_MS, TimeUnit.MILLISECONDS)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        // KEEP: if monitoring is already enqueued or running, don't stack
        // a second competing instance on top of it (e.g. the service
        // restarting while a previous run is still winding down).
        // Only keep the existing job if it is actually running. One left
        // waiting in WorkManager's retry backoff (which grows to hours, and
        // earlier test versions could leave behind) is replaced so
        // monitoring starts now instead of whenever that backoff ends.
        serviceScope.launch(Dispatchers.IO) {
            val running = try {
                workManager.getWorkInfosForUniqueWorkFlow(DriveMonitoringWorker.WORK_NAME).first()
                    .any { it.state == WorkInfo.State.RUNNING }
            } catch (e: Exception) {
                false
            }
            if (running) {
                Log.i(TAG, "Monitoring worker already running")
            } else {
                Log.i(TAG, "Starting monitoring worker")
                workManager.enqueueUniqueWork(DriveMonitoringWorker.WORK_NAME, ExistingWorkPolicy.REPLACE, request)
            }
        }
    }

    private fun stopMonitoring() {
        floatingButton.stop()
        workManager.cancelUniqueWork(DriveMonitoringWorker.WORK_NAME)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Swiped away from recent apps. Some phone makers kill the whole app
     * at this point; schedule the watchdog to bring it straight back.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "App swiped away; scheduling a restart")
        MonitoringStarter.event(applicationContext, "App swiped away from recent apps")
        MonitoringStarter.restartSoon(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Deliberately does NOT cancel the monitoring worker any more: the
        // system destroying this service (memory pressure, a battery
        // manager) must not switch protection off. The worker keeps itself
        // in the foreground, and the watchdog restarts this service.
        Log.i(TAG, "Service destroyed; monitoring worker left running, restart scheduled")
        MonitoringStarter.serviceRunning = false
        MonitoringStarter.event(applicationContext, "Monitoring service stopped; restart scheduled")
        floatingButton.stop()
        serviceScope.cancel()
        MonitoringStarter.restartSoon(applicationContext)
        super.onDestroy()
    }
}
