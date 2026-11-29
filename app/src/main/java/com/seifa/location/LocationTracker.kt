package com.seifa.location

import android.annotation.SuppressLint
import android.location.Location
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

private const val TAG = "LocationTracker"

/** One fix per second: enough to tell driving from walking without burning
 *  extra battery on a faster GPS rate. */
internal const val UPDATE_INTERVAL_MS = 1_000L

/** Fixes worse than this (meters) are too unreliable to trust — skip them
 *  rather than let bad GPS corrupt the velocity estimate. */
internal const val MAX_ACCURACY_METERS = 50f

/** A single-update jump bigger than this (m/s) can't be real acceleration —
 *  it's almost certainly a GPS glitch. It's logged AND clamped (see
 *  [LocationTracker.processLocation]) rather than fed to the filter raw or
 *  dropped outright: clamping caps how far one bad sample can move the
 *  estimate while still letting a *persistent* trend beyond this threshold
 *  get incorporated gradually over subsequent updates. */
internal const val VELOCITY_JUMP_THRESHOLD_MPS = 20f

// Kalman filter tuning. See the explanation below the class for why these
// specific values were chosen.
internal const val PROCESS_NOISE_Q = 1.0f
internal const val MEASUREMENT_NOISE_R = 0.2f
internal const val INITIAL_UNCERTAINTY_P = 1.0f

data class VelocityUpdate(
    val timestamp: Long,
    val rawVelocity: Float,
    val filteredVelocity: Float,
    val accuracy: Float,
    val isValid: Boolean,
    val location: LatLng,
    /**
     * The receiver's own Doppler speed (m/s) when the fix carries one.
     * Far more trustworthy near zero than [filteredVelocity], which is
     * derived from position deltas and so reads a parked phone's GPS
     * wobble as a few m/s of "movement". Null when unavailable.
     */
    val reportedSpeedMps: Float? = null
)

data class LocationUpdate(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val timestamp: Long
)

/**
 * A bare coordinate pair. DriveDetectionEngine needs "where was the phone
 * when the driving state changed" without any of [LocationUpdate]'s other
 * fields, so this is deliberately smaller than reusing that class would be.
 */
data class LatLng(
    val latitude: Double,
    val longitude: Double
)

/**
 * A scalar Kalman filter tracking velocity itself as the one state
 * variable — not position+velocity as a 2-state filter would need. That's
 * enough here because the measurement fed in is already "velocity"
 * (computed from a location delta upstream), not a raw position fix.
 *
 * Predict step — assume velocity persists since the last update, but grow
 * the uncertainty by [processNoise] (Q) to admit that real acceleration
 * happens between samples:
 * ```
 * x_pred = x
 * P_pred = P + Q
 * ```
 *
 * Update step — blend the prediction with the new measurement, weighted by
 * the Kalman gain K (how much more to trust the fresh measurement than the
 * prediction, based on their relative uncertainties):
 * ```
 * K = P_pred / (P_pred + R)
 * x = x_pred + K * (measurement - x_pred)
 * P = (1 - K) * P_pred
 * ```
 * Note P's recursion never depends on the measurement's value, only on Q,
 * R and the previous P — so confidence converges the same way whether
 * you're standing still or driving.
 *
 * This filter alone does *not* protect against a single wild outlier: with
 * Q large enough to track real acceleration within a few updates (see the
 * tuning notes below), the steady-state gain K is high enough that one bad
 * measurement would still swing the estimate substantially. That's handled
 * one layer up, in [LocationTracker.processLocation], by clamping the
 * measurement passed to [update] rather than by this class refusing to
 * trust it — a fast-but-occasionally-wrong filter plus an explicit clamp on
 * suspicious jumps is more robust than trying to make the filter itself
 * both fast *and* outlier-proof, which a fixed Q/R can't do at once (a
 * slow-to-trust filter that resists outliers also lags real ramps, and a
 * filter fast enough to track a ramp within a few samples also trusts a
 * single spurious 50 m/s reading almost as much as a real one).
 */
private class KalmanFilter1D(
    private val processNoise: Float,
    private val measurementNoise: Float,
    initialEstimate: Float,
    initialUncertainty: Float
) {
    var estimate: Float = initialEstimate
        private set

    private var uncertainty: Float = initialUncertainty

    fun update(measurement: Float): Float {
        val predictedEstimate = estimate
        val predictedUncertainty = uncertainty + processNoise

        val gain = predictedUncertainty / (predictedUncertainty + measurementNoise)
        estimate = predictedEstimate + gain * (measurement - predictedEstimate)
        uncertainty = (1f - gain) * predictedUncertainty

        return estimate
    }
}

/**
 * Turns raw FusedLocationProviderClient updates into a smoothed velocity
 * signal, so the rest of the app can threshold "driving" (>10 m/s) vs.
 * "walking" (<2 m/s) without being fooled by GPS jitter.
 *
 * Injected via Hilt for the same reasons as
 * [com.seifa.sensor.MotionSensorCollector]: it needs a client Hilt can
 * supply consistently (see [LocationModule]), and tests need to substitute
 * a mocked [FusedLocationProviderClient] instead of touching real GPS
 * hardware.
 */
