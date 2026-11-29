package com.seifa.motion

import android.util.Log
import com.seifa.sensor.SensorDataWindow
import org.apache.commons.math3.transform.DftNormalization
import org.apache.commons.math3.transform.FastFourierTransformer
import org.apache.commons.math3.transform.TransformType
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.cos

private const val TAG = "AccelerometerAnalyzer"

/** Sample rate MotionSensorCollector actually runs at — see that class for
 *  why 100Hz was chosen. Everything below is derived from this. */
internal const val SAMPLE_RATE_HZ = 100f

/**
 * The "true" analysis window: 2 seconds @ 100Hz. This is what actually
 * determines frequency resolution (0.5Hz/bin = 100Hz / 200 samples) — see
 * the class doc below for why the FFT itself doesn't run on exactly this
 * many samples.
 */
internal const val WINDOW_SIZE = 200

/**
 * Apache Commons Math's FastFourierTransformer only accepts power-of-2
 * input lengths (it implements radix-2 Cooley-Tukey, not a general-N FFT).
 * 200 isn't a power of 2, so the 200 real samples are zero-padded up to
 * this length before transforming. Zero-padding doesn't add information —
 * the true resolution is still set by [WINDOW_SIZE] above — but it does
 * let the FFT interpolate the spectrum more finely (256 bins instead of
 * 200), which only helps peak-frequency estimates.
 */
internal const val FFT_SIZE = 256

/** FFT_SIZE / 2 bins cover [0, Nyquist]; each bin is this many Hz wide. */
internal const val BIN_WIDTH_HZ = SAMPLE_RATE_HZ / FFT_SIZE

/**
 * Engine idle/cruising vibration and its harmonics. **Caveat:** at 100Hz
 * sampling, the Nyquist limit is 50Hz — the FFT here physically cannot
 * observe anything above that, so the "60Hz" upper bound is only reachable
 * on paper; in practice this band is really 20-50Hz until
 * MotionSensorCollector's sample rate goes up. Flagged rather than quietly
 * clamped to 50, since raising the sample rate later is a plausible fix and
 * would make the literal 60 meaningful again.
 */
internal const val ENGINE_BAND_LOW_HZ = 20f
internal const val ENGINE_BAND_HIGH_HZ = 60f

/** Just outside the engine band: not enough on its own, but not nothing —
 *  could be a rough idle, a revving engine, or engine + road noise mixing. */
internal const val EDGE_BAND_LOW_HZ = 10f
internal const val EDGE_BAND_HIGH_HZ = 80f

/**
 * Minimum peak spectral magnitude to treat as a real vibration rather than
 * sensor/hand noise. Derived empirically (see PR description / commit
 * notes): a stationary phone's noise floor (~0.05 m/s^2 std, typical MEMS
 * accelerometer) peaks around magnitude ~1.5 in this pipeline, while a
 * modest 0.5 m/s^2 engine-vibration amplitude peaks around ~25 — this
 * threshold sits safely between the two. **Needs revalidation against real
 * device recordings once available**; a phone held in a hand (vs. resting
 * on a surface) has a much noisier floor than this was tuned against.
 */
internal const val PEAK_MAGNITUDE_THRESHOLD = 2f

/** Peak magnitude at which the within-bucket confidence score saturates at
 *  its bucket's maximum. Same caveat as [PEAK_MAGNITUDE_THRESHOLD]. */
internal const val PEAK_MAGNITUDE_SATURATION = 10f

data class EngineVibrationScore(
    val dominantFrequency: Float,
    val confidence: Float,
    val timestamp: Long,
    val peakMagnitude: Float
)

