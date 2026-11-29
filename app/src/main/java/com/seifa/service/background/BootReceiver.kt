package com.seifa.service.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

private const val TAG = "BootReceiver"

/**
 * Brings Seifa back without the driver doing anything:
 * - after the phone restarts (including the "quick boot" some phone
 *   makers use instead of the standard broadcast),
 * - after the app is updated — Android stops the old version's service
 *   and nothing would restart it otherwise.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in HANDLED) return
        Log.i(TAG, "$action: making sure Seifa is running")
        MonitoringStarter.event(
            context,
            if (action == Intent.ACTION_MY_PACKAGE_REPLACED) "App updated" else "Phone restarted"
        )
        if (action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            SafetyWarnings.onPhoneRestarted(context, System.currentTimeMillis())
        }
        MonitoringStarter.scheduleWatchdog(context)
        MonitoringStarter.ensureRunning(context, action.substringAfterLast('.'))
    }

    private companion object {
        val HANDLED = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
    }
}
