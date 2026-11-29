package com.seifa.motion

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Battery-saving switch and a short diagnostic log (Developer & testing):
 * when Seifa went to low power, what woke it, when a drive started or ended.
 * Kept in SharedPreferences, last [MAX] lines.
 */
object PowerLog {
    private const val PREFS = "seifa_power"
    private const val KEY_SAVER = "battery_saver"
    private const val KEY_LOG = "log"
    private const val MAX = 600

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    private val _saver = MutableStateFlow(false)
    val saverFlow: StateFlow<Boolean> = _saver

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Battery saving is OFF by default until it is proven on real drives. */
    fun saverOn(c: Context): Boolean = prefs(c).getBoolean(KEY_SAVER, false).also { _saver.value = it }

    fun setSaver(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(KEY_SAVER, on).apply()
        _saver.value = on
        add(c, if (on) "Battery saving turned ON" else "Battery saving turned OFF")
    }

    fun load(c: Context) {
        _lines.value = prefs(c).getString(KEY_LOG, "")!!.split('\n').filter { it.isNotBlank() }
        _saver.value = prefs(c).getBoolean(KEY_SAVER, false)
    }

    /**
     * The whole log as text for "Share log", oldest line first, with what a
     * reader needs to make sense of it: app build, phone, and the rules in force.
     */
    fun export(c: Context, rules: com.seifa.rules.SeifaRules, testTimings: String = ""): String {
        val lines = prefs(c).getString(KEY_LOG, "")!!.split('\n').filter { it.isNotBlank() }.reversed()
        val version = runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull()
        return buildString {
            appendLine("Seifa log, exported ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("Build $version (${if (com.seifa.BuildConfig.DEBUG) "pilot" else "Play"}) on ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}")
            appendLine("Rules: still ${rules.parking.stillMinutes} min, countdown ${rules.countdown.minutes} min, " +
                "alert ${rules.driverAlert.gentleSeconds}+${rules.driverAlert.urgentSeconds}+${rules.driverAlert.finalSeconds} s, " +
                "distance ${rules.countdown.distanceAlertM} m, walking ${rules.parking.walkingMinSteps} steps")
            if (testTimings.isNotBlank()) appendLine("*** $testTimings ***")
            appendLine("Battery saving ${if (saverOn(c)) "on" else "off"}")
            appendLine("----")
            lines.forEach { appendLine(it) }
        }
    }

    @Synchronized
    fun add(c: Context, message: String) {
        val stamp = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
        val current = prefs(c).getString(KEY_LOG, "")!!.split('\n').filter { it.isNotBlank() }
        val next = (listOf("$stamp  $message") + current).take(MAX)
        prefs(c).edit().putString(KEY_LOG, next.joinToString("\n")).apply()
        _lines.value = next
    }
}