/**
 * Turns a 2-second accelerometer window into a car-vibration confidence
 * score via FFT, so the rest of the app can reject "walking" and other
 * non-engine motion before it ever reaches a driving-detection decision.
 *
 * ### Frequency resolution
 * A 2-second window sampled at 100Hz gives a fundamental frequency
 * resolution of `100Hz / 200 samples = 0.5Hz per bin` — that's the finest
 * distinction the *observation* actually supports, independent of how the
 * FFT itself is padded. See [FFT_SIZE]'s doc for why the transform runs on
 * 256 zero-padded samples rather than 200 directly.
 *
 * ### Why the input is [SensorDataWindow]'s magnitude, not literal X-axis
 * [SensorDataWindow.samples] holds accelerometer *magnitude*
 * (`sqrt(x^2+y^2+z^2)`), not the raw X-axis — that's a deliberate deviation
 * from a literal "X-axis only" reading: magnitude is orientation-independent,
 * so vibration shows up regardless of how the phone is mounted or carried,
 * whereas a single axis would miss vibration whenever that axis happens to
 * be perpendicular to it. Re-buffering a second, per-axis stream in
 * [com.seifa.sensor.MotionSensorCollector] just for this would also undercut
 * that class's whole point of keeping memory bounded.
 *
 * ### Why the DC/gravity offset is removed before windowing
 * Every sample includes ~9.8 m/s^2 of gravity. Left in, that huge offset
 * doesn't stay neatly in bin 0 — a window function's own frequency response
 * has a main lobe a few bins wide, so the gravity term leaks into bin 1 and
 * beyond hard enough to completely bury a real vibration signal underneath
 * it (verified empirically while tuning this: leaving gravity in made bin 1
 * carry ~30x more energy than a genuine 25Hz/0.5 m/s^2 tone). Subtracting
 * the window's mean before applying the Hann window removes that offset
 * before it ever reaches the FFT.
 *
 * ### Why the Hann window matters
 * Cutting a continuous vibration signal off at an arbitrary 2-second
 * boundary is itself a discontinuity, which smears ("leaks") energy across
 * many neighboring bins instead of the one bin the real frequency belongs
 * in. Measured directly on a 25.2Hz test tone deliberately not aligned to a
 * bin: a plain (rectangular) window put ~7.6% of the peak's energy 5 bins
 * away; a Hann-tapered window put only ~0.35% there — roughly a 20x
 * reduction. That's what keeps a strong low-frequency component (footsteps,
 * or the gravity offset itself) from bleeding into the engine band and
 * producing a false positive.
 *
 * ### Returns synchronously
 * [analyze] is plain, non-suspending math — a 256-point real FFT completes
 * in well under a millisecond, so there's nothing to suspend on. Call it
 * from whatever coroutine context is already consuming
 * [com.seifa.sensor.MotionSensorCollector]'s flow; it never itself blocks
 * on I/O or a dispatcher switch.
 */
@Singleton
class AccelerometerAnalyzer @Inject constructor() {

    private val fft = FastFourierTransformer(DftNormalization.STANDARD)

    /**
     * Analyzes the most recent [WINDOW_SIZE] samples in [window]. Returns
     * `null` if the window doesn't have enough history yet (e.g. right
     * after the app starts collecting).
     */
    fun analyze(window: SensorDataWindow): EngineVibrationScore? {
        val spectrum = computeSpectrum(window, applyHannWindow = true) ?: return null

        // Bin 0 is DC; it's already been mean-subtracted away, but skip it
        // regardless since it's never a meaningful "frequency" anyway.
        val peakBin = (1 until spectrum.size).maxByOrNull { spectrum[it] } ?: return null
        val dominantFrequency = peakBin * BIN_WIDTH_HZ
        val peakMagnitude = spectrum[peakBin]

        return EngineVibrationScore(
            dominantFrequency = dominantFrequency,
            confidence = scoreConfidence(dominantFrequency, peakMagnitude),
            timestamp = System.currentTimeMillis(),
            peakMagnitude = peakMagnitude
        )
    }

    /**
     * Debug helper: logs the [topN] strongest frequency bins in [window].
     * Not called from any production code path — for manually inspecting
     * what a captured window actually looks like in the frequency domain
     * while tuning thresholds or diagnosing a bad classification.
     */
    fun debugPrintTopPeaks(window: SensorDataWindow, topN: Int = 5) {
        val spectrum = computeSpectrum(window, applyHannWindow = true)
        if (spectrum == null) {
            Log.d(TAG, "debugPrintTopPeaks: window too short (${window.samples.size} < $WINDOW_SIZE)")
            return
        }

        val topBins = (1 until spectrum.size).sortedByDescending { spectrum[it] }.take(topN)
        Log.d(TAG, "Top $topN frequency peaks:")
        topBins.forEachIndexed { rank, bin ->
            val freq = bin * BIN_WIDTH_HZ
            Log.d(TAG, "  #${rank + 1}: %.1f Hz, magnitude=%.3f".format(freq, spectrum[bin]))
        }
    }

