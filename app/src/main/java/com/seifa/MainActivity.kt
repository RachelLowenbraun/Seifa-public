package com.seifa

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.seifa.journey.JourneyPhase
import com.seifa.safety.DriverProfile
import com.seifa.safety.SafetyContact
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyUiState
import com.seifa.rules.SeifaRules
import com.seifa.rules.TestOverrides
import com.seifa.rules.minutesMs
import com.seifa.rules.secondsMs
import kotlin.math.roundToInt
import com.seifa.safety.data.MAX_SAFETY_CONTACTS
import com.seifa.safety.ui.AlertActivity
import com.seifa.safety.ui.CarLocationMap
import com.seifa.safety.data.SavedCarLocation
import com.seifa.safety.notify.WhatsAppSettings
import com.seifa.safety.ui.HoldToConfirmButton
import com.seifa.safety.ui.formatCountdown
import com.seifa.service.background.MonitoringStarter
import com.seifa.safety.data.setMonitoringEnabled
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay

/**
 * Home screen: Seifa on/off and live status, the driver's details, the
 * Safety Circle, and the permissions Seifa needs to work reliably.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onResume() {
        super.onResume()
        // Always on: opening the app (or coming back from granting a
        // permission) starts monitoring if it isn't running. From the
        // foreground Android always allows this.
        // Opening the app always means Seifa is on — this also clears a
        // switch-off saved by an earlier test version that had a Stop button.
        setMonitoringEnabled(this, true)
        MonitoringStarter.ensureRunning(this, "app opened", fromForeground = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = SeifaColorScheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SeifaApp()
                }
            }
        }
    }
}

@Composable
internal fun StatusCard(
    state: SafetyUiState,
    onConfirm: () -> Unit,
    onActivate: () -> Unit,
    onSolo: (Boolean) -> Unit,
    onOpenAlert: () -> Unit
) {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.session) {
        while (state.session != null) {
            now.longValue = System.currentTimeMillis()
            delay(500)
        }
    }
    val problem by MonitoringStarter.problem.collectAsState()
    val session = state.session
    // A Solo trip's parking is not a check: show "deactivated", never a countdown.
    // During the silent part of the countdown the screen still reads as a trip.
    val silent = session?.countdownHidden(now.longValue, state.config) == true
    val check = session?.takeUnless { it.solo || silent }
    val tripShown = state.onTrip || silent
    val soloNow = session?.solo == true || (tripShown && state.solo)
    val status = when {
        !state.monitoring -> stringResource(R.string.home_status_starting)
        check != null && check.stage != SafetyStage.BUFFER -> stringResource(R.string.home_status_alert)
        check != null -> stringResource(R.string.home_status_stopped, formatCountdown(check.remainingMs(now.longValue) ?: 0))
        soloNow -> stringResource(R.string.home_status_solo)
        tripShown -> stringResource(R.string.home_status_driving)
        else -> stringResource(R.string.home_status_idle)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Seifa", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(status, style = MaterialTheme.typography.titleMedium)
            if (!state.monitoring && problem != null) {
                Text(problem!!, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            when {
                check != null && check.stage != SafetyStage.BUFFER ->
                    Button(onClick = onOpenAlert, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.home_open_alert)) }
                check != null ->
                    HoldToConfirmButton(
                        label = stringResource(R.string.home_confirm_now),
                        onConfirmed = onConfirm,
                        background = Color(0xFF2E7D32)
                    )
                state.monitoring && soloNow ->
                    OutlinedButton(onClick = { onSolo(false) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.home_solo_off))
                    }
                state.monitoring && state.phase == JourneyPhase.IDLE && check == null ->
                    Button(onClick = onActivate, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        Text(stringResource(R.string.home_activate))
                    }
                state.monitoring && tripShown ->
                    HoldToConfirmButton(
                        label = stringResource(R.string.home_solo_hold),
                        onConfirmed = { onSolo(true) },
                        background = Color(0xFF5F6368)
                    )
            }
            // No Stop button: Seifa stays on at all times.
        }
    }
}

@Composable
internal fun ProfileCard(profile: DriverProfile, onSave: (String, String) -> Unit, showHeader: Boolean = true) {
    val context = LocalContext.current
    var name by rememberSaveable(profile.name) { mutableStateOf(profile.name) }
    var phone by rememberSaveable(profile.phone) { mutableStateOf(profile.phone) }
    var autoFailed by remember { mutableStateOf(false) }

    // Fill in the driver's own name and number from the phone; no typing needed.
    fun autofill() {
        val found = OwnProfile.read(context)
        val newName = name.ifBlank { found.name }
        val newPhone = phone.ifBlank { found.phone }
        autoFailed = newPhone.isBlank() || newName.isBlank()
        if (newName != profile.name || newPhone != profile.phone) {
            name = newName
            phone = newPhone
            onSave(newName, newPhone)
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { autofill() }
    LaunchedEffect(Unit) {
        if (profile.name.isBlank() || profile.phone.isBlank()) permissionLauncher.launch(OwnProfile.permissions)
    }
    // Leaving the screen saves straight away (no waiting for the pause).
    val latest by androidx.compose.runtime.rememberUpdatedState(Triple(name, phone, profile))
    DisposableEffect(Unit) {
        onDispose {
            val (n, p, saved) = latest
            if (n != saved.name || p != saved.phone) onSave(n, p)
        }
    }
    // Save automatically a moment after typing stops.
    LaunchedEffect(name, phone) {
        if (name == profile.name && phone == profile.phone) return@LaunchedEffect
        delay(1_000)
        onSave(name, phone)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showHeader) {
                Text(stringResource(R.string.home_you), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.home_you_hint_auto), style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.home_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                phone, { phone = it },
                label = { Text(stringResource(R.string.home_phone)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth()
            )
            if (autoFailed) {
                Text(stringResource(R.string.home_auto_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (name.isBlank() || phone.isBlank()) {
                OutlinedButton(onClick = { permissionLauncher.launch(OwnProfile.permissions) }) {
                    Text(stringResource(R.string.home_fill_auto))
                }
            }
        }
    }
}

@Composable
internal fun CircleCard(
    contacts: List<SafetyContact>,
    pending: Set<Long>,
    onAdd: (String, String) -> Unit,
    onRemove: (Long) -> Unit,
    onResend: (SafetyContact) -> Unit,
    onConfirm: (Long) -> Unit,
    showHeader: Boolean = true
) {
    var name by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val home = remember { com.seifa.cloud.Countries.home(context) }
    var countryIso by rememberSaveable { mutableStateOf(home.iso) }
    val country = com.seifa.cloud.Countries.byIso(countryIso) ?: com.seifa.cloud.Countries.all.first()
    val manualNumber = com.seifa.cloud.Countries.international(phone, country)
    // The phone's own contact picker: no contacts permission needed, the
    // picked number is shared with Seifa just for this one choice.
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data ?: return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0).orEmpty()
                    val p = c.getString(1).orEmpty()
                    if (p.isNotBlank()) onAdd(n.ifBlank { p }, p)
                }
            }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showHeader) {
                Text(stringResource(R.string.home_circle), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.home_circle_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (contacts.isEmpty()) {
                Text(stringResource(R.string.home_circle_empty), color = MaterialTheme.colorScheme.error)
            } else if (contacts.all { com.seifa.cloud.Countries.isAbroad(it.phone, home) }) {
                // Everyone is abroad: nobody may be able to get to the car in time.
                Text(
                    "🌍 " + stringResource(R.string.circle_none_nearby),
                    color = Color(0xFFB26A00), style = MaterialTheme.typography.bodyMedium
                )
            }
            contacts.forEach { contact ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val isPending = contact.id in pending
                    Column(Modifier.weight(1f)) {
                        Text(contact.name, style = MaterialTheme.typography.bodyLarge)
                        Text(contact.phone, style = MaterialTheme.typography.bodySmall)
                        if (com.seifa.cloud.Countries.isAbroad(contact.phone, home)) {
                            Text("🌍 " + stringResource(R.string.circle_abroad_label), style = MaterialTheme.typography.labelMedium, color = Color(0xFFB26A00))
                        }
                        Text(
                            stringResource(if (isPending) R.string.circle_pending else R.string.circle_confirmed),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isPending) Color(0xFFB26A00) else Color(0xFF2E8B3D)
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        if (isPending) {
                            TextButton(onClick = { onConfirm(contact.id) }) { Text(stringResource(R.string.circle_mark_confirmed)) }
                            TextButton(onClick = { onResend(contact) }) { Text(stringResource(R.string.circle_resend)) }
                        }
                        TextButton(onClick = { onRemove(contact.id) }) { Text(stringResource(R.string.home_remove)) }
                    }
                }
                HorizontalDivider()
            }
            if (contacts.size < MAX_SAFETY_CONTACTS) {
                Button(onClick = { runCatching { pickLauncher.launch(Intent(Intent.ACTION_PICK, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI)) } }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.home_pick_contact))
                }
                Text(stringResource(R.string.home_add_manually), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.home_contact_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                CountryPicker(country, enabled = true) { countryIso = it.iso }
                if (country.dial != home.dial) {
                    Text(stringResource(R.string.circle_abroad_note), style = MaterialTheme.typography.bodySmall, color = Color(0xFFB26A00))
                }
                OutlinedTextField(
                    phone, { phone = it },
                    label = { Text(stringResource(R.string.home_contact_phone)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = { manualNumber?.let { onAdd(name, it) }; name = ""; phone = "" },
                    enabled = name.isNotBlank() && manualNumber != null
                ) { Text(stringResource(R.string.home_add)) }
            }
        }
    }
}

@Composable
internal fun PermissionsCard() {
    val perms = rememberPermissionSteps()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.home_permissions), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.home_permissions_hint), style = MaterialTheme.typography.bodySmall)
            perms.steps.forEach { row ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(row.title), Modifier.weight(1f))
                    if (row.granted) {
                        Text(stringResource(R.string.perm_granted), color = MaterialTheme.colorScheme.primary)
                    } else {
                        TextButton(onClick = row.request) { Text(stringResource(R.string.perm_allow)) }
                    }
                }
            }
            if (perms.smsRestricted) {
                Text(
                    stringResource(R.string.perm_sms_restricted),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

/**
 * Testing settings: time before alerting after the car stops, how far
 * from the car counts as walking away, and the length of each alert stage.
 * All take effect from the next stop.
 */
