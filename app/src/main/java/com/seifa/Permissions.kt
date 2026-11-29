package com.seifa

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * One thing Seifa needs from the phone, explained in a sentence.
 * [granted] is read fresh on every resume. Phone-maker settings that
 * apps can't read (auto-start, Xiaomi pop-ups) count as done once opened.
 */
data class PermissionStep(
    val key: String,
    @StringRes val title: Int,
    @StringRes val why: Int,
    @StringRes val button: Int,
    val icon: String,
    val granted: Boolean,
    val request: () -> Unit
)

/** Everything Seifa needs, in the order it should be asked. */
class PermissionSteps(val steps: List<PermissionStep>, val smsRestricted: Boolean) {
    val done: Int get() = steps.count { it.granted }
    val total: Int get() = steps.size
    val missing: List<PermissionStep> get() = steps.filter { !it.granted }
}

private const val VISITED_PREFS = "seifa_perm_visited"

/** A circle member only needs to be able to receive an urgent alert. */
private val MEMBER_PERMISSIONS = setOf("notifications", "full_screen", "popup", "autostart", "battery")

@Composable
fun rememberPermissionSteps(): PermissionSteps {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val runtimeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    // Android blocks text-message permission for apps installed from an APK
    // ("restricted setting"): the request then does nothing. After one try,
    // Allow opens App info instead, where it can be unlocked.
    var smsAsked by remember { mutableStateOf(false) }
    val visited = context.getSharedPreferences(VISITED_PREFS, Context.MODE_PRIVATE)
    fun markVisited(key: String) {
        visited.edit().putBoolean(key, true).apply()
        refresh++
    }
    fun appInfo() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    val member = AppMode.isMember(context)
    val steps = remember(refresh, smsAsked, member) { buildList {
        add(PermissionStep("location", R.string.perm_location, R.string.why_location, R.string.allow_location, "📍",
            has(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            runtimeLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Must be asked separately, after foreground location.
            add(PermissionStep("bg_location", R.string.perm_background_location, R.string.why_background_location, R.string.allow_all_time, "🗺️",
                has(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                if (!has(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
                    runtimeLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                } else {
                    runtimeLauncher.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                }
            })
            add(PermissionStep("activity", R.string.perm_activity, R.string.why_activity, R.string.perm_allow, "🚶",
                has(context, Manifest.permission.ACTIVITY_RECOGNITION)) {
                runtimeLauncher.launch(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION))
            })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(PermissionStep("notifications", R.string.perm_notifications, R.string.why_notifications, R.string.perm_allow, "🔔",
                has(context, Manifest.permission.POST_NOTIFICATIONS)) {
                runtimeLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            })
        }
        // Google Play builds don't text from the phone (the server does), so
        // there is no SMS permission to ask for.
        if (!com.seifa.BuildConfig.SERVER_SMS) add(PermissionStep("sms", R.string.perm_sms, R.string.why_sms, R.string.perm_allow, "✉️",
            has(context, Manifest.permission.SEND_SMS)) {
            if (!smsAsked) {
                smsAsked = true
                runtimeLauncher.launch(arrayOf(Manifest.permission.SEND_SMS))
            } else {
                context.startActivity(appInfo())
            }
        })
        add(PermissionStep("overlay", R.string.perm_overlay, R.string.why_overlay, R.string.perm_allow, "🔵",
            Settings.canDrawOverlays(context)) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
        })
        val power = context.getSystemService(PowerManager::class.java)
        add(PermissionStep("battery", R.string.perm_battery, R.string.why_battery, R.string.perm_allow, "🔋",
            power.isIgnoringBatteryOptimizations(context.packageName)) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                )
            }.onFailure {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val nm = context.getSystemService(NotificationManager::class.java)
            add(PermissionStep("full_screen", R.string.perm_full_screen, R.string.why_full_screen, R.string.perm_allow, "📱",
                nm.canUseFullScreenIntent()) {
                context.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${context.packageName}")))
            })
        }
        // Xiaomi blocks apps from opening screens from the background unless
        // "Display pop-up windows while running in the background" is on.
        if (Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco")) {
            add(PermissionStep("popup", R.string.perm_popup, R.string.why_popup, R.string.perm_open, "🪟",
                visited.getBoolean("popup", false)) {
                markVisited("popup")
                runCatching {
                    context.startActivity(
                        Intent("miui.intent.action.APP_PERM_EDITOR")
                            .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                            .putExtra("extra_pkgname", context.packageName)
                    )
                }.onFailure { context.startActivity(appInfo()) }
            })
        }
        // Some phone makers block apps from restarting themselves unless
        // "Auto-start" is on in their own settings, which apps can't read.
        if (autoStartIntents(context).isNotEmpty()) {
            add(PermissionStep("autostart", R.string.perm_autostart, R.string.why_autostart, R.string.perm_open, "🔄",
                visited.getBoolean("autostart", false)) {
                markVisited("autostart")
                openAutoStartSettings(context)
            })
        }
    }.filter { !member || it.key in MEMBER_PERMISSIONS } }
    return PermissionSteps(steps, !com.seifa.BuildConfig.SERVER_SMS && smsAsked && !has(context, Manifest.permission.SEND_SMS))
}

/** Phone-maker screens where "auto-start" / background launch is switched on. */
internal fun autoStartIntents(context: Context): List<Intent> {
    val maker = Build.MANUFACTURER.lowercase()
    val components = when {
        maker in setOf("xiaomi", "redmi", "poco") -> listOf(
            "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity"
        )
        maker in setOf("huawei", "honor") -> listOf(
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity"
        )
        maker in setOf("oppo", "realme", "oneplus") -> listOf(
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to "com.coloros.safecenter.startupapp.StartupAppListActivity"
        )
        maker == "vivo" -> listOf(
            "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
        )
        maker == "asus" -> listOf(
            "com.asus.mobilemanager" to "com.asus.mobilemanager.autostart.AutoStartActivity"
        )
        else -> emptyList() // Samsung: battery "Unrestricted" is what counts
    }
    val pm = context.packageManager
    return components
        .map { (pkg, cls) -> Intent().setComponent(android.content.ComponentName(pkg, cls)) }
        .filter { it.resolveActivity(pm) != null }
}

internal fun openAutoStartSettings(context: Context) {
    val intent = autoStartIntents(context).firstOrNull()
        ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(intent) }.onFailure {
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
    }
}

internal fun has(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
