package com.seifa.motion

import com.google.android.gms.location.DetectedActivity
import com.seifa.location.LatLng
import com.seifa.location.LocationTracker
import com.seifa.location.VelocityUpdate
import com.seifa.sensor.MotionSensorCollector
import com.seifa.sensor.SensorDataWindow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * Robolectric is required here for the same reason as LocationTrackerTest:
 * DriveDetectionEngine logs every transition via android.util.Log, which
 * (like Location.distanceBetween) throws "not mocked" under a plain JVM
 * unit test's stub android.jar.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class DriveDetectionEngineTest {

    private lateinit var motionSensorCollector: MotionSensorCollector
    private lateinit var locationTracker: LocationTracker
    private lateinit var accelerometerAnalyzer: AccelerometerAnalyzer
    private lateinit var activityRecognitionProvider: ActivityRecognitionProvider

    private lateinit var dataWindowFlow: MutableStateFlow<SensorDataWindow?>
    private lateinit var gyroFlow: MutableStateFlow<Float>
    private lateinit var velocityFlow: MutableStateFlow<VelocityUpdate?>
    private lateinit var activityFlow: MutableStateFlow<ActivityRecognitionScore?>

    private lateinit var engine: DriveDetectionEngine

    private val dummyWindow = SensorDataWindow(samples = List(200) { 9.81f }, timestampNanos = 0L)

    @Before
    fun setUp() {
        motionSensorCollector = mock()
        locationTracker = mock()
        accelerometerAnalyzer = mock()
        activityRecognitionProvider = mock()

        dataWindowFlow = MutableStateFlow(dummyWindow)
        gyroFlow = MutableStateFlow(0f)
        velocityFlow = MutableStateFlow(null)
        activityFlow = MutableStateFlow(null)

        whenever(motionSensorCollector.dataWindow).thenReturn(dataWindowFlow)
        whenever(motionSensorCollector.gyroHeadingChangeDegPerSec).thenReturn(gyroFlow)
        whenever(locationTracker.velocityUpdates).thenReturn(velocityFlow)
        whenever(activityRecognitionProvider.activityUpdates).thenReturn(activityFlow)

        val wakeWatcher: LowPowerWakeWatcher = mock()
        whenever(wakeWatcher.wakes).thenReturn(kotlinx.coroutines.flow.emptyFlow())
        engine = DriveDetectionEngine(motionSensorCollector, locationTracker, accelerometerAnalyzer, activityRecognitionProvider, wakeWatcher)
    }

    // ---- Scenario helpers ----

    private fun setInVehicle(confidencePercent: Int) {
        activityFlow.value = ActivityRecognitionScore(DetectedActivity.IN_VEHICLE, confidencePercent, 0L)
    }

    private fun setWalking(confidencePercent: Int) {
        activityFlow.value = ActivityRecognitionScore(DetectedActivity.WALKING, confidencePercent, 0L)
    }

    private fun setVelocity(metersPerSecond: Float, lat: Double = 37.7749, lon: Double = -122.4194) {
        velocityFlow.value = VelocityUpdate(
            timestamp = 0L,
            rawVelocity = metersPerSecond,
            filteredVelocity = metersPerSecond,
            accuracy = 5f,
            isValid = true,
            location = LatLng(lat, lon)
        )
    }

    private fun setFft(confidence: Float) {
        whenever(accelerometerAnalyzer.analyze(any())).thenReturn(
            EngineVibrationScore(dominantFrequency = 30f, confidence = confidence, timestamp = 0L, peakMagnitude = 10f)
        )
    }

    private fun setGyro(degPerSec: Float) {
        gyroFlow.value = degPerSec
    }

    private fun setDrivingScenario() {
        setInVehicle(90); setVelocity(15f); setFft(0.8f); setGyro(5f)
    }

    private fun setWalkingScenario() {
        setWalking(80); setVelocity(1f); setFft(0.1f); setGyro(60f)
    }

    // ---- 1. Constant driving scenario ----

    @Test
    fun `constant driving scenario reaches high confidence and flips to driving within 3 updates`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)
        setDrivingScenario()

        var last: com.seifa.motion.DrivingStateChange? = null
        repeat(3) { last = engine.tick() }

        assertTrue("expected confidence > 0.65, got ${last!!.confidence}", last!!.confidence > 0.65f)
        assertTrue(last!!.isDriving)
    }

    // ---- 2. Sudden transition driving -> walking ----

    @Test
    fun `sudden transition from driving to walking is detected with location captured`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)
        setDrivingScenario()
        repeat(3) { engine.tick() } // establish driving

        setWalkingScenario()
        val afterFirstLow = engine.tick()
        assertTrue("2 consecutive lows required; 1 shouldn't flip it yet", afterFirstLow.isDriving)

        val afterSecondLow = engine.tick()
        assertFalse(afterSecondLow.isDriving)
        assertTrue(afterSecondLow.transitionOccurred)
        assertNotNull("transition should carry a location", afterSecondLow.location)
    }

    // ---- 3. Noisy GPS (single-tick bounces) doesn't flicker the state ----

    @Test
    fun `noisy GPS around the 10mps threshold does not flip driving state`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)
        setInVehicle(90); setFft(0.8f); setGyro(5f)
        setVelocity(12f)
        repeat(3) { engine.tick() } // establish driving with GPS above threshold

        // Bounce single ticks below 10mps, never twice in a row - realistic
        // GPS jitter, not a sustained drop below driving speed.
        val bounces = listOf(9f, 12f, 8f, 11f, 9f, 12f)
        var sawNonDriving = false
        for (v in bounces) {
            setVelocity(v)
            if (!engine.tick().isDriving) sawNonDriving = true
        }

        assertFalse("a single-tick GPS dip should never flip isDriving", sawNonDriving)
    }

    // ---- 4. Drive start requires 3 consecutive high reads ----

    @Test
    fun `drive start requires 3 consecutive high reads before flipping`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)
        setWalkingScenario()
        val low1 = engine.tick()
        val low2 = engine.tick()
        assertFalse(low1.isDriving)
        assertFalse(low2.isDriving)

        setDrivingScenario()
        val high1 = engine.tick()
        val high2 = engine.tick()
        assertFalse("only 1 consecutive high so far", high1.isDriving)
        assertFalse("only 2 consecutive high so far", high2.isDriving)

        val high3 = engine.tick()
        assertTrue("3rd consecutive high should confirm drive start", high3.isDriving)
    }

    // ---- 5. Sensor disagreement: AR high, GPS low ----

    @Test
    fun `sensor disagreement between AR and GPS lands in the ambiguous middle band`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)
        setInVehicle(90)  // strong AR signal
        setVelocity(3f)   // GPS says not driving-speed
        setFft(0.7f)
        setGyro(5f)       // stable heading

        val change = engine.tick()

        assertTrue("expected confidence in the ambiguous 0.45-0.65 band, got ${change.confidence}",
            change.confidence in 0.45f..0.65f)
        assertFalse(change.isDriving)
    }

    // ---- 6. Activity Recognition unavailable ----

    @Test
    fun `activity recognition failure still produces a fused score from the remaining 3 signals`() = runTest(UnconfinedTestDispatcher()) {
        whenever(activityRecognitionProvider.activityUpdates).thenReturn(
            flow { throw RuntimeException("Activity Recognition unavailable") }
        )
        engine.startCollectingInputs(backgroundScope)

        setVelocity(15f); setFft(0.8f); setGyro(5f)
        val change = engine.tick()

        // Renormalized over gps(0.30)+fft(0.20)+gyro(0.20)=0.70:
        // (0.30*1 + 0.20*0.8 + 0.20*0.8) / 0.70 ~= 0.886
        assertTrue("expected renormalized confidence still high, got ${change.confidence}", change.confidence > 0.8f)
        assertTrue(change.debugScores!!.score_ar == 0f)
        assertTrue(change.isDriving || change.confidence > DRIVING_THRESHOLD)
    }

    // ---- 7. Integration: full 10-second drive scenario ----

    @Test
    fun `full stationary-to-driving-to-walking scenario transitions cleanly with no false positives`() = runTest(UnconfinedTestDispatcher()) {
        engine.startCollectingInputs(backgroundScope)

        val changes = mutableListOf<com.seifa.motion.DrivingStateChange>()

        // Stationary: car parked, phone still.
        repeat(4) {
            setWalking(20); setVelocity(0f); setFft(0.1f); setGyro(3f)
            changes += engine.tick()
        }

        // Ramp up: pulling out of the driveway.
        val rampUpVelocities = listOf(3f, 6f, 9f, 12f)
        val rampUpArConfidence = listOf(55, 65, 75, 85)
        val rampUpFft = listOf(0.3f, 0.5f, 0.65f, 0.75f)
        for (i in rampUpVelocities.indices) {
            setInVehicle(rampUpArConfidence[i])
            setVelocity(rampUpVelocities[i])
            setFft(rampUpFft[i])
            setGyro(8f)
            changes += engine.tick()
        }

        // Maintain: steady highway driving.
        repeat(6) {
            setDrivingScenario()
            changes += engine.tick()
        }

        // Ramp down: slowing to a stop.
        val rampDownVelocities = listOf(10f, 7f, 4f, 1f)
        val rampDownFft = listOf(0.7f, 0.5f, 0.3f, 0.15f)
        for (i in rampDownVelocities.indices) {
            setInVehicle(60 - i * 10)
            setVelocity(rampDownVelocities[i])
            setFft(rampDownFft[i])
            setGyro(15f)
            changes += engine.tick()
        }

        // Walking away from the parked car.
        repeat(4) {
            setWalkingScenario()
            changes += engine.tick()
        }

        val transitions = changes.filter { it.transitionOccurred }
        assertTrue("expected exactly one drive-start and one drive-end transition, got ${transitions.size}",
            transitions.size == 2)
        assertTrue("first transition should be drive start", transitions[0].isDriving)
        assertFalse("second transition should be drive end", transitions[1].isDriving)
        transitions.forEach { assertNotNull("every transition should capture a location", it.location) }

        // No driving detected before the ramp-up phase even started.
        assertFalse(changes.take(4).any { it.isDriving })
    }
}