@Composable
internal fun TestingCard(
    state: SafetyUiState,
    onOverrides: (TestOverrides) -> Unit,
    onDemo: (Boolean) -> Unit,
    onTestAlerts: () -> Unit
) {
    val defaults = if (state.demoTimings) SeifaRules.demo() else SeifaRules.DEFAULT
    val rules = state.config
    val countdownMin = rules.countdown.minutes
    val stillMs = rules.parking.stillMinutes.minutesMs
    val distance = rules.countdown.distanceAlertM.roundToInt()
    val o = state.testOverrides

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.test_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.test_hint), style = MaterialTheme.typography.bodySmall)

            Button(
                onClick = onTestAlerts,
                enabled = state.session == null,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.test_alert_button)) }
            Text(stringResource(R.string.test_alert_hint), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()

            Stepper(
                label = stringResource(R.string.test_still),
                value = formatMinutes(stillMs),
                defaultText = stringResource(R.string.test_default, formatMinutes(defaults.parking.stillMinutes.minutesMs)),
                onMinus = { onOverrides(o.copy(stillMs = (stillMs - 60_000L).coerceAtLeast(60_000L))) },
                onPlus = { onOverrides(o.copy(stillMs = (stillMs + 60_000L).coerceAtMost(15 * 60_000L))) }
            )
            Stepper(
                label = stringResource(R.string.test_buffer),
                value = formatMinutes(countdownMin.minutesMs),
                defaultText = stringResource(R.string.test_default, formatMinutes(defaults.countdown.minutes.minutesMs)),
                onMinus = { onOverrides(o.copy(bufferMs = (countdownMin - 1).coerceAtLeast(1).minutesMs)) },
                onPlus = { onOverrides(o.copy(bufferMs = (countdownMin + 1).coerceAtMost(15).minutesMs)) }
            )
            Stepper(
                label = stringResource(R.string.test_distance),
                value = "$distance m",
                defaultText = stringResource(R.string.test_default, "${defaults.countdown.distanceAlertM.roundToInt()} m"),
                onMinus = { onOverrides(o.copy(walkAwayDistanceM = (distance - 25).coerceAtLeast(25).toFloat())) },
                onPlus = { onOverrides(o.copy(walkAwayDistanceM = (distance + 25).coerceAtMost(1000).toFloat())) }
            )
            StageStepper(R.string.test_gentle, rules.driverAlert.gentleSeconds.secondsMs, defaults.driverAlert.gentleSeconds.secondsMs) {
                onOverrides(o.copy(gentleMs = it))
            }
            StageStepper(R.string.test_urgent, rules.driverAlert.urgentSeconds.secondsMs, defaults.driverAlert.urgentSeconds.secondsMs) {
                onOverrides(o.copy(urgentMs = it))
            }
            StageStepper(R.string.test_final, rules.driverAlert.finalSeconds.secondsMs, defaults.driverAlert.finalSeconds.secondsMs) {
                onOverrides(o.copy(finalMs = it))
            }
            if (o.any) {
                OutlinedButton(onClick = { onOverrides(TestOverrides()) }) { Text(stringResource(R.string.test_reset)) }
            }

            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.home_demo), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.home_demo_hint), style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = state.demoTimings, onCheckedChange = onDemo)
            }
        }
    }
}

