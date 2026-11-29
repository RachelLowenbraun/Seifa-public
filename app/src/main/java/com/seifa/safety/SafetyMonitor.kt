package com.seifa.safety

import com.seifa.journey.JourneyEvent
import com.seifa.journey.StopSignal
import com.seifa.journey.VehicleFix
import com.seifa.rules.SeifaRules
import com.seifa.rules.minutesMs
import com.seifa.rules.secondsMs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The safety check that runs once parking is confirmed: the visible
 * countdown, the driver alerts, and alerting the Safety Circle. All
 * timings and choices come from [SeifaRules].
 *
 * Pure Kotlin and clock-free: it reacts to [JourneyEvent]s from
 * [com.seifa.journey.JourneyTracker], to [onTick] with the current time,
 * and to the driver's own actions ([confirmAllClear], [setSolo]). Every
 * call returns the [SafetyOutput]s the caller must act on.
 *
 * ### Flow
 * 1. **Parked** ([JourneyEvent.Parked]) → a [SafetySession] starts in
 *    [SafetyStage.BUFFER]: the countdown, visible from the first second.
 *    A stop that is not yet confirmed as parking never reaches this class.
 * 2. The countdown ends on whichever comes first:
 *    - **time:** it runs out;
 *    - **distance:** the driver is far from the car *on foot*.
 * 3. **Driver alerts:** gentle → urgent → final.
 * 4. **Safety Circle** is alerted. The driver can still confirm, which
 *    sends the circle an all-clear.
 *
 * ### The car drives off before the driver confirmed
 * - **Same car:** the check closes. The driver is back in the car, and the
 *   next parking starts a full new check. If the circle had already been
 *   alerted they are told the car is moving and the driver has not
 *   confirmed — not an all-clear.
 * - **A different car** ([JourneyEvent.DrivingResumed.otherVehicle]): the
 *   parked car may still have a child in it, so the alerts start (or go on).
 */
class SafetyMonitor(rules: SeifaRules = SeifaRules.DEFAULT) {

    /** Rules in use. Can only change while no check is open, so a running countdown never jumps. */
    var rules: SeifaRules = rules
        private set

    fun updateRules(newRules: SeifaRules): Boolean {
        if (session != null) return false
        rules = newRules
        return true
    }

    var session: SafetySession? = null
        private set

    /** Solo Drive for the current journey: no child-risk, no check at the end. */
    var soloActive: Boolean = false
        private set

    private var walkAwayCount = 0

    /** The parking (by its confirmation time) whose countdown has already been shown, so the chime plays once. */
    private var countdownShownFor: Long? = null

