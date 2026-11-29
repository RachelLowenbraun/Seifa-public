package com.seifa.safety.notify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.seifa.R
import com.seifa.safety.SafetyStage

private const val TAG = "AlarmSounder"

/**
 * The sounds of a driver alert, played on the *alarm* stream (like an
 * alarm clock) so silent and vibrate mode don't mute them. The volume
 * starts low and rises steadily to full; the driver's own alarm volume is
 * put back afterwards:
 *
 * | Stage                     | Sound                                         |
 * |---------------------------|-----------------------------------------------|
 * | Countdown appears (float) | one quiet Bell A ([chimeOnce])                |
 * | Blue screen, step 1       | Bell A, closer and closer, getting louder     |
 * | Blue screen, step 2       | the ring every 10 s (SeifaRules)              |
 * | Red screen                | the ring every 5 s (SeifaRules)               |
 * | Safety Circle alerted     | the ring, without pause                       |
 *
 * Vibration runs with every ring. Only a "total silence" Do Not Disturb
 * mode can still block alarms.
 */
class AlarmSounder(private val context: Context) {

    private enum class Pattern { NONE, BELLS, EVERY_10_S, EVERY_5_S, SIREN }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var savedAlarmVolume: Int? = null
    @Volatile private var pattern = Pattern.NONE
    /** When the first alert started; the volume grows from here. */
    private var alertStartedAtMs: Long? = null

    /** Raises the volume step by step while an alert is running. */
    private val ramp = object : Runnable {
        override fun run() {
            if (pattern == Pattern.NONE) return
            applyLevel()
            handler.postDelayed(this, 2_000L)
        }
    }

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private val repeatRing = object : Runnable {
        override fun run() {
            val every = when (pattern) {
                Pattern.EVERY_10_S -> com.seifa.rules.SeifaRules.DEFAULT.driverAlert.urgentRingEverySeconds * 1000L
                Pattern.EVERY_5_S -> com.seifa.rules.SeifaRules.DEFAULT.driverAlert.finalRingEverySeconds * 1000L
                else -> return
            }
            applyLevel()
            playOnce(R.raw.seifa_ring)
            handler.postDelayed(this, every)
        }
    }

    /**
     * Step 1: Bell A again and again; the gap shrinks steadily from
     * gentleBellFirstGapSeconds to gentleBellLastGapSeconds (SeifaRules).
     */
    private val bells = object : Runnable {
        override fun run() {
            if (pattern != Pattern.BELLS) return
            applyLevel()
            playOnce(R.raw.seifa_gentle)
            val r = com.seifa.rules.SeifaRules.DEFAULT.driverAlert
            val elapsed = System.currentTimeMillis() - (alertStartedAtMs ?: System.currentTimeMillis())
            val share = (elapsed / (r.gentleSeconds * 1000f)).coerceIn(0f, 1f)
            val gapS = r.gentleBellFirstGapSeconds - (r.gentleBellFirstGapSeconds - r.gentleBellLastGapSeconds) * share
            handler.postDelayed(this, (gapS * 1000).toLong())
        }
    }

    /**
     * One quiet Bell A when the countdown appears on the floating button
     * (SeifaRules: countdown.chimeWhenShown). Played at the alerts'
     * starting volume, with a short buzz; the driver's alarm volume is put
     * back when it ends. Skipped if an alert is already sounding.
     */
    fun chimeOnce() {
        handler.post {
            if (pattern != Pattern.NONE) return@post
            try {
                if (savedAlarmVolume == null) savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                audio.setStreamVolume(AudioManager.STREAM_ALARM, (max * START_LEVEL).toInt().coerceIn(1, max), 0)
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't set alarm volume", e)
            }
            releasePlayer()
            player = create(R.raw.seifa_gentle, looping = false)?.apply {
                setOnCompletionListener {
                    if (player === it) releasePlayer()
                    if (pattern == Pattern.NONE) stopAll()
                }
                start()
            }
            if (player == null) stopAll() else vibrate(longArrayOf(0, 300), repeat = false)
        }
    }

