package com.seifa.journey

import com.seifa.location.LatLng
import com.seifa.rules.SeifaRules
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val METERS_PER_DEG_LAT = 111_195.0

/**
 * Replays drives through [JourneyTracker]: DRIVING, STOPPED (undecided),
 * PARKED (confirmed). Each test is one of the situations in the
 * stabilization plan's test scripts.
 */
class JourneyTrackerTest {

    private val rules = SeifaRules.DEFAULT
    private val stillSeconds = (rules.parking.stillMinutes * 60).toDouble()

    /** Simulates a phone moving north along a straight line. */
    private class Sim(val tracker: JourneyTracker = JourneyTracker()) {
        var t = 0L
        var northM = 0.0
        val events = mutableListOf<JourneyEvent>()
        var walkingTransitionAtMs: Long? = null
        /** Hardware step total; null = the phone can't give a fresh total. */
        var steps: Double? = 0.0
        /** The unconfirmed step total; null = no step sensor. */
        var rawSteps: Double? = null

        fun at(meters: Double) = LatLng(32.0 + meters / METERS_PER_DEG_LAT, 34.8)

        fun run(
            seconds: Double,
            speed: Float,
            activity: MotionActivity = MotionActivity.IN_VEHICLE,
            confidence: Int = 80,
            engine: Boolean = speed > 9f,
            gps: Boolean = true,
            accuracy: Float = 8f,
            stepsPerSecond: Double = 0.0
        ) {
            repeat((seconds * 2).toInt()) {
                t += 500
                northM += speed * 0.5
                steps = steps?.plus(stepsPerSecond * 0.5)
                rawSteps = rawSteps?.plus(stepsPerSecond * 0.5)
                events += tracker.onSample(
                    JourneySample(
                        timestampMs = t,
                        location = if (gps) at(northM) else null,
                        accuracyM = if (gps) accuracy else null,
                        gpsValid = gps,
                        speedMps = if (gps) speed else null,
                        activity = activity,
                        activityConfidence = confidence,
                        engineDriving = engine,
                        walkingTransitionAtMs = walkingTransitionAtMs,
                        stepCount = steps?.toLong(),
                        stepTotalRaw = rawSteps?.toLong()
                    )
                )
            }
        }

        fun drive(seconds: Double, speed: Float = 14f) = run(seconds, speed)
        fun stand(seconds: Double, activity: MotionActivity = MotionActivity.STILL) = run(seconds, 0f, activity, engine = false)
        /** Walking with the phone: steps counted, Google unsure (the hard case). */
        fun walk(seconds: Double, speed: Float = 1.4f, activity: MotionActivity = MotionActivity.UNKNOWN) =
            run(seconds, speed, activity, if (activity == MotionActivity.ON_FOOT) 85 else 0, engine = false, stepsPerSecond = 1.8)

        inline fun <reified T : JourneyEvent> all() = events.filterIsInstance<T>()
        val phase get() = tracker.phase
    }

    // ==================== trip start ====================