    fun onJourneyEvent(event: JourneyEvent): List<SafetyOutput> {
        val now = event.atMs
        return when (event) {
            is JourneyEvent.DriveStarted -> {
                val out = mutableListOf<SafetyOutput>()
                session?.let { out += resolve(now, it, Resolution.DRIVING_RESUMED, null) }
                // Each new journey starts protected; Solo Drive is per journey.
                if (soloActive && rules.solo.resetsEveryTrip) {
                    soloActive = false
                    out += SafetyOutput.SoloChanged(now, false)
                }
                out
            }
            is JourneyEvent.Parked -> {
                if (session != null) return emptyList()
                walkAwayCount = 0
                val started = SafetySession(
                    stoppedAtMs = event.stoppedAtMs,
                    confirmedStopAtMs = event.atMs,
                    stopSignal = event.signal,
                    vehicle = event.vehicle,
                    solo = soloActive,
                    stage = SafetyStage.BUFFER,
                    stageEndsAtMs = event.atMs + rules.countdown.minutes.minutesMs
                )
                session = started
                // A deactivated trip has no child to check: it closes as
                // soon as parking is confirmed (SoloRules.closesAtParking).
                if (started.solo && rules.solo.closesAtParking) {
                    return listOf(SafetyOutput.SessionStarted(now, started)) +
                        trigger(now, started, TriggerReason.TIME, null)
                }
                listOf(SafetyOutput.SessionStarted(now, started)) + onTick(now)
            }
            is JourneyEvent.VehicleLocationRefined -> {
                val current = session ?: return emptyList()
                val updated = current.copy(vehicle = event.vehicle)
                session = updated
                listOf(SafetyOutput.SessionUpdated(now, updated))
            }
            is JourneyEvent.DrivingResumed -> {
                val current = session ?: return emptyList()
                when {
                    // Another vehicle: never close the parked car's check.
                    event.otherVehicle && current.stage == SafetyStage.BUFFER && !current.solo ->
                        trigger(now, current, TriggerReason.OTHER_VEHICLE, event.startDistanceFromVehicleM)
                    event.otherVehicle && !current.solo -> emptyList() // already alerting: carry on
                    current.solo || rules.parking.sameCarDriveOffClosesCheck -> {
                        val out = mutableListOf<SafetyOutput>()
                        if (current.circleAlertedAtMs != null && rules.circle.tellCircleWhenCarMovesUnconfirmed) {
                            out += SafetyOutput.DrivingAgainUnconfirmed(now, current)
                        }
                        out + resolve(now, current, Resolution.DRIVING_RESUMED, null)
                    }
                    else -> emptyList()
                }
            }
            is JourneyEvent.DriverPosition -> onDriverPosition(event)
            is JourneyEvent.ManualStartExpired -> {
                // The activated trip never happened: back to plain protection.
                if (soloActive) {
                    soloActive = false
                    listOf(SafetyOutput.SoloChanged(now, false))
                } else emptyList()
            }
            // Before parking is confirmed there is no check to run.
            is JourneyEvent.StopCandidate, is JourneyEvent.DriveContinued -> emptyList()
        }
    }

    /** Advances the countdown and alert stages. Call at least once a second while a session is open. */
    fun onTick(nowMs: Long): List<SafetyOutput> {
        val out = mutableListOf<SafetyOutput>()
        // At most one pass per stage, so a long gap can't loop forever.
        for (pass in SafetyStage.values()) {
            val current = session ?: break
            val endsAt = current.stageEndsAtMs ?: break
            if (nowMs < endsAt) break
            if (current.stage == SafetyStage.BUFFER) {
                out += trigger(nowMs, current, TriggerReason.TIME, null)
            } else {
                out += advance(nowMs, current)
            }
        }
        // The moment the countdown appears on the floating button: one chime.
        val shown = session
        if (shown != null && shown.stage == SafetyStage.BUFFER && !shown.solo &&
            countdownShownFor != shown.confirmedStopAtMs && !shown.countdownHidden(nowMs, rules)
        ) {
            countdownShownFor = shown.confirmedStopAtMs
            if (rules.countdown.chimeWhenShown) out += SafetyOutput.CountdownShown(nowMs, shown)
        }
        return out
    }

    /**
     * "Test alerts": behaves exactly like a parking whose countdown has
     * just run out — the first driver alert starts now and the stages
     * follow on their normal timers, up to and including the Safety Circle
     * (whose messages are marked as a test). Refused while a check is open.
     */
    fun startTest(nowMs: Long, vehicle: VehicleFix?): List<SafetyOutput> {
        if (session != null) return emptyList()
        walkAwayCount = 0
        val started = SafetySession(
            stoppedAtMs = nowMs,
            confirmedStopAtMs = nowMs,
            stopSignal = StopSignal.TEST,
            vehicle = vehicle,
            solo = false,
            stage = SafetyStage.GENTLE,
            stageEndsAtMs = nowMs + rules.driverAlert.gentleSeconds.secondsMs,
            trigger = TriggerReason.TEST,
            triggeredAtMs = nowMs
        )
        session = started
        return listOf(
            SafetyOutput.SessionStarted(nowMs, started),
            SafetyOutput.AlertTriggered(nowMs, started, TriggerReason.TEST),
            SafetyOutput.StageChanged(nowMs, started, SafetyStage.BUFFER, SafetyStage.GENTLE)
        )
    }

