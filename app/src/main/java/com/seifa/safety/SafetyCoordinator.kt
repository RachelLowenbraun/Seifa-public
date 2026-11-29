package com.seifa.safety

import com.seifa.journey.JourneyEvent
import com.seifa.journey.JourneyPhase
import com.seifa.journey.JourneySample
import com.seifa.journey.JourneyTracker
import com.seifa.journey.VehicleFix
import com.seifa.location.LatLng
import com.seifa.rules.SeifaRules
import com.seifa.rules.TestOverrides
import com.seifa.rules.minutesMs
import com.seifa.rules.withTestOverrides
import com.seifa.trip.TripRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Runs the whole end-of-drive chain for one phone:
 *
 * engine samples → [JourneyTracker] (stop detection) → [SafetyMonitor]
 * (silent buffer, dual trigger, driver alerts, Safety Circle) → effects
 * (trips, persistence, notifications, SMS, pilot telemetry).
 *
 * Every entry point takes the same lock, so samples from the background
 * worker, the 1-second ticker, and taps from the floating button, alert
 * screen or notifications never interleave. State is persisted as it
 * changes and restored on first use, so a process restart in the middle
 * of a check carries on from where it was instead of forgetting it.
 *
 * A failing side effect (storage, SMS, telemetry) is reported through
 * [onError] and never stops the safety flow itself.
 */
