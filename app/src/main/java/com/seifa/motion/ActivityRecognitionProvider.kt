package com.seifa.motion

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.PendingIntentCompat
import com.google.android.gms.location.ActivityRecognitionClient
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import javax.inject.Singleton

private const val ACTION_ACTIVITY_UPDATE = "com.seifa.motion.ACTIVITY_RECOGNITION_UPDATE"
private const val REQUEST_CODE = 1001
private const val ACTION_TRANSITION_UPDATE = "com.seifa.motion.ACTIVITY_TRANSITION_UPDATE"
private const val TRANSITION_REQUEST_CODE = 1002
private const val TAG = "ActivityRecognition"

/** How often Play Services should evaluate activity — not how often it
 *  actually reports (it only reports on a *change*, batched to at most
 *  this often). */
internal const val ACTIVITY_UPDATE_INTERVAL_MS = 5_000L

/** How often to ask Google again for activity updates while they aren't running. */
internal const val RETRY_EVERY_MS = 10_000L

data class ActivityRecognitionScore(
    /** A [com.google.android.gms.location.DetectedActivity] type constant. */
    val activityType: Int,
    val confidencePercent: Int,
    val timestamp: Long
)

/**
 * One event from Android's Activity Transition API, e.g. "IN_VEHICLE EXIT"
 * or "WALKING ENTER". [eventAtMs] is when the activity actually changed
 * (wall clock, converted from the event's elapsed-realtime stamp);
 * [receivedAtMs] is when Seifa got it. The gap is the detection + delivery
 * delay the pilot needs to measure.
 */
data class ActivityTransitionSignal(
    /** A [DetectedActivity] type constant. */
    val activityType: Int,
    /** [ActivityTransition.ACTIVITY_TRANSITION_ENTER] or [ActivityTransition.ACTIVITY_TRANSITION_EXIT]. */
    val transitionType: Int,
    val eventAtMs: Long,
    val receivedAtMs: Long
) {
    val enter: Boolean get() = transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER

    /** "WALKING ENTER", "IN_VEHICLE EXIT", ... */
    val label: String get() = "${activityName(activityType)} ${if (enter) "ENTER" else "EXIT"}"

    companion object {
        fun activityName(type: Int): String = when (type) {
            DetectedActivity.IN_VEHICLE -> "IN_VEHICLE"
            DetectedActivity.WALKING -> "WALKING"
            DetectedActivity.RUNNING -> "RUNNING"
            DetectedActivity.ON_BICYCLE -> "ON_BICYCLE"
            DetectedActivity.STILL -> "STILL"
            DetectedActivity.ON_FOOT -> "ON_FOOT"
            else -> "TYPE_$type"
        }
    }
}

/**
 * Wraps [ActivityRecognitionClient] to expose activity updates as a plain
 * [StateFlow], the same shape as every other sensor source in Phase 1
 * ([com.seifa.sensor.MotionSensorCollector], [com.seifa.location.LocationTracker]).
 *
 * This is a deliberate deviation from injecting [ActivityRecognitionClient]
 * directly into [DriveDetectionEngine]: unlike FusedLocationProviderClient's
 * simple callback-based API, ActivityRecognitionClient only delivers
 * results through a [android.app.PendingIntent] to a
 * [BroadcastReceiver] — there's no direct listener to hand a Flow-friendly
 * callback to. Wrapping that PendingIntent/BroadcastReceiver plumbing here
 * once means DriveDetectionEngine (and its tests) only ever see a Flow,
 * exactly like the other three sources.
 *
 * Two subscriptions run side by side:
 * - **Periodic samples** ([activityUpdates]): "most probable activity now,
 *   with confidence" — used by the fusion engine and stop detection.
 * - **Transitions** ([transitions]): Google's filtered ENTER/EXIT events
 *   for in-vehicle, walking, running, cycling and still. Designed for the
 *   "left the car and started walking" moment, and filtered against brief
 *   stops. Every event is written to the Developer & testing log with its
 *   delay, so pilot drives show how quickly and reliably they arrive.
 */
