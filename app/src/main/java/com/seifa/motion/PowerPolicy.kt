package com.seifa.motion

/**
 * Decides when the battery-hungry sensors (GPS every second, accelerometer
 * and gyroscope at 100 Hz) are needed. The rest of the time Seifa only
 * listens to Android's low-power "in a vehicle" detection and to location
 * fixes the phone is getting anyway, and wakes the full sensors on a hint
 * that a drive may have started.
 *
 * Full sensors are on:
 *  - while [busy]: a drive, a safety check, or a manual Activate waiting for the car to move;
 *  - for [keepFullAfterMs] (10 minutes) after the last busy moment, so a
 *    drive that continues after a short stop is picked up straight away;
 *  - for [wakeHoldMs] after a wake hint, long enough to confirm a drive start;
 *  - for [startupFullMs] after monitoring starts (catches a drive already under way).
 *
 * Plain Kotlin, no Android, so it can be unit-tested.
 */
class PowerPolicy(
    // Defaults are set in SeifaRules (batterySaving).
    val keepFullAfterMs: Long = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.keepFullAfterDriveMinutes * 60_000L,
    val wakeHoldMs: Long = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.wakeHoldMinutes * 60_000L,
    val startupFullMs: Long = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.startupFullMinutes * 60_000L
) {
    private var fullUntilMs = Long.MIN_VALUE

    fun onStart(nowMs: Long) {
        fullUntilMs = maxOf(fullUntilMs, nowMs + startupFullMs)
    }

    /** A hint that a drive may have started (in-vehicle activity, a fast location fix). */
    fun onWake(nowMs: Long) {
        fullUntilMs = maxOf(fullUntilMs, nowMs + wakeHoldMs)
    }

    /** True when the full sensors should be running right now. */
    fun shouldRunFull(nowMs: Long, busy: Boolean): Boolean {
        if (busy) fullUntilMs = maxOf(fullUntilMs, nowMs + keepFullAfterMs)
        return busy || nowMs < fullUntilMs
    }
}
