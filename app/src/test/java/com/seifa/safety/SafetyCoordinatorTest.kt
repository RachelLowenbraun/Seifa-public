package com.seifa.safety

import com.seifa.journey.JourneyPhase
import com.seifa.journey.JourneySample
import com.seifa.journey.MotionActivity
import com.seifa.location.LatLng
import com.seifa.rules.SeifaRules
import com.seifa.rules.TestOverrides
import com.seifa.trip.TripRepository
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Drives the full chain — samples → stopped/parked → countdown →
 * alerts → Safety Circle — through [SafetyCoordinator] with in-memory
 * fakes for storage, SMS, notifications and trips.
 */
class SafetyCoordinatorTest {

    private class FakeTrips : TripRepository {
        val started = mutableListOf<Pair<LatLng, Long>>()
        val ended = mutableListOf<Triple<Long, LatLng, Long>>()
        override suspend fun startTrip(location: LatLng, timestamp: Long): Long { started += location to timestamp; return started.size.toLong() }
        override suspend fun endTrip(tripId: Long, location: LatLng, timestamp: Long) { ended += Triple(tripId, location, timestamp) }
        override suspend fun recordEvent(tripId: Long?, description: String, timestamp: Long) = Unit
        override suspend fun activeTripId(): Long? = null
    }

    private class FakeStore : SafetyStore {
        val sessions = mutableMapOf<Long, StoredSession>()
        val resolutions = mutableMapOf<Long, Resolution>()
        var solo = false
        var demo = false
        override suspend fun openSession(session: SafetySession, tripId: Long?): Long {
            val id = sessions.size + 1L
            sessions[id] = StoredSession(id, tripId, session)
            return id
        }
        override suspend fun updateSession(id: Long, session: SafetySession) {
            sessions[id] = sessions.getValue(id).copy(session = session)
        }
        override suspend fun resolveSession(id: Long, session: SafetySession, resolution: Resolution, source: ConfirmSource?, atMs: Long) {
            sessions[id] = sessions.getValue(id).copy(session = session)
            resolutions[id] = resolution
        }
        override suspend fun loadOpenSession() = sessions.values.lastOrNull { it.id !in resolutions }
        override fun loadSolo() = solo
        override fun saveSolo(solo: Boolean) { this.solo = solo }
        override fun loadDemoTimings() = demo
        override fun saveDemoTimings(enabled: Boolean) { demo = enabled }
        override fun saveMonitoringEnabled(enabled: Boolean) = Unit
        var overrides = TestOverrides()
        override fun loadTestOverrides() = overrides
        override fun saveTestOverrides(overrides: TestOverrides) { this.overrides = overrides }
    }

    private class FakeCircle : SafetyCircleGateway {
        val alerts = mutableListOf<SafetySession>()
        val allClears = mutableListOf<Resolution>()
        override suspend fun alertCircle(session: SafetySession, nowMs: Long): CircleDispatch {
            alerts += session; return CircleDispatch(nowMs, 2, 2)
        }
        override suspend fun sendAllClear(session: SafetySession, resolution: Resolution, nowMs: Long): CircleDispatch {
            allClears += resolution; return CircleDispatch(nowMs, 2, 2)
        }
        var drivingAgain = 0
        override suspend fun sendDrivingAgain(session: SafetySession, nowMs: Long): CircleDispatch {
            drivingAgain++; return CircleDispatch(nowMs, 2, 2)
        }
    }

    private class FakeAlerts : DriverAlerts {
        val stages = mutableListOf<SafetyStage?>()
        var askedAfterSolo = 0
        var chimes = 0
        override fun askAfterSolo(session: SafetySession) { askedAfterSolo++ }
        override fun countdownShown(session: SafetySession) { chimes++ }
        override fun render(state: SafetyUiState) {
            val stage = state.session?.stage
            if (stages.lastOrNull() != stage || stages.isEmpty()) stages += stage
        }
    }

    private class FakeWake : WakeHolder {
        var held = 0
        override fun acquire() { held++ }
        override fun release() { held = 0 }
    }

    private class FakeTelemetry : TelemetryLog {
        val types = mutableListOf<String>()
        override suspend fun log(atMs: Long, type: String, detail: String, tripId: Long?, sessionId: Long?) { types += type }
    }

