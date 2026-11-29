package com.seifa.location

import android.location.Location
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/**
 * Robolectric (rather than a plain JVM unit test) is required here because
 * [LocationTracker] calls the real `Location.distanceBetween` — under a
 * plain unit test's stub android.jar that throws "not mocked"; Robolectric
 * runs the actual framework implementation so distances (and the
 * velocities derived from them) are physically real numbers.
 */
@RunWith(RobolectricTestRunner::class)
class LocationTrackerTest {

    // Arbitrary base position; only the deltas between fixes matter here.
    private val baseLat = 45.0
    private val baseLon = -122.0
    private val metersPerDegreeLatitude = 111_320.0

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var tracker: LocationTracker
    private lateinit var capturedCallback: LocationCallback
    private lateinit var capturedRequest: LocationRequest

    @Before
    fun setUp() {
        fusedLocationClient = mock()
        tracker = LocationTracker(fusedLocationClient)
        tracker.startTracking()

        val callbackCaptor = argumentCaptor<LocationCallback>()
        val requestCaptor = argumentCaptor<LocationRequest>()
        verify(fusedLocationClient).requestLocationUpdates(
            requestCaptor.capture(), callbackCaptor.capture(), any()
        )
        capturedCallback = callbackCaptor.firstValue
        capturedRequest = requestCaptor.firstValue
    }

    // ---- 1. Mock FusedLocationProviderClient + capture LocationCallback ----

    @Test
    fun `startTracking requests high-accuracy 1-second updates and captures the callback`() {
        assertEquals(UPDATE_INTERVAL_MS, capturedRequest.intervalMillis)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, capturedRequest.priority)