/** One alert stage's length, in 5-second steps from 5 seconds to 10 minutes. */
@Composable
private fun StageStepper(label: Int, currentMs: Long, defaultMs: Long, onChange: (Long) -> Unit) {
    Stepper(
        label = stringResource(label),
        value = formatMinutes(currentMs),
        defaultText = stringResource(R.string.test_default, formatMinutes(defaultMs)),
        onMinus = { onChange((currentMs - STAGE_STEP_MS).coerceAtLeast(5_000L)) },
        onPlus = { onChange((currentMs + STAGE_STEP_MS).coerceAtMost(10 * 60_000L)) }
    )
}

private const val STAGE_STEP_MS = 5_000L

@Composable
private fun Stepper(label: String, value: String, defaultText: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(defaultText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = onMinus) { Text("−") }
        Text(value, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = onPlus) { Text("+") }
    }
}

@Composable
internal fun formatMinutes(ms: Long): String {
    val totalSeconds = ms / 1000
    val m = (totalSeconds / 60).toInt()
    val s = (totalSeconds % 60).toInt()
    return if (s == 0) stringResource(R.string.minutes_whole, m) else stringResource(R.string.minutes_seconds, m, s)
}

/** English / עברית for the whole app, including the Safety Circle's messages. */
@Composable
internal fun LanguageCard() {
    val context = LocalContext.current
    val current = remember { AppLanguage.current(context) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.lang_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.lang_hint), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(AppLanguage.ENGLISH to "English", AppLanguage.HEBREW to "עברית").forEach { (code, name) ->
                    val choose = {
                        if (code != current) {
                            AppLanguage.set(context, code)
                            (context as? android.app.Activity)?.recreate()
                        }
                    }
                    if (code == current) Button(onClick = choose) { Text(name) }
                    else OutlinedButton(onClick = choose) { Text(name) }
                }
            }
        }
    }
}


