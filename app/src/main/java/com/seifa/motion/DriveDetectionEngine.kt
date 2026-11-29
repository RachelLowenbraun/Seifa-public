package com.seifa.motion

import android.util.Log
import com.google.android.gms.location.DetectedActivity
import com.seifa.journey.JourneySample
import com.seifa.journey.MotionActivity
import com.seifa.location.LatLng
import com.seifa.location.LocationTracker
import com.seifa.location.VelocityUpdate
import com.seifa.rules.SeifaRules
import com.seifa.rules.kmh
import com.seifa.rules.secondsMs
import com.seifa.sensor.MotionSensorCollector
import com.seifa.sensor.SensorDataWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "DriveDetectionEngine"

/** How often a fused decision is emitted. Independent of how fast the 4
 *  underlying sources actually update (100Hz accelerometer/gyro, ~1Hz GPS,
 *  event-driven Activity Recognition) — see the class doc for why. */
internal const val EMISSION_INTERVAL_MS = 500L

/** In low-power mode nothing changes quickly, so the fused verdict is computed less often. */
internal const val LOW_POWER_EMISSION_INTERVAL_MS = 2_000L

/** ~10s of fused-score history at [EMISSION_INTERVAL_MS]. Not used by the
 *  transition logic itself (that only needs the last [SMOOTHING_WINDOW]
 *  scores) — kept for future phases that want a longer look-back. */
internal const val HISTORY_SIZE = 20

/** Reported `confidence` is a moving average over this many ticks, purely
 *  to keep the *displayed* number from flickering — see class doc. */
internal const val SMOOTHING_WINDOW = 3

/** Set in SeifaRules (signals). */
internal val DRIVING_THRESHOLD: Float get() = SeifaRules.DEFAULT.signals.engineDrivingScore
internal const val CONSECUTIVE_HIGH_TO_START = 3
internal const val CONSECUTIVE_LOW_TO_END = 2

/** Log a full score breakdown every 10 ticks (500ms * 10 = 5s). */
internal const val DEBUG_LOG_EVERY_N_TICKS = 10

internal const val WEIGHT_AR = 0.30f
internal const val WEIGHT_GPS = 0.30f
internal const val WEIGHT_FFT = 0.20f
internal const val WEIGHT_GYRO = 0.20f

/** Set in SeifaRules (signals). */
internal val GPS_VELOCITY_THRESHOLD_MPS: Float get() = SeifaRules.DEFAULT.signals.engineFullSpeedKmh.kmh

/** A GPS fix older than this is treated as "no GPS" (garage, tunnel). */
internal const val GPS_STALE_MS = 5_000L
internal const val GYRO_STABLE_THRESHOLD_DEG_PER_SEC = 30f

@Suppress("PropertyName") // score_ar etc. are the literal contract this task specified.
data class DebugScores(
    val score_ar: Float,
    val score_gps: Float,
    val score_fft: Float,
    val score_gyro: Float,
    val movingAverage: Float
)

data class DrivingStateChange(
    val isDriving: Boolean,
    val confidence: Float,
    val transitionOccurred: Boolean,
    val location: LatLng?,
    val timestamp: Long,
    val reason: String,
    val debugScores: DebugScores?
)

/** What the sensors say right now — shown live on the Developer & testing screen. */
data class LiveStatus(
    val sample: JourneySample,
    /** The fusion engine's smoothed "driving" confidence, 0..1. */
    val engineConfidence: Float,
    /** Steps counted in the last minute; null without a step detector. */
    val stepsLastMinute: Int?,
    val lowPower: Boolean,
    /** Whether Android lets Seifa see walking at all (Physical activity permission). */
    val activityPermission: Boolean = true,
    /** Health of the two walking signals, one line each. */
    val googleActivityStatus: String = "",
    val stepSensorStatus: String = ""
)

private data class ComponentScores(
    val ar: Float,
    val gps: Float,
    val fft: Float,
    val gyro: Float,
    val arAvailable: Boolean
)