    /**
     * Shared pipeline for [analyze] and [debugPrintTopPeaks]: take the last
     * [WINDOW_SIZE] samples, remove the DC/gravity offset, apply a Hann
     * window, zero-pad to [FFT_SIZE], and return the magnitude spectrum
     * (only the first half — the rest mirrors it for a real-valued input
     * and carries no new information).
     *
     * [applyHannWindow] defaults to true for every production call site;
     * it's exposed (internal, not private) so tests can directly compare
     * this exact pipeline with and without windowing to verify the
     * leakage-reduction claim above, rather than reimplementing the FFT
     * setup separately just to test it.
     */
    internal fun computeSpectrum(window: SensorDataWindow, applyHannWindow: Boolean = true): FloatArray? {
        val samples = window.samples
        if (samples.size < WINDOW_SIZE) return null

        val recent = samples.subList(samples.size - WINDOW_SIZE, samples.size)
        val mean = recent.sum() / WINDOW_SIZE

        val padded = DoubleArray(FFT_SIZE)
        for (i in 0 until WINDOW_SIZE) {
            val centered = recent[i] - mean
            val sample = if (applyHannWindow) centered * hannCoefficient(i) else centered
            padded[i] = sample.toDouble()
        }
        // Indices WINDOW_SIZE..FFT_SIZE-1 stay zero: the padding.

        val transformed = fft.transform(padded, TransformType.FORWARD)
        return FloatArray(FFT_SIZE / 2) { i -> transformed[i].abs().toFloat() }
    }

    private fun hannCoefficient(i: Int): Float =
        0.5f * (1f - cos((2f * Math.PI.toFloat() * i) / (WINDOW_SIZE - 1)))

    /**
     * Buckets by frequency range first (does this look like engine
     * vibration at all?), then scales within the bucket by how far the
     * peak's absolute magnitude sits above [PEAK_MAGNITUDE_THRESHOLD] —
     * *not* by how much it stands out from the window's mean magnitude
     * ("prominence"). Prominence was tried first and rejected: with ~127
     * spectral bins, pure noise's own peak-to-mean ratio is naturally 2-4x
     * from extreme-value statistics alone (confirmed empirically: 98% of
     * pure-noise trials cleared a prominence-of-2 gate), so it can't tell a
     * real tone apart from noise. Absolute magnitude can, because it's
     * tied to actual physical vibration energy rather than a ratio that's
     * elevated by chance whenever you look at enough bins.
     */
    private fun scoreConfidence(dominantFrequency: Float, peakMagnitude: Float): Float {
        val inEngineBand = dominantFrequency in ENGINE_BAND_LOW_HZ..ENGINE_BAND_HIGH_HZ
        val inEdgeBand = dominantFrequency in EDGE_BAND_LOW_HZ..<ENGINE_BAND_LOW_HZ ||
            dominantFrequency in ENGINE_BAND_HIGH_HZ..EDGE_BAND_HIGH_HZ

        val magnitudeFactor = ((peakMagnitude - PEAK_MAGNITUDE_THRESHOLD) /
            (PEAK_MAGNITUDE_SATURATION - PEAK_MAGNITUDE_THRESHOLD)).coerceIn(0f, 1f)

        val score = when {
            inEngineBand && peakMagnitude > PEAK_MAGNITUDE_THRESHOLD -> 0.7f + 0.3f * magnitudeFactor
            inEdgeBand && peakMagnitude > PEAK_MAGNITUDE_THRESHOLD -> 0.3f + 0.3f * magnitudeFactor
            // Below the noise-floor threshold, or the right magnitude but
            // the wrong frequency entirely (e.g. footsteps): capped low
            // regardless of how strong that irrelevant signal is — a loud
            // walking cadence isn't "more car-like" than a quiet one.
            else -> (0.1f + 0.1f * magnitudeFactor).coerceAtMost(0.25f)
        }
        return score.coerceIn(0f, 1f)
    }
}