    /** The driver confirmed that everyone is out of the vehicle. */
    fun confirmAllClear(nowMs: Long, source: ConfirmSource): List<SafetyOutput> {
        val current = session ?: return emptyList()
        val resolution = when (current.stage) {
            SafetyStage.BUFFER -> Resolution.CONFIRMED_BEFORE_ALERT
            SafetyStage.CIRCLE_ALERTED -> Resolution.CONFIRMED_AFTER_CIRCLE
            else -> Resolution.CONFIRMED_AFTER_ALERT
        }
        return resolve(nowMs, current, resolution, source)
    }

    /**
     * Turns Solo Drive on or off for the current journey. During the
     * countdown, turning it on also closes the check. Once alerts have
     * started it is refused — the driver has to confirm instead, so an
     * alert can't be dismissed sideways.
     */
    fun setSolo(solo: Boolean, nowMs: Long): List<SafetyOutput> {
        val current = session
        if (current != null && current.alerting) return emptyList()
        if (soloActive == solo) return emptyList()
        soloActive = solo
        val out = mutableListOf<SafetyOutput>(SafetyOutput.SoloChanged(nowMs, solo))
        if (current != null) {
            if (solo) {
                out += resolve(nowMs, current, Resolution.SOLO_DRIVE, ConfirmSource.FLOATING_BUTTON)
            } else {
                val updated = current.copy(solo = false)
                session = updated
                out += SafetyOutput.SessionUpdated(nowMs, updated)
            }
        }
        return out
    }

    /**
     * "A child is with me" after a Solo Drive trip ended: the trip was not
     * solo after all, so a normal check opens for that parking. The
     * countdown counts from when parking was confirmed, never shorter than
     * a moment on screen. Refused if a check is already open.
     */
    fun reopenAfterSolo(nowMs: Long, ended: SafetySession): List<SafetyOutput> {
        if (session != null) return emptyList()
        walkAwayCount = 0
        soloActive = false
        val reopened = ended.copy(
            solo = false,
            stage = SafetyStage.BUFFER,
            stageEndsAtMs = max(
                ended.confirmedStopAtMs + rules.countdown.minutes.minutesMs,
                nowMs + rules.driverAlert.minStepVisibleSeconds.secondsMs
            ),
            trigger = null,
            triggeredAtMs = null,
            triggerDistanceM = null,
            circleAlertedAtMs = null
        )
        session = reopened
        return listOf(SafetyOutput.SoloChanged(nowMs, false), SafetyOutput.SessionStarted(nowMs, reopened)) + onTick(nowMs)
    }

    /** Monitoring is being switched off: close any open check. */
    fun stopMonitoring(nowMs: Long): List<SafetyOutput> {
        val current = session ?: return emptyList()
        return resolve(nowMs, current, Resolution.MONITORING_STOPPED, ConfirmSource.APP)
    }

    /** Restores state persisted before a process restart. */
    fun restore(session: SafetySession?, soloActive: Boolean) {
        this.session = session
        this.soloActive = soloActive
        walkAwayCount = 0
        // After a restart, don't chime again for a parking that was already under way.
        countdownShownFor = session?.confirmedStopAtMs
    }

    // ==================== internals ====================

    private fun onDriverPosition(event: JourneyEvent.DriverPosition): List<SafetyOutput> {
        val c = rules.countdown
        val current = session ?: return emptyList()
        val distance = event.distanceFromVehicleM
        val updated = current.copy(lastDriverDistanceM = distance, lastDriverOnFoot = event.onFoot)
        session = updated

        if (updated.stage != SafetyStage.BUFFER || distance == null) return emptyList()
        // A car pulling away is not a driver walking away.
        if (c.distanceAlertNeedsWalking && !event.walking) {
            walkAwayCount = 0
            return emptyList()
        }
        val driverAccuracy = event.accuracyM ?: c.distanceMaxAccuracyM
        if (driverAccuracy > c.distanceMaxAccuracyM) return emptyList()

        val vehicleAccuracy = updated.vehicle?.accuracyM ?: c.distanceMaxAccuracyM
        val margin = sqrt((vehicleAccuracy * vehicleAccuracy + driverAccuracy * driverAccuracy).toDouble()).toFloat()
        val effective = distance - margin
        if (effective >= c.distanceAlertM) {
            walkAwayCount++
            if (walkAwayCount >= c.distanceConfirmReadings) {
                return trigger(event.atMs, updated, TriggerReason.DISTANCE, distance)
            }
        } else {
            walkAwayCount = 0
        }
        return emptyList()
    }