/**
 * Fuses [MotionSensorCollector] (accelerometer + gyro), [LocationTracker]
 * (GPS velocity), [AccelerometerAnalyzer] (engine-vibration FFT) and
 * [ActivityRecognitionProvider] into one driving/not-driving decision with
 * hysteresis, so nothing downstream has to reconcile four disagreeing
 * signals itself.
 *
 * ### Deviation: AccelerometerAnalyzer isn't a 5th subscribed Flow
 * Unlike the other three sources, [AccelerometerAnalyzer] has no Flow of
 * its own — it's a stateless `analyze(window)` function over the *same*
 * [SensorDataWindow]s [MotionSensorCollector] already streams. So rather
 * than bolting on an artificial Flow, this engine calls `analyze()` itself
 * each tick against the latest window. It's still one of the "4 sensors";
 * it just doesn't need its own subscription to get there.
 *
 * ### Why emission is decoupled from the 4 sources' own update rates
 * The accelerometer/gyro stream at 100Hz, GPS at ~1Hz, and Activity
 * Recognition only when Play Services decides something changed.
 * `Flow.combine()`-ing all of them directly would re-emit a fused value on
 * *every* upstream tick — i.e. up to 100 times/sec, nowhere near the
 * intended 500ms cadence, and `debounce()` doesn't help either: it only
 * fires after a quiet period, and the accelerometer stream never goes
 * quiet while driving. Instead, four collector coroutines each just keep a
 * "latest value" field up to date, and a single periodic ticker
 * ([EMISSION_INTERVAL_MS]) reads whatever's latest and computes one fused
 * decision — the "private mutable state" the task described.
 *
 * ### Why the transition gate uses raw per-tick scores, not the smoothed average
 * Smoothing (last [SMOOTHING_WINDOW] ticks) and the "N consecutive"
 * transition gate both exist to fight flicker, but they're not the same
 * mechanism and were kept independent on purpose: gating transitions on
 * the *already-smoothed* value would mean a real state change needs
 * roughly (smoothing window + consecutive-tick requirement) ticks of
 * true signal before confirming, not just the consecutive-tick
 * requirement — quietly making "3 consecutive high reads" mean something
 * closer to 5 or 6. Keeping them separate means the smoothing only affects
 * the *reported* confidence number (so it doesn't visibly jitter), while
 * the transition gate reacts to exactly what its name says: 3 consecutive
 * raw high-confidence ticks, 2 consecutive raw low ones.
 */