class SafetyCoordinator(
    private val tripRepository: TripRepository,
    private val store: SafetyStore,
    private val alerts: DriverAlerts,
    private val circle: SafetyCircleGateway,
    private val telemetry: TelemetryLog,
    private val wake: WakeHolder,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onError: (String, Throwable) -> Unit = { _, _ -> }
) {
    private val mutex = Mutex()
    private val tracker = JourneyTracker()
    private val monitor = SafetyMonitor()

    private var restored = false
    private var monitoring = false
    private var demoTimings = false
    private var testOverrides = TestOverrides()
    private var sessionId: Long? = null
    private var tripId: Long? = null
    private var tripPending = false
    private var lastLocation: LatLng? = null
    private var circleDispatch: CircleDispatch? = null
    /** The Solo Drive stop that just ended, while "A child is with me" can still reopen it. */
    private var soloEnded: SafetySession? = null
    private var soloEndedAtMs = 0L

    private var lastPersistMs = 0L

    private val _uiState = MutableStateFlow(SafetyUiState())
    val uiState: StateFlow<SafetyUiState> = _uiState.asStateFlow()

    // ==================== entry points ====================

    /**
     * Loads persisted state (if not already loaded) and publishes it. UI
     * entry points that only *read* [uiState] — the alert screen, a
     * notification button tapped after the process was restarted — call
     * this first, or they'd see an empty state and think there's no check.
     */
    suspend fun refresh() = mutex.withLock {
        ensureRestored()
        publish()
    }

    /**
     * Re-reads the stored state when the app comes to the front. If the
     * check this process still shows was closed elsewhere (another screen,
     * a restarted process), drop it so the app never asks again for a
     * check that is already over.
     */
    suspend fun resync() = mutex.withLock {
        ensureRestored()
        val current = monitor.session
        val id = sessionId
        if (current != null && id != null) {
            val stored = attempt("reload open session") { store.loadOpenSession() }
            if (stored == null || stored.id != id) {
                log(clock(), "RESYNC", "dropped stale in-memory check id=$id")
                monitor.restore(null, monitor.soloActive)
                sessionId = null
                circleDispatch = null
                wake.release()
                if (!current.isTest) tracker.endJourney()
            }
        }
        publish()
    }

    suspend fun startMonitoring() = mutex.withLock {
        ensureRestored()
        if (!monitoring) {
            monitoring = true
            attempt("save monitoring on") { store.saveMonitoringEnabled(true) }
            log(clock(), "MONITORING_ON", "")
        }
        publish()
    }

    /**
     * Switches monitoring off. Refused (returns false) while any real safety
     * check is open — including the silent wait before the first alert. A
     * worried driver reaching for "stop" must never be the gesture that
     * quietly disarms the check: they confirm everyone is out first (one
     * tap), then Seifa can be turned off. A "Test alerts" rehearsal can
     * still be stopped.
     */
    suspend fun stopMonitoring(): Boolean = mutex.withLock {
        ensureRestored()
        val open = monitor.session
        if (open != null && !open.solo && (open.alerting || !open.isTest)) {
            log(clock(), "STOP_REFUSED", "stage=${open.stage} sinceStopMs=${clock() - open.stoppedAtMs}")
            return@withLock false
        }
        val now = clock()
        handle(monitor.stopMonitoring(now))
        closeTrip(null)
        tracker.endJourney()
        if (monitoring) log(now, "MONITORING_OFF", "")
        monitoring = false
        attempt("save monitoring off") { store.saveMonitoringEnabled(false) }
        publish()
        true
    }

    suspend fun onSample(sample: JourneySample) = mutex.withLock {
        ensureRestored()
        if (!monitoring) return@withLock
        if (sample.gpsValid && sample.location != null) {
            lastLocation = sample.location
            if (tripPending) startTrip(sample.location, sample.timestampMs)
        }
        for (event in tracker.onSample(sample)) onJourneyEvent(event)
        publish()
    }

    suspend fun onTick(nowMs: Long) = mutex.withLock {
        ensureRestored()
        handle(monitor.onTick(nowMs))
        val open = monitor.session
        val id = sessionId
        if (open != null && id != null && nowMs - lastPersistMs >= PERSIST_EVERY_MS) {
            lastPersistMs = nowMs
            attempt("persist session") { store.updateSession(id, open) }
        }
        publish()
    }

    /**
     * "Activate": protect this trip now, without waiting for automatic
     * drive detection. Returns false if Seifa is off or a journey is
     * already in progress (nothing to do).
     */
    suspend fun activateManually(): Boolean = mutex.withLock {
        ensureRestored()
        if (!monitoring) return@withLock false
        val events = tracker.startManually(clock(), lastLocation)
        for (event in events) onJourneyEvent(event)
        publish()
        events.isNotEmpty()
    }

    /**
     * "Test alerts" from the app. The car's location is the last GPS fix
     * Seifa has, or [fallback] (a fresh fix the app just asked for).
     * Returns false if Seifa is off or a check is already running.
     */
    suspend fun startTestAlert(fallback: VehicleFix? = null): Boolean = mutex.withLock {
        ensureRestored()
        if (!monitoring) return@withLock false
        val now = clock()
        val vehicle = fallback ?: lastLocation?.let { VehicleFix(it, null, now, 1) }
        val out = monitor.startTest(now, vehicle)
        handle(out)
        publish()
        out.isNotEmpty()
    }

    /** "Everyone is out of the car." Returns false if there was no open check. */
    suspend fun confirmAllClear(source: ConfirmSource): Boolean = mutex.withLock {
        ensureRestored()
        val out = monitor.confirmAllClear(clock(), source)
        handle(out)
        publish()
        out.isNotEmpty()
    }

    /**
     * "Close" on the floating button while the car is stopped: the driver
     * has arrived and everyone is out. Parking is confirmed on the spot
     * and the check is closed at once, so the stop is recorded as
     * confirmed and the trip ends. If parking was confirmed meanwhile
     * (the driver got out while choosing), this simply confirms that check.
     * Returns false when there is no stop to close (the car drove on).
     */
    suspend fun closeAtStop(): Boolean = mutex.withLock {
        ensureRestored()
        val now = clock()
        if (monitor.session == null) {
            val events = tracker.parkByDriver(now)
            if (events.isEmpty()) {
                log(now, "CLOSE_REFUSED", "phase=${tracker.phase}")
                publish()
                return@withLock false
            }
            for (event in events) onJourneyEvent(event)
        }
        val out = monitor.confirmAllClear(now, ConfirmSource.FLOATING_BUTTON)
        handle(out)
        publish()
        out.isNotEmpty()
    }

    /** Solo Drive on/off for this journey. Returns false if refused (alert already running). */
    suspend fun setSolo(solo: Boolean): Boolean = mutex.withLock {
        ensureRestored()
        if (monitor.soloActive == solo) return@withLock true
        // "Activate" was tapped but the car never moved: deactivating just
        // undoes the activation, back to "Protected — waiting for your next
        // drive". Marking it Deactivated would look as if automatic
        // protection were off.
        if (solo && tracker.phase == JourneyPhase.DRIVING && !tracker.movementSeen && monitor.session == null) {
            val now = clock()
            tracker.endJourney()
            log(now, "MANUAL_START_CANCELLED", "")
            closeTrip(null)
            publish()
            return@withLock true
        }
        val out = monitor.setSolo(solo, clock())
        handle(out)
        publish()
        out.isNotEmpty()
    }

    /**
     * "A child is with me", answered on the question shown after a Solo
     * Drive trip: reopens a normal safety check from that stop. Refused
     * (false) once the question has expired, a new drive has started, or
     * another check is open.
     */
    suspend fun childJoinedAfterSolo(): Boolean = mutex.withLock {
        ensureRestored()
        val now = clock()
        val ended = soloEnded
        soloEnded = null
        alerts.clearAfterSolo()
        if (ended == null || now - soloEndedAtMs > nextRules().solo.afterTripQuestionMinutes.minutesMs ||
            monitor.session != null || tracker.phase != JourneyPhase.IDLE
        ) {
            log(now, "CHILD_JOINED_REFUSED", "pending=${ended != null} phase=${tracker.phase}")
            publish()
            return@withLock false
        }
        log(now, "CHILD_JOINED_AFTER_SOLO", "sinceStopMs=${now - ended.stoppedAtMs}")
        tracker.restoreParked(ended.stoppedAtMs, ended.vehicle)
        handle(monitor.reopenAfterSolo(now, ended))
        publish()
        true
    }

    /** Short demo timings for walk-through testing. Applied from the next stop on. */
    suspend fun setDemoTimings(enabled: Boolean) = mutex.withLock {
        ensureRestored()
        demoTimings = enabled
        attempt("save demo timings") { store.saveDemoTimings(enabled) }
        applyRulesIfIdle()
        publish()
    }

    /**
     * Testing settings: time before alerting and walk-away distance.
     * Like demo timings, they take effect from the next stop, so a check
     * that is already counting down never jumps.
     */
    suspend fun setTestOverrides(overrides: TestOverrides) = mutex.withLock {
        ensureRestored()
        testOverrides = overrides
        attempt("save test settings") { store.saveTestOverrides(overrides) }
        applyRulesIfIdle()
        publish()
    }

    // ==================== journey events ====================

    private suspend fun onJourneyEvent(event: JourneyEvent) {
        when (event) {
            is JourneyEvent.DriveStarted -> {
                applyRulesIfIdle()
                if (soloEnded != null) {
                    soloEnded = null
                    alerts.clearAfterSolo()
                }
                log(event.atMs, "DRIVE_STARTED", "signal=${event.signal} why=[${event.note}]")
                if (tripId == null) {
                    val at = event.location ?: lastLocation
                    if (at != null) startTrip(at, event.atMs) else tripPending = true
                }
            }
            is JourneyEvent.StopCandidate -> log(
                event.atMs, "STOPPED_UNDECIDED", "standingForMs=${event.atMs - event.stoppedAtMs}"
            )
            is JourneyEvent.DriveContinued -> log(
                event.atMs, "DRIVE_CONTINUED", "reason=${event.reason} stoppedForMs=${event.stoppedForMs} why=[${event.note}]"
            )
            is JourneyEvent.Parked -> log(
                event.atMs, "PARKED",
                "signal=${event.signal} sinceStopMs=${event.atMs - event.stoppedAtMs} why=[${event.note}] " +
                    "vehicleAccuracyM=${event.vehicle?.accuracyM} vehicleFixes=${event.vehicle?.sampleCount}"
            )
            is JourneyEvent.DrivingResumed -> log(
                event.atMs, "DROVE_OFF",
                "reason=${event.reason} parkedForMs=${event.stoppedForMs} otherVehicle=${event.otherVehicle} " +
                    "startDistanceM=${event.startDistanceFromVehicleM} why=[${event.note}]"
            )
            is JourneyEvent.ManualStartExpired -> {
                log(event.atMs, "MANUAL_START_EXPIRED", "")
                closeTrip(null)
            }
            is JourneyEvent.VehicleLocationRefined, is JourneyEvent.DriverPosition -> Unit
        }
        handle(monitor.onJourneyEvent(event))
    }

    // ==================== safety outputs ====================

    private suspend fun handle(outputs: List<SafetyOutput>) {
        for (output in outputs) {
            when (output) {
                is SafetyOutput.SessionStarted -> {
                    circleDispatch = null
                    sessionId = attempt("open session") { store.openSession(output.session, tripId) }
                    lastPersistMs = output.atMs
                    wake.acquire()
                }
                is SafetyOutput.SessionUpdated -> persist(output.session)
                is SafetyOutput.CountdownShown -> {
                    attempt("countdown chime") { alerts.countdownShown(output.session) }
                    log(output.atMs, "COUNTDOWN_SHOWN", "sinceParkedMs=${output.atMs - output.session.confirmedStopAtMs}")
                }
                is SafetyOutput.AlertTriggered -> log(
                    output.atMs, "ALERT_TRIGGERED",
                    "trigger=${output.reason} sinceParkedMs=${output.atMs - output.session.confirmedStopAtMs} " +
                        "driverDistanceM=${output.session.triggerDistanceM ?: output.session.lastDriverDistanceM}"
                )
                is SafetyOutput.StageChanged -> {
                    persist(output.session)
                    log(output.atMs, "STAGE", "from=${output.from} to=${output.to} sinceParkedMs=${output.atMs - output.session.confirmedStopAtMs}")
                }
                is SafetyOutput.CircleAlertRequired -> {
                    val dispatch = attempt("alert Safety Circle") { circle.alertCircle(output.session, output.atMs) }
                        ?: CircleDispatch(output.atMs, 0, 0, "Sending failed")
                    circleDispatch = dispatch
                    log(
                        output.atMs, "CIRCLE_ALERT",
                        "attempted=${dispatch.contactsAttempted} sent=${dispatch.contactsSent} problem=${dispatch.problem}"
                    )
                }
                is SafetyOutput.CircleAllClearRequired -> {
                    val dispatch = attempt("send all-clear") { circle.sendAllClear(output.session, output.resolution, output.atMs) }
                    log(output.atMs, "CIRCLE_ALL_CLEAR", "resolution=${output.resolution} sent=${dispatch?.contactsSent}")
                }
                is SafetyOutput.Resolved -> {
                    val id = sessionId
                    if (id != null) {
                        attempt("resolve session") {
                            store.resolveSession(id, output.session, output.resolution, output.source, output.atMs)
                        }
                    }
                    log(
                        output.atMs, "RESOLVED",
                        "resolution=${output.resolution} source=${output.source} " +
                            "sinceParkedMs=${output.atMs - output.session.confirmedStopAtMs} stage=${output.session.stage}"
                    )
                    sessionId = null
                    circleDispatch = null
                    wake.release()
                    if (output.resolution != Resolution.DRIVING_RESUMED && !output.session.isTest) {
                        // The journey is over: close its trip and start fresh next time.
                        closeTrip(output.session)
                        tracker.endJourney()
                    }
                }
                is SafetyOutput.DrivingAgainUnconfirmed -> {
                    log(
                        output.atMs, "DRIVING_AGAIN_UNCONFIRMED",
                        "stage=${output.session.stage} circleAlerted=${output.session.circleAlertedAtMs != null}"
                    )
                    run {
                        val dispatch = attempt("tell circle driving again") { circle.sendDrivingAgain(output.session, output.atMs) }
                        log(output.atMs, "CIRCLE_DRIVING_AGAIN", "sent=${dispatch?.contactsSent} problem=${dispatch?.problem}")
                    }
                }
                is SafetyOutput.SoloTripEnded -> {
                    soloEnded = output.session
                    soloEndedAtMs = output.atMs
                    attempt("ask after solo") { alerts.askAfterSolo(output.session) }
                }
                is SafetyOutput.SoloChanged -> {
                    attempt("save solo") { store.saveSolo(output.solo) }
                    log(output.atMs, "SOLO", "on=${output.solo}")
                }
            }
        }
    }

    // ==================== helpers ====================

    private suspend fun ensureRestored() {
        if (restored) return
        restored = true
        demoTimings = attempt("load demo timings") { store.loadDemoTimings() } ?: false
        testOverrides = attempt("load test settings") { store.loadTestOverrides() } ?: TestOverrides()
        applyRulesIfIdle()
        val solo = attempt("load solo") { store.loadSolo() } ?: false
        val open = attempt("load open session") { store.loadOpenSession() }
        if (open != null) {
            sessionId = open.id
            tripId = open.tripId
            monitor.restore(open.session, solo)
            tracker.restoreParked(open.session.stoppedAtMs, open.session.vehicle)
            wake.acquire()
        } else {
            // No open check: start idle. If the car is actually moving, the
            // engine reports driving again within seconds and a new journey
            // starts. Resuming "driving" from a stale stored trip instead
            // would turn a phone sitting at home into a confirmed stop — and
            // a false alarm — a few minutes after every restart.
            monitor.restore(null, solo)
        }
    }

    /** New rules apply only between journeys and between checks, so nothing jumps midway. */
    private fun applyRulesIfIdle() {
        val next = nextRules()
        monitor.updateRules(next)
        tracker.updateRules(next)
    }

    /** [SeifaRules] (or the demo timings) with this phone's test settings applied. */
    private fun nextRules(): SeifaRules =
        (if (demoTimings) SeifaRules.demo() else SeifaRules.DEFAULT).withTestOverrides(testOverrides)

    private suspend fun startTrip(location: LatLng, atMs: Long) {
        tripPending = false
        tripId = attempt("start trip") { tripRepository.startTrip(location, atMs) }
    }

    private suspend fun closeTrip(session: SafetySession?) {
        val id = tripId
        tripId = null
        tripPending = false
        if (id == null) return
        val location = session?.vehicle?.location ?: lastLocation ?: return
        attempt("end trip") { tripRepository.endTrip(id, location, session?.stoppedAtMs ?: clock()) }
    }

    private suspend fun persist(session: SafetySession) {
        val id = sessionId ?: return
        lastPersistMs = clock()
        attempt("persist session") { store.updateSession(id, session) }
    }

    private val _events = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 32)
    /** Every journey decision with its reason, for the Developer & testing log. */
    val events: kotlinx.coroutines.flow.SharedFlow<String> = _events

    private suspend fun log(atMs: Long, type: String, detail: String) {
        _events.tryEmit(if (detail.isBlank()) type else "$type $detail")
        attempt("telemetry") { telemetry.log(atMs, type, detail, tripId, sessionId) }
    }

    private fun publish() {
        _uiState.value = SafetyUiState(
            monitoring = monitoring,
            phase = if (monitor.session != null) JourneyPhase.PARKED else tracker.phase,
            solo = monitor.soloActive,
            session = monitor.session,
            circle = circleDispatch,
            demoTimings = demoTimings,
            config = nextRules(),
            trackerStatus = tracker.status,
            testOverrides = testOverrides,
            movementSeen = tracker.movementSeen
        )
        try {
            alerts.render(_uiState.value)
        } catch (e: Exception) {
            onError("render alerts", e)
        }
    }

    private inline fun <T> attempt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(what, e)
        null
    }

    private companion object {
        const val PERSIST_EVERY_MS = 15_000L
    }
}

