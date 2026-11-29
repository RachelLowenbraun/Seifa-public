package com.seifa.motion

import com.seifa.sensor.SensorDataWindow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

private const val GRAVITY = 9.81f

class AccelerometerAnalyzerTest {

    private val analyzer = AccelerometerAnalyzer()

    // ---- 1. Simulated engine vibration ----

    @Test
    fun `25Hz engine vibration is detected with high confidence`() {
        val window = windowOf(sineSamples(frequencyHz = 25.0, amplitude = 0.5f))
        val score = analyzer.analyze(window)!!

        assertTrue("expected ~25Hz, got ${score.dominantFrequency}", abs(score.dominantFrequency - 25f) < 1f)
        assertTrue("expected confidence > 0.7, got ${score.confidence}", score.confidence > 0.7f)
    }

    // ---- 2. Simulated walking ----

    @Test
    fun `2Hz walking cadence is detected with low confidence`() {
        val window = windowOf(sineSamples(frequencyHz = 2.0, amplitude = 0.3f, noiseAmplitude = 0.09f, seed = 1))
        val score = analyzer.analyze(window)!!

        assertTrue("expected ~2Hz, got ${score.dominantFrequency}", abs(score.dominantFrequency - 2f) < 1f)
        assertTrue("expected confidence < 0.3, got ${score.confidence}", score.confidence < 0.3f)
    }

    // ---- 3. Simulated stationary (noise only) ----

    @Test
    fun `stationary noise floor yields low confidence`() {
        // Repeated across several seeds rather than one, since this is
        // exactly the scenario a weaker discriminator (see class doc's
        // note on why "prominence" was rejected) could pass by luck on a
        // single seed and still be broken in general.
        for (seed in 0 until 20) {
            val window = windowOf(noiseSamples(amplitude = 0.09f, seed = seed))
            val score = analyzer.analyze(window)!!
            assertTrue(
                "seed=$seed expected confidence < 0.2, got ${score.confidence} (peak=${score.peakMagnitude})",
                score.confidence < 0.2f
            )
        }
    }

    // ---- 4. Mixed signal: engine + noise ----

    @Test
    fun `25Hz engine signal remains dominant under added noise`() {
        val window = windowOf(sineSamples(frequencyHz = 25.0, amplitude = 0.5f, noiseAmplitude = 0.17f, seed = 2))
        val score = analyzer.analyze(window)!!

        assertTrue("expected ~25Hz dominant even with noise, got ${score.dominantFrequency}",
            abs(score.dominantFrequency - 25f) < 1f)
    }

    // ---- 5. Performance ----

    @Test
    fun `FFT analysis of a full window completes well under 100ms`() {
        val window = windowOf(sineSamples(frequencyHz = 25.0, amplitude = 0.5f))

        val start = System.nanoTime()
        val score = analyzer.analyze(window)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000.0

        assertNotNull(score)
        assertTrue("expected <100ms, took ${elapsedMs}ms", elapsedMs < 100.0)
    }

    // ---- 6. Hann window reduces spectral leakage ----

    @Test
    fun `Hann window reduces spectral leakage versus no windowing`() {
        // 25.2Hz is deliberately NOT aligned to an FFT bin (bins are
        // 100Hz/256 = 0.390625Hz apart), so a rectangular (unwindowed)
        // transform is guaranteed to leak energy into neighboring bins.
        val window = windowOf(sineSamples(frequencyHz = 25.2, amplitude = 0.5f))

        val rectangular = analyzer.computeSpectrum(window, applyHannWindow = false)!!
        val hann = analyzer.computeSpectrum(window, applyHannWindow = true)!!

        val rectangularLeakage = sidebandRatio(rectangular)
        val hannLeakage = sidebandRatio(hann)

        assertTrue(
            "Hann leakage ($hannLeakage) should be much smaller than rectangular ($rectangularLeakage)",
            hannLeakage * 5f < rectangularLeakage
        )
    }

    /** Energy 5 bins away from the peak, as a fraction of the peak itself —
     *  a direct measure of how much a window function smears the spectrum. */
    private fun sidebandRatio(spectrum: FloatArray): Float {
        val peakBin = (1 until spectrum.size).maxBy { spectrum[it] }
        val sidebandBin = (peakBin + 5).coerceAtMost(spectrum.size - 1)
        return spectrum[sidebandBin] / spectrum[peakBin]
    }

    private fun windowOf(samples: FloatArray): SensorDataWindow =
        SensorDataWindow(samples = samples.toList(), timestampNanos = 0L)

    private fun sineSamples(
        frequencyHz: Double,
        amplitude: Float,
        noiseAmplitude: Float = 0f,
        seed: Int = 0
    ): FloatArray {
        val random = Random(seed)
        return FloatArray(WINDOW_SIZE) { i ->
            val t = i / SAMPLE_RATE_HZ
            val noise = if (noiseAmplitude > 0f) random.nextFloat() * 2 * noiseAmplitude - noiseAmplitude else 0f
            GRAVITY + amplitude * sin(2 * PI * frequencyHz * t).toFloat() + noise
        }
    }

    private fun noiseSamples(amplitude: Float, seed: Int): FloatArray {
        val random = Random(seed)
        return FloatArray(WINDOW_SIZE) {
            GRAVITY + (random.nextFloat() * 2 * amplitude - amplitude)
        }
    }
}