    private fun trigger(nowMs: Long, current: SafetySession, reason: TriggerReason, distance: Float?): List<SafetyOutput> {
        if (current.solo) {
            // A Solo Drive journey has ended: no check needed — but ask once
            // whether a child joined after all.
            return resolve(nowMs, current, Resolution.SOLO_JOURNEY_ENDED, null) +
                SafetyOutput.SoloTripEnded(nowMs, current)
        }
        val previousEnd = current.stageEndsAtMs ?: nowMs
        val triggered = current.copy(
            stage = SafetyStage.GENTLE,
            stageEndsAtMs = nextEnd(nowMs, if (reason == TriggerReason.TIME) previousEnd else nowMs, rules.driverAlert.gentleSeconds.secondsMs),
            trigger = reason,
            triggeredAtMs = nowMs,
            triggerDistanceM = distance
        )
        session = triggered
        return listOf(
            SafetyOutput.AlertTriggered(nowMs, triggered, reason),
            SafetyOutput.StageChanged(nowMs, triggered, SafetyStage.BUFFER, SafetyStage.GENTLE)
        )
    }

    private fun advance(nowMs: Long, current: SafetySession): List<SafetyOutput> {
        val previousEnd = current.stageEndsAtMs ?: nowMs
        val next = when (current.stage) {
            SafetyStage.GENTLE -> SafetyStage.URGENT
            SafetyStage.URGENT -> SafetyStage.FINAL_COUNTDOWN
            SafetyStage.FINAL_COUNTDOWN -> SafetyStage.CIRCLE_ALERTED
            else -> return emptyList()
        }
        val duration = rules.stageMs(next)
        val updated = current.copy(
            stage = next,
            stageEndsAtMs = duration?.let { nextEnd(nowMs, previousEnd, it) },
            circleAlertedAtMs = if (next == SafetyStage.CIRCLE_ALERTED) nowMs else current.circleAlertedAtMs
        )
        session = updated
        val out = mutableListOf<SafetyOutput>(SafetyOutput.StageChanged(nowMs, updated, current.stage, next))
        if (next == SafetyStage.CIRCLE_ALERTED) out += SafetyOutput.CircleAlertRequired(nowMs, updated)
        return out
    }

    /**
     * Stages keep to their schedule, but a stage reached late — for example
     * after the app was restarted — is still shown for a minimum time
     * rather than flashing past.
     */
    private fun nextEnd(nowMs: Long, previousEndMs: Long, durationMs: Long): Long =
        max(previousEndMs + durationMs, nowMs + rules.driverAlert.minStepVisibleSeconds.secondsMs)

    private fun resolve(nowMs: Long, current: SafetySession, resolution: Resolution, source: ConfirmSource?): List<SafetyOutput> {
        session = null
        walkAwayCount = 0
        val out = mutableListOf<SafetyOutput>(SafetyOutput.Resolved(nowMs, current, resolution, source))
        // Driving off is never an all-clear: the circle gets "moving, not confirmed" instead.
        val allClear = resolution != Resolution.DRIVING_RESUMED || !rules.circle.tellCircleWhenCarMovesUnconfirmed
        if (current.circleAlertedAtMs != null && allClear) out += SafetyOutput.CircleAllClearRequired(nowMs, current, resolution)
        return out
    }
}