@Singleton
class ActivityRecognitionProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: ActivityRecognitionClient
) {
    private val _activityUpdates = MutableStateFlow<ActivityRecognitionScore?>(null)

    // Exposed as the plain Flow interface, not StateFlow: nothing outside
    // this class needs synchronous `.value` access, and keeping the public
    // contract to "just a Flow" is also what lets tests substitute any
    // Flow (including one that throws, to simulate AR being unavailable)
    // rather than being forced to fake a StateFlow specifically.
    val activityUpdates: Flow<ActivityRecognitionScore?> = _activityUpdates

    private val _transitions = MutableSharedFlow<ActivityTransitionSignal>(extraBufferCapacity = 16)

    /** Activity Transition API events, as they arrive. */
    val transitions: Flow<ActivityTransitionSignal> = _transitions

    private var transitionIntent: android.app.PendingIntent? = null

    private var isTracking = false
    /** True once Google accepted the request for activity updates. */
    @Volatile private var updatesAccepted = false
    @Volatile private var lastUpdateAtMs = 0L
    @Volatile private var lastTransitionAtMs = 0L
    @Volatile private var lastError: String? = null
    private var lastRetryMs = 0L

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACTIVITY_RECOGNITION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** One line for the Developer & testing screen. */
    fun diagnostics(nowMs: Long): String = when {
        !hasPermission() -> "BLOCKED: Physical activity permission is off"
        !updatesAccepted -> "not started" + (lastError?.let { " ($it)" } ?: "")
        else -> "last update " + age(nowMs, lastUpdateAtMs) + ", last walking/vehicle report " + age(nowMs, lastTransitionAtMs)
    }

    private fun age(nowMs: Long, atMs: Long) = if (atMs == 0L) "never" else "${(nowMs - atMs) / 1000} s ago"

    /**
     * A request made before the permission was granted fails and is never
     * repeated by Android. Called regularly: asks again once the
     * permission is there, until Google accepts.
     */
    @SuppressLint("MissingPermission")
    fun ensureUpdates(nowMs: Long) {
        if (!isTracking || updatesAccepted || !hasPermission()) return
        if (nowMs - lastRetryMs < RETRY_EVERY_MS) return
        lastRetryMs = nowMs
        val pi = pendingIntent ?: return
        requestUpdates(pi)
        startTransitions()
    }

    @SuppressLint("MissingPermission")
    private fun requestUpdates(pi: android.app.PendingIntent) {
        runCatching {
            client.requestActivityUpdates(ACTIVITY_UPDATE_INTERVAL_MS, pi)
                .addOnSuccessListener {
                    if (!updatesAccepted) PowerLog.add(context, "Activity updates: listening")
                    updatesAccepted = true
                    lastError = null
                }
                .addOnFailureListener {
                    lastError = it.javaClass.simpleName
                    PowerLog.add(context, "Activity updates unavailable: ${it.javaClass.simpleName}")
                }
        }.onFailure { lastError = it.javaClass.simpleName }
    }

    private var receiver: BroadcastReceiver? = null
    private var pendingIntent: android.app.PendingIntent? = null

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (isTracking) return

        val intent = Intent(ACTION_ACTIVITY_UPDATE).setPackage(context.packageName)
        val broadcastIntent = PendingIntentCompat.getBroadcast(
            context, REQUEST_CODE, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT, true
        ) ?: return
        pendingIntent = broadcastIntent

        val activityReceiver = object : BroadcastReceiver() {
            override fun onReceive(receivedContext: Context, received: Intent) {
                if (received.action == ACTION_TRANSITION_UPDATE) {
                    onTransitions(received)
                    return
                }
                if (!ActivityRecognitionResult.hasResult(received)) return
                val result = ActivityRecognitionResult.extractResult(received) ?: return
                val mostProbable = result.mostProbableActivity
                lastUpdateAtMs = System.currentTimeMillis()
                updatesAccepted = true
                _activityUpdates.value = ActivityRecognitionScore(
                    activityType = mostProbable.type,
                    confidencePercent = mostProbable.confidence,
                    timestamp = System.currentTimeMillis()
                )
            }
        }
        receiver = activityReceiver

        val filter = IntentFilter(ACTION_ACTIVITY_UPDATE).apply { addAction(ACTION_TRANSITION_UPDATE) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(activityReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(activityReceiver, filter)
        }

        requestUpdates(broadcastIntent)
        startTransitions()
        isTracking = true
    }

    @SuppressLint("MissingPermission")
    private fun startTransitions() {
        try {
            val intent = Intent(ACTION_TRANSITION_UPDATE).setPackage(context.packageName)
            val pi = PendingIntentCompat.getBroadcast(
                context, TRANSITION_REQUEST_CODE, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT, true
            ) ?: return
            transitionIntent = pi
            val transitions = buildList {
                for (type in listOf(DetectedActivity.IN_VEHICLE, DetectedActivity.WALKING, DetectedActivity.STILL)) {
                    add(ActivityTransition.Builder().setActivityType(type)
                        .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build())
                    add(ActivityTransition.Builder().setActivityType(type)
                        .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT).build())
                }
                for (type in listOf(DetectedActivity.RUNNING, DetectedActivity.ON_BICYCLE)) {
                    add(ActivityTransition.Builder().setActivityType(type)
                        .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build())
                }
            }
            client.requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), pi)
                .addOnSuccessListener { PowerLog.add(context, "Activity transitions: listening") }
                .addOnFailureListener {
                    Log.w(TAG, "Activity transitions unavailable", it)
                    PowerLog.add(context, "Activity transitions unavailable: ${it.javaClass.simpleName}")
                }
        } catch (e: Exception) {
            // Never let the transition subscription take the periodic samples down with it.
            Log.w(TAG, "Couldn't request activity transitions", e)
        }
    }

    private fun onTransitions(received: Intent) {
        if (!ActivityTransitionResult.hasResult(received)) return
        val result = ActivityTransitionResult.extractResult(received) ?: return
        val nowMs = System.currentTimeMillis()
        lastTransitionAtMs = nowMs
        val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
        for (event in result.transitionEvents) {
            val ageMs = ((nowElapsedNs - event.elapsedRealTimeNanos) / 1_000_000L).coerceAtLeast(0L)
            val signal = ActivityTransitionSignal(event.activityType, event.transitionType, nowMs - ageMs, nowMs)
            _transitions.tryEmit(signal)
            Log.i(TAG, "Transition ${signal.label}, ${ageMs} ms old")
            PowerLog.add(context, "AR transition: ${signal.label} (arrived ${"%.1f".format(ageMs / 1000f)} s after it happened)")
        }
    }

    @SuppressLint("MissingPermission") // same justification as startTracking(): the
    // ACTIVITY_RECOGNITION permission gates both requestActivityUpdates and
    // removeActivityUpdates, and the app-level runtime request/handling for
    // it lives outside this class.
    fun stopTracking() {
        if (!isTracking) return
        pendingIntent?.let { client.removeActivityUpdates(it) }
        transitionIntent?.let { runCatching { client.removeActivityTransitionUpdates(it) } }
        transitionIntent = null
        receiver?.let { context.unregisterReceiver(it) }
        receiver = null
        pendingIntent = null
        updatesAccepted = false
        isTracking = false
    }
}