/** The car location Seifa saved at the last stop or test, on a map. */
@Composable
internal fun CarLocationCard(state: SafetyUiState, saved: SavedCarLocation?) {
    val context = LocalContext.current
    // While a check is open, show what it's using right now.
    val live = state.session?.vehicle
    val lat = live?.location?.latitude ?: saved?.latitude
    val lon = live?.location?.longitude ?: saved?.longitude
    val acc = if (live != null) live.accuracyM else saved?.accuracyM
    val at = state.session?.stoppedAtMs ?: saved?.atMs
    val test = state.session?.isTest ?: saved?.test ?: false
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.car_title), style = MaterialTheme.typography.titleLarge)
            if (lat == null || lon == null) {
                Text(stringResource(R.string.car_none), style = MaterialTheme.typography.bodyMedium)
                return@Column
            }
            val time = at?.let { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(it)) } ?: ""
            Text(
                stringResource(if (test) R.string.car_saved_test else R.string.car_saved_real, time),
                style = MaterialTheme.typography.bodyMedium
            )
            CarLocationMap(lat, lon, acc)
            Text(
                "%.6f, %.6f".format(java.util.Locale.US, lat, lon) +
                    (acc?.let { "  ·  ±${it.roundToInt()} m" } ?: ""),
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?q=$lat,$lon(Car)")))
                }.onFailure {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=$lat,$lon")))
                }
            }) { Text(stringResource(R.string.car_open_maps)) }
        }
    }
}

/** WhatsApp alerts to the Safety Circle (Meta WhatsApp Cloud API; sender and template built in). */
@Composable
internal fun WhatsAppCard(
    config: WhatsAppSettings,
    status: String?,
    last: String?,
    onSave: (WhatsAppSettings) -> Unit,
    onTest: () -> Unit
) {
    var enabled by rememberSaveable(config) { mutableStateOf(config.enabled) }
    var token by rememberSaveable(config) { mutableStateOf(config.accessToken) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.wa_title), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.wa_hint), style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = enabled, onCheckedChange = { enabled = it; onSave(config.copy(enabled = it, accessToken = token)) })
            }
            if (enabled) {
                OutlinedTextField(
                    token, { token = it }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.wa_token)) }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSave(config.copy(enabled = enabled, accessToken = token)) }, enabled = token != config.accessToken) {
                        Text(stringResource(R.string.home_save))
                    }
                    if (config.ready) OutlinedButton(onClick = onTest) { Text(stringResource(R.string.wa_test)) }
                }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                last?.let {
                    Text(stringResource(R.string.wa_last, it), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                }
                Text(stringResource(R.string.wa_sandbox_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
