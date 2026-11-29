package com.seifa.safety

import com.seifa.journey.JourneyPhase
import com.seifa.rules.SeifaRules
import com.seifa.rules.TestOverrides

/**
 * Everything [SafetyCoordinator] needs from the outside world, as plain
 * interfaces so the coordinator itself stays free of Android and can be
 * unit-tested with fakes. The Android implementations live in
 * `com.seifa.safety.data` and `com.seifa.safety.notify`.
 */

/** What the UI (floating button, alert screen, notifications, home screen) draws from. */
data class SafetyUiState(
    val monitoring: Boolean = false,
    val phase: JourneyPhase = JourneyPhase.IDLE,
    val solo: Boolean = false,
    val session: SafetySession? = null,
    val circle: CircleDispatch? = null,
    val demoTimings: Boolean = false,
    /** The rules the next journey will use ([SeifaRules] plus any test settings). */
    val config: SeifaRules = SeifaRules.DEFAULT,
    val testOverrides: TestOverrides = TestOverrides(),
    /** False while a manual Activate is waiting for the car to start moving. */
    val movementSeen: Boolean = true,
    /** What the trip logic is waiting for right now, in words (testing screen). */
    val trackerStatus: String = ""
) {
    /** On a trip: driving, or standing at a stop that isn't confirmed as parking. */
    val onTrip: Boolean get() = phase == JourneyPhase.DRIVING || phase == JourneyPhase.STOPPED
}

/** Outcome of alerting the Safety Circle, shown to the driver and logged for the pilot. */
data class CircleDispatch(
    val atMs: Long,
    val contactsAttempted: Int,
    val contactsSent: Int,
    /** Human-readable reason when nothing could be sent (no contacts, no SMS permission...). */
    val problem: String? = null,
    /**
     * Google Play builds: the alert went to the cloud, so [contactsSent]
     * isn't known when sending. Who it reached is read live from the alert
     * (members' apps, and the server's texts once those are set up).
     */
    val viaServer: Boolean = false
)

data class SafetyContact(
    val id: Long = 0,
    val name: String,
    val phone: String
)

data class DriverProfile(
    val name: String,
    val phone: String
) {
    val isComplete: Boolean get() = name.isNotBlank() && phone.isNotBlank()
}

/** A safety session as persisted, with its database id and trip. */
data class StoredSession(
    val id: Long,
    val tripId: Long?,
    val session: SafetySession
)

interface SafetyStore {
    suspend fun openSession(session: SafetySession, tripId: Long?): Long
    suspend fun updateSession(id: Long, session: SafetySession)
    suspend fun resolveSession(id: Long, session: SafetySession, resolution: Resolution, source: ConfirmSource?, atMs: Long)
    /** The most recent unresolved session, if the app was restarted mid-check. */
    suspend fun loadOpenSession(): StoredSession?

    fun loadSolo(): Boolean
    fun saveSolo(solo: Boolean)
    fun loadDemoTimings(): Boolean
    fun saveDemoTimings(enabled: Boolean)

    fun loadTestOverrides(): TestOverrides
    fun saveTestOverrides(overrides: TestOverrides)

    /** Whether the driver has Seifa switched on; consulted after a reboot. */
    fun saveMonitoringEnabled(enabled: Boolean)
}

interface SafetyCircleGateway {
    /** Sends the actionable alert to every contact. Must not throw. */
    suspend fun alertCircle(session: SafetySession, nowMs: Long): CircleDispatch

    /** Tells contacts the situation is resolved. Must not throw. */
    suspend fun sendAllClear(session: SafetySession, resolution: Resolution, nowMs: Long): CircleDispatch

    /**
     * Tells contacts already alerted that the car is moving again but the
     * driver hasn't confirmed yet (not an all-clear). Must not throw.
     */
    suspend fun sendDrivingAgain(session: SafetySession, nowMs: Long): CircleDispatch? = null
}

/** Driver-facing alerts: notifications, alarm sound, full-screen alert. */
interface DriverAlerts {
    /** Idempotent: draw whatever [state] calls for, and only re-alert when the stage changes. */
    fun render(state: SafetyUiState)

    /** A Solo Drive trip ended: ask once whether a child joined after all. */
    fun askAfterSolo(session: SafetySession) {}

    /** The countdown just appeared on the floating button: one quiet chime. */
    fun countdownShown(session: SafetySession) {}

    /** The after-Solo question no longer applies (answered, expired, new drive). */
    fun clearAfterSolo() {}
}

/** Keeps the CPU awake while a check is running so timers fire with the screen off. */
interface WakeHolder {
    fun acquire()
    fun release()
}

/** Pilot telemetry: one row per meaningful event. Must not throw. */
interface TelemetryLog {
    suspend fun log(atMs: Long, type: String, detail: String, tripId: Long? = null, sessionId: Long? = null)
}
