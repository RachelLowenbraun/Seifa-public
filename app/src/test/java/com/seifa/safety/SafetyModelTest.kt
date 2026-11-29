package com.seifa.safety

import com.seifa.journey.StopSignal
import com.seifa.rules.SeifaRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the driver sees of the countdown: when it appears and its colours (decided 17 Nov 2026). */
class SafetyModelTest {

    private val rules = SeifaRules.DEFAULT
    private val countdownMs = rules.countdown.minutes * 60_000L
    private val parkedAt = 1_000_000L

    private fun session(signal: StopSignal) = SafetySession(
        stoppedAtMs = parkedAt,
        confirmedStopAtMs = parkedAt,
        stopSignal = signal,
        vehicle = null,
        solo = false,
        stage = SafetyStage.BUFFER,
        stageEndsAtMs = parkedAt + countdownMs
    )

    private fun secondsLeft(s: Int) = parkedAt + countdownMs - s * 1000L

    @Test
    fun `parking confirmed by walking shows only the last minutes too (decided 22 Nov 2026)`() {
        assertFalse(rules.countdown.showWholeWhenWalking)
        val walked = session(StopSignal.WALKING_DETECTED)
        val visibleMs = rules.countdown.visibleMinutes * 60_000L
        if (countdownMs > visibleMs) assertTrue(walked.countdownHidden(parkedAt, rules))
        assertFalse(walked.countdownHidden(parkedAt + countdownMs - visibleMs, rules))
        assertEquals(minOf(countdownMs, visibleMs), walked.visibleCountdownMs(rules))
    }

    @Test
    fun `parking confirmed by standing still shows only the last minutes`() {
        val still = session(StopSignal.STATIONARY)
        val visibleMs = rules.countdown.visibleMinutes * 60_000L
        if (countdownMs > visibleMs) assertTrue(still.countdownHidden(parkedAt, rules))
        assertFalse(still.countdownHidden(parkedAt + countdownMs - visibleMs, rules))
        assertEquals(minOf(countdownMs, visibleMs), still.visibleCountdownMs(rules))
    }

    @Test
    fun `walking can be switched to show the whole countdown from the first second`() {
        val whole = rules.copy(countdown = rules.countdown.copy(showWholeWhenWalking = true))
        val walked = session(StopSignal.WALKING_DETECTED)
        assertFalse(walked.countdownHidden(parkedAt, whole))
        assertEquals(countdownMs, walked.visibleCountdownMs(whole))
        // Standing still stays quiet either way.
        val visibleMs = whole.countdown.visibleMinutes * 60_000L
        assertEquals(countdownMs > visibleMs, session(StopSignal.STATIONARY).countdownHidden(parkedAt, whole))
    }

    @Test
    fun `countdown is blue, then yellow, then red for the final minute`() {
        val s = session(StopSignal.WALKING_DETECTED)
        assertEquals(CountdownTone.BLUE, s.countdownTone(secondsLeft(120), rules))
        assertEquals(CountdownTone.BLUE, s.countdownTone(secondsLeft(91), rules))
        assertEquals(CountdownTone.YELLOW, s.countdownTone(secondsLeft(90), rules))
        assertEquals(CountdownTone.YELLOW, s.countdownTone(secondsLeft(61), rules))
        assertEquals(CountdownTone.RED, s.countdownTone(secondsLeft(60), rules))
        assertEquals(CountdownTone.RED, s.countdownTone(secondsLeft(1), rules))
    }

    @Test
    fun `demo timings fit the colours into their one-minute countdown`() {
        val demo = SeifaRules.demo()
        val s = session(StopSignal.STATIONARY).copy(stageEndsAtMs = parkedAt + 60_000L)
        assertEquals(CountdownTone.BLUE, s.countdownTone(parkedAt, demo))
        assertEquals(CountdownTone.YELLOW, s.countdownTone(parkedAt + 60_000L - 45_000L, demo))
        assertEquals(CountdownTone.RED, s.countdownTone(parkedAt + 60_000L - 30_000L, demo))
    }
}
