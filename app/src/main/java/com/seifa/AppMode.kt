package com.seifa

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How Seifa is used on this phone:
 *  - FULL: the driver's app. Watches for drives and runs safety checks
 *    (needs to run in the background all the time).
 *  - MEMBER: only in someone else's Safety Circle. Nothing runs in the
 *    background; alerts arrive as push notifications. Can be switched to
 *    FULL at any time in Settings.
 */
object AppMode {
    const val FULL = "full"
    const val MEMBER = "member"
    private const val PREFS = "seifa_mode"
    private const val KEY = "mode"

    private val _mode = MutableStateFlow<String?>(null)
    val mode: StateFlow<String?> = _mode.asStateFlow()

    fun current(context: Context): String {
        _mode.value?.let { return it }
        val m = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, FULL) ?: FULL
        _mode.value = m
        return m
    }

    fun isMember(context: Context) = current(context) == MEMBER

    fun set(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, mode).apply()
        _mode.value = mode
        if (mode == MEMBER) {
            com.seifa.service.background.MonitoringStarter.stop(context)
        } else {
            com.seifa.service.background.MonitoringStarter.ensureRunning(context, "switched to full Seifa", fromForeground = true)
        }
    }
}