    @Test
    fun `driving speed starts a trip`() {
        val sim = Sim()
        sim.run(12.0, 8f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(StartSignal.FAST_SPEED, sim.all<JourneyEvent.DriveStarted>().single().signal)
    }

    @Test
    fun `the motion engine's verdict starts a trip`() {
        val sim = Sim()
        sim.drive(3.0)
        assertEquals(StartSignal.MOTION_FUSION, sim.all<JourneyEvent.DriveStarted>().single().signal)
    }

    @Test
    fun `a phone switched on mid-drive starts within seconds`() {
        val sim = Sim()
        sim.run(5.5, 8f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `slow driving at 9 km per h with no steps starts a trip`() {
        val sim = Sim()
        sim.run(15.0, 2.5f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(JourneyPhase.IDLE, sim.phase, "not before the hold time and distance")
        sim.run(15.0, 2.5f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(StartSignal.SLOW_SPEED, sim.all<JourneyEvent.DriveStarted>().single().signal)
    }

    @Test
    fun `jogging at the same speed takes steps and never starts a trip`() {
        val sim = Sim()
        sim.run(180.0, 2.8f, MotionActivity.UNKNOWN, 0, engine = false, stepsPerSecond = 2.8)
        assertTrue(sim.events.isEmpty())
    }

    @Test
    fun `slow movement with steps unknown needs Google to say in vehicle`() {
        val unsure = Sim().apply { steps = null }
        unsure.run(120.0, 2.5f, MotionActivity.UNKNOWN, 0, engine = false)
        assertTrue(unsure.events.isEmpty(), "unknown steps are never treated as no steps")

        val inCar = Sim().apply { steps = null }
        inCar.run(40.0, 2.5f, MotionActivity.IN_VEHICLE, 70, engine = false)
        assertEquals(StartSignal.SLOW_SPEED, inCar.all<JourneyEvent.DriveStarted>().single().signal)
    }

    @Test
    fun `walking 300 m with the screen off - steps stale - never starts a trip`() {
        // The failure behind "trips start when I'm not driving": steps not delivered.
        val sim = Sim().apply { steps = null }
        sim.run(240.0, 1.4f, MotionActivity.UNKNOWN, 0, engine = false)
        assertTrue(sim.events.isEmpty())
    }

    @Test
    fun `walking with steps and Google unsure never starts a trip`() {
        val sim = Sim()
        sim.walk(300.0)
        assertTrue(sim.events.isEmpty())
    }

    @Test
    fun `a crawl needs Google in vehicle - no steps alone is not enough`() {
        val noGoogle = Sim()
        noGoogle.run(300.0, 0.5f, MotionActivity.STILL, 70, engine = false)
        assertTrue(noGoogle.events.isEmpty())

        val withGoogle = Sim()
        withGoogle.run(300.0, 0.5f, MotionActivity.IN_VEHICLE, 70, engine = false)
        assertEquals(StartSignal.CRAWL, withGoogle.all<JourneyEvent.DriveStarted>().single().signal)
    }

    @Test
    fun `cycling never starts a trip`() {
        val sim = Sim()
        sim.run(120.0, 6f, MotionActivity.ON_BICYCLE, 80, engine = false)
        assertTrue(sim.events.isEmpty())
    }

    // ==================== stopped (undecided) ====================

    @Test
    fun `a standstill is only a stop candidate - nothing is parked`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(20.0)
        assertEquals(JourneyPhase.STOPPED, sim.phase)
        assertEquals(1, sim.all<JourneyEvent.StopCandidate>().size)
        assertTrue(sim.all<JourneyEvent.Parked>().isEmpty())
    }

    @Test
    fun `a two minute red light then driving on is one drive with no parking`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(120.0)
        sim.drive(30.0)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
        assertTrue(sim.all<JourneyEvent.Parked>().isEmpty())
        assertEquals(1, sim.all<JourneyEvent.DriveContinued>().size)
        assertEquals(1, sim.all<JourneyEvent.DriveStarted>().size, "still the same trip")
    }

    @Test
    fun `stop and go crawl for five minutes stays one drive`() {
        val sim = Sim()
        sim.drive(30.0)
        repeat(10) {
            sim.stand(20.0, MotionActivity.UNKNOWN)
            sim.run(15.0, 1.6f, MotionActivity.UNKNOWN, 0, engine = false) // ~6 km/h creep, Google unsure
        }
        assertTrue(sim.all<JourneyEvent.Parked>().isEmpty(), "never parked in a jam")
        assertTrue(sim.all<JourneyEvent.DriveContinued>().size >= 5)
        assertEquals(1, sim.all<JourneyEvent.DriveStarted>().size)
    }

    @Test
    fun `pulling away slowly after 30 seconds continues the drive`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(30.0)
        sim.run(20.0, 2.2f, MotionActivity.UNKNOWN, 0, engine = false) // 8 km/h
        assertEquals(JourneyPhase.DRIVING, sim.phase)
        assertEquals(ResumeReason.VEHICLE_MOVED_NO_STEPS, sim.all<JourneyEvent.DriveContinued>().single().reason)
    }

    // ==================== parked ====================

    @Test
    fun `walking away parks the car within seconds`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(15.0)
        val before = sim.t
        sim.walk(10.0)
        val parked = sim.all<JourneyEvent.Parked>().single()
        assertEquals(StopSignal.WALKING_DETECTED, parked.signal)
        assertTrue(parked.atMs - before <= 8_000L, "parked ${parked.atMs - before} ms after walking began")
        assertNotNull(parked.vehicle)
        assertTrue(GeoMath.distanceMeters(parked.vehicle!!.location, sim.at(30 * 14.0)) < 5.0, "car position is where it stood")
    }

    @Test
    fun `steps the phone can't confirm as current still prove walking`() {
        // Rachel's phone, 16 Nov: steps were never "confirmed", Google said nothing.
        val sim = Sim()
        sim.steps = null
        sim.rawSteps = 500.0
        sim.drive(60.0)
        sim.stand(10.0)
        assertEquals(JourneyPhase.STOPPED, sim.phase)
        sim.walk(8.0) // about 14 steps, 11 m: far too short for the distance rule
        val parked = sim.all<JourneyEvent.Parked>().single()
        assertEquals(StopSignal.WALKING_DETECTED, parked.signal)
        assertTrue(sim.t - parked.stoppedAtMs < 20_000L)
    }

    @Test
    fun `an unconfirmed step total that doesn't rise proves nothing`() {
        val sim = Sim()
        sim.steps = null
        sim.rawSteps = 500.0
        sim.drive(60.0)
        sim.stand(60.0)
        assertEquals(JourneyPhase.STOPPED, sim.phase, "still undecided: no walking seen, not 5 minutes yet")
        sim.drive(20.0)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `the driver closing at a stop parks the car where it stands`() {
        val sim = Sim()
        sim.drive(60.0)
        sim.stand(20.0)
        assertEquals(JourneyPhase.STOPPED, sim.phase)
        val parked = assertIs<JourneyEvent.Parked>(sim.tracker.parkByDriver(sim.t).single())
        assertEquals(StopSignal.DRIVER_CLOSED, parked.signal)
        assertNotNull(parked.vehicle, "the car's position is kept for the history")
        assertEquals(JourneyPhase.PARKED, sim.phase)
    }

    @Test
    fun `closing does nothing unless the car is stopped`() {
        val sim = Sim()
        sim.drive(60.0)
        assertTrue(sim.tracker.parkByDriver(sim.t).isEmpty())
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `stray steps spread over a long jam never add up to walking`() {
        val sim = Sim()
        sim.drive(60.0)
        // 3 minutes standing in a jam, the phone "counting" a step every 12 seconds from bumps: 15 in all.
        sim.run(180.0, 0f, MotionActivity.STILL, engine = false, stepsPerSecond = 1.0 / 12)
        assertEquals(JourneyPhase.STOPPED, sim.phase, "still undecided, not parked by phantom steps")
        assertTrue(sim.all<JourneyEvent.Parked>().isEmpty())
        // ...and they don't stop the drive from continuing either.
        sim.drive(20.0)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `Android's walking report parks the car even without steps`() {
        val sim = Sim().apply { steps = null }
        sim.drive(30.0)
        sim.stand(15.0)
        sim.walkingTransitionAtMs = sim.t + 500
        sim.run(2.0, 1.2f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(StopSignal.WALKING_DETECTED, sim.all<JourneyEvent.Parked>().single().signal)
    }

    @Test
    fun `a walking report from before the drive does not park a slow start`() {
        val sim = Sim()
        sim.walkingTransitionAtMs = 1L // walked to the car
        sim.drive(10.0)
        sim.run(20.0, 2.0f, engine = false) // crawling out of the car park
        assertTrue(sim.all<JourneyEvent.Parked>().isEmpty())
    }

    @Test
    fun `staying put with no walking parks after the still time`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(stillSeconds - 10)
        assertEquals(JourneyPhase.STOPPED, sim.phase)
        sim.stand(20.0)
        val parked = sim.all<JourneyEvent.Parked>().single()
        assertEquals(StopSignal.STATIONARY, parked.signal)
        assertTrue(parked.atMs - parked.stoppedAtMs in (stillSeconds * 1000).toLong()..(stillSeconds * 1000).toLong() + 1_000L)
    }

    @Test
    fun `driving into a garage parks when GPS disappears`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.run(25.0, 0f, MotionActivity.STILL, engine = false, gps = false)
        assertEquals(StopSignal.GPS_LOST, sim.all<JourneyEvent.Parked>().single().signal)
    }

    @Test
    fun `a tunnel is not parking while the phone is still in a vehicle`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.run(60.0, 0f, MotionActivity.IN_VEHICLE, engine = true, gps = false)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `while parked the driver's distance and walking are reported`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(15.0)
        sim.walk(120.0)
        val last = sim.all<JourneyEvent.DriverPosition>().last()
        assertTrue(last.walking)
        assertTrue(last.distanceFromVehicleM!! > 140f)
    }

    @Test
    fun `a car pulling away from a time-parked spot is not reported as walking`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(stillSeconds + 5)
        sim.run(8.0, 2.2f, MotionActivity.UNKNOWN, 0, engine = false)
        assertTrue(sim.all<JourneyEvent.DriverPosition>().none { it.walking })
    }

    @Test
    fun `walk to a shop, come back, drive off - the same car`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(15.0)
        sim.walk(40.0)                  // 56 m to the shop
        sim.run(40.0, -1.4f, MotionActivity.UNKNOWN, 0, engine = false, stepsPerSecond = 1.8) // back
        sim.stand(10.0)
        sim.drive(10.0)
        val off = sim.all<JourneyEvent.DrivingResumed>().single()
        assertEquals(false, off.otherVehicle)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
    }

