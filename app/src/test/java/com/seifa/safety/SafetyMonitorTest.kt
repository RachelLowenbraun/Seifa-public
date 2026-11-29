package com.seifa.safety

import com.seifa.journey.JourneyEvent
import com.seifa.journey.ResumeReason
import com.seifa.journey.StartSignal
import com.seifa.journey.StopSignal
import com.seifa.journey.VehicleFix
import com.seifa.location.LatLng
import com.seifa.rules.AlertStep
import com.seifa.rules.SeifaRules
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafetyMonitorTest {

    private val rules = SeifaRules.DEFAULT
    private val countdownMs = rules.countdown.minutes * 60_000L
    private val gentleMs = rules.driverAlert.gentleSeconds * 1000L
    private val alertMs = rules.driverAlert.totalSeconds * 1000L
    private val car = VehicleFix(LatLng(32.0, 34.8), 5f, 0L, 20)

    private fun monitor() = SafetyMonitor(rules)

    /** Parking confirmed at [at] for a car that came to rest at [stoppedAt]. */
    private fun park(m: SafetyMonitor, at: Long = 30_000L, stoppedAt: Long = 0L, signal: StopSignal = StopSignal.WALKING_DETECTED) =
        m.onJourneyEvent(JourneyEvent.Parked(at, stoppedAt, car, signal))

    private fun tickRange(m: SafetyMonitor, from: Long, to: Long): List<SafetyOutput> {
        val out = mutableListOf<SafetyOutput>()
        var t = from
        while (t <= to) { out += m.onTick(t); t += 1_000L }
        return out
    }

    private fun driverAt(m: SafetyMonitor, t: Long, meters: Float, walking: Boolean = true, accuracy: Float = 8f) =
        m.onJourneyEvent(JourneyEvent.DriverPosition(t, LatLng(32.0, 34.8), accuracy, meters, onFoot = walking, walking = walking))

    @Test
    fun `decided timings - 4 minute countdown then a 3_5 minute driver alert`() {
        assertEquals(4, rules.countdown.minutes)
        assertEquals(3, rules.countdown.visibleMinutes)
        assertEquals(5f, rules.parking.stillMinutes)
        assertEquals(90, rules.driverAlert.gentleSeconds)   // blue screen, Bell A
        assertEquals(60, rules.driverAlert.urgentSeconds)   // blue screen, ring every 10 s
        assertEquals(60, rules.driverAlert.finalSeconds)    // red screen, ring every 5 s
        assertEquals(10, rules.driverAlert.urgentRingEverySeconds)
        assertEquals(5, rules.driverAlert.finalRingEverySeconds)
        assertEquals(AlertStep.GENTLE, rules.driverAlert.fullScreenFrom)
        assertEquals(150f, rules.countdown.distanceAlertM)
        assertEquals(7.5f, rules.minutesFromParkedToCircle)
    }

    @Test
    fun `an undecided stop never opens a check`() {
        val m = monitor()
        assertTrue(m.onJourneyEvent(JourneyEvent.StopCandidate(8_000L, 0L)).isEmpty())
        assertTrue(tickRange(m, 8_000L, 600_000L).isEmpty())
        assertTrue(m.onJourneyEvent(JourneyEvent.DriveContinued(601_000L, 601_000L, ResumeReason.SPEED)).isEmpty())
        assertNull(m.session)
    }

    @Test
    fun `parking starts the countdown, counted from when parking was confirmed`() {
        val m = monitor()
        val started = assertIs<SafetyOutput.SessionStarted>(park(m, at = 30_000L).single())
        assertEquals(SafetyStage.BUFFER, started.session.stage)
        assertEquals(30_000L + countdownMs, started.session.stageEndsAtMs)
        // Only the chime when the countdown appears; nothing else until it ends.
        assertTrue(tickRange(m, 30_000L, 30_000L + countdownMs - 1_000L).all { it is SafetyOutput.CountdownShown })
    }

    @Test
    fun `after standing still, 1 minute is silent, then the last 3 minutes of the countdown are shown`() {
        assertEquals(3, rules.countdown.visibleMinutes)
        val m = monitor()
        park(m, at = 30_000L, signal = StopSignal.STATIONARY)
        val s = m.session!!
        assertTrue(s.countdownHidden(30_000L, rules), "silent from the moment of parking")
        val quietMs = countdownMs - 3 * 60_000L
        assertEquals(60_000L, quietMs)
        assertTrue(s.countdownHidden(30_000L + quietMs - 1_000L, rules), "still silent just before the last 3 minutes")
        assertTrue(!s.countdownHidden(30_000L + quietMs + 1_000L, rules), "visible for the last 3 minutes")
        // The first alert: when the countdown ends.
        assertEquals(30_000L + countdownMs, s.stageEndsAtMs)
    }

    @Test
    fun `after walking away, the countdown is also quiet until the last 3 minutes`() {
        val m = monitor()
        park(m, at = 30_000L, signal = StopSignal.WALKING_DETECTED)
        val s = m.session!!
        val quietMs = countdownMs - rules.countdown.visibleMinutes * 60_000L
        assertTrue(s.countdownHidden(30_000L, rules), "silent from the moment of parking")
        assertTrue(!s.countdownHidden(30_000L + quietMs + 1_000L, rules), "visible for the last 3 minutes")
    }

    @Test
    fun `one chime when the countdown appears, after the silent minute, and only once`() {
        val m = monitor()
        val atPark = park(m, at = 30_000L, signal = StopSignal.STATIONARY)
        assertTrue(atPark.none { it is SafetyOutput.CountdownShown }, "no chime in the silent minute")
        val quietMs = countdownMs - rules.countdown.visibleMinutes * 60_000L
        assertTrue(tickRange(m, 30_000L, 30_000L + quietMs - 1_000L).isEmpty())
        val chimes = tickRange(m, 30_000L + quietMs, 30_000L + countdownMs - 1_000L).filterIsInstance<SafetyOutput.CountdownShown>()
        assertEquals(1, chimes.size)
        assertEquals(30_000L + quietMs, chimes.single().atMs, "the moment 3:00 appears")
    }

    @Test
    fun `no countdown chime for a deactivated trip, after a restart, or when switched off`() {
        val solo = monitor()
        solo.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        solo.setSolo(true, 1_000L)
        val out = park(solo, at = 30_000L) + tickRange(solo, 30_000L, 30_000L + countdownMs)
        assertTrue(out.none { it is SafetyOutput.CountdownShown })

        val first = monitor()
        park(first, at = 30_000L)
        val restarted = monitor()
        restarted.restore(first.session, soloActive = false)
        assertTrue(tickRange(restarted, 30_000L, 30_000L + countdownMs - 1_000L).none { it is SafetyOutput.CountdownShown })

        val quiet = SafetyMonitor(rules.copy(countdown = rules.countdown.copy(chimeWhenShown = false)))
        park(quiet, at = 30_000L)
        assertTrue(tickRange(quiet, 30_000L, 30_000L + countdownMs - 1_000L).none { it is SafetyOutput.CountdownShown })
    }

    @Test
    fun `unconfirmed parking escalates gentle, urgent, final, then the circle`() {
        val m = monitor()
        park(m)
        val out = tickRange(m, 30_000L, 30_000L + countdownMs + alertMs + 2_000L)
        assertEquals(TriggerReason.TIME, out.filterIsInstance<SafetyOutput.AlertTriggered>().single().reason)
        assertEquals(
            listOf(SafetyStage.GENTLE, SafetyStage.URGENT, SafetyStage.FINAL_COUNTDOWN, SafetyStage.CIRCLE_ALERTED),
            out.filterIsInstance<SafetyOutput.StageChanged>().map { it.to }
        )
        val circle = out.filterIsInstance<SafetyOutput.CircleAlertRequired>().single()
        assertEquals(30_000L + countdownMs + alertMs, circle.atMs)
    }

    @Test
    fun `walking 150 m from the car ends the countdown early`() {
        val m = monitor()
        park(m)
        assertTrue(driverAt(m, 40_000L, 200f).isEmpty())
        assertTrue(driverAt(m, 41_000L, 200f).isEmpty())
        val out = driverAt(m, 42_000L, 200f)
        assertEquals(TriggerReason.DISTANCE, assertIs<SafetyOutput.AlertTriggered>(out.first()).reason)
        assertEquals(42_000L + gentleMs, m.session?.stageEndsAtMs)
    }

    @Test
    fun `a car pulling away is far from the stop point but not walking - no distance alert`() {
        val m = monitor()
        park(m, signal = StopSignal.STATIONARY)
        repeat(20) { assertTrue(driverAt(m, 40_000L + it * 1_000L, 300f, walking = false).isEmpty()) }
        assertEquals(SafetyStage.BUFFER, m.session?.stage)
    }

    @Test
    fun `a single GPS jump does not trigger the distance alert`() {
        val m = monitor()
        park(m)
        driverAt(m, 40_000L, 400f)
        driverAt(m, 41_000L, 5f)
        driverAt(m, 42_000L, 400f)
        assertEquals(SafetyStage.BUFFER, m.session?.stage)
    }

    @Test
    fun `confirming during the countdown closes the check quietly`() {
        val m = monitor()
        park(m)
        val out = m.confirmAllClear(60_000L, ConfirmSource.FLOATING_BUTTON)
        assertEquals(Resolution.CONFIRMED_BEFORE_ALERT, assertIs<SafetyOutput.Resolved>(out.single()).resolution)
        assertNull(m.session)
    }

    @Test
    fun `confirming after the circle was alerted sends them an all-clear`() {
        val m = monitor()
        park(m)
        tickRange(m, 30_000L, 30_000L + countdownMs + alertMs + 5_000L)
        val out = m.confirmAllClear(30_000L + countdownMs + alertMs + 60_000L, ConfirmSource.ALERT_SCREEN)
        assertEquals(Resolution.CONFIRMED_AFTER_CIRCLE, assertIs<SafetyOutput.Resolved>(out[0]).resolution)
        assertIs<SafetyOutput.CircleAllClearRequired>(out[1])
    }

    // ==================== the car drives off unconfirmed ====================

    @Test
    fun `same car drives off during the countdown - the check closes silently`() {
        val m = monitor()
        park(m)
        val out = m.onJourneyEvent(JourneyEvent.DrivingResumed(90_000L, 90_000L, ResumeReason.SPEED))
        assertEquals(Resolution.DRIVING_RESUMED, assertIs<SafetyOutput.Resolved>(out.single()).resolution)
        assertNull(m.session)
    }

    @Test
    fun `same car drives off during the alerts - the check closes and the next parking gets a new one`() {
        val m = monitor()
        park(m)
        tickRange(m, 30_000L, 30_000L + countdownMs + 5_000L)
        assertEquals(SafetyStage.GENTLE, m.session?.stage)
        val t = 30_000L + countdownMs + 10_000L
        val out = m.onJourneyEvent(JourneyEvent.DrivingResumed(t, t, ResumeReason.SPEED))
        assertIs<SafetyOutput.Resolved>(out.single())
        // Nothing follows the driver to the next red light...
        assertTrue(tickRange(m, t, t + 600_000L).isEmpty())
        // ...and the next confirmed parking starts a full new countdown.
        val again = park(m, at = t + 700_000L, stoppedAt = t + 690_000L)
        assertEquals(SafetyStage.BUFFER, assertIs<SafetyOutput.SessionStarted>(again.single()).session.stage)
    }

    @Test
    fun `same car drives off after the circle was alerted - they hear moving, not confirmed, never all-clear`() {
        val m = monitor()
        park(m)
        tickRange(m, 30_000L, 30_000L + countdownMs + alertMs + 5_000L)
        val out = m.onJourneyEvent(JourneyEvent.DrivingResumed(900_000L, 900_000L, ResumeReason.SPEED))
        assertIs<SafetyOutput.DrivingAgainUnconfirmed>(out[0])
        assertIs<SafetyOutput.Resolved>(out[1])
        assertTrue(out.none { it is SafetyOutput.CircleAllClearRequired })
        assertNull(m.session)
    }

    @Test
    fun `driving off in another vehicle starts the alerts instead of closing the check`() {
        val m = monitor()
        park(m)
        val out = m.onJourneyEvent(
            JourneyEvent.DrivingResumed(90_000L, 90_000L, ResumeReason.SPEED, otherVehicle = true, startDistanceFromVehicleM = 160f)
        )
        assertEquals(TriggerReason.OTHER_VEHICLE, assertIs<SafetyOutput.AlertTriggered>(out.first()).reason)
        assertEquals(SafetyStage.GENTLE, m.session?.stage)
    }

    @Test
    fun `driving off in another vehicle while already alerting keeps escalating`() {
        val m = monitor()
        park(m)
        tickRange(m, 30_000L, 30_000L + countdownMs + 1_000L)
        val out = m.onJourneyEvent(
            JourneyEvent.DrivingResumed(30_000L + countdownMs + 2_000L, 0L, ResumeReason.SPEED, otherVehicle = true, startDistanceFromVehicleM = 300f)
        )
        assertTrue(out.isEmpty())
        assertEquals(SafetyStage.GENTLE, m.session?.stage)
    }

    // ==================== Solo Drive ====================

    @Test
    fun `a deactivated trip closes as soon as parking is confirmed, with no alerts, and asks whether a child joined`() {
        val m = monitor()
        m.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        m.setSolo(true, 1_000L)
        val out = park(m, at = 30_000L)
        assertEquals(Resolution.SOLO_JOURNEY_ENDED, out.filterIsInstance<SafetyOutput.Resolved>().single().resolution)
        assertEquals(30_000L, out.filterIsInstance<SafetyOutput.Resolved>().single().atMs, "no extra wait")
        assertIs<SafetyOutput.SoloTripEnded>(out.last())
        assertTrue(out.none { it is SafetyOutput.StageChanged || it is SafetyOutput.AlertTriggered })
        assertNull(m.session)
        assertTrue(tickRange(m, 30_000L, 30_000L + countdownMs + 60_000L).isEmpty())
    }

    @Test
    fun `a deactivated trip can be set to wait the countdown before closing, as up to 0_2_5`() {
        val waiting = rules.copy(solo = rules.solo.copy(closesAtParking = false))
        val m = SafetyMonitor(waiting)
        m.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        m.setSolo(true, 1_000L)
        park(m, at = 30_000L)
        assertEquals(true, m.session?.solo, "still open during the countdown")
        val out = tickRange(m, 30_000L, 30_000L + countdownMs + 60_000L)
        assertEquals(Resolution.SOLO_JOURNEY_ENDED, assertIs<SafetyOutput.Resolved>(out.first()).resolution)
        assertIs<SafetyOutput.SoloTripEnded>(out.last())
    }

    @Test
    fun `a false park in traffic closes a deactivated trip, and the drive that follows is protected`() {
        val m = monitor()
        m.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        m.setSolo(true, 1_000L)
        val out = park(m, signal = StopSignal.STATIONARY)
        assertEquals(Resolution.SOLO_JOURNEY_ENDED, out.filterIsInstance<SafetyOutput.Resolved>().single().resolution)
        assertNull(m.session)
        // The closed trip is over; moving again is a new trip, protected as usual.
        m.onJourneyEvent(JourneyEvent.DriveStarted(60_000L, null, StartSignal.MOTION_FUSION))
        assertTrue(!m.soloActive, "the next trip is protected")
    }

    @Test
    fun `yes to the after-solo question opens a normal check for that parking`() {
        val m = monitor()
        m.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        m.setSolo(true, 1_000L)
        val asked = assertIs<SafetyOutput.SoloTripEnded>(park(m, at = 30_000L).last())
        // Answered a minute after parking: the countdown still ends 5 minutes after parking.
        val soon = 30_000L + 60_000L
        assertIs<SafetyOutput.SessionStarted>(m.reopenAfterSolo(soon, asked.session)[1])
        val s = assertNotNull(m.session)
        assertEquals(false, s.solo)
        assertEquals(false, m.soloActive)
        assertEquals(30_000L + countdownMs, s.stageEndsAtMs)

        // Answered after the countdown would have ended: a short moment on screen first.
        val n = monitor()
        n.onJourneyEvent(JourneyEvent.DriveStarted(0L, null, StartSignal.MOTION_FUSION))
        n.setSolo(true, 1_000L)
        val asked2 = assertIs<SafetyOutput.SoloTripEnded>(park(n, at = 30_000L).last())
        val late = 30_000L + countdownMs + 30_000L
        n.reopenAfterSolo(late, asked2.session)
        assertEquals(late + rules.driverAlert.minStepVisibleSeconds * 1000L, n.session?.stageEndsAtMs)
    }

    @Test
    fun `solo switched on during the countdown closes the check, but not once alerts started`() {
        val m = monitor()
        park(m)
        val out = m.setSolo(true, 40_000L)
        assertEquals(Resolution.SOLO_DRIVE, assertIs<SafetyOutput.Resolved>(out[1]).resolution)

        val n = monitor()
        park(n)
        tickRange(n, 30_000L, 30_000L + countdownMs + 1_000L)
        assertTrue(n.setSolo(true, 30_000L + countdownMs + 2_000L).isEmpty())
        assertEquals(SafetyStage.GENTLE, n.session?.stage)
    }

    @Test
    fun `every new journey starts protected again`() {
        val m = monitor()
        m.setSolo(true, 0L)
        val out = m.onJourneyEvent(JourneyEvent.DriveStarted(100_000L, null, StartSignal.MOTION_FUSION))
        assertEquals(false, assertIs<SafetyOutput.SoloChanged>(out.single()).solo)
    }

    // ==================== misc ====================

    @Test
    fun `test alerts start at the first alert`() {
        val m = monitor()
        val out = m.startTest(1_000L, car)
        assertIs<SafetyOutput.SessionStarted>(out[0])
        assertEquals(SafetyStage.GENTLE, m.session?.stage)
        assertTrue(m.session!!.isTest)
    }

    @Test
    fun `a restored check that is long overdue still shows each stage briefly`() {
        val m = monitor()
        val overdue = SafetySession(0L, 30_000L, StopSignal.STATIONARY, car, false, SafetyStage.BUFFER, 30_000L + countdownMs)
        m.restore(overdue, soloActive = false)
        val now = 30_000L + countdownMs + 600_000L
        val out = m.onTick(now)
        assertEquals(SafetyStage.GENTLE, m.session?.stage)
        assertTrue(out.none { it is SafetyOutput.CircleAlertRequired })
        assertEquals(now + rules.driverAlert.minStepVisibleSeconds * 1000L, m.session?.stageEndsAtMs)
    }

    @Test
    fun `rules cannot change while a check is open`() {
        val m = monitor()
        park(m)
        assertEquals(false, m.updateRules(SeifaRules.demo()))
        m.confirmAllClear(40_000L, ConfirmSource.APP)
        assertTrue(m.updateRules(SeifaRules.demo()))
    }

    @Test
    fun `refined vehicle position is carried into the session`() {
        val m = monitor()
        park(m)
        val better = VehicleFix(LatLng(32.00001, 34.8), 3f, 20_000L, 40)
        val out = m.onJourneyEvent(JourneyEvent.VehicleLocationRefined(40_000L, better))
        assertEquals(better, assertIs<SafetyOutput.SessionUpdated>(out.single()).session.vehicle)
    }
}
