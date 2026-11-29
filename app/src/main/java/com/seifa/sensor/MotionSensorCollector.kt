package com.seifa.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Samples kept in the rolling window: 3s of history at 100Hz. Enough
 * lookback for Phase 2's FFT without letting memory grow while the app
 * runs for hours — see [CircularBuffer]'s doc for why that matters.
 */
internal const val BUFFER_CAPACITY = 300

/**
 * Emit a window every 5 samples: at 100Hz that's every 50ms (20Hz) — fast
 * enough for Phase 2's vibration analysis without pushing a new window on
 * every single sample and flooding whoever collects [MotionSensorCollector.dataWindow].
 */
internal const val SAMPLES_PER_EMISSION = 5

/** 100Hz, expressed as the microsecond sampling period SensorManager expects. */
internal const val SAMPLING_PERIOD_US = 10_000

/** How often the phone is asked to deliver held-back step events. */
internal const val STEP_FLUSH_EVERY_MS = 2_000L

/** A phone that never confirms a flush after this many requests can't confirm at all. */
internal const val STEP_FLUSH_GIVE_UP_AFTER = 8

/**
 * Wraps the platform [SensorManager] to turn raw accelerometer events into a
 * steady stream of [SensorDataWindow]s.
 *
 * Why 100Hz: detecting engine vibration in Phase 2 means an FFT over these
 * windows, and by the Nyquist theorem you can only resolve frequency content
 * up to half your sample rate. Engine idle vibration and its harmonics sit
 * in roughly the 10-100Hz band; sampling at 100Hz (Nyquist ceiling 50Hz)
 * is what keeps that band visible. A slower rate — e.g. the ~20Hz typical
 * of step-counting sensors — would alias right through the signature the
 * next phase needs to detect.
 *
 * Constructed via Hilt (`@Inject`) rather than `new`'d directly, for two
 * reasons: (1) it needs the application [Context] to reach `SensorManager`,
 * and DI means every call site gets a correctly-scoped instance without
 * knowing how to obtain one itself; (2) tests need to substitute a fake or
 * mocked `Context`/`SensorManager` instead of touching real hardware, which
 * is only possible if construction goes through an injected constructor
 * rather than a hardcoded `getSystemService` call buried in the class that
 * uses it.
 */