    @Test
    fun `walk 150 m and drive off from there - another vehicle`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(15.0)
        sim.walk(110.0)
        sim.stand(5.0, MotionActivity.UNKNOWN)
        sim.drive(10.0)
        assertTrue(sim.all<JourneyEvent.DrivingResumed>().single().otherVehicle)
    }

    @Test
    fun `creeping away from a time-parked spot with no steps is driving off`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(stillSeconds + 5)
        sim.run(40.0, 1.8f, MotionActivity.UNKNOWN, 0, engine = false)
        val off = sim.all<JourneyEvent.DrivingResumed>().single()
        assertEquals(ResumeReason.VEHICLE_MOVED_NO_STEPS, off.reason)
        assertEquals(false, off.otherVehicle)
    }

    @Test
    fun `walking away slowly is never mistaken for the car creeping`() {
        val sim = Sim()
        sim.drive(30.0)
        sim.stand(15.0)
        sim.walk(200.0, speed = 0.9f)
        assertEquals(JourneyPhase.PARKED, sim.phase)
        assertTrue(sim.all<JourneyEvent.DrivingResumed>().isEmpty())
    }

    @Test
    fun `moving away with steps unknown and no vehicle reading is treated as walking`() {
        val sim = Sim().apply { steps = null }
        sim.drive(30.0)
        sim.stand(15.0, MotionActivity.UNKNOWN)
        sim.run(60.0, 1.2f, MotionActivity.UNKNOWN, 0, engine = false)
        assertEquals(JourneyPhase.PARKED, sim.phase, "when in doubt, the check starts")
    }

    // ==================== manual start, restore ====================

    @Test
    fun `manual activation while parked does not count as a stop`() {
        val sim = Sim()
        sim.events += sim.tracker.startManually(0L, sim.at(0.0))
        sim.stand(60.0)
        assertEquals(JourneyPhase.DRIVING, sim.phase)
        assertTrue(sim.all<JourneyEvent.StopCandidate>().isEmpty())
        sim.run(30.0, 4f, engine = false)
        sim.stand(20.0)
        assertEquals(JourneyPhase.STOPPED, sim.phase)
    }

    @Test
    fun `manual activation with no movement expires`() {
        val sim = Sim()
        sim.events += sim.tracker.startManually(0L, sim.at(0.0))
        sim.stand(rules.tripStart.manualExpiryMinutes * 60.0 + 5)
        assertEquals(1, sim.all<JourneyEvent.ManualStartExpired>().size)
        assertEquals(JourneyPhase.IDLE, sim.phase)
    }

    @Test
    fun `restored parking keeps reporting distance from the stored car position`() {
        val sim = Sim()
        sim.tracker.restoreParked(0L, VehicleFix(sim.at(0.0), 5f, 0L, 10))
        sim.walk(60.0)
        assertTrue(sim.all<JourneyEvent.DriverPosition>().last().distanceFromVehicleM!! > 70f)
    }

    @Test
    fun `rules only change between journeys`() {
        val sim = Sim()
        sim.drive(10.0)
        assertEquals(false, sim.tracker.updateRules(SeifaRules.demo()))
        sim.tracker.endJourney()
        assertTrue(sim.tracker.updateRules(SeifaRules.demo()))
    }
}