    private val trips = FakeTrips()
    private val store = FakeStore()
    private val circle = FakeCircle()
    private val alerts = FakeAlerts()
    private val wake = FakeWake()
    private val telemetry = FakeTelemetry()
    private val rules = SeifaRules.DEFAULT
    private val stillS = (rules.parking.stillMinutes * 60).toInt()
    private val countdownS = rules.countdown.minutes * 60
    private val alertS = rules.driverAlert.totalSeconds
    private var now = 0L
    private var north = 0.0
    private var steps = 0.0

    private fun coordinator() = SafetyCoordinator(trips, store, alerts, circle, telemetry, wake, clock = { now })

    private fun SafetyCoordinator.run(
        seconds: Int,
        speed: Float,
        activity: MotionActivity = MotionActivity.IN_VEHICLE,
        stepsPerSecond: Double = 0.0
    ) = runBlocking {
        repeat(seconds * 2) {
            now += 500
            north += speed * 0.5
            steps += stepsPerSecond * 0.5
            onSample(
                JourneySample(
                    timestampMs = now,
                    location = LatLng(32.0 + north / 111_195.0, 34.8),
                    accuracyM = 6f,
                    gpsValid = true,
                    speedMps = speed,
                    activity = activity,
                    activityConfidence = 85,
                    engineDriving = speed > 9f,
                    stepCount = steps.toLong()
                )
            )
            if (now % 1000 == 0L) onTick(now)
        }
    }

    /** The driver gets out and walks with the phone. */
    private fun SafetyCoordinator.walk(seconds: Int, speed: Float = 1.4f) = run(seconds, speed, MotionActivity.UNKNOWN, 1.8)

    private fun started(): SafetyCoordinator = coordinator().also { runBlocking { it.startMonitoring() } }

    @Test
    fun `parking with the phone left in the car escalates all the way to the Safety Circle`() {
        val c = started()
        c.run(60, 14f)
        assertEquals(1, trips.started.size)
        c.run(stillS + countdownS + alertS + 30, 0f, MotionActivity.STILL)

        val alerted = circle.alerts.single()
        val expected = alerted.stoppedAtMs + (stillS + countdownS + alertS) * 1000L
        assertTrue(alerted.circleAlertedAtMs!! - expected in 0L..2_000L, "circle at ${(alerted.circleAlertedAtMs!! - alerted.stoppedAtMs) / 1000} s")
        assertNotNull(alerted.vehicle)
        assertEquals(
            listOf(null, SafetyStage.BUFFER, SafetyStage.GENTLE, SafetyStage.URGENT, SafetyStage.FINAL_COUNTDOWN, SafetyStage.CIRCLE_ALERTED),
            alerts.stages
        )
        assertTrue(wake.held > 0)
        assertTrue("CIRCLE_ALERT" in telemetry.types)
    }