        // Feeding a location through the captured callback should reach
        // the tracker's own flow — proving it's really wired up, not just
        // present.
        deliver(locationAt(baseLat, baseLon, accuracy = 5f, timeMillis = 0L))
        assertEquals(0f, tracker.velocityUpdates.value!!.rawVelocity)
    }

    // ---- 2. Constant velocity (highway) ----

    @Test
    fun `constant 20 mps converges to within 1 mps within 5 updates`() {
        var meters = 0.0
        deliver(movedLocation(meters, timeMillis = 0L))

        var filtered = 0f
        for (step in 1..5) {
            meters += 20.0
            deliver(movedLocation(meters, timeMillis = step * 1000L))
            filtered = tracker.velocityUpdates.value!!.filteredVelocity
        }

        assertEquals(20f, filtered, 1f)
    }

    // ---- 3. Acceleration 0 -> 25 m/s ----

    @Test
    fun `acceleration from 0 to 25 mps is followed smoothly, without overshoot`() {
        var meters = 0.0
        deliver(movedLocation(meters, timeMillis = 0L))

        val filteredSequence = mutableListOf<Float>()
        for (step in 1..10) {
            val targetVelocity = step * 2.5 // ramps 2.5 -> 25 m/s
            meters += targetVelocity
            deliver(movedLocation(meters, timeMillis = step * 1000L))
            filteredSequence += tracker.velocityUpdates.value!!.filteredVelocity
        }

        // Smooth = monotonically catching up, never overshooting the ramp
        // it's chasing.
        for (i in 1 until filteredSequence.size) {
            assertTrue("filtered velocity should not decrease during acceleration",
                filteredSequence[i] >= filteredSequence[i - 1] - 0.01f)
        }
        assertEquals(25f, filteredSequence.last(), 3f)
    }

    // ---- 4. Deceleration 25 -> 5 m/s (stopping) ----

    @Test
    fun `deceleration from 25 to 5 mps is a smooth curve, without overshoot`() {
        var meters = 0.0
        var time = 0L
        deliver(movedLocation(meters, timeMillis = time))

        // Warm up at a steady 25 m/s so the filter starts the deceleration
        // already converged near 25, like cruising before braking.
        repeat(5) {
            time += 1000
            meters += 25.0
            deliver(movedLocation(meters, timeMillis = time))
        }

        val filteredSequence = mutableListOf<Float>()
        for (step in 1..8) {
            val targetVelocity = 25.0 - step * 2.5 // ramps 22.5 -> 5 m/s
            time += 1000
            meters += targetVelocity
            deliver(movedLocation(meters, timeMillis = time))
            filteredSequence += tracker.velocityUpdates.value!!.filteredVelocity
        }

        for (i in 1 until filteredSequence.size) {
            assertTrue("filtered velocity should not increase during deceleration",
                filteredSequence[i] <= filteredSequence[i - 1] + 0.01f)
        }
        assertEquals(5f, filteredSequence.last(), 3f)
    }

    // ---- 5. Noisy GPS around a steady true signal ----

    @Test
    fun `noisy GPS fluctuations around 10 mps are smoothed`() {
        var meters = 0.0
        var time = 0L
        deliver(movedLocation(meters, timeMillis = time))

        val rawVelocities = mutableListOf<Float>()
        val filteredVelocities = mutableListOf<Float>()
        val noisyOffsets = listOf(5.0, -5.0, 4.0, -4.0, 5.0, -5.0, 3.0, -3.0)
        for (offset in noisyOffsets) {
            time += 1000
            meters += 10.0 + offset
            deliver(movedLocation(meters, timeMillis = time))
            val update = tracker.velocityUpdates.value!!
            rawVelocities += update.rawVelocity
            filteredVelocities += update.filteredVelocity
        }

        val maxRawDeviation = rawVelocities.maxOf { kotlin.math.abs(it - 10f) }
        val maxFilteredDeviation = filteredVelocities.maxOf { kotlin.math.abs(it - 10f) }
        assertTrue(
            "Kalman filter should reduce peak deviation from the true 10 mps signal",
            maxFilteredDeviation < maxRawDeviation
        )
        assertEquals(10f, filteredVelocities.average().toFloat(), 2f)
    }

    // ---- 6. Bad accuracy is skipped and doesn't touch Kalman state ----

    @Test
    fun `locations with accuracy over 50m are skipped and do not affect Kalman state`() {
        var meters = 0.0
        var time = 0L
        deliver(movedLocation(meters, timeMillis = time))
        repeat(5) {
            time += 1000
            meters += 10.0
            deliver(movedLocation(meters, timeMillis = time))
        }
        val beforeBadFix = tracker.velocityUpdates.value!!

        // A wildly-displaced fix, but flagged with a bad accuracy radius.
        // The vehicle keeps moving at ~10 mps during this second in the
        // real world — `meters` tracks that real movement — even though
        // the *reported* position for this one bad fix is garbage and
        // must be ignored.
        time += 1000
        meters += 10.0
        deliver(movedLocation(meters + 100_000.0, accuracy = 100f, timeMillis = time))
        val afterBadFix = tracker.velocityUpdates.value!!

        assertFalse(afterBadFix.isValid)
        assertEquals(beforeBadFix.filteredVelocity, afterBadFix.filteredVelocity, 0f)

        // The next good fix should diff against the last GOOD location
        // (from 2 seconds ago now, since the bad fix in between was
        // skipped), not the skipped one — so over that 2-second gap and
        // 20m of real travel it should still read as ~10 mps, not the
        // huge jump the skipped fix's reported position would imply.
        time += 1000
        meters += 10.0
        deliver(movedLocation(meters, timeMillis = time))
        val afterGoodFix = tracker.velocityUpdates.value!!

        assertTrue(afterGoodFix.isValid)
        assertEquals(10f, afterGoodFix.rawVelocity, 0.5f)
    }

    // ---- 7. Sudden velocity jump: logged, but adapted to gradually ----

    @Test
    fun `sudden 0 to 50 mps jump is logged as an anomaly and adapted to gradually`() {
        ShadowLog.clear()

        // Converge the filter near-stationary first, like a parked car —
        // this is what drives its uncertainty (and therefore its trust in
        // any single new measurement) down.
        var meters = 0.0
        var time = 0L
        deliver(movedLocation(meters, timeMillis = time))
        repeat(9) {
            time += 1000
            deliver(movedLocation(meters, timeMillis = time)) // stays put
        }
        val beforeJump = tracker.velocityUpdates.value!!.filteredVelocity
        assertEquals(0f, beforeJump, 0.5f)

        // A single update implying 50 m/s (e.g. a GPS glitch).
        time += 1000
        meters += 50.0
        deliver(movedLocation(meters, timeMillis = time))
        val afterJump = tracker.velocityUpdates.value!!

        assertTrue("should not snap straight to the raw jump", afterJump.filteredVelocity < 20f)
        assertTrue("should still move meaningfully toward it", afterJump.filteredVelocity > 5f)

        val warningLogged = ShadowLog.getLogsForTag("LocationTracker")
            .any { it.type == android.util.Log.WARN && it.msg.contains("jump") }
        assertTrue("velocity jump should be logged as a warning", warningLogged)
    }

    private fun locationAt(lat: Double, lon: Double, accuracy: Float, timeMillis: Long): Location =
        Location("gps").apply {
            latitude = lat
            longitude = lon
            this.accuracy = accuracy
            time = timeMillis
        }

    private fun movedLocation(cumulativeMeters: Double, accuracy: Float = 5f, timeMillis: Long): Location =
        locationAt(baseLat + cumulativeMeters / metersPerDegreeLatitude, baseLon, accuracy, timeMillis)

    private fun deliver(location: Location) {
        capturedCallback.onLocationResult(LocationResult.create(listOf(location)))
    }
}
