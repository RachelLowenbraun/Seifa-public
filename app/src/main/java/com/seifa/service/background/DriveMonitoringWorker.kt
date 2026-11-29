package com.seifa.service.background

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.seifa.journey.JourneyPhase
import com.seifa.motion.DriveDetectionEngine
import com.seifa.motion.PowerPolicy
import com.seifa.motion.PowerLog
import com.seifa.safety.SafetyCoordinator
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "DriveMonitoringWorker"

/** After a failure the monitoring loop restarts itself after this long, growing to [MAX_RESTART_DELAY_MS]. */
internal const val RESTART_DELAY_MS = 5_000L
internal const val MAX_RESTART_DELAY_MS = 60_000L

/**
 * The closest legal approximation of the requested "5s" initial backoff:
 * WorkManager enforces [androidx.work.WorkRequest.MIN_BACKOFF_MILLIS] (10s)
 * as a hard platform floor — 5s cannot actually be configured. See
 * [DriveMonitoringService] for where this is wired into the WorkRequest.
 */
internal const val BACKOFF_INITIAL_DELAY_MS = 10_000L

/** How often the safety check's timers are advanced. */
internal const val SAFETY_TICK_MS = 1_000L

/** How often to decide between full sensors and low power. */
internal const val POWER_CHECK_MS = 2_000L

/** How often to look at the battery level for the low-battery warning. */
internal val BATTERY_CHECK_MS: Long get() = com.seifa.rules.SeifaRules.DEFAULT.warnings.batteryCheckMinutes * 60_000L

/**
 * Runs [DriveDetectionEngine]'s fusion loop for as long as WorkManager
 * lets it and feeds every sample into [SafetyCoordinator], which owns
 * everything from there: deciding when a journey starts and really ends
 * (as opposed to a traffic light), the silent buffer, the dual trigger,
 * driver alerts and the Safety Circle.
 *
 * This worker used to start and end trips itself on the engine's own
 * driving/not-driving flips. That verdict drops to "not driving" after
 * about a second below ~36 km/h, so every red light ended the trip and
 * started the escalation timer. The engine verdict is now just one input
 * to [com.seifa.journey.JourneyTracker].
 *
 * ### Why this can run "forever" despite CoroutineWorker's ~10-minute limit
 * A plain background `CoroutineWorker.doWork()` is subject to an
 * OS-enforced execution window of roughly 10 minutes before WorkManager
 * force-stops it. [setForeground] (Android's documented "long-running
 * worker" pattern) promotes it to run behind a foreground-service
 * notification, exempting it from that limit. This worker and
 * [DriveMonitoringService] post the *same* notification (same ID) — two
 * mechanisms for one "Seifa is on" state.
 */
