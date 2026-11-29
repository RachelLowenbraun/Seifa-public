package com.seifa.journey

import com.seifa.location.LatLng

/**
 * What the phone itself appears to be doing, reduced from Play Services'
 * DetectedActivity types to the handful the stop logic actually cares
 * about. Kept free of Android/Play Services types so the whole journey
 * state machine runs (and is tested) as plain Kotlin.
 */
enum class MotionActivity { IN_VEHICLE, ON_FOOT, ON_BICYCLE, STILL, UNKNOWN }

/**
 * One fused reading, produced every engine tick (~500ms). Everything the
 * journey logic needs and nothing more: speed for stopped/moving, position
 * for the vehicle location and walking-away distance, the activity
 * classifier for "in a car" vs "on foot", and the fusion engine's own
 * driving verdict as a secondary resume/start signal.
 */
data class JourneySample(
    val timestampMs: Long,
    val location: LatLng?,
    val accuracyM: Float?,
    /** False when the latest fix was too inaccurate to trust, or there's no fix at all. */
    val gpsValid: Boolean,
    /** Kalman-filtered speed in m/s; null when no speed estimate exists yet. */
    val speedMps: Float?,
    val activity: MotionActivity = MotionActivity.UNKNOWN,
    val activityConfidence: Int = 0,
    /** The 4-signal fusion engine's current driving verdict. */
    val engineDriving: Boolean = false,
    /**
     * When Android's Activity Transition API last reported "started
     * walking/running" (WALKING or RUNNING ENTER), as wall-clock time of
     * the activity itself — or null if it hasn't, or a later IN_VEHICLE
     * ENTER replaced it. Unlike [activity] (a periodic sample), this is
     * Google's filtered transition event, designed for exactly the
     * "got out of the car and walked off" moment.
     */
    val walkingTransitionAtMs: Long? = null,
    /**
     * Running total of steps from the phone's step detector, or null when
     * the phone has none. Only differences matter: a vehicle creeping
     * forward in traffic moves the phone with (almost) no steps.
     *
     * Null also when the total could not be confirmed as up to date (see
     * SignalRules.stepsFreshSeconds): unknown is never treated as zero.
     */
    val stepCount: Long? = null,
    /**
     * The step total as last heard from the phone, even if not confirmed
     * current. It may lag, so "it didn't rise" proves nothing — but a RISE
     * is proof that steps were taken. Used only as positive evidence of
     * walking. Null without a step sensor.
     */
    val stepTotalRaw: Long? = null
)

/** Where the vehicle was left, with an honest accuracy estimate. */
data class VehicleFix(
    val location: LatLng,
    /** Estimated error radius in meters; null if unknown. */
    val accuracyM: Float?,
    val fixedAtMs: Long,
    /** How many GPS fixes were averaged into [location]. */
    val sampleCount: Int
)

/**
 * Where a journey is.
 *
 * - [IDLE]: no drive in progress.
 * - [DRIVING]: a drive is in progress.
 * - [STOPPED]: the car stood still for a few seconds. Undecided — a traffic
 *   light, a jam or the start of parking. Nothing is shown; the car moving
 *   again simply continues the drive.
 * - [PARKED]: parking is confirmed (the driver walked, or the car stayed
 *   put for the full still time). Only now does the safety check exist.
 */
enum class JourneyPhase { IDLE, DRIVING, STOPPED, PARKED }

/** Why a journey was considered started. Recorded for the pilot. */
enum class StartSignal {
    /** Seifa's motion engine (sensors + GPS) said "driving". */
    MOTION_FUSION,
    /** Driving speed held for a few seconds. */
    FAST_SPEED,
    /** Slow driving: speed held with almost no steps, or with Google saying "in vehicle". */
    SLOW_SPEED,
    /** Heavy traffic: a clear distance covered while Google said "in vehicle". */
    CRAWL,
    /** The driver tapped "Activate". */
    MANUAL
}

/** What confirmed that the vehicle is parked. Stored by name; don't rename. */
enum class StopSignal {
    /** The car stayed put for the full still time with no walking seen. */
    STATIONARY,
    /** The driver was seen walking (steps, Android's walking report, or Google "on foot"). */
    WALKING_DETECTED,
    /** GPS disappeared while driving (garage, basement) and the phone was no longer in a vehicle. */
    GPS_LOST,
    /** Not a real stop: the driver started "Test alerts" from the app. */
    TEST,
    /** The driver chose "Close" on the floating button while stopped: arrived, everyone out. */
    DRIVER_CLOSED
}

/** Why the car is considered to be driving again. Recorded for the pilot. */
enum class ResumeReason {
    /** Speed a person on foot doesn't reach, held for a few seconds. */
    SPEED,
    /** The phone moved clearly away with Google saying "in vehicle". */
    VEHICLE_MOVED,
    /** The phone moved clearly away with (almost) no steps: it moved with the car. */
    VEHICLE_MOVED_NO_STEPS,
    /** Seifa's motion engine reported driving again. */
    MOTION_FUSION
}

sealed class JourneyEvent {
    abstract val atMs: Long

    /** [note] carries the values the decision was made on, for the testing log. */
    data class DriveStarted(
        override val atMs: Long,
        val location: LatLng?,
        val signal: StartSignal,
        val note: String = ""
    ) : JourneyEvent()

    /** DRIVING -> STOPPED: the car is standing. Undecided; nothing is shown. */
    data class StopCandidate(
        override val atMs: Long,
        val stoppedAtMs: Long
    ) : JourneyEvent()

    /** STOPPED -> DRIVING: the stop was temporary; the same drive goes on. */
    data class DriveContinued(
        override val atMs: Long,
        val stoppedForMs: Long,
        val reason: ResumeReason,
        val note: String = ""
    ) : JourneyEvent()

    /**
     * Parking is confirmed: the safety check starts now.
     *
     * [stoppedAtMs] is when the vehicle actually came to rest, which is
     * earlier than [atMs] (when parking was confirmed).
     */
    data class Parked(
        override val atMs: Long,
        val stoppedAtMs: Long,
        val vehicle: VehicleFix?,
        val signal: StopSignal,
        val note: String = ""
    ) : JourneyEvent()

    /** A better estimate of where the vehicle is parked became available. */
    data class VehicleLocationRefined(
        override val atMs: Long,
        val vehicle: VehicleFix
    ) : JourneyEvent()

    /**
     * Driving again after parking was confirmed.
     *
     * [otherVehicle] is true when the driver had walked away from the
     * parked vehicle and the new drive began far from it — they got into a
     * different vehicle. That must NOT close the check for the parked one.
     */
    data class DrivingResumed(
        override val atMs: Long,
        val stoppedForMs: Long,
        val reason: ResumeReason,
        val otherVehicle: Boolean = false,
        /** How far from the parked vehicle the new movement began (m), if known. */
        val startDistanceFromVehicleM: Float? = null,
        val note: String = ""
    ) : JourneyEvent()

    /** A manual start never saw the vehicle move in time, so it was dropped. */
    data class ManualStartExpired(override val atMs: Long) : JourneyEvent()

    /** The driver's (phone's) position while the vehicle is parked. */
    data class DriverPosition(
        override val atMs: Long,
        val location: LatLng,
        val accuracyM: Float?,
        val distanceFromVehicleM: Float?,
        val onFoot: Boolean,
        /** True when the driver is moving on foot (steps counted or Google "on foot") since leaving the car. */
        val walking: Boolean = false
    ) : JourneyEvent()
}