    @Test
    fun `walking away starts the countdown at once and alerts when it ends`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        assertNull(c.uiState.value.session, "a standstill shows nothing")
        c.walk(10)
        val session = assertNotNull(c.uiState.value.session)
        assertEquals(SafetyStage.BUFFER, session.stage)
        assertEquals(JourneyPhase.PARKED, c.uiState.value.phase)
        c.walk(20) // 42 m in total: under the distance alert
        c.run(countdownS - 20, 0f, MotionActivity.STILL)
        assertEquals(SafetyStage.GENTLE, c.uiState.value.session?.stage)
        assertTrue("PARKED" in telemetry.types)
    }

    @Test
    fun `the countdown chimes once when it appears on the float, a minute after parking`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertNotNull(c.uiState.value.session)
        assertEquals(0, alerts.chimes, "silent minute")
        c.run(70, 0f, MotionActivity.STILL)
        assertEquals(1, alerts.chimes)
        assertTrue("COUNTDOWN_SHOWN" in telemetry.types)
        c.run(60, 0f, MotionActivity.STILL)
        assertEquals(1, alerts.chimes, "only once")
    }

    @Test
    fun `walking 150 m from the car alerts before the countdown ends`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(140)
        assertEquals(TriggerReason.DISTANCE, c.uiState.value.session?.trigger)
    }

    @Test
    fun `red lights and jams along the way never reach the driver`() {
        val c = started()
        c.run(60, 14f)
        repeat(4) {
            c.run(90, 0f)   // long red light
            c.run(60, 14f)
        }
        repeat(6) {
            c.run(25, 0f, MotionActivity.UNKNOWN)
            c.run(20, 1.8f, MotionActivity.UNKNOWN) // creeping at 6 km/h
        }
        assertEquals(listOf<SafetyStage?>(null), alerts.stages, "no check was ever opened")
        assertTrue(circle.alerts.isEmpty())
        assertTrue(store.sessions.isEmpty())
        assertEquals(1, trips.started.size, "still the same journey")
        assertTrue(trips.ended.isEmpty())
        assertTrue(c.uiState.value.onTrip)
        assertTrue("DRIVE_CONTINUED" in telemetry.types)
    }

    @Test
    fun `stopping briefly and pulling away slowly never fires the distance alert`() {
        val c = started()
        c.run(60, 14f)
        c.run(30, 0f, MotionActivity.UNKNOWN)
        c.run(120, 2.2f, MotionActivity.UNKNOWN) // 260 m at 8 km/h
        assertNull(c.uiState.value.session)
        assertTrue("ALERT_TRIGGERED" !in telemetry.types)
    }

    @Test
    fun `park, walk to the shop, return and drive off - the check closes, the next parking gets a new one`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(40)
        c.walk(40, speed = -1.4f)
        c.run(10, 0f, MotionActivity.STILL)
        assertEquals(SafetyStage.BUFFER, c.uiState.value.session?.stage)
        c.run(30, 14f)
        assertNull(c.uiState.value.session)
        assertEquals(Resolution.DRIVING_RESUMED, store.resolutions.values.single())
        assertEquals(1, trips.started.size, "same journey")
        // Next real parking: a full new check.
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertEquals(SafetyStage.BUFFER, c.uiState.value.session?.stage)
        assertEquals(2, store.sessions.size)
    }

    @Test
    fun `driving off after the circle was alerted tells them moving, not confirmed - never all-clear`() {
        val c = started()
        c.run(60, 14f)
        c.run(stillS + countdownS + alertS + 30, 0f, MotionActivity.STILL)
        assertEquals(SafetyStage.CIRCLE_ALERTED, c.uiState.value.session?.stage)
        c.run(30, 14f)
        assertEquals(1, circle.drivingAgain)
        assertTrue(circle.allClears.isEmpty())
        assertNull(c.uiState.value.session)
        assertEquals(JourneyPhase.DRIVING, c.uiState.value.phase)
    }

    @Test
    fun `confirming from the floating button during the countdown ends the journey quietly`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertTrue(runBlocking { c.confirmAllClear(ConfirmSource.FLOATING_BUTTON) })
        assertNull(c.uiState.value.session)
        assertEquals(JourneyPhase.IDLE, c.uiState.value.phase)
        assertEquals(1, trips.ended.size)
        c.run(600, 0f, MotionActivity.STILL)
        assertTrue(circle.alerts.isEmpty())
    }

    @Test
    fun `Close on the button while stopped ends the trip as confirmed, with no countdown`() {
        val c = started()
        c.run(60, 14f)
        c.run(20, 0f, MotionActivity.STILL)
        assertEquals(JourneyPhase.STOPPED, c.uiState.value.phase)
        assertNull(c.uiState.value.session)
        assertTrue(runBlocking { c.closeAtStop() })
        assertNull(c.uiState.value.session)
        assertEquals(JourneyPhase.IDLE, c.uiState.value.phase)
        assertEquals(1, trips.ended.size)
        assertEquals(Resolution.CONFIRMED_BEFORE_ALERT, store.resolutions.values.single(), "recorded as confirmed")
        assertTrue("CLOSE_REFUSED" !in telemetry.types)
        // Standing on afterwards never brings a countdown or an alert.
        c.run(900, 0f, MotionActivity.STILL)
        assertNull(c.uiState.value.session)
        assertTrue(circle.alerts.isEmpty())
        // The next drive is a new, protected trip.
        c.run(60, 14f)
        assertEquals(JourneyPhase.DRIVING, c.uiState.value.phase)
        assertEquals(2, trips.started.size)
    }

    @Test
    fun `Close is refused once the car is driving again`() {
        val c = started()
        c.run(60, 14f)
        assertFalse(runBlocking { c.closeAtStop() })
        assertEquals(JourneyPhase.DRIVING, c.uiState.value.phase)
        assertTrue(store.resolutions.isEmpty())
    }

    @Test
    fun `Close after parking was confirmed meanwhile simply confirms that check`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertNotNull(c.uiState.value.session)
        assertTrue(runBlocking { c.closeAtStop() })
        assertNull(c.uiState.value.session)
        assertEquals(Resolution.CONFIRMED_BEFORE_ALERT, store.resolutions.values.single())
    }

    @Test
    fun `switching monitoring off is refused while a check is open`() {
        val c = started()
        c.run(60, 14f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertFalse(runBlocking { c.stopMonitoring() })
        assertTrue(c.uiState.value.monitoring)
        assertNotNull(c.uiState.value.session, "the check is still open")
        c.run(countdownS + 5, 0f, MotionActivity.STILL)
        assertFalse(runBlocking { c.stopMonitoring() })
    }

    @Test
    fun `a restart in the middle of a check carries on from the stored session`() {
        val first = started()
        first.run(60, 14f)
        first.run(15, 0f, MotionActivity.STILL)
        first.walk(10)
        val stoppedAt = assertNotNull(first.uiState.value.session).stoppedAtMs

        val second = started()
        assertEquals(stoppedAt, second.uiState.value.session?.stoppedAtMs)
        assertEquals(JourneyPhase.PARKED, second.uiState.value.phase)
        second.run(countdownS + alertS + 30, 0f, MotionActivity.STILL)
        assertEquals(1, circle.alerts.size)
    }

    @Test
    fun `a solo trip ends without any alert, shows no check countdown, and the next trip is protected`() {
        val c = started()
        c.run(60, 14f)
        assertTrue(runBlocking { c.setSolo(true) })
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        // Closed as soon as walking confirmed the parking: no extra wait.
        assertNull(c.uiState.value.session)
        assertEquals(Resolution.SOLO_JOURNEY_ENDED, store.resolutions.values.single())
        assertEquals(1, alerts.askedAfterSolo)
        c.run(countdownS + 10, 0f, MotionActivity.STILL)
        assertTrue(circle.alerts.isEmpty())
        assertEquals(1, store.resolutions.size)
        c.run(30, 14f)
        assertFalse(c.uiState.value.solo)
    }

    @Test
    fun `a deactivated trip that stops without walking closes after the regular 5 still minutes`() {
        val c = started()
        c.run(60, 14f)
        assertTrue(runBlocking { c.setSolo(true) })
        val stillS = (rules.parking.stillMinutes * 60).toInt()
        c.run(stillS - 30, 0f, MotionActivity.STILL)
        assertTrue(store.resolutions.isEmpty(), "not before 5 still minutes")
        c.run(60, 0f, MotionActivity.STILL)
        assertEquals(Resolution.SOLO_JOURNEY_ENDED, store.resolutions.values.single())
        assertNull(c.uiState.value.session)
        assertTrue(circle.alerts.isEmpty())
    }

    @Test
    fun `a child joining after a solo trip reopens the check for that parking`() {
        val c = started()
        c.run(60, 14f)
        assertTrue(runBlocking { c.setSolo(true) })
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        c.run(countdownS + 10, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.childJoinedAfterSolo() })
        val reopened = assertNotNull(c.uiState.value.session)
        assertFalse(reopened.solo)
        assertEquals(SafetyStage.BUFFER, reopened.stage)
        c.run(15, 0f, MotionActivity.STILL)
        assertEquals(SafetyStage.GENTLE, c.uiState.value.session?.stage)
        assertFalse(runBlocking { c.childJoinedAfterSolo() }, "only once")
    }

    @Test
    fun `the after-solo question expires`() {
        val c = started()
        c.run(60, 14f)
        assertTrue(runBlocking { c.setSolo(true) })
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        c.run(countdownS + 10, 0f, MotionActivity.STILL)
        now += rules.solo.afterTripQuestionMinutes * 60_000L + 1_000L
        assertFalse(runBlocking { c.childJoinedAfterSolo() })
        assertNull(c.uiState.value.session)
    }

    @Test
    fun `manual activation protects a trip that automatic detection would have missed`() {
        val c = started()
        c.run(5, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.activateManually() })
        assertEquals(JourneyPhase.DRIVING, c.uiState.value.phase)
        assertEquals(1, trips.started.size)
        c.run(60, 0f, MotionActivity.STILL)   // still parked after tapping
        assertNull(c.uiState.value.session)
        c.run(30, 6f)
        c.run(15, 0f, MotionActivity.STILL)
        c.walk(10)
        assertEquals(SafetyStage.BUFFER, c.uiState.value.session?.stage)
    }

    @Test
    fun `deactivating an activation the car never moved for goes back to protected, not deactivated`() {
        val c = started()
        c.run(5, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.activateManually() })
        c.run(10, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.setSolo(true) })
        assertEquals(JourneyPhase.IDLE, c.uiState.value.phase)
        assertFalse(c.uiState.value.solo)
        c.run(40, 15f)
        assertEquals(JourneyPhase.DRIVING, c.uiState.value.phase)
    }

    @Test
    fun `manual activation does nothing while Seifa is off`() {
        val c = coordinator()
        assertFalse(runBlocking { c.activateManually() })
        assertEquals(JourneyPhase.IDLE, c.uiState.value.phase)
    }

    @Test
    fun `testing settings change the still time, the countdown and the alert steps from the next journey`() {
        val c = coordinator()
        runBlocking {
            c.startMonitoring()
            c.setTestOverrides(TestOverrides(stillMs = 60_000L, bufferMs = 120_000L, walkAwayDistanceM = 50f, gentleMs = 30_000L, urgentMs = 30_000L, finalMs = 15_000L))
        }
        val r = c.uiState.value.config
        assertEquals(1f, r.parking.stillMinutes)
        assertEquals(2, r.countdown.minutes)
        assertEquals(50f, r.countdown.distanceAlertM)
        assertEquals(75, r.driverAlert.totalSeconds)
        c.run(60, 14f)
        c.run(60 + 120 + 75 + 20, 0f, MotionActivity.STILL)
        val alerted = circle.alerts.single()
        assertTrue(alerted.circleAlertedAtMs!! - alerted.stoppedAtMs in 255_000L..258_000L)
        runBlocking { c.confirmAllClear(ConfirmSource.APP); c.setTestOverrides(TestOverrides()) }
        assertEquals(SeifaRules.DEFAULT, c.uiState.value.config)
    }

    @Test
    fun `confirming after the Safety Circle was alerted ends the check and tells the circle`() {
        val c = started()
        c.run(60, 14f)
        c.run(stillS + countdownS + alertS + 30, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.confirmAllClear(ConfirmSource.FLOATING_BUTTON) })
        assertNull(c.uiState.value.session)
        assertEquals(Resolution.CONFIRMED_AFTER_CIRCLE, circle.allClears.single())
    }

    @Test
    fun `test alerts start at the first alert, keep the location and run through to the circle`() {
        val c = started()
        c.run(5, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { c.startTestAlert() })
        val session = assertNotNull(c.uiState.value.session)
        assertEquals(SafetyStage.GENTLE, session.stage)
        assertTrue(session.isTest)
        assertFalse(runBlocking { c.startTestAlert() }, "only one check at a time")
        c.run(alertS + 20, 0f, MotionActivity.STILL)
        val alerted = circle.alerts.single()
        assertTrue(alerted.isTest)
        assertTrue(CircleMessages().alert(DriverProfile("Rachel", ""), alerted).startsWith("*** SEIFA TEST"))
        assertTrue(runBlocking { c.confirmAllClear(ConfirmSource.APP) })
        assertTrue(trips.ended.isEmpty(), "a test never ends a real journey")
    }

    @Test
    fun `a check closed elsewhere is dropped when the app resyncs`() {
        val shown = started()
        shown.run(5, 0f, MotionActivity.STILL)
        assertTrue(runBlocking { shown.startTestAlert() })
        val other = started()
        assertTrue(runBlocking { other.confirmAllClear(ConfirmSource.ALERT_SCREEN) })
        assertNotNull(shown.uiState.value.session, "stale until resync")
        runBlocking { shown.resync() }
        assertNull(shown.uiState.value.session)
    }
}