@Singleton
class MotionSensorCollector @Inject constructor(
    @ApplicationContext private val context: Context
) : SensorEventListener2 {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val accelerometer: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Not folded into the buffered signal yet, but Phase 1 registers it
    // opportunistically where available. Many budget devices lack a
    // gyroscope entirely, so its absence (null) must be a no-op, not a crash.
    private val gyroscope: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    // ---- Steps -----------------------------------------------------------
    // A car creeping through a traffic jam moves the phone with no steps; a
    // person walking takes ~1.3 steps per metre. That only helps if the
    // step total is CURRENT: with the screen off, phones may hold step
    // events back for a long time, and a stale total looks like "no steps".
    //
    // So two sensors are combined, and freshness is checked:
    //  - the step COUNTER is the phone's own running total. It never loses
    //    steps, even ones taken while Seifa wasn't listening;
    //  - the step DETECTOR reports each step sooner, filling in between
    //    counter updates;
    //  - before the total is trusted, the phone is asked to hand over
    //    everything it is holding back (flush). Only a total confirmed by a
    //    recent flush counts; otherwise steps are UNKNOWN (see freshSteps).
    private val stepDetector: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    private val stepCounter: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)

    /** True when this phone can count steps at all. */
    val hasStepSensor: Boolean get() = stepDetector != null || stepCounter != null

    @Volatile private var stepTotal = 0L
    private var lastCounterValue: Long? = null
    private var totalAtLastCounter = 0L
    private var detectorSinceCounter = 0L
    /** When the phone last confirmed it had delivered every step it was holding. */
    @Volatile private var stepsConfirmedAtMs = 0L
    @Volatile private var lastFlushRequestMs = 0L
    /** False once the phone refused a flush: then freshness can't be checked and the total is used as is. */
    @Volatile private var flushSupported = true
    private var flushRequests = 0
    /** When any step event last arrived (0 = never). */
    @Volatile private var lastStepEventAtMs = 0L
    /** Whether the step sensors were registered while the Physical activity permission was granted. */
    private var stepSensorsHavePermission = false

    /** Android only delivers step events to apps with the Physical activity permission. */
    fun hasActivityPermission(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q ||
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACTIVITY_RECOGNITION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * The step total as last heard, without the freshness check. Only a
     * rise in it means anything (steps were taken); null when the phone
     * can't count steps or isn't allowed to.
     */
    val stepTotalRaw: Long? get() = if (hasStepSensor && isCollecting && stepSensorsHavePermission) stepTotal else null

    /** One line for the Developer & testing screen. */
    fun stepDiagnostics(nowMs: Long): String = when {
        !hasStepSensor -> "no step sensor on this phone"
        !hasActivityPermission() -> "BLOCKED: Physical activity permission is off"
        else -> "total $stepTotal, last step " + age(nowMs, lastStepEventAtMs) + ", confirmed " +
            (if (!flushSupported) "not possible on this phone" else age(nowMs, stepsConfirmedAtMs))
    }

    private fun age(nowMs: Long, atMs: Long) = if (atMs == 0L) "never" else "${(nowMs - atMs) / 1000} s ago"

    private fun registerStepSensors() {
        // maxReportLatency 0: ask the phone not to hold step events back.
        stepDetector?.let { runCatching { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, 0) } }
        stepCounter?.let { runCatching { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, 0) } }
        stepSensorsHavePermission = hasActivityPermission()
    }

    /**
     * Sensors registered before the permission was granted stay silent
     * forever. Once the permission appears, register them again.
     */
    private fun reRegisterStepSensorsIfPermissionArrived() {
        if (stepSensorsHavePermission || !hasActivityPermission()) return
        stepDetector?.let { runCatching { sensorManager.unregisterListener(this, it) } }
        stepCounter?.let { runCatching { sensorManager.unregisterListener(this, it) } }
        lastCounterValue = null
        registerStepSensors()
    }

    private val _stepCount = MutableStateFlow(0L)
    /** Steps counted since Seifa started (only grows). May lag; decisions use [freshSteps]. */
    val stepCount: StateFlow<Long> = _stepCount.asStateFlow()

    /**
     * The step total, or null when it can't be trusted to be current
     * (no step sensor, sensors off, or the phone hasn't confirmed delivery
     * within [maxAgeMs]). Unknown must never be read as "no steps".
     *
     * Also asks the phone to deliver held-back steps, at most every two
     * seconds, so the next call can be confirmed.
     */
    fun freshSteps(nowMs: Long, maxAgeMs: Long): Long? {
        if (!hasStepSensor || !isCollecting) return null
        if (nowMs - lastFlushRequestMs >= STEP_FLUSH_EVERY_MS) {
            lastFlushRequestMs = nowMs
            reRegisterStepSensorsIfPermissionArrived()
            val accepted = runCatching { sensorManager.flush(this) }.getOrDefault(false)
            if (!accepted) flushSupported = false
            // Some phones accept the request but never answer it.
            if (stepsConfirmedAtMs == 0L && ++flushRequests >= STEP_FLUSH_GIVE_UP_AFTER && stepSensorsHavePermission) flushSupported = false
        }
        if (!stepSensorsHavePermission) return null
        if (!flushSupported) return stepTotal
        return if (nowMs - stepsConfirmedAtMs <= maxAgeMs) stepTotal else null
    }

    override fun onFlushCompleted(sensor: Sensor?) {
        val type = sensor?.type ?: return
        if (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR) {
            stepsConfirmedAtMs = System.currentTimeMillis()
        }
    }

    private fun onStepDetected() {
        lastStepEventAtMs = System.currentTimeMillis()
        detectorSinceCounter++
        raiseStepTotal(totalAtLastCounter + detectorSinceCounter)
    }

    private fun onStepCounter(value: Long) {
        val last = lastCounterValue
        if (last != null && value != last) lastStepEventAtMs = System.currentTimeMillis()
        if (last != null) {
            // The counter restarts from zero when the phone reboots.
            val delta = (value - last).coerceAtLeast(0L)
            raiseStepTotal(totalAtLastCounter + delta)
        }
        lastCounterValue = value
        totalAtLastCounter = stepTotal
        detectorSinceCounter = 0L
    }

    private fun raiseStepTotal(candidate: Long) {
        if (candidate > stepTotal) {
            stepTotal = candidate
            _stepCount.value = candidate
        }
    }

    private val buffer = CircularBuffer<Float>(BUFFER_CAPACITY)
    private var samplesSinceEmission = 0

    private val _dataWindow = MutableStateFlow<SensorDataWindow?>(null)
    val dataWindow: StateFlow<SensorDataWindow?> = _dataWindow.asStateFlow()

    // Latest instantaneous turn rate, in degrees/sec. Deliberately not
    // buffered like the accelerometer signal — Phase 1's drive-detection
    // fusion (see com.seifa.motion.DriveDetectionEngine) only needs "how
    // fast is heading changing right now", not a windowed history of it.
    private val _gyroHeadingChangeDegPerSec = MutableStateFlow(0f)
    val gyroHeadingChangeDegPerSec: StateFlow<Float> = _gyroHeadingChangeDegPerSec.asStateFlow()

    var isCollecting: Boolean = false
        private set

    fun startCollection() {
        if (isCollecting) return
        accelerometer?.let { sensorManager.registerListener(this, it, SAMPLING_PERIOD_US) }
        gyroscope?.let { sensorManager.registerListener(this, it, SAMPLING_PERIOD_US) }
        registerStepSensors()
        isCollecting = true
    }

    fun stopCollection() {
        if (!isCollecting) return
        sensorManager.unregisterListener(this)
        isCollecting = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> onAccelerometerChanged(event)
            Sensor.TYPE_GYROSCOPE -> onGyroscopeChanged(event)
            Sensor.TYPE_STEP_DETECTOR -> onStepDetected()
            Sensor.TYPE_STEP_COUNTER -> onStepCounter(event.values[0].toLong())
        }
    }

    private fun onAccelerometerChanged(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        // x*x+y*y+z*z rather than values[i].pow(2): pow() round-trips
        // through Double under the hood, which is wasted cost at 100Hz for
        // an exponent as simple as squaring.
        buffer.add(sqrt(x * x + y * y + z * z))

        samplesSinceEmission++
        if (samplesSinceEmission >= SAMPLES_PER_EMISSION) {
            samplesSinceEmission = 0
            // MutableStateFlow's value setter is atomic on its own, so no
            // extra locking is needed here even though this callback runs on
            // the sensor's Handler thread rather than whichever thread ends
            // up collecting `dataWindow`. Throttling the emission to once
            // per 5 samples (20Hz) — rather than every sample — is also
            // what keeps this cheap: the buffer snapshot copy in toList()
            // only happens 20 times a second, not 100.
            _dataWindow.value = SensorDataWindow(
                samples = buffer.toList(),
                timestampNanos = event.timestamp
            )
        }
    }

    private fun onGyroscopeChanged(event: SensorEvent) {
        // TYPE_GYROSCOPE reports angular velocity in rad/s per axis; the
        // magnitude of that vector is "how fast is orientation changing
        // overall right now", regardless of which axis it's happening
        // around — deliberately axis-independent for the same reason the
        // accelerometer buffer uses magnitude (see CircularBuffer's
        // consumer): phone orientation while mounted/carried is unknown.
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val radiansPerSecond = sqrt(x * x + y * y + z * z)
        _gyroHeadingChangeDegPerSec.value = Math.toDegrees(radiansPerSecond.toDouble()).toFloat()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Accuracy drift doesn't change how `values` is read; nothing to do.
    }
}