@Singleton
class LocationTracker @Inject constructor(
    private val fusedLocationClient: FusedLocationProviderClient
) {
    private val kalman = KalmanFilter1D(
        processNoise = PROCESS_NOISE_Q,
        measurementNoise = MEASUREMENT_NOISE_R,
        initialEstimate = 0f,
        initialUncertainty = INITIAL_UNCERTAINTY_P
    )

    private var lastLocation: Location? = null

    private val _velocityUpdates = MutableStateFlow<VelocityUpdate?>(null)
    val velocityUpdates: StateFlow<VelocityUpdate?> = _velocityUpdates.asStateFlow()

    var isTracking: Boolean = false
        private set

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { processLocation(it) }
        }
    }

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (isTracking) return
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS).build()
        fusedLocationClient.requestLocationUpdates(request, locationCallback, Looper.getMainLooper())
        isTracking = true
    }

    fun stopTracking() {
        if (!isTracking) return
        fusedLocationClient.removeLocationUpdates(locationCallback)
        isTracking = false
        // After a low-power pause the old fix is minutes away: measuring
        // speed from it would be meaningless.
        lastLocation = null
    }

    internal fun processLocation(location: Location) {
        val timestamp = System.currentTimeMillis()
        val accuracy = location.accuracy

        val currentLatLng = LatLng(location.latitude, location.longitude)

        if (accuracy > MAX_ACCURACY_METERS) {
            // Too unreliable to trust: report it as invalid so callers know
            // GPS is degraded, but don't let it become the reference point
            // for the next delta, or touch the Kalman state at all. Its
            // coordinates are still reported, though — even an inaccurate
            // fix is better-than-nothing context for "where roughly is
            // the phone", which callers can weigh against `isValid` however
            // they see fit.
            emitUpdate(timestamp, rawVelocity = 0f, accuracy = accuracy, isValid = false, location = currentLatLng, reportedSpeed = null)
            return
        }

        val previous = lastLocation
        val rawVelocity = previous?.let { computeVelocityMetersPerSecond(it, location) }

        // Only adopt this fix as the new reference point once it's known to
        // produce a usable delta (or it's the very first fix ever) — a
        // duplicate/out-of-order timestamp shouldn't replace a good
        // reference with one we can't measure a delta from.
        if (previous == null || rawVelocity != null) {
            lastLocation = location
        }

        if (rawVelocity == null) {
            // First-ever fix, or a duplicate/zero-elapsed-time timestamp:
            // there's no real measurement here, so the Kalman state is left
            // untouched rather than corrupted with a fabricated "0 m/s"
            // reading.
            emitUpdate(timestamp, rawVelocity = 0f, accuracy = accuracy, isValid = true, location = currentLatLng, reportedSpeed = reportedSpeedOf(location))
            return
        }

        val delta = rawVelocity - kalman.estimate
        val measurementForFilter: Float
        if (abs(delta) > VELOCITY_JUMP_THRESHOLD_MPS) {
            Log.w(TAG, "Velocity jump: ${kalman.estimate} -> $rawVelocity m/s in one update (likely GPS error)")
            // Cap the innovation rather than feeding the raw outlier
            // straight into the filter: one glitchy sample now moves the
            // estimate by at most the threshold, but if the "glitch"
            // actually persists across several updates (real acceleration
            // this abrupt), each subsequent update is measured from a
            // higher estimate and can keep advancing toward it.
            measurementForFilter = kalman.estimate + VELOCITY_JUMP_THRESHOLD_MPS * (if (delta > 0) 1f else -1f)
        } else {
            measurementForFilter = rawVelocity
        }

        kalman.update(measurementForFilter)
        // rawVelocity here is the true, unclamped measurement — clamping is
        // an internal detail of what feeds the filter, not something we
        // hide from callers inspecting the raw signal.
        emitUpdate(timestamp, rawVelocity = rawVelocity, accuracy = accuracy, isValid = true, location = currentLatLng, reportedSpeed = reportedSpeedOf(location))
    }

    private fun reportedSpeedOf(location: Location): Float? = if (location.hasSpeed()) location.speed else null

    private fun emitUpdate(
        timestamp: Long,
        rawVelocity: Float,
        accuracy: Float,
        isValid: Boolean,
        location: LatLng,
        reportedSpeed: Float?
    ) {
        _velocityUpdates.value = VelocityUpdate(
            timestamp = timestamp,
            rawVelocity = rawVelocity,
            filteredVelocity = kalman.estimate,
            location = location,
            accuracy = accuracy,
            isValid = isValid,
            reportedSpeedMps = reportedSpeed
        )
    }

    /**
     * v = distance / elapsed_time. `Location.distanceBetween` is Android's
     * built-in geodesic distance calculation. It's *not* a simple Haversine
     * (spherical-Earth) approximation — it implements Vincenty's iterative
     * formula over the WGS-84 ellipsoid, which is more accurate than
     * Haversine because it accounts for Earth's actual oblate shape. At the
     * distances between consecutive 1-second GPS fixes (meters to tens of
     * meters) that precision is essentially free — this is still a cheap,
     * fast call, just a more correct one than "Haversine" suggests.
     */
    private fun computeVelocityMetersPerSecond(previous: Location, current: Location): Float? {
        val elapsedSeconds = (current.time - previous.time) / 1000f
        if (elapsedSeconds <= 0f) return null // duplicate or out-of-order timestamp

        val distanceResult = FloatArray(1)
        Location.distanceBetween(
            previous.latitude, previous.longitude,
            current.latitude, current.longitude,
            distanceResult
        )
        return distanceResult[0] / elapsedSeconds
    }
}
