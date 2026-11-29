package com.seifa.sensor

/**
 * A snapshot of the accelerometer's rolling buffer, emitted every 5 samples
 * (~50ms at 100Hz). Phase 2's FFT-based vibration analysis will consume
 * these windows directly — see [MotionSensorCollector] for why 100Hz is the
 * sampling rate that makes that analysis possible.
 */
data class SensorDataWindow(
    val samples: List<Float>,
    val timestampNanos: Long
)
