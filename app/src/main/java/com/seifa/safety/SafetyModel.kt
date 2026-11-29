package com.seifa.safety

import com.seifa.journey.StopSignal
import com.seifa.journey.VehicleFix
import com.seifa.rules.AlertStep
import com.seifa.rules.SeifaRules
import com.seifa.rules.minutesMs
import com.seifa.rules.secondsMs

/**
 * Where a safety check currently is. Ordered by urgency. Stored by name;
 * don't rename. BUFFER is the visible countdown that starts at PARKED.
 */
enum class SafetyStage {
    BUFFER, GENTLE, URGENT, FINAL_COUNTDOWN, CIRCLE_ALERTED;

    /** The timed step in [SeifaRules] this stage corresponds to; null once the circle is alerted. */
    val step: AlertStep?
        get() = when (this) {
            BUFFER -> AlertStep.COUNTDOWN
            GENTLE -> AlertStep.GENTLE
            URGENT -> AlertStep.URGENT
            FINAL_COUNTDOWN -> AlertStep.FINAL
            CIRCLE_ALERTED -> null
        }

    /** True from [step] on (the circle stage counts as after every step). */
    fun atOrAfter(step: AlertStep): Boolean = (this.step?.ordinal ?: Int.MAX_VALUE) >= step.ordinal
}

/** Length of [stage] under [rules], in ms; null for the open-ended circle stage. */
fun SeifaRules.stageMs(stage: SafetyStage): Long? = stage.step?.let { stageSeconds(it).secondsMs }

/** What ended the silent buffer. */
enum class TriggerReason {
    /** The buffer ran out without confirmation (covers phone left in the car). */
    TIME,
    /** The driver walked away from the vehicle without confirming. */
    DISTANCE,
    /** "Test alerts" in the app: the alerts start straight away. */
    TEST,
    /**
     * The driver walked away and started driving a different vehicle
     * while this one's check was still open: alert now, don't drop it.
     */
    OTHER_VEHICLE
}

/** How a safety check ended. Recorded for the pilot. */
enum class Resolution {
    /** Driver confirmed everyone is out before any alert was shown. */
    CONFIRMED_BEFORE_ALERT,
    /** Driver confirmed during the driver alerts. */
    CONFIRMED_AFTER_ALERT,
    /** Driver confirmed after the Safety Circle had already been alerted. */
    CONFIRMED_AFTER_CIRCLE,
    /** The vehicle drove off again: the driver is back with the car. */
    DRIVING_RESUMED,
    /** Driver switched on Solo Drive while the vehicle was stopped. */
    SOLO_DRIVE,
    /** A Solo Drive journey ended; no check was needed. */
    SOLO_JOURNEY_ENDED,
    /** Monitoring was switched off. */
    MONITORING_STOPPED
}

enum class ConfirmSource { FLOATING_BUTTON, NOTIFICATION, ALERT_SCREEN, APP }

/**
 * One safety check: from the moment parking was confirmed until it is
 * resolved. Never says anything about whether a child is in the car —
 * Seifa can't know that. It tracks whether the *driver* has confirmed.
 */