    /** Call on every state change; the sound only changes when the stage does. */
    @Synchronized
    fun update(stage: SafetyStage?) {
        val wanted = when (stage) {
            null, SafetyStage.BUFFER -> Pattern.NONE
            SafetyStage.GENTLE -> Pattern.BELLS
            SafetyStage.URGENT -> Pattern.EVERY_10_S
            SafetyStage.FINAL_COUNTDOWN -> Pattern.EVERY_5_S
            SafetyStage.CIRCLE_ALERTED -> Pattern.SIREN
        }
        if (wanted == pattern) return
        pattern = wanted
        handler.post { apply(wanted) }
    }

    private fun apply(wanted: Pattern) {
        handler.removeCallbacks(repeatRing)
        handler.removeCallbacks(bells)
        handler.removeCallbacks(ramp)
        releasePlayer()
        if (wanted == Pattern.NONE) {
            alertStartedAtMs = null
            stopAll()
            return
        }
        if (alertStartedAtMs == null) alertStartedAtMs = System.currentTimeMillis()
        applyLevel()
        handler.postDelayed(ramp, 2_000L)
        when (wanted) {
            // DECIDED 22 Nov 2026: step 1 is Bell A, repeating closer together, not the ring.
            Pattern.BELLS -> bells.run()
            Pattern.EVERY_10_S, Pattern.EVERY_5_S -> repeatRing.run()
            Pattern.SIREN -> playLooping(R.raw.seifa_ring) // the usual ring, continuously (no siren)
            Pattern.NONE -> Unit
        }
    }

    private fun playOnce(res: Int) {
        releasePlayer()
        player = create(res, looping = false)?.apply {
            setOnCompletionListener { if (player === it) releasePlayer() }
            start()
        }
        vibrate(longArrayOf(0, 700, 300, 700), repeat = false)
    }

    private fun playLooping(res: Int) {
        player = create(res, looping = true)?.apply { start() }
        vibrate(longArrayOf(0, 1000, 300), repeat = true)
    }

    private fun create(res: Int, looping: Boolean): MediaPlayer? = try {
        MediaPlayer().apply {
            setAudioAttributes(attributes)
            setDataSource(context, Uri.parse("android.resource://${context.packageName}/$res"))
            isLooping = looping
            prepare()
        }
    } catch (e: Exception) {
        Log.e(TAG, "Couldn't prepare alert sound", e)
        null
    }

    /**
     * Gentle start: the first ring plays at about a quarter of full volume,
     * then the volume climbs steadily and reaches full after [RAMP_MS]
     * (around the time the screen turns red), so the driver isn't startled
     * but can't sleep through it either.
     */
    private fun applyLevel() {
        try {
            if (savedAlarmVolume == null) savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            val elapsed = System.currentTimeMillis() - (alertStartedAtMs ?: System.currentTimeMillis())
            val fraction = if (pattern == Pattern.SIREN) 1f
            else (START_LEVEL + (1f - START_LEVEL) * (elapsed.toFloat() / RAMP_MS)).coerceIn(START_LEVEL, 1f)
            val target = (max * fraction).toInt().coerceIn(1, max)
            if (audio.getStreamVolume(AudioManager.STREAM_ALARM) != target) {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't set alarm volume", e)
        }
    }

    private companion object {
        // Both set in SeifaRules (driverAlert).
        val START_LEVEL: Float get() = com.seifa.rules.SeifaRules.DEFAULT.driverAlert.volumeStart
        val RAMP_MS: Float get() = com.seifa.rules.SeifaRules.DEFAULT.driverAlert.volumeRampSeconds * 1000f
    }

    private fun stopAll() {
        runCatching { vibrator()?.cancel() }
        savedAlarmVolume?.let { runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) } }
        savedAlarmVolume = null
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        runCatching { p.release() }
    }

    private fun vibrate(pattern: LongArray, repeat: Boolean) {
        val v = vibrator() ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, if (repeat) 0 else -1), attributes)
            } else {
                @Suppress("DEPRECATION") v.vibrate(pattern, if (repeat) 0 else -1)
            }
        }
    }

    private fun vibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
        }
}