@Singleton
class DriveDetectionEngine @Inject constructor(
    private val motionSensorCollector: MotionSensorCollector,
    private val locationTracker: LocationTracker,
    private val accelerometerAnalyzer: AccelerometerAnalyzer,
    private val activityRecognitionProvider: ActivityRecognitionProvider,
    private val wakeWatcher: LowPowerWakeWatcher
) {
    private val _lowPower = MutableStateFlow(false)
    /**
     * True while GPS and the motion sensors are off to save battery (no
     * drive going on). Only Android's activity detection and free/cheap
     * location hints are watched then; see [PowerPolicy].
     */
    val lowPower: StateFlow<Boolean> = _lowPower.asStateFlow()

    private val _activityWakes = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Hints that a drive may have started, heard while in low-power mode. */
    val wakeSignals: Flow<String> = merge(_activityWakes, wakeWatcher.wakes)

    private var latestWindow: SensorDataWindow? = null
    private var latestVelocity: VelocityUpdate? = null
    private var latestGyroDegPerSec: Float = 0f
    private var latestActivity: ActivityRecognitionScore? = null
    /** Latest WALKING/RUNNING ENTER and IN_VEHICLE ENTER transition times (event time). */
    private var lastWalkingEnterAtMs: Long? = null
    private var lastVehicleEnterAtMs: Long? = null
    private var activityRecognitionAvailable = true

    // Longer-lived history (~10s at 500ms/tick) for future phases; the
    // transition state machine itself only consults recentRawScores' last
    // SMOOTHING_WINDOW entries via movingAverageOf().
    private val recentRawScores = ArrayDeque<Float>(HISTORY_SIZE)

    private var isDriving = false
    private var consecutiveHigh = 0
    private var consecutiveLow = 0
    private var tickCount = 0

    private val _stateChanges = MutableSharedFlow<DrivingStateChange>(replay = 1, extraBufferCapacity = 8)

    // Exposed as plain Flow, not SharedFlow: nothing outside this class
    // needs SharedFlow-specific members (replay cache introspection,
    // tryEmit, etc.), and — same reasoning as ActivityRecognitionProvider
    // in Phase 1 — a narrower public contract is what lets
    // DriveMonitoringWorkerTest substitute a plain `flow { throw ... }` to
    // simulate the fusion loop failing.
    val stateChanges: Flow<DrivingStateChange> = _stateChanges

    private val _samples = MutableSharedFlow<JourneySample>(extraBufferCapacity = 16)

    /**
     * One [JourneySample] per tick: the raw ingredients (speed, accuracy,
     * activity, this engine's own verdict) that
     * [com.seifa.journey.JourneyTracker] uses to tell a real end of
     * journey from a traffic light. Emitted alongside [stateChanges];
     * this engine's own 1-second "stopped" verdict is far too quick to
     * end a journey on by itself.
     */
    val samples: Flow<JourneySample> = _samples

    private val _liveStatus = MutableStateFlow<LiveStatus?>(null)
    /** Latest reading, updated every tick, for the testing screen. */
    val liveStatus: StateFlow<LiveStatus?> = _liveStatus.asStateFlow()
    private val stepHistory = ArrayDeque<Pair<Long, Long>>()

    private var engineJob: Job? = null

    /**
     * Registers the real accelerometer/gyroscope, GPS, and Activity
     * Recognition listeners, wires their Flows into this engine's fusion
     * loop, and starts emitting on [EMISSION_INTERVAL_MS].
     *
     * This is the one place that owns turning the underlying sensors on:
     * [startCollectingInputs] alone only subscribes to Flows that are
     * silent until something separately calls `startCollection()` /
     * `startTracking()` on the sources behind them — a gap from Phase 1,
     * where each source's own start/stop lifecycle was exercised directly
     * in that source's own tests rather than through this engine. Phase 2
     * wrapping this engine in a service is what actually surfaced it: without
     * this, a service that only calls `start(scope)` would sit there
     * fusing four permanently-empty signals forever.
     */
    fun start(scope: CoroutineScope) {
        if (engineJob?.isActive == true) return
        // Always start with the full sensors; the worker's PowerPolicy
        // switches to low power once nothing is going on.
        _lowPower.value = false
        wakeWatcher.stop()
        motionSensorCollector.startCollection()
        locationTracker.startTracking()
        activityRecognitionProvider.startTracking()
        engineJob = scope.launch {
            startCollectingInputs(this)
            while (isActive) {
                tick()
                delay(if (_lowPower.value) LOW_POWER_EMISSION_INTERVAL_MS else EMISSION_INTERVAL_MS)
            }
        }
    }

    /**
     * Low power: GPS and the 100 Hz accelerometer/gyroscope off, cheap
     * wake hints on. Full: the reverse. Activity detection stays on in both.
     */
    fun setLowPower(low: Boolean) {
        if (engineJob?.isActive != true || low == _lowPower.value) return
        _lowPower.value = low
        if (low) {
            Log.i(TAG, "Low-power mode: GPS and motion sensors off")
            motionSensorCollector.stopCollection()
            locationTracker.stopTracking()
            latestWindow = null
            latestVelocity = null
            latestGyroDegPerSec = 0f
            wakeWatcher.start()
        } else {
            Log.i(TAG, "Full mode: GPS and motion sensors on")
            wakeWatcher.stop()
            motionSensorCollector.startCollection()
            locationTracker.startTracking()
        }
    }

    fun stop() {
        engineJob?.cancel()
        engineJob = null
        motionSensorCollector.stopCollection()
        locationTracker.stopTracking()
        activityRecognitionProvider.stopTracking()
        wakeWatcher.stop()
        _lowPower.value = false
    }

    /**
     * Launches the 4 input collectors only, without the emission ticker —
     * split out from [start] so tests can drive [tick] manually, once per
     * call, with full control over exactly what each source's "latest"
     * value is at that moment (see AccelerometerAnalyzerTest-style tests
     * for the same pattern applied to sensor callbacks directly).
     */
    @Suppress("DEPRECATION") // .catch on a Flow that's a StateFlow in production never fires there
    // (StateFlow can't throw) — kept because ActivityRecognitionProvider's
    // *contract* is just "a Flow", and this must still hold if that Flow
    // ever throws (e.g. exactly what the test double for "AR unavailable"
    // does).
    internal fun startCollectingInputs(scope: CoroutineScope) {
        scope.launch { motionSensorCollector.dataWindow.collect { latestWindow = it } }
        scope.launch { locationTracker.velocityUpdates.collect { latestVelocity = it } }
        scope.launch { motionSensorCollector.gyroHeadingChangeDegPerSec.collect { latestGyroDegPerSec = it } }
        scope.launch {
            activityRecognitionProvider.activityUpdates
                .catch {
                    // Activity Recognition failing (unavailable client,
                    // missing permission, Play Services error) must not
                    // crash this coroutine and take the other 3 collectors
                    // down with it — the whole point of DriveDetectionEngine
                    // is to keep working on the remaining signals.
                    Log.w(TAG, "Activity Recognition unavailable, continuing with 3 signals", it)
                    activityRecognitionAvailable = false
                }
                .collect {
                    latestActivity = it
                    activityRecognitionAvailable = true
                    if (it != null && it.activityType == DetectedActivity.IN_VEHICLE && it.confidencePercent >= 30) {
                        _activityWakes.tryEmit("in vehicle (${it.confidencePercent}%)")
                    }
                }
        }
        scope.launch {
            // Null-safe for test doubles that don't stub transitions.
            val transitions: Flow<ActivityTransitionSignal>? = activityRecognitionProvider.transitions
            transitions
                ?.catch { Log.w(TAG, "Activity transitions unavailable", it) }
                ?.collect { onTransition(it) }
        }
    }

    /** Records the latest walking / in-vehicle transition for the journey logic. */
    internal fun onTransition(t: ActivityTransitionSignal) {
        if (!t.enter) return
        when (t.activityType) {
            DetectedActivity.WALKING, DetectedActivity.RUNNING -> lastWalkingEnterAtMs = t.eventAtMs
            DetectedActivity.IN_VEHICLE -> {
                lastVehicleEnterAtMs = t.eventAtMs
                _activityWakes.tryEmit("in vehicle (transition)")
            }
        }
    }

    /**
     * Computes one fused decision from whatever each source's latest value
     * currently is, updates the transition state machine, and emits the
     * result. Internal (not private) so tests can call it directly and
     * deterministically instead of waiting on real or virtual delays.
     */
    internal fun tick(): DrivingStateChange {
        val scores = computeComponentScores()
        val rawConfidence = fuse(scores)

        recentRawScores.addLast(rawConfidence)
        if (recentRawScores.size > HISTORY_SIZE) recentRawScores.removeFirst()
        val movingAverage = movingAverageOfLast(SMOOTHING_WINDOW)

        val rawIsHigh = rawConfidence > DRIVING_THRESHOLD
        consecutiveHigh = if (rawIsHigh) consecutiveHigh + 1 else 0
        consecutiveLow = if (!rawIsHigh) consecutiveLow + 1 else 0

        var transitioned = false
        val confidenceBeforeTransition = movingAverage
        if (!isDriving && consecutiveHigh >= CONSECUTIVE_HIGH_TO_START) {
            isDriving = true
            transitioned = true
        } else if (isDriving && consecutiveLow >= CONSECUTIVE_LOW_TO_END) {
            isDriving = false
            transitioned = true
        }

        tickCount++
        if (tickCount % DEBUG_LOG_EVERY_N_TICKS == 0) {
            Log.d(TAG, "scores: ar=${scores.ar} gps=${scores.gps} fft=${scores.fft} gyro=${scores.gyro} " +
                "movingAvg=$movingAverage isDriving=$isDriving")
        }

        val location = latestVelocity?.location
        val change = DrivingStateChange(
            isDriving = isDriving,
            confidence = movingAverage,
            transitionOccurred = transitioned,
            location = location,
            timestamp = System.currentTimeMillis(),
            reason = describeReason(scores),
            debugScores = DebugScores(scores.ar, scores.gps, scores.fft, scores.gyro, movingAverage)
        )

        if (transitioned) {
            Log.i(TAG, formatTransitionLog(change, confidenceBeforeTransition))
        }

        _stateChanges.tryEmit(change)
        val sample = buildSample(change.timestamp)
        _samples.tryEmit(sample)
        // A request made before the permission was granted is never retried by Android.
        runCatching { activityRecognitionProvider.ensureUpdates(sample.timestampMs) }
        _liveStatus.value = LiveStatus(
            sample, movingAverage, stepsLastMinute(sample), _lowPower.value,
            activityPermission = runCatching { activityRecognitionProvider.hasPermission() }.getOrDefault(true),
            googleActivityStatus = runCatching { activityRecognitionProvider.diagnostics(sample.timestampMs) }.getOrNull().orEmpty(),
            stepSensorStatus = runCatching { motionSensorCollector.stepDiagnostics(sample.timestampMs) }.getOrNull().orEmpty()
        )
        return change
    }

    private fun stepsLastMinute(sample: JourneySample): Int? {
        val steps = sample.stepCount ?: return null
        stepHistory.addLast(sample.timestampMs to steps)
        while (stepHistory.isNotEmpty() && sample.timestampMs - stepHistory.first().first > 60_000L) stepHistory.removeFirst()
        return (steps - stepHistory.first().second).toInt()
    }

    internal fun buildSample(now: Long): JourneySample {
        val velocity = latestVelocity
        val fresh = velocity != null && now - velocity.timestamp <= GPS_STALE_MS
        val gpsValid = fresh && velocity!!.isValid
        val activity = latestActivity.takeIf { activityRecognitionAvailable }
        return JourneySample(
            timestampMs = now,
            location = if (fresh) velocity!!.location else null,
            accuracyM = if (fresh) velocity!!.accuracy else null,
            gpsValid = gpsValid,
            speedMps = if (gpsValid) velocity!!.reportedSpeedMps ?: velocity.filteredVelocity else null,
            activity = activity?.let { mapActivity(it.activityType) } ?: MotionActivity.UNKNOWN,
            activityConfidence = activity?.confidencePercent ?: 0,
            engineDriving = isDriving,
            walkingTransitionAtMs = lastWalkingEnterAtMs?.takeIf { walk ->
                lastVehicleEnterAtMs.let { it == null || walk > it }
            },
            // Null unless the phone confirmed the total is up to date:
            // unknown steps must never be read as "no steps were taken".
            stepCount = motionSensorCollector.freshSteps(now, SeifaRules.DEFAULT.signals.stepsFreshSeconds.secondsMs),
            stepTotalRaw = motionSensorCollector.stepTotalRaw
        )
    }

    private fun mapActivity(type: Int): MotionActivity = when (type) {
        DetectedActivity.IN_VEHICLE -> MotionActivity.IN_VEHICLE
        DetectedActivity.ON_FOOT, DetectedActivity.WALKING, DetectedActivity.RUNNING -> MotionActivity.ON_FOOT
        DetectedActivity.ON_BICYCLE -> MotionActivity.ON_BICYCLE
        DetectedActivity.STILL -> MotionActivity.STILL
        else -> MotionActivity.UNKNOWN
    }

    private fun computeComponentScores(): ComponentScores {
        val arScore = if (activityRecognitionAvailable) scoreActivityRecognition(latestActivity) else null
        return ComponentScores(
            ar = arScore ?: 0f,
            gps = scoreGps(latestVelocity),
            fft = scoreFft(latestWindow),
            gyro = scoreGyro(latestGyroDegPerSec),
            arAvailable = arScore != null
        )
    }

    /**
     * Only [DetectedActivity.IN_VEHICLE] feeds the `(confidence-50)/50`
     * formula — this is a deliberate deviation from the task's own
     * "WALKING 80% -> 0.6" example, which would otherwise score a
     * confident WALKING detection almost as "driving-like" as a confident
     * IN_VEHICLE one. That can't be right for a fusion whose whole point
     * is telling driving apart from walking, so every activity type other
     * than IN_VEHICLE (WALKING, ON_FOOT, STILL, TILTING, UNKNOWN, ...)
     * scores 0 regardless of confidence, matching the task's own
     * "TILTING/OTHER -> 0.0" example instead.
     */
    private fun scoreActivityRecognition(activity: ActivityRecognitionScore?): Float {
        if (activity == null || activity.activityType != DetectedActivity.IN_VEHICLE) return 0f
        return ((activity.confidencePercent - 50) / 50f).coerceIn(0f, 1f)
    }

    private fun scoreGps(velocity: VelocityUpdate?): Float {
        val filtered = velocity?.filteredVelocity ?: return 0f
        return if (filtered > GPS_VELOCITY_THRESHOLD_MPS) 1f else 0f
    }

    /** Reuses AccelerometerAnalyzer's own confidence directly — see class
     *  doc for why this isn't a second, parallel scoring scheme. */
    private fun scoreFft(window: SensorDataWindow?): Float {
        val currentWindow = window ?: return 0.1f
        return accelerometerAnalyzer.analyze(currentWindow)?.confidence ?: 0.1f
    }

    private fun scoreGyro(headingChangeDegPerSec: Float): Float =
        if (headingChangeDegPerSec < GYRO_STABLE_THRESHOLD_DEG_PER_SEC) 0.8f else 0.2f

    /**
     * GPS gets the same 30% weight as Activity Recognition despite being
     * the noisiest of the four (see LocationTracker's Kalman filter) for
     * one reason: it's the only signal measuring actual physical speed.
     * Activity Recognition is itself an ML classifier's best guess, and
     * the FFT/gyro scores are pattern heuristics (does this *look* like an
     * engine, does the phone *feel* steady) — GPS is the one signal
     * directly answering "is this thing moving at car speed", which is
     * what "driving" fundamentally means. Noisy-but-physical outweighs
     * clean-but-inferred.
     */
    private fun fuse(scores: ComponentScores): Float {
        return if (scores.arAvailable) {
            WEIGHT_AR * scores.ar + WEIGHT_GPS * scores.gps + WEIGHT_FFT * scores.fft + WEIGHT_GYRO * scores.gyro
        } else {
            // Renormalize across the remaining 3 weights so confidence
            // still spans the full 0-1 scale, rather than being silently
            // capped at 1 - WEIGHT_AR = 0.70 whenever AR is unavailable.
            val remainingWeight = WEIGHT_GPS + WEIGHT_FFT + WEIGHT_GYRO
            (WEIGHT_GPS * scores.gps + WEIGHT_FFT * scores.fft + WEIGHT_GYRO * scores.gyro) / remainingWeight
        }
    }

    private fun movingAverageOfLast(n: Int): Float {
        if (recentRawScores.isEmpty()) return 0f
        val window = recentRawScores.takeLast(n)
        return window.sum() / window.size
    }

    private fun describeReason(scores: ComponentScores): String {
        fun describe(name: String, value: Float) = when {
            value > 0.6f -> "strong $name"
            value < 0.4f -> "weak $name"
            else -> null
        }
        val parts = listOfNotNull(
            describe("AR", scores.ar).takeIf { scores.arAvailable },
            describe("GPS", scores.gps),
            describe("FFT", scores.fft),
            describe("gyro", scores.gyro)
        )
        return if (parts.isEmpty()) "all signals neutral" else parts.joinToString(", ")
    }

    private fun formatTransitionLog(change: DrivingStateChange, confidenceBefore: Float): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val formattedTimestamp = formatter.format(Date(change.timestamp))
        val locationPart = change.location?.let { "lat=${it.latitude}, lon=${it.longitude}" } ?: "location unknown"
        val direction = if (change.isDriving) "rose" else "dropped"
        return "Transition at $formattedTimestamp UTC, $locationPart, confidence $direction " +
            "from $confidenceBefore to ${change.confidence}"
    }
}