data class SafetySession(
    /** When the vehicle came to rest. */
    val stoppedAtMs: Long,
    /** When parking was confirmed; the countdown counts from here. */
    val confirmedStopAtMs: Long,
    val stopSignal: StopSignal,
    val vehicle: VehicleFix?,
    val solo: Boolean,
    val stage: SafetyStage,
    /** When the current stage ends (buffer end, or next alert stage). Null once the circle is alerted. */
    val stageEndsAtMs: Long?,
    val trigger: TriggerReason? = null,
    val triggeredAtMs: Long? = null,
    val triggerDistanceM: Float? = null,
    val circleAlertedAtMs: Long? = null,
    val lastDriverDistanceM: Float? = null,
    val lastDriverOnFoot: Boolean = false
) {
    val alerting: Boolean get() = stage != SafetyStage.BUFFER

    /** A rehearsal started from "Test alerts", not a real stop. */
    val isTest: Boolean get() = stopSignal == StopSignal.TEST

    fun remainingMs(nowMs: Long): Long? = stageEndsAtMs?.let { (it - nowMs).coerceAtLeast(0L) }

    /**
     * True during the silent part of the countdown: the check is running
     * but nothing is shown to the driver yet
     * ([com.seifa.rules.CountdownRules.visibleMinutes]).
     */
    fun countdownHidden(nowMs: Long, rules: com.seifa.rules.SeifaRules): Boolean =
        stage == SafetyStage.BUFFER && !solo && !isTest && !showsWholeCountdown(rules) &&
            (remainingMs(nowMs) ?: 0L) > rules.countdown.visibleMinutes.minutesMs

    /** Walking confirmed the parking, so the countdown is visible from its first second. */
    fun showsWholeCountdown(rules: com.seifa.rules.SeifaRules): Boolean =
        rules.countdown.showWholeWhenWalking && stopSignal == StopSignal.WALKING_DETECTED

    /** Length of the countdown the driver sees (all of it, or only its last minutes); null outside the countdown. */
    fun visibleCountdownMs(rules: com.seifa.rules.SeifaRules): Long? {
        if (stage != SafetyStage.BUFFER) return null
        val whole = rules.stageSeconds(com.seifa.rules.AlertStep.COUNTDOWN).secondsMs
        return if (showsWholeCountdown(rules) || isTest) whole else minOf(whole, rules.countdown.visibleMinutes.minutesMs)
    }

    /** Colour of the countdown right now: blue, then yellow, then red for the final minute. */
    fun countdownTone(nowMs: Long, rules: com.seifa.rules.SeifaRules): CountdownTone {
        val left = remainingMs(nowMs) ?: return CountdownTone.RED
        return when {
            left <= rules.countdown.redFromSecondsLeft.secondsMs -> CountdownTone.RED
            left <= rules.countdown.yellowFromSecondsLeft.secondsMs -> CountdownTone.YELLOW
            else -> CountdownTone.BLUE
        }
    }
}

/** The three colours of the countdown on the floating button (SEIFA-006). */
enum class CountdownTone { BLUE, YELLOW, RED }

sealed class SafetyOutput {
    abstract val atMs: Long

    data class SessionStarted(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    /** The countdown just appeared on the floating button (after the silent part): one quiet chime. */
    data class CountdownShown(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    /** Vehicle position or driver distance changed; persist / refresh UI. */
    data class SessionUpdated(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    data class AlertTriggered(override val atMs: Long, val session: SafetySession, val reason: TriggerReason) : SafetyOutput()

    data class StageChanged(
        override val atMs: Long,
        val session: SafetySession,
        val from: SafetyStage,
        val to: SafetyStage
    ) : SafetyOutput()

    /** The driver did not respond: alert every Safety Circle contact now. */
    data class CircleAlertRequired(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    data class Resolved(
        override val atMs: Long,
        val session: SafetySession,
        val resolution: Resolution,
        val source: ConfirmSource?
    ) : SafetyOutput()

    /** The circle was alerted and the situation has since been resolved: tell them. */
    data class CircleAllClearRequired(
        override val atMs: Long,
        val session: SafetySession,
        val resolution: Resolution
    ) : SafetyOutput()

    /**
     * The circle was alerted and the same car is now driving off without a
     * confirmation: tell them it is moving and the driver hasn't confirmed
     * (never an all-clear). The check itself closes; the next parking
     * starts a new one.
     */
    data class DrivingAgainUnconfirmed(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    /**
     * A Solo Drive trip just ended. The driver is asked once whether a
     * child joined; answering yes reopens the check from this stop.
     */
    data class SoloTripEnded(override val atMs: Long, val session: SafetySession) : SafetyOutput()

    data class SoloChanged(override val atMs: Long, val solo: Boolean) : SafetyOutput()
}
