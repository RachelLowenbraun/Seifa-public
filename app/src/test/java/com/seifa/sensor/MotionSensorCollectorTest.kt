package com.seifa.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** 10ms between samples, i.e. 100Hz — matches [SAMPLING_PERIOD_US]. */
private const val SAMPLE_PERIOD_NANOS = 10_000_000L

class MotionSensorCollectorTest {

    private lateinit var context: Context
    private lateinit var sensorManager: SensorManager
    private lateinit var accelerometer: Sensor
    private lateinit var gyroscope: Sensor
    private lateinit var collector: MotionSensorCollector

    @Before
    fun setUp() {
        accelerometer = mockSensor(Sensor.TYPE_ACCELEROMETER)
        gyroscope = mockSensor(Sensor.TYPE_GYROSCOPE)

        // Mock SensorManager: startCollection/stopCollection exercise it,
        // and it's what would otherwise require real hardware to test.
        sensorManager = mock()
        whenever(sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)).thenReturn(accelerometer)
        whenever(sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)).thenReturn(gyroscope)

        context = mock()
        whenever(context.getSystemService(Context.SENSOR_SERVICE)).thenReturn(sensorManager)

        collector = MotionSensorCollector(context)
    }

    // ---- CircularBuffer: the storage backing the collector's window ----

    @Test
    fun `buffer never exceeds its capacity`() {
        val buffer = CircularBuffer<Float>(BUFFER_CAPACITY)
        repeat(500) { i -> buffer.add(i.toFloat()) }
        assertEquals(BUFFER_CAPACITY, buffer.toList().size)
    }

    @Test
    fun `old samples are evicted as new ones are added`() {
        val buffer = CircularBuffer<Float>(BUFFER_CAPACITY)
        repeat(305) { i -> buffer.add(i.toFloat()) } // 5 more than capacity
        val stored = buffer.toList()
        assertEquals(5f, stored.first())   // samples 0..4 were pushed out
        assertEquals(304f, stored.last())
    }

    @Test
    fun `wraps correctly exactly at capacity`() {
        val buffer = CircularBuffer<Float>(BUFFER_CAPACITY)
        repeat(BUFFER_CAPACITY) { i -> buffer.add(i.toFloat()) } // fills 0..299
        buffer.add(300f) // one more sample: must wrap and evict sample 0

        val stored = buffer.toList()
        assertEquals(BUFFER_CAPACITY, stored.size)
        assertEquals(1f, stored.first())
        assertEquals(300f, stored.last())
    }

    // ---- MotionSensorCollector ----

    @Test
    fun `flow emits a window every 5 samples, 50ms apart at 100Hz`() {
        // First 5 samples (indices 0..4) should trigger exactly one emission.
        repeat(SAMPLES_PER_EMISSION) { i ->
            collector.onSensorChanged(accelerometerEvent(i * SAMPLE_PERIOD_NANOS))
        }
        val firstWindow = collector.dataWindow.value
        assertNotNull("expected an emission after 5 samples", firstWindow)
        assertEquals(5, firstWindow!!.samples.size)

        // Next 5 samples (indices 5..9) should trigger the second emission.
        repeat(SAMPLES_PER_EMISSION) { i ->
            val sampleIndex = SAMPLES_PER_EMISSION + i
            collector.onSensorChanged(accelerometerEvent(sampleIndex * SAMPLE_PERIOD_NANOS))
        }
        val secondWindow = collector.dataWindow.value
        assertNotNull(secondWindow)
        assertEquals(10, secondWindow!!.samples.size)

        // 5 samples @ 100Hz = 50ms between consecutive emissions. Checking
        // this via the events' own injected timestamps (rather than
        // wall-clock sleeps) keeps the test deterministic.
        assertEquals(50_000_000L, secondWindow.timestampNanos - firstWindow.timestampNanos)
    }

    @Test
    fun `startCollection registers every available sensor exactly once`() {
        collector.startCollection()
        collector.startCollection() // idempotent: must not double-register

        verify(sensorManager, times(1)).registerListener(eq(collector), eq(accelerometer), eq(SAMPLING_PERIOD_US))
        verify(sensorManager, times(1)).registerListener(eq(collector), eq(gyroscope), eq(SAMPLING_PERIOD_US))
    }

    @Test
    fun `stopCollection unregisters the listener`() {
        collector.startCollection()
        collector.stopCollection()

        verify(sensorManager, times(1)).unregisterListener(collector)
    }

    @Test
    fun `missing gyroscope does not crash startCollection`() {
        whenever(sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)).thenReturn(null)
        val collectorWithoutGyro = MotionSensorCollector(context)

        collectorWithoutGyro.startCollection() // must not throw

        verify(sensorManager, times(1)).registerListener(
            eq(collectorWithoutGyro), eq(accelerometer), eq(SAMPLING_PERIOD_US)
        )
    }

    private fun mockSensor(sensorType: Int): Sensor {
        val sensor: Sensor = mock()
        whenever(sensor.type).thenReturn(sensorType)
        return sensor
    }

    private fun accelerometerEvent(timestampNanos: Long): SensorEvent =
        mockSensorEvent(Sensor.TYPE_ACCELEROMETER, floatArrayOf(1f, 0f, 0f), timestampNanos)

    private fun mockSensorEvent(type: Int, values: FloatArray, timestampNanos: Long): SensorEvent {
        val event: SensorEvent = mock()
        event.sensor = mockSensor(type)
        event.timestamp = timestampNanos

        // `values` is `public final float[]` with no setter. Mockito's
        // mock() allocates the instance via Objenesis without running
        // SensorEvent's constructor, so the field starts out null — the
        // only way in is reflection. setAccessible(true) bypasses the
        // compile-time "val can't be reassigned" restriction, which the JVM
        // permits for non-static final *instance* fields (unlike static
        // final constants, which get inlined and can't be changed this way).
        val valuesField = SensorEvent::class.java.getField("values")
        valuesField.isAccessible = true
        valuesField.set(event, values)

        return event
    }
}