@HiltWorker
class DriveMonitoringWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val driveDetectionEngine: DriveDetectionEngine,
    private val coordinator: SafetyCoordinator
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        Log.d(TAG, "doWork starting, attempt #$runAttemptCount")

        try {
            setForeground(createForegroundInfo())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            // Android refused to make this a foreground job (background-start
            // limits, permission revoked). Let WorkManager retry; the
            // watchdog also restarts the service, which re-enqueues this.
            Log.e(TAG, "Couldn't run in the foreground; will retry", e)
            MonitoringStarter.problem.value = "Android refused to run Seifa in the background: ${e.javaClass.simpleName}." 
            return Result.retry()
        }

        // Always on: a failure in the sensors or the safety loop restarts
        // the loop here, within seconds, instead of returning Result.retry()
        // and waiting out WorkManager's growing backoff (up to hours).
        var failures = 0
        while (true) {
            try {
                // Restores any safety check that was open when the process died.
                coordinator.startMonitoring()
                MonitoringStarter.problem.value = null

                // coroutineScope { } (not `CoroutineScope(coroutineContext)`):
                // inside a CoroutineWorker an unqualified `coroutineContext`
                // resolves to the deprecated dispatcher property, which has no
                // Job — the engine ticker and the safety ticker would then
                // outlive this worker's cancellation.
                coroutineScope {
                    driveDetectionEngine.start(this)
                    val power = PowerPolicy()
                    power.onStart(System.currentTimeMillis())
                    launch {
                        while (isActive) {
                            coordinator.onTick(System.currentTimeMillis())
                            delay(SAFETY_TICK_MS)
                        }
                    }
                    // Battery: when battery saving is on, GPS and motion sensors
                    // run only around drives (and for 10 minutes after);
                    // otherwise always. Battery saving is off by default.
                    val ctx = applicationContext
                    PowerLog.add(ctx, "Monitoring started (battery saving ${if (PowerLog.saverOn(ctx)) "on" else "off"})")
                    launch {
                        driveDetectionEngine.wakeSignals.collect { reason ->
                            power.onWake(System.currentTimeMillis())
                            if (driveDetectionEngine.lowPower.value) PowerLog.add(ctx, "Woken: $reason")
                            driveDetectionEngine.setLowPower(false)
                        }
                    }
                    launch {
                        coordinator.events.collect { PowerLog.add(ctx, it) }
                    }
                    launch {
                        var lastPhase: JourneyPhase? = null
                        var lastCheckOpen: Boolean? = null
                        var lastLow: Boolean? = null
                        var lastBatteryCheckMs = 0L
                        while (isActive) {
                            val ui = coordinator.uiState.value
                            val now = System.currentTimeMillis()
                            val phaseChanged = ui.phase != lastPhase
                            if (phaseChanged) {
                                if (lastPhase != null) PowerLog.add(ctx, "Journey: ${lastPhase} -> ${ui.phase}")
                                lastPhase = ui.phase
                            }
                            val checkOpen = ui.session?.let { !it.solo && !it.isTest } == true
                            if (phaseChanged || checkOpen != lastCheckOpen) {
                                lastCheckOpen = checkOpen
                                SafetyWarnings.recordPhase(ctx, ui.phase, checkOpen, now)
                            }
                            if (now - lastBatteryCheckMs >= BATTERY_CHECK_MS) {
                                lastBatteryCheckMs = now
                                SafetyWarnings.checkBattery(ctx, now)
                            }
                            val busy = ui.phase != JourneyPhase.IDLE || ui.session != null || !ui.movementSeen
                            val full = power.shouldRunFull(System.currentTimeMillis(), busy)
                            val low = PowerLog.saverOn(ctx) && !full
                            driveDetectionEngine.setLowPower(low)
                            if (low != lastLow) {
                                PowerLog.add(ctx, if (low) "Low power: GPS and motion sensors off" else "Full sensors on")
                                lastLow = low
                            }
                            delay(POWER_CHECK_MS)
                        }
                    }
                    // How long the phone takes to get a usable GPS fix after Seifa
                    // starts decides how fast a drive already under way is noticed.
                    val startedAt = System.currentTimeMillis()
                    var firstFixLogged = false
                    driveDetectionEngine.samples.collect { sample ->
                        if (!firstFixLogged && sample.gpsValid) {
                            firstFixLogged = true
                            PowerLog.add(ctx, "First GPS fix ${(sample.timestampMs - startedAt) / 1000} s after start")
                        }
                        coordinator.onSample(sample)
                    }
                }
            } catch (cancellation: CancellationException) {
                Log.i(TAG, "Stopped by WorkManager — cleaning up")
                cleanup()
                throw cancellation // never swallow cancellation; let it propagate
            } catch (e: Exception) {
                failures++
                val wait = minOf(RESTART_DELAY_MS * failures, MAX_RESTART_DELAY_MS)
                Log.e(TAG, "Monitoring loop failed ($failures); restarting in ${wait}ms", e)
                cleanup()
                delay(wait)
            }
        }
    }

    /**
     * Stops the sensors only. The coordinator keeps its state (and any
     * open safety check, which is also persisted) so the next attempt or
     * a process restart carries on with it.
     */
    private fun cleanup() {
        driveDetectionEngine.stop()
    }

    private fun createForegroundInfo(): ForegroundInfo {
        val notification = buildMonitoringNotification(applicationContext, coordinator.uiState.value)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(MONITORING_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            ForegroundInfo(MONITORING_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val WORK_NAME = "drive_monitoring_worker"
    }
}
