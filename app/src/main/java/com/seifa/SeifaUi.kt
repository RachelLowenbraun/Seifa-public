package com.seifa

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.seifa.journey.JourneyPhase
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyUiState
import com.seifa.safety.data.SafetySessionEntity
import com.seifa.safety.ui.AlertActivity
import com.seifa.safety.ui.HoldCircle
import com.seifa.safety.ui.HoldToConfirmButton
import com.seifa.safety.ui.formatCountdown
import com.seifa.service.background.MonitoringStarter
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

// ---------------------------------------------------------------- look

internal object SeifaColors {
    val Navy = Color(0xFF1E4A9A)
    val Blue = Color(0xFF2563EB)
    val BlueSoft = Color(0xFFE6EDFB)
    val BlueMid = Color(0xFFB4C6F2)
    val Page = Color(0xFFF4F6FA)
    val CardBg = Color.White
    val Line = Color(0xFFE3E7EF)
    val Ink = Color(0xFF14213D)
    val Muted = Color(0xFF5B6475)
    val Green = Color(0xFF2E8B3D)
    val GreenSoft = Color(0xFFE3F3E6)
    val Amber = Color(0xFFB26A00)
    val AmberSoft = Color(0xFFFFF5E1)
    val Red = Color(0xFFC62828)
    val RedSoft = Color(0xFFFDE7E7)
    val Grey = Color(0xFF6B7280)
}

internal val SeifaColorScheme = lightColorScheme(
    primary = SeifaColors.Blue,
    onPrimary = Color.White,
    secondary = SeifaColors.Navy,
    background = SeifaColors.Page,
    surface = SeifaColors.Page,
    surfaceVariant = Color.White,
    onSurface = SeifaColors.Ink,
    onSurfaceVariant = SeifaColors.Muted,
    error = SeifaColors.Red
)

/** Whether the first-run setup has been finished. */
internal object OnboardingStore {
    private const val PREFS = "seifa_onboarding"
    fun isDone(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("done", false)
    fun setDone(context: Context, done: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("done", done).apply()
    }
}

// ---------------------------------------------------------------- root

@Composable
fun SeifaApp(viewModel: MainViewModel = hiltViewModel()) {
    val context = LocalContext.current
    var onboarded by remember { mutableStateOf(OnboardingStore.isDone(context)) }
    var startStep by remember { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val message by viewModel.message.collectAsState()
    val messageText = message?.let { stringResource(it) }
    LaunchedEffect(messageText) {
        if (messageText != null) {
            snackbar.showSnackbar(messageText)
            viewModel.messageShown()
        }
    }
    // Re-sync with the stored state every time the app is opened, so a check
    // closed from the alert screen never shows as still running here.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) viewModel.resync() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Invitation to send from the driver's own WhatsApp.
    val pendingInvite by viewModel.pendingInvite.collectAsState()
    pendingInvite?.let { inv ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = viewModel::dismissPendingInvite,
            title = { Text(stringResource(R.string.wa_invite_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.wa_invite_body, inv.name))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(SeifaColors.GreenSoft).padding(12.dp)) {
                        Text(inv.text, fontSize = 13.sp, color = SeifaColors.Ink, maxLines = 6)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = viewModel::sendPendingInviteOnWhatsApp,
                    colors = ButtonDefaults.buttonColors(containerColor = SeifaColors.Green)
                ) { Text(stringResource(R.string.wa_invite_open)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::sendPendingInviteBySms) { Text(stringResource(R.string.wa_invite_sms)) }
            }
        )
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, containerColor = SeifaColors.Page) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            // Signed out (or not finished signing in): nothing else until both steps are done.
            val signInStage by viewModel.signInStage.collectAsState()
            val phoneSkipped by viewModel.phoneSkipped.collectAsState()
            if (onboarded && !com.seifa.cloud.SignInStages.mayUseApp(signInStage, phoneSkipped)) {
                SignInPage(viewModel, dot = null, onDone = {})
            } else if (onboarded) {
                MainTabs(
                    viewModel,
                    onRestartSetup = {
                        OnboardingStore.setDone(context, false)
                        startStep = 0
                        onboarded = false
                    },
                    onSwitchToFull = {
                        // A circle member starts using Seifa for their own drives.
                        AppMode.set(context, AppMode.FULL)
                        OnboardingStore.setDone(context, false)
                        startStep = 3
                        onboarded = false
                    }
                )
            } else {
                OnboardingFlow(viewModel, startStep) {
                    OnboardingStore.setDone(context, true)
                    onboarded = true
                }
            }
        }
    }
}

// ---------------------------------------------------------------- onboarding

@Composable
private fun OnboardingFlow(viewModel: MainViewModel, startStep: Int = 0, onFinished: () -> Unit) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableIntStateOf(startStep) }
    var practiced by rememberSaveable { mutableStateOf(false) }
    val profile by viewModel.profile.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val pending by viewModel.pendingContacts.collectAsState()
    BackHandler(enabled = step > 0) {
        step = when (step) {
            30 -> 0
            10 -> 30
            3, 21 -> 10
            else -> step - 1
        }
    }

    // DECIDED 23 Nov 2026: sign in first (Google or email + password, then
    // the texted code), before choosing driver or Safety Circle member and
    // before any permission is asked. Only the language comes before it.
    when (step) {
        0 -> WelcomeStep { step = 30 }
        30 -> SignInPage(viewModel, dot = 0, askName = true, onDone = { step = 10 })
        // Who is this for: the driver, or someone in a driver's Safety Circle?
        10 -> RoleStep(
            onDriver = { AppMode.set(context, AppMode.FULL); step = 3 },
            onMember = { AppMode.set(context, AppMode.MEMBER); step = 21 }
        )
        // Circle member: allow alerts, done. No drive monitoring.
        21 -> PermissionStepper(onDone = { step = 22 }, dot = null)
        22 -> MemberAllSetStep(viewModel, onFinished)
        // Steps from before 0.3.3 (a saved half-finished setup): signing in is now step 30.
        1, 2 -> { LaunchedEffect(Unit) { step = 3 } }
        20 -> { LaunchedEffect(Unit) { step = 21 } }
        3 -> SetupPage(
            dot = 1,
            title = stringResource(R.string.ob_circle_title),
            body = stringResource(R.string.ob_circle_body),
            primary = stringResource(R.string.ob_continue),
            onPrimary = { step = 4 },
            primaryEnabled = contacts.isNotEmpty(),
            secondary = if (contacts.isEmpty()) stringResource(R.string.ob_later) else null,
            onSecondary = { step = 4 }
        ) {
            CircleCard(
                contacts, pending, viewModel::addContact, viewModel::removeContact,
                viewModel::resendInvite, viewModel::confirmContact, showHeader = false
            )
        }
        4 -> PermissionStepper(onDone = { step = 5 })
        5 -> PracticeStep(
            onDone = { practiced = true; step = 6 },
            onSkip = { step = 6 }
        )
        else -> AllSetStep(
            circleCount = contacts.size,
            practiced = practiced,
            onFinish = onFinished
        )
    }
}

@Composable
private fun WelcomeStep(onStart: () -> Unit) {
    val context = LocalContext.current
    val current = remember { AppLanguage.current(context) }
    Column(
        Modifier.fillMaxSize().background(SeifaColors.Navy).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.weight(1f))
        ShieldLogo(Modifier.size(96.dp), shield = Color.White, arrow = SeifaColors.Navy)
        Spacer(Modifier.height(16.dp))
        Text("Seifa", color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(28.dp))
        Text(
            stringResource(R.string.ob_welcome_title), color = Color.White, fontSize = 30.sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = 36.sp
        )
        Spacer(Modifier.height(14.dp))
        Text(
            stringResource(R.string.ob_welcome_body), color = Color.White.copy(alpha = 0.9f),
            fontSize = 16.sp, textAlign = TextAlign.Center, lineHeight = 22.sp
        )
        Spacer(Modifier.weight(1.4f))
        Text(stringResource(R.string.lang_title), color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(AppLanguage.ENGLISH to "English", AppLanguage.HEBREW to "עברית").forEach { (code, name) ->
                val selected = code == current
                Box(
                    Modifier.clip(RoundedCornerShape(10.dp))
                        .background(if (selected) Color.White else Color.Transparent)
                        .border(1.5.dp, Color.White.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                        .clickable {
                            if (!selected) {
                                AppLanguage.set(context, code)
                                (context as? android.app.Activity)?.recreate()
                            }
                        }
                        .padding(horizontal = 26.dp, vertical = 10.dp)
                ) {
                    Text(name, color = if (selected) SeifaColors.Navy else Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = onStart,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = SeifaColors.Navy)
        ) { Text(stringResource(R.string.ob_get_started), fontSize = 17.sp, fontWeight = FontWeight.Bold) }
    }
}

/** A setup page: progress dots, a title and line, the content, and the main button at the bottom. */
@Composable
private fun SetupPage(
    dot: Int,
    title: String,
    body: String,
    primary: String,
    onPrimary: () -> Unit,
    primaryEnabled: Boolean = true,
    secondary: String? = null,
    onSecondary: () -> Unit = {},
    centered: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        ProgressDots(dot, Modifier.align(Alignment.CenterHorizontally))
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(20.dp))
            Text(
                title, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, lineHeight = 31.sp,
                textAlign = if (centered) TextAlign.Center else TextAlign.Start
            )
            Text(
                body, fontSize = 16.sp, color = SeifaColors.Muted, lineHeight = 22.sp,
                textAlign = if (centered) TextAlign.Center else TextAlign.Start
            )
            Spacer(Modifier.height(4.dp))
            content()
            Spacer(Modifier.height(12.dp))
        }
        PrimaryButton(primary, onPrimary, enabled = primaryEnabled)
        if (secondary != null) {
            TextButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth()) {
                Text(secondary, color = SeifaColors.Muted)
            }
        } else {
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = SeifaColors.Blue)
    ) { Text(text, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
}

@Composable
private fun ProgressDots(current: Int, modifier: Modifier = Modifier, count: Int = 5) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            Box(
                Modifier.height(7.dp).width(if (i == current) 22.dp else 7.dp)
                    .clip(CircleShape)
                    .background(if (i == current) SeifaColors.Blue else SeifaColors.BlueMid)
            )
        }
    }
}

@Composable
private fun PermissionStepper(onDone: () -> Unit, dot: Int? = 2) {
    val perms = rememberPermissionSteps()
    val steps = perms.steps
    // Start at the first one still missing.
    var index by rememberSaveable { mutableIntStateOf(-1) }
    LaunchedEffect(Unit) {
        if (index < 0) {
            val first = steps.indexOfFirst { !it.granted }
            if (first < 0) onDone() else index = first
        }
    }
    if (index < 0 || steps.isEmpty()) return
    fun next() {
        val n = (index + 1 until steps.size).firstOrNull { !steps[it].granted }
        if (n == null) onDone() else index = n
    }
    val step = steps[index.coerceIn(0, steps.lastIndex)]
    BackHandler(enabled = index > 0) { index-- }
    // Granted: move on by itself after a moment.
    LaunchedEffect(index, step.granted) {
        if (step.granted) {
            delay(700)
            next()
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        if (dot != null) ProgressDots(dot, Modifier.align(Alignment.CenterHorizontally))
        Spacer(Modifier.height(20.dp))
        Text(stringResource(R.string.ob_step_of, index + 1, steps.size), color = SeifaColors.Muted, fontSize = 14.sp)
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { (index + 1f) / steps.size },
            modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
            color = SeifaColors.Blue,
            trackColor = SeifaColors.Line
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth().height(170.dp).clip(RoundedCornerShape(22.dp)).background(SeifaColors.BlueSoft),
                contentAlignment = Alignment.Center
            ) {
                Text(step.icon, fontSize = 72.sp)
                if (step.granted) {
                    Box(Modifier.align(Alignment.TopEnd).padding(14.dp)) { CheckBadge(true, 30.dp) }
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(stringResource(step.title), fontSize = 25.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, lineHeight = 30.sp)
            Text(stringResource(step.why), fontSize = 16.sp, color = SeifaColors.Muted, lineHeight = 22.sp)
            if (step.key == "sms" && perms.smsRestricted) {
                Text(stringResource(R.string.perm_sms_restricted), fontSize = 14.sp, color = SeifaColors.Red)
            }
        }
        if (step.granted) {
            PrimaryButton(stringResource(R.string.ob_allowed_next), { next() })
        } else {
            PrimaryButton(stringResource(step.button), step.request)
        }
        TextButton(onClick = { next() }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ob_not_now), color = SeifaColors.Muted)
        }
    }
}

@Composable
private fun PracticeStep(onDone: () -> Unit, onSkip: () -> Unit) {
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(done) {
        if (done) {
            delay(900)
            onDone()
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(16.dp))
        ProgressDots(3)
        Spacer(Modifier.height(24.dp))
        Text(stringResource(R.string.ob_practice_title), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.ob_practice_body), fontSize = 16.sp, color = SeifaColors.Muted, textAlign = TextAlign.Center, lineHeight = 22.sp)
        Spacer(Modifier.weight(1f))
        if (done) {
            CheckBadge(true, 120.dp)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.ob_practice_done), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Green)
        } else {
            HoldCircle(
                label = stringResource(R.string.alert_child_safe),
                accent = SeifaColors.Blue,
                mid = SeifaColors.BlueMid,
                light = SeifaColors.BlueSoft,
                onConfirmed = { done = true },
                outer = 270.dp,
                inner = 170.dp,
                labelSize = 26.sp
            )
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.alert_hold_hint), color = SeifaColors.Muted, fontSize = 14.sp)
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.ob_skip), color = SeifaColors.Muted)
        }
    }
}

@Composable
private fun AllSetStep(circleCount: Int, practiced: Boolean, onFinish: () -> Unit) {
    val perms = rememberPermissionSteps()
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(16.dp))
        ProgressDots(4)
        Spacer(Modifier.weight(0.7f))
        Box(Modifier.size(130.dp).clip(CircleShape).background(SeifaColors.GreenSoft), contentAlignment = Alignment.Center) {
            CheckBadge(true, 96.dp)
        }
        Spacer(Modifier.height(24.dp))
        Text(stringResource(R.string.ob_done_title), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.ob_done_body), fontSize = 16.sp, color = SeifaColors.Muted, textAlign = TextAlign.Center, lineHeight = 22.sp)
        Spacer(Modifier.height(20.dp))
        WhiteCard {
            CheckLine(
                if (circleCount > 0) stringResource(R.string.ob_done_circle, circleCount) else stringResource(R.string.ob_done_circle_none),
                ok = circleCount > 0
            )
            CheckLine(
                if (perms.missing.isEmpty()) stringResource(R.string.ob_done_perms) else stringResource(R.string.ob_done_perms_some, perms.done, perms.total),
                ok = perms.missing.isEmpty()
            )
            CheckLine(
                stringResource(if (practiced) R.string.ob_done_practice else R.string.ob_done_practice_skipped),
                ok = practiced
            )
        }
        Spacer(Modifier.weight(1f))
        PrimaryButton(stringResource(R.string.ob_go_home), onFinish)
        Spacer(Modifier.height(16.dp))
    }
}

// ---------------------------------------------------------------- tabs

private enum class Tab(val label: Int) {
    HOME(R.string.tab_home), HISTORY(R.string.tab_history), CIRCLE(R.string.tab_circle), SETTINGS(R.string.tab_settings)
}

@Composable
private fun MainTabs(viewModel: MainViewModel, onRestartSetup: () -> Unit, onSwitchToFull: () -> Unit) {
    val context = LocalContext.current
    val mode by AppMode.mode.collectAsState()
    val member = (mode ?: AppMode.current(context)) == AppMode.MEMBER
    val tabs = if (member) listOf(Tab.HOME, Tab.SETTINGS) else Tab.values().toList()
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    BackHandler(enabled = tab != Tab.HOME) { tab = Tab.HOME }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                Tab.HOME -> if (member) MemberHomeTab(viewModel, onSwitchToFull) else HomeTab(viewModel, openTab = { tab = it })
                Tab.HISTORY -> HistoryTab(viewModel)
                Tab.CIRCLE -> CircleTab(viewModel)
                Tab.SETTINGS -> SettingsTab(viewModel, onRestartSetup, openCircle = { tab = Tab.CIRCLE }, member = member, onSwitchToFull = onSwitchToFull)
            }
        }
        NavigationBar(containerColor = Color.White, tonalElevation = 0.dp) {
            tabs.forEach { t ->
                val selected = t == tab
                NavigationBarItem(
                    selected = selected,
                    onClick = { tab = t },
                    icon = { TabIcon(t, if (selected) SeifaColors.Blue else SeifaColors.Grey) },
                    label = { Text(stringResource(t.label), fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedTextColor = SeifaColors.Blue,
                        unselectedTextColor = SeifaColors.Grey,
                        indicatorColor = SeifaColors.BlueSoft
                    )
                )
            }
        }
    }
}

@Composable
private fun TabPage(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        if (title != null) Text(title, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        content()
        Spacer(Modifier.height(20.dp))
    }
}

// ---------------------------------------------------------------- home

@Composable
private fun HomeTab(viewModel: MainViewModel, openTab: (Tab) -> Unit) {
    val context = LocalContext.current
    val safety by viewModel.safety.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val pending by viewModel.pendingContacts.collectAsState()
    val history by viewModel.history.collectAsState()
    val perms = rememberPermissionSteps()
    val allGood = perms.missing.isEmpty() && contacts.isNotEmpty() && safety.monitoring

    TabPage(null) {
        // App logo: the same round badge as the app icon and the floating button.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SeifaBadge(44.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                "Seifa", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Navy,
                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic, modifier = Modifier.weight(1f)
            )
            Pill(
                text = stringResource(if (allGood) R.string.home2_all_good else R.string.home2_attention),
                fg = if (allGood) SeifaColors.Green else SeifaColors.Amber,
                bg = if (allGood) SeifaColors.GreenSoft else SeifaColors.AmberSoft,
                dot = true,
                onClick = if (allGood) null else ({ openTab(Tab.SETTINGS) })
            )
        }
        Column {
            Text(stringResource(greetingRes()), color = SeifaColors.Muted, fontSize = 15.sp)
            val first = profile.name.trim().split(" ").firstOrNull().orEmpty()
            if (first.isNotBlank()) Text(first, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        }
        MemberAlertBanner(viewModel)
        StatusHero(
            state = safety,
            onConfirm = viewModel::confirmAllClear,
            onActivate = viewModel::activateManually,
            onSolo = viewModel::setSolo,
            onOpenAlert = { context.startActivity(AlertActivity.intent(context)) }
        )
        val last = history.firstOrNull()
        WhiteCard(onClick = { openTab(Tab.HISTORY) }) {
            Text(stringResource(R.string.home2_last_trip).uppercase(), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Muted, letterSpacing = 1.sp)
            if (last == null) {
                Text(stringResource(R.string.home2_no_trips), color = SeifaColors.Muted, fontSize = 15.sp)
            } else {
                val outcome = outcomeOf(last)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(outcome.kind)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            stringResource(R.string.home2_parked_at, timeOf(last.stoppedAtMs), stringResource(outcome.label)),
                            fontWeight = FontWeight.Bold, fontSize = 16.sp, color = SeifaColors.Ink
                        )
                        Text(dayOf(last.stoppedAtMs), color = SeifaColors.Muted, fontSize = 13.sp)
                    }
                }
            }
        }
        WhiteCard(onClick = { openTab(Tab.CIRCLE) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.home_circle), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = SeifaColors.Ink)
                    Text(
                        if (contacts.isEmpty()) stringResource(R.string.home_circle_empty)
                        else contacts.joinToString(" · ") { c ->
                            val first = c.name.trim().split(" ").firstOrNull().orEmpty().ifBlank { c.phone }
                            if (c.id in pending) "$first (${context.getString(R.string.circle_waiting)})" else "$first ✓"
                        },
                        color = if (contacts.isEmpty()) SeifaColors.Red else SeifaColors.Muted, fontSize = 14.sp
                    )
                    val home = remember { com.seifa.cloud.Countries.home(context) }
                    if (contacts.isNotEmpty() && contacts.all { com.seifa.cloud.Countries.isAbroad(it.phone, home) }) {
                        Text("🌍 " + stringResource(R.string.circle_none_nearby), color = SeifaColors.Amber, fontSize = 13.sp)
                    }
                }
                Chevron()
            }
        }
    }
}

private fun greetingRes(): Int {
    val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    return when (h) {
        in 5..11 -> R.string.home2_morning
        in 12..16 -> R.string.home2_afternoon
        in 17..21 -> R.string.home2_evening
        else -> R.string.home2_night
    }
}

/** The big status circle on Home, with the one action that fits right now. */
@Composable
private fun StatusHero(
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
    data class Look(val color: Color, val title: String, val sub: String)
    val look = when {
        !state.monitoring -> Look(SeifaColors.Grey, stringResource(R.string.home2_starting), stringResource(R.string.home2_starting_sub))
        check != null && check.stage != SafetyStage.BUFFER ->
            Look(SeifaColors.Red, stringResource(R.string.home2_alert), stringResource(R.string.home2_alert_sub))
        check != null ->
            Look(SeifaColors.Amber, stringResource(R.string.home2_parked), stringResource(R.string.home2_parked_sub, formatCountdown(check.remainingMs(now.longValue) ?: 0)))
        soloNow ->
            Look(SeifaColors.Grey, stringResource(R.string.home2_deactivated), stringResource(R.string.home2_deactivated_sub))
        tripShown ->
            Look(SeifaColors.Blue, stringResource(R.string.home2_driving), stringResource(R.string.home2_driving_sub))
        else -> Look(SeifaColors.Navy, stringResource(R.string.home2_protected), stringResource(R.string.home2_protected_sub))
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(250.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) { drawCircle(look.color.copy(alpha = 0.12f)) }
            Column(
                Modifier.size(196.dp).clip(CircleShape).background(look.color).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                ShieldLogo(Modifier.size(46.dp), shield = Color.White, arrow = look.color)
                Spacer(Modifier.height(8.dp))
                Text(look.title, color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(look.sub, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp, textAlign = TextAlign.Center, lineHeight = 17.sp)
            }
        }
        if (!state.monitoring && problem != null) {
            Text(problem!!, color = SeifaColors.Red, fontSize = 14.sp, textAlign = TextAlign.Center)
        }
        when {
            check != null && check.stage != SafetyStage.BUFFER ->
                PrimaryButton(stringResource(R.string.home_open_alert), onOpenAlert)
            check != null ->
                HoldToConfirmButton(label = stringResource(R.string.home_confirm_now), onConfirmed = onConfirm, background = SeifaColors.Green)
            state.monitoring && soloNow ->
                PrimaryButton(stringResource(R.string.home_solo_off), { onSolo(false) })
            state.monitoring && state.phase == JourneyPhase.IDLE && check == null ->
                OutlinedButton(
                    onClick = onActivate,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.5.dp, SeifaColors.Blue)
                ) { Text(stringResource(R.string.home_activate), color = SeifaColors.Blue, fontWeight = FontWeight.Bold) }
            state.monitoring && tripShown ->
                HoldToConfirmButton(label = stringResource(R.string.home_solo_hold), onConfirmed = { onSolo(true) }, background = Color(0xFF5F6368))
        }
    }
}

// ---------------------------------------------------------------- history

private enum class OutcomeKind { OK, WARN, BAD, OPEN }
private data class Outcome(val label: Int, val kind: OutcomeKind)

private fun outcomeOf(s: SafetySessionEntity): Outcome = when (s.resolution) {
    null -> Outcome(R.string.hist_open, OutcomeKind.OPEN)
    "CONFIRMED_BEFORE_ALERT" -> Outcome(R.string.hist_confirmed, OutcomeKind.OK)
    "CONFIRMED_AFTER_ALERT" -> Outcome(R.string.hist_confirmed_after_alert, OutcomeKind.WARN)
    "CONFIRMED_AFTER_CIRCLE" -> Outcome(R.string.hist_confirmed_after_circle, OutcomeKind.BAD)
    "DRIVING_RESUMED" -> Outcome(R.string.hist_drove_on, OutcomeKind.OK)
    "SOLO_DRIVE", "SOLO_JOURNEY_ENDED" -> Outcome(R.string.hist_deactivated, OutcomeKind.OK)
    else -> Outcome(R.string.hist_closed, OutcomeKind.OK)
}

private fun timeOf(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ms))
private fun dayOf(ms: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))

@Composable
private fun HistoryTab(viewModel: MainViewModel) {
    val safety by viewModel.safety.collectAsState()
    val savedCar by viewModel.savedCar.collectAsState()
    val history by viewModel.history.collectAsState()
    TabPage(stringResource(R.string.tab_history)) {
        CarLocationCard(safety, savedCar)
        Text(stringResource(R.string.hist_title), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        if (history.isEmpty()) {
            Text(stringResource(R.string.home2_no_trips), color = SeifaColors.Muted)
        }
        history.forEach { s ->
            val outcome = outcomeOf(s)
            val test = s.stopSignal == "TEST" || s.trigger == "TEST"
            WhiteCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(outcome.kind)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${dayOf(s.stoppedAtMs)} · ${timeOf(s.stoppedAtMs)}",
                            fontWeight = FontWeight.Bold, fontSize = 15.sp, color = SeifaColors.Ink
                        )
                        Text(stringResource(outcome.label), fontSize = 14.sp, color = SeifaColors.Muted)
                        if (s.circleAlertedAtMs != null) {
                            Text(stringResource(R.string.hist_circle_alerted), fontSize = 13.sp, color = SeifaColors.Red, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    if (test) Pill(stringResource(R.string.hist_test), SeifaColors.Navy, SeifaColors.BlueSoft)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- circle

@Composable
private fun CircleTab(viewModel: MainViewModel) {
    val contacts by viewModel.contacts.collectAsState()
    val pending by viewModel.pendingContacts.collectAsState()
    val memberOf by viewModel.memberOf.collectAsState()
    TabPage(stringResource(R.string.home_circle)) {
        MemberAlertBanner(viewModel)
        Text(stringResource(R.string.ob_circle_body), color = SeifaColors.Muted, fontSize = 15.sp)
        CircleCard(
            contacts, pending, viewModel::addContact, viewModel::removeContact,
            viewModel::resendInvite, viewModel::confirmContact, showHeader = false
        )
        // The other side: circles this person was added to by other drivers.
        if (memberOf.isNotEmpty()) {
            WhiteCard {
                Text(stringResource(R.string.circle_member_of), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = SeifaColors.Ink)
                Text(stringResource(R.string.circle_member_of_hint), color = SeifaColors.Muted, fontSize = 14.sp)
                memberOf.forEach { m ->
                    CheckLine(stringResource(R.string.circle_member_of_line, m.ownerName.ifBlank { m.ownerPhone }), ok = true)
                }
            }
        }
    }
}

/** A red banner while a driver whose circle this person is in has an active alert. */
@Composable
private fun MemberAlertBanner(viewModel: MainViewModel) {
    val context = LocalContext.current
    val alerts by viewModel.memberAlerts.collectAsState()
    alerts.filter { it.active }.forEach { a ->
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SeifaColors.Red)
                .clickable {
                    context.startActivity(
                        android.content.Intent(context, com.seifa.safety.ui.MemberAlertActivity::class.java)
                            .putExtra(com.seifa.safety.ui.MemberAlertActivity.EXTRA_ALERT_ID, a.id)
                    )
                }
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("⚠️", fontSize = 24.sp)
            Spacer(Modifier.width(12.dp))
            Text(
                stringResource(R.string.home_member_alert, a.ownerName),
                Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp
            )
        }
    }
}

// ---------------------------------------------------------------- settings

private enum class SettingsPage { MAIN, LANGUAGE, DETAILS, ACCOUNT, PERMISSIONS, WHATSAPP, SOUNDS, TEST, DEVELOPER, DELETE_ACCOUNT }

@Composable
private fun SettingsTab(
    viewModel: MainViewModel,
    onRestartSetup: () -> Unit,
    openCircle: () -> Unit,
    member: Boolean = false,
    onSwitchToFull: () -> Unit = {}
) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(SettingsPage.MAIN) }
    BackHandler(enabled = page != SettingsPage.MAIN) { page = SettingsPage.MAIN }
    val safety by viewModel.safety.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val contacts by viewModel.contacts.collectAsState()
    val whatsApp by viewModel.whatsAppConfig.collectAsState()
    val whatsAppStatus by viewModel.whatsAppStatus.collectAsState()
    val whatsAppLast by viewModel.whatsAppLast.collectAsState()
    val perms = rememberPermissionSteps()
    val signInStage by viewModel.signInStage.collectAsState()
    val signedIn = signInStage == com.seifa.cloud.SignInStage.READY
    val phoneMissing = signInStage == com.seifa.cloud.SignInStage.ADD_PHONE

    if (page != SettingsPage.MAIN) {
        val title = when (page) {
            SettingsPage.LANGUAGE -> R.string.lang_title
            SettingsPage.DETAILS -> R.string.set_details
            SettingsPage.ACCOUNT -> R.string.set_account
            SettingsPage.PERMISSIONS -> R.string.home_permissions
            SettingsPage.WHATSAPP -> R.string.set_whatsapp
            SettingsPage.SOUNDS -> R.string.set_sounds
            SettingsPage.TEST -> R.string.set_test
            SettingsPage.DELETE_ACCOUNT -> R.string.delete_title
            else -> R.string.set_developer
        }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { page = SettingsPage.MAIN }) {
                    Text(if (LocalLayoutDirection.current == LayoutDirection.Rtl) "→" else "←", fontSize = 22.sp, color = SeifaColors.Ink)
                }
                Text(stringResource(title), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
            }
            TabPage(null) {
                when (page) {
                    SettingsPage.LANGUAGE -> LanguageCard()
                    SettingsPage.DETAILS -> ProfileCard(profile, viewModel::saveProfile)
                    SettingsPage.ACCOUNT -> Box(Modifier.fillMaxWidth().height(560.dp)) {
                        SignInPage(viewModel, dot = null, allowSignOut = true, onDone = { page = SettingsPage.MAIN })
                    }
                    SettingsPage.PERMISSIONS -> PermissionsCard()
                    SettingsPage.WHATSAPP -> WhatsAppCard(whatsApp, whatsAppStatus, whatsAppLast, viewModel::saveWhatsApp, viewModel::sendWhatsAppTest)
                    SettingsPage.SOUNDS -> WhiteCard {
                        Text(stringResource(R.string.set_sounds_body), fontSize = 15.sp, color = SeifaColors.Ink, lineHeight = 22.sp)
                    }
                    SettingsPage.DELETE_ACCOUNT -> WhiteCard {
                        val deleting by viewModel.deleting.collectAsState()
                        var sure by rememberSaveable { mutableStateOf(false) }
                        Text(stringResource(R.string.delete_body), fontSize = 15.sp, color = SeifaColors.Ink, lineHeight = 22.sp)
                        Button(
                            onClick = { if (!sure) sure = true else viewModel.deleteAccount { page = SettingsPage.MAIN } },
                            enabled = !deleting,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828), contentColor = Color.White),
                            modifier = Modifier.fillMaxWidth().height(52.dp)
                        ) {
                            Text(
                                stringResource(if (deleting) R.string.delete_working else if (sure) R.string.delete_confirm else R.string.delete_button),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    SettingsPage.TEST -> WhiteCard {
                        Text(stringResource(R.string.test_alert_hint), fontSize = 15.sp, color = SeifaColors.Ink, lineHeight = 21.sp)
                        PrimaryButton(stringResource(R.string.test_alert_button), viewModel::startTestAlert, enabled = safety.session == null)
                    }
                    else -> {
                        val lowPower by viewModel.lowPower.collectAsState()
                        LaunchedEffect(Unit) { com.seifa.motion.PowerLog.load(context) }
                        val saver by com.seifa.motion.PowerLog.saverFlow.collectAsState()
                        val log by com.seifa.motion.PowerLog.lines.collectAsState()
                        val live by viewModel.liveStatus.collectAsState()
                        LiveStatusCard(live, safety)
                        WhiteCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.set_saver_title), fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
                                    Text(stringResource(R.string.set_saver_hint), color = SeifaColors.Muted, fontSize = 13.sp)
                                }
                                Switch(checked = saver, onCheckedChange = { com.seifa.motion.PowerLog.setSaver(context, it) })
                            }
                            HorizontalDivider(color = SeifaColors.Line)
                            Text(stringResource(R.string.set_sensors_title), fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
                            Text(
                                stringResource(if (lowPower) R.string.set_sensors_low else R.string.set_sensors_full),
                                color = if (lowPower) SeifaColors.Green else SeifaColors.Blue, fontSize = 15.sp
                            )
                        }
                        WhiteCard {
                            Text(stringResource(R.string.set_log_title), fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
                            OutlinedButton(
                                onClick = {
                                    val text = com.seifa.motion.PowerLog.export(context, safety.config, testTimingsNote(safety))
                                    val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                                        .setType("text/plain")
                                        .putExtra(android.content.Intent.EXTRA_SUBJECT, "Seifa log")
                                        .putExtra(android.content.Intent.EXTRA_TEXT, text)
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent.createChooser(send, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                },
                                enabled = log.isNotEmpty(),
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.set_log_share)) }
                            if (log.isEmpty()) Text(stringResource(R.string.set_log_empty), color = SeifaColors.Muted, fontSize = 13.sp)
                            log.take(30).forEach { line ->
                                Text(line, fontSize = 12.sp, color = SeifaColors.Ink, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                            }
                        }
                        TestingCard(safety, viewModel::setTestOverrides, viewModel::setDemoTimings, viewModel::startTestAlert)
                        OutlinedButton(onClick = onRestartSetup, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.set_restart_setup))
                        }
                    }
                }
            }
        }
        return
    }

    // Things to fix, most important first.
    data class Issue(val text: String, val fix: () -> Unit)
    val issues = buildList {
        perms.missing.forEach { add(Issue(context.getString(it.title), it.request)) }
        if (contacts.isEmpty() && !member) add(Issue(context.getString(R.string.home_circle_empty), openCircle))
        if (profile.name.isBlank() || profile.phone.isBlank()) add(Issue(context.getString(R.string.set_details_missing)) { page = SettingsPage.DETAILS })
        if (phoneMissing) add(Issue(context.getString(R.string.auth_phone_missing_issue)) { page = SettingsPage.ACCOUNT })
        else if (!signedIn) add(Issue(context.getString(R.string.set_account_missing)) { page = SettingsPage.ACCOUNT })
    }

    TabPage(stringResource(R.string.tab_settings)) {
        if (issues.isNotEmpty()) {
            val first = issues.first()
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(SeifaColors.AmberSoft)
                    .border(1.dp, Color(0xFFF2D49B), RoundedCornerShape(16.dp))
                    .clickable { first.fix() }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("⚠️", fontSize = 24.sp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (issues.size == 1) stringResource(R.string.set_attention_one)
                        else stringResource(R.string.set_attention_many, issues.size),
                        fontWeight = FontWeight.Bold, color = SeifaColors.Ink, fontSize = 15.sp
                    )
                    Text("${first.text} · ${stringResource(R.string.set_fix)}", color = SeifaColors.Amber, fontSize = 14.sp)
                }
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.White)) {
            SettingsRow(stringResource(R.string.lang_title), if (AppLanguage.isHebrew(context)) "עברית" else "English") { page = SettingsPage.LANGUAGE }
            SettingsRow(stringResource(R.string.set_details), profile.name.trim().split(" ").firstOrNull().orEmpty()) { page = SettingsPage.DETAILS }
            SettingsRow(
                stringResource(R.string.set_account),
                when {
                    signedIn -> stringResource(R.string.set_account_ok)
                    phoneMissing -> stringResource(R.string.auth_phone_not_added)
                    else -> stringResource(R.string.set_account_no)
                }
            ) { page = SettingsPage.ACCOUNT }
            if (signInStage != com.seifa.cloud.SignInStage.SIGNED_OUT) {
                SettingsRow(stringResource(R.string.delete_title), "") { page = SettingsPage.DELETE_ACCOUNT }
            }
            SettingsRow(stringResource(R.string.home_permissions), stringResource(R.string.set_perm_count, perms.done, perms.total)) { page = SettingsPage.PERMISSIONS }
            if (member) {
                SettingsRow(stringResource(R.string.member_switch_full), "") { onSwitchToFull() }
                SettingsRow(stringResource(R.string.set_developer), "", muted = true, divider = false) { page = SettingsPage.DEVELOPER }
            } else {
            Row(
                Modifier.fillMaxWidth().clickable { page = SettingsPage.WHATSAPP }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.set_whatsapp), Modifier.weight(1f), fontSize = 16.sp, color = SeifaColors.Ink)
                Switch(
                    checked = whatsApp.enabled,
                    onCheckedChange = { on ->
                        viewModel.saveWhatsApp(whatsApp.copy(enabled = on))
                        if (on && whatsApp.accessToken.isBlank()) page = SettingsPage.WHATSAPP
                    }
                )
            }
            HorizontalDivider(color = SeifaColors.Line)
            SettingsRow(stringResource(R.string.set_sounds), stringResource(R.string.set_sounds_value)) { page = SettingsPage.SOUNDS }
            SettingsRow(stringResource(R.string.set_test), "") { page = SettingsPage.TEST }
            SettingsRow(stringResource(R.string.set_developer), "", muted = true, divider = false) { page = SettingsPage.DEVELOPER }
            }
        }
        Text(stringResource(R.string.home_disclaimer), fontSize = 13.sp, color = SeifaColors.Muted)
    }
}

@Composable
private fun SettingsRow(label: String, value: String, muted: Boolean = false, divider: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, Modifier.weight(1f), fontSize = 16.sp, color = if (muted) SeifaColors.Muted else SeifaColors.Ink)
        if (value.isNotBlank()) Text(value, fontSize = 14.sp, color = SeifaColors.Muted)
        Spacer(Modifier.width(6.dp))
        Chevron()
    }
    if (divider) HorizontalDivider(color = SeifaColors.Line)
}

// ---------------------------------------------------------------- small pieces

/** The phone's motion right now, in plain words (what Seifa believes is happening). */
private enum class PhoneMotion(val emoji: String, val label: Int, val color: Color) {
    WALKING("🚶", R.string.live_walking, SeifaColors.Amber),
    VEHICLE_MOVING("🚗", R.string.live_vehicle_moving, SeifaColors.Blue),
    VEHICLE_STILL("🚦", R.string.live_vehicle_still, SeifaColors.Blue),
    STILL("⏸", R.string.live_still, SeifaColors.Muted),
    CYCLING("🚲", R.string.live_cycling, SeifaColors.Amber),
    NO_DATA("…", R.string.live_no_data, SeifaColors.Muted)
}

private fun phoneMotion(live: com.seifa.motion.LiveStatus?): PhoneMotion {
    val s = live?.sample ?: return PhoneMotion.NO_DATA
    val speed = s.speedMps ?: 0f
    val walkingSteps = (live.stepsLastMinute ?: 0) >= 30
    val ar = s.activity
    val conf = s.activityConfidence
    return when {
        (ar == com.seifa.journey.MotionActivity.ON_FOOT && conf >= 60) || walkingSteps -> PhoneMotion.WALKING
        ar == com.seifa.journey.MotionActivity.ON_BICYCLE && conf >= 60 -> PhoneMotion.CYCLING
        speed >= 1.5f || s.engineDriving -> PhoneMotion.VEHICLE_MOVING
        ar == com.seifa.journey.MotionActivity.IN_VEHICLE && conf >= 50 -> PhoneMotion.VEHICLE_STILL
        else -> PhoneMotion.STILL
    }
}

/** Says so when this phone is not running the real timings. */
private fun testTimingsNote(safety: com.seifa.safety.SafetyUiState): String {
    val r = safety.config
    val what = listOfNotNull(
        "DEMO TIMINGS ON".takeIf { safety.demoTimings },
        "testing settings changed".takeIf { safety.testOverrides.any }
    )
    if (what.isEmpty()) return ""
    return what.joinToString(" + ") + ": parks after ${r.parking.stillMinutes} min still, countdown ${r.countdown.minutes} min, " +
        "alert ${r.driverAlert.gentleSeconds}+${r.driverAlert.urgentSeconds}+${r.driverAlert.finalSeconds} s, distance ${r.countdown.distanceAlertM.toInt()} m"
}

@Composable
private fun LiveStatusCard(live: com.seifa.motion.LiveStatus?, safety: com.seifa.safety.SafetyUiState) {
    val motion = phoneMotion(live)
    val journey = when (safety.phase) {
        com.seifa.journey.JourneyPhase.IDLE -> R.string.live_journey_idle
        com.seifa.journey.JourneyPhase.DRIVING ->
            if (!safety.movementSeen) R.string.live_journey_manual_waiting else R.string.live_journey_driving
        com.seifa.journey.JourneyPhase.STOPPED -> R.string.live_journey_stopped
        com.seifa.journey.JourneyPhase.PARKED -> R.string.live_journey_parked
    }
    val session = safety.session
    val check = session?.let {
        when {
            it.solo -> R.string.live_check_solo
            it.countdownHidden(System.currentTimeMillis(), safety.config) -> R.string.live_check_silent
            it.stage == com.seifa.safety.SafetyStage.BUFFER -> R.string.live_check_countdown
            it.stage == com.seifa.safety.SafetyStage.CIRCLE_ALERTED -> R.string.live_check_circle
            else -> R.string.live_check_alerting
        }
    }
    WhiteCard {
        Text(stringResource(R.string.live_title), fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        // Shortened timers are easy to leave on by accident and look like bugs in a road test.
        testTimingsNote(safety).takeIf { it.isNotBlank() }?.let {
            Text(it, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Red)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(motion.emoji, fontSize = 30.sp)
            Spacer(Modifier.width(12.dp))
            Column {
                Text(stringResource(motion.label), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = motion.color)
                Text(stringResource(journey), fontSize = 15.sp, color = SeifaColors.Ink)
                if (check != null) Text(stringResource(check), fontSize = 15.sp, color = SeifaColors.Red, fontWeight = FontWeight.Bold)
                if (safety.trackerStatus.isNotBlank()) Text(safety.trackerStatus, fontSize = 13.sp, color = SeifaColors.Ink)
            }
        }
        if (live != null) {
            val s = live.sample
            HorizontalDivider(color = SeifaColors.Line)
            val mono = androidx.compose.ui.text.font.FontFamily.Monospace
            val speed = s.speedMps?.let { "%.0f km/h".format(it * 3.6f) } ?: "—"
            val gps = if (s.gpsValid) s.accuracyM?.let { "±%.0f m".format(it) } ?: "?" else "no fix"
            Text("Speed $speed · GPS $gps", fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
            val fromCar = session?.lastDriverDistanceM?.let { "%.0f m".format(it) } ?: if (session != null) "?" else "— (not parked)"
            Text("Distance from car: $fromCar", fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
            if (!live.activityPermission) {
                Text(stringResource(R.string.live_no_activity_permission), fontSize = 14.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Red)
            }
            Text("Google activity: ${s.activity} ${s.activityConfidence}%", fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
            if (live.googleActivityStatus.isNotBlank()) Text("  ${live.googleActivityStatus}", fontSize = 12.sp, fontFamily = mono, color = SeifaColors.Ink)
            Text("Steps last minute: ${live.stepsLastMinute ?: "unknown (not confirmed)"}", fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
            if (live.stepSensorStatus.isNotBlank()) Text("  ${live.stepSensorStatus}", fontSize = 12.sp, fontFamily = mono, color = SeifaColors.Ink)
            Text("Motion engine: ${if (s.engineDriving) "DRIVING" else "not driving"} (%.2f)".format(live.engineConfidence), fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
            Text("Sensors: ${if (live.lowPower) "low power" else "full"}", fontSize = 13.sp, fontFamily = mono, color = SeifaColors.Ink)
        }
    }
}

@Composable
private fun WhiteCard(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.White)
            .border(1.dp, SeifaColors.Line, RoundedCornerShape(16.dp))
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

@Composable
private fun Pill(text: String, fg: Color, bg: Color, dot: Boolean = false, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.clip(CircleShape).background(bg)
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dot) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(fg))
            Spacer(Modifier.width(6.dp))
        }
        Text(text, color = fg, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Chevron() {
    Text(if (LocalLayoutDirection.current == LayoutDirection.Rtl) "‹" else "›", fontSize = 22.sp, color = SeifaColors.Muted)
}

@Composable
private fun StatusDot(kind: OutcomeKind) {
    when (kind) {
        OutcomeKind.OK -> CheckBadge(true, 30.dp)
        OutcomeKind.OPEN -> Box(Modifier.size(30.dp).clip(CircleShape).background(SeifaColors.Blue), contentAlignment = Alignment.Center) {
            Text("…", color = Color.White, fontWeight = FontWeight.Bold)
        }
        OutcomeKind.WARN -> CheckBadge(false, 30.dp)
        OutcomeKind.BAD -> Box(Modifier.size(30.dp).clip(CircleShape).background(SeifaColors.Red), contentAlignment = Alignment.Center) {
            Text("!", color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
}

/** Green circle with a tick, or amber with "!". */
@Composable
private fun CheckBadge(ok: Boolean, diameter: Dp) {
    Box(Modifier.size(diameter).clip(CircleShape).background(if (ok) SeifaColors.Green else SeifaColors.Amber), contentAlignment = Alignment.Center) {
        if (ok) {
            Canvas(Modifier.size(diameter * 0.5f)) {
                val w = size.width
                val h = size.height
                val p = Path().apply {
                    moveTo(0f, h * 0.55f)
                    lineTo(w * 0.38f, h * 0.88f)
                    lineTo(w, h * 0.15f)
                }
                drawPath(p, Color.White, style = Stroke(w * 0.16f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        } else {
            Text("!", color = Color.White, fontWeight = FontWeight.Bold, fontSize = (diameter.value * 0.5f).sp)
        }
    }
}

@Composable
private fun CheckLine(text: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CheckBadge(ok, 22.dp)
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 15.sp, color = if (ok) SeifaColors.Ink else SeifaColors.Amber, fontWeight = FontWeight.Medium)
    }
}

/** Round Seifa badge (navy circle, white shield) — matches the app icon and floating button. */
@Composable
internal fun SeifaBadge(diameter: Dp) {
    Box(
        Modifier.size(diameter).clip(CircleShape).background(SeifaColors.Navy)
            .border(diameter * 0.04f, Color.White.copy(alpha = 0.35f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        ShieldLogo(Modifier.size(diameter * 0.52f), shield = Color.White, arrow = SeifaColors.Navy)
    }
}

/**
 * Seifa's mark: a rounded shield with a four-point star, joined by a line
 * from the top and a line from the left edge. Drawn from the same 100 x
 * 112.6 outline as the app icon and the notification icon, scaled to fit.
 * [arrow] is the colour of the cut-outs (the star and its two lines).
 */
@Composable
internal fun ShieldLogo(modifier: Modifier, shield: Color, arrow: Color) {
    Canvas(modifier) {
        val s = minOf(size.width / 100f, size.height / 112.6f)
        val ox = (size.width - 100f * s) / 2f
        val oy = (size.height - 112.6f * s) / 2f
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s
        val outline = Path().apply {
            moveTo(x(0f), y(13f))
            cubicTo(x(0f), y(5.82f), x(5.82f), y(0f), x(13f), y(0f))
            lineTo(x(87f), y(0f))
            cubicTo(x(94.18f), y(0f), x(100f), y(5.82f), x(100f), y(13f))
            lineTo(x(100f), y(61f))
            cubicTo(x(100f), y(92f), x(78f), y(112.6f), x(50f), y(112.6f))
            cubicTo(x(22f), y(112.6f), x(0f), y(92f), x(0f), y(61f))
            close()
        }
        drawPath(outline, shield)
        val cut = Path().apply {
            moveTo(x(48.3f), y(0f))
            lineTo(x(51.7f), y(0f))
            lineTo(x(51.7f), y(30f))
            quadraticBezierTo(x(55.5f), y(49.5f), x(75f), y(53.3f))
            lineTo(x(75f), y(56.7f))
            quadraticBezierTo(x(55.5f), y(60.5f), x(51.7f), y(80f))
            lineTo(x(48.3f), y(80f))
            quadraticBezierTo(x(44.5f), y(60.5f), x(25f), y(56.7f))
            lineTo(x(0f), y(56.7f))
            lineTo(x(0f), y(53.3f))
            lineTo(x(25f), y(53.3f))
            quadraticBezierTo(x(44.5f), y(49.5f), x(48.3f), y(30f))
            close()
        }
        drawPath(cut, arrow)
    }
}

/** Bottom-bar icons, drawn by hand (no icon library). */
@Composable
private fun TabIcon(tab: Tab, color: Color) {
    Canvas(Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val sw = w * 0.085f
        val stroke = Stroke(sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (tab) {
            Tab.HOME -> {
                val p = Path().apply {
                    moveTo(w * 0.12f, h * 0.48f)
                    lineTo(w * 0.5f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.48f)
                    moveTo(w * 0.22f, h * 0.40f)
                    lineTo(w * 0.22f, h * 0.88f)
                    lineTo(w * 0.78f, h * 0.88f)
                    lineTo(w * 0.78f, h * 0.40f)
                }
                drawPath(p, color, style = stroke)
            }
            Tab.HISTORY -> {
                drawCircle(color, w * 0.40f, style = stroke)
                drawLine(color, center, Offset(w * 0.5f, h * 0.24f), sw, StrokeCap.Round)
                drawLine(color, center, Offset(w * 0.68f, h * 0.62f), sw, StrokeCap.Round)
            }
            Tab.CIRCLE -> {
                drawCircle(color, w * 0.42f, style = stroke)
                drawCircle(color, w * 0.12f, Offset(w * 0.5f, h * 0.38f))
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.74f)
                    quadraticBezierTo(w * 0.5f, h * 0.48f, w * 0.72f, h * 0.74f)
                }
                drawPath(p, color, style = stroke)
            }
            Tab.SETTINGS -> {
                drawCircle(color, w * 0.14f, style = stroke)
                drawCircle(color, w * 0.30f, style = stroke)
                for (i in 0 until 8) {
                    val ang = Math.toRadians(i * 45.0)
                    val c = Math.cos(ang).toFloat()
                    val s = Math.sin(ang).toFloat()
                    drawLine(
                        color,
                        Offset(w * 0.5f + c * w * 0.32f, h * 0.5f + s * h * 0.32f),
                        Offset(w * 0.5f + c * w * 0.45f, h * 0.5f + s * h * 0.45f),
                        sw * 1.3f, StrokeCap.Round
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- confirm your number (phone sign-in)

private tailrec fun Context.findActivity(): android.app.Activity? = when (this) {
    is android.app.Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * "Confirm your number": a code is texted once, typed (or read by Android
 * automatically), and the person is signed in to Seifa for good. Used in
 * the first-run setup, and once for people who set up Seifa before this
 * step existed. "Skip for now" only appears after something went wrong,
 * so a missing signal never locks anyone out of their safety checks.
 */
@Composable
private fun SignInPage(
    viewModel: MainViewModel,
    dot: Int?,
    askName: Boolean = false,
    allowSignOut: Boolean = false,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val stage by viewModel.signInStage.collectAsState()
    val challenge by viewModel.signInChallengePhone.collectAsState()
    val confirmed by viewModel.accountPhone.collectAsState()
    val finishFailed by viewModel.signInFinishFailed.collectAsState()
    val step by viewModel.signInStep.collectAsState()
    val profile by viewModel.profile.collectAsState()
    var phone by rememberSaveable { mutableStateOf(profile.phone) }
    var name by rememberSaveable { mutableStateOf(profile.name) }
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var showPassword by rememberSaveable { mutableStateOf(false) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var askSignOut by remember { mutableStateOf(false) }
    // No permission prompts here: the name comes from the Google account
    // (or is typed), and the number is typed (the code fills in by itself).
    LaunchedEffect(Unit) { context.findActivity()?.let(viewModel::attachSignIn) }
    LaunchedEffect(profile.name) { if (name.isBlank()) name = profile.name }
    LaunchedEffect(stage) { if (name.isBlank()) viewModel.accountName?.let { name = it } }
    var countryIso by rememberSaveable { mutableStateOf(com.seifa.cloud.Countries.guess(context).iso) }
    val country = com.seifa.cloud.Countries.byIso(countryIso) ?: com.seifa.cloud.Countries.all.first()
    fun saveDetails() {
        if (askName) viewModel.saveProfile(name, confirmed ?: viewModel.internationalNumber(phone, country) ?: phone)
    }
    var code by rememberSaveable { mutableStateOf("") }
    var badNumber by remember { mutableStateOf(false) }
    val failed = step as? com.seifa.cloud.SignInStep.Failed
    LaunchedEffect(profile.phone) { if (phone.isBlank()) phone = profile.phone }
    LaunchedEffect(stage) { code = "" }

    // The account already has a phone: text it the code to finish signing in.
    LaunchedEffect(challenge) {
        val activity = context.findActivity()
        if (challenge != null && activity != null && step is com.seifa.cloud.SignInStep.Idle && !viewModel.awaitingCode) {
            viewModel.sendFinishSignInCode(activity)
        }
    }
    // Waiting for the email link: notice when it was opened.
    LaunchedEffect(stage) {
        while (stage == com.seifa.cloud.SignInStage.VERIFY_EMAIL) {
            kotlinx.coroutines.delay(com.seifa.rules.SeifaRules.DEFAULT.account.emailLinkCheckSeconds * 1_000L)
            viewModel.checkEmailConfirmed(quiet = true)
        }
    }

    val finishing = challenge != null
    val firstStep = !finishing && (stage == com.seifa.cloud.SignInStage.SIGNED_OUT || stage == com.seifa.cloud.SignInStage.MOVE_OVER)
    val addingPhone = !finishing && stage == com.seifa.cloud.SignInStage.ADD_PHONE
    val ready = !finishing && stage == com.seifa.cloud.SignInStage.READY
    val codeStage = finishing || (addingPhone && (step is com.seifa.cloud.SignInStep.CodeSent || step is com.seifa.cloud.SignInStep.Verifying ||
        (failed != null && viewModel.awaitingCode)))
    val busy = step is com.seifa.cloud.SignInStep.Sending || step is com.seifa.cloud.SignInStep.Verifying ||
        step is com.seifa.cloud.SignInStep.Working
    val sentTo = (step as? com.seifa.cloud.SignInStep.CodeSent)?.phone
        ?: challenge ?: viewModel.internationalNumber(phone, country).orEmpty()
    val emailSent = step as? com.seifa.cloud.SignInStep.EmailSent

    // "Send again" becomes available 30 seconds after a code was sent.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(step) {
        while (step is com.seifa.cloud.SignInStep.CodeSent) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(1_000)
        }
    }
    val sentAt = (step as? com.seifa.cloud.SignInStep.CodeSent)?.sentAtMs
    val canResend = sentAt == null || now - sentAt > 30_000

    // Typing the 6th digit confirms straight away.
    LaunchedEffect(code) {
        if (code.length == 6 && step is com.seifa.cloud.SignInStep.CodeSent) viewModel.confirmSignInCode(code)
    }

    val (icon, title, body) = when {
        finishing -> Triple("📱", stringResource(R.string.auth_challenge_title), stringResource(R.string.auth_challenge_body, challenge.orEmpty()))
        stage == com.seifa.cloud.SignInStage.MOVE_OVER -> Triple("🔐", stringResource(R.string.auth_move_title), stringResource(R.string.auth_move_body))
        firstStep -> Triple("🔐", stringResource(R.string.auth_title), stringResource(R.string.auth_body))
        stage == com.seifa.cloud.SignInStage.VERIFY_EMAIL -> Triple("✉️", stringResource(R.string.auth_verify_title), stringResource(R.string.auth_verify_body, viewModel.accountEmail.orEmpty()))
        addingPhone -> Triple("📱", stringResource(R.string.auth_phone_title), stringResource(R.string.auth_phone_body))
        stage == com.seifa.cloud.SignInStage.FINISHING -> Triple("⏳", stringResource(R.string.auth_finishing_title), stringResource(R.string.auth_finishing_body))
        askName -> Triple(null, stringResource(R.string.verify_you_title), stringResource(R.string.auth_you_body))
        else -> Triple("✅", stringResource(R.string.set_account), "")
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Spacer(Modifier.height(16.dp))
        if (dot != null) ProgressDots(dot, Modifier.align(Alignment.CenterHorizontally))
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(20.dp))
            if (icon != null) Text(icon, fontSize = 40.sp)
            Text(title, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, lineHeight = 31.sp)
            if (body.isNotEmpty()) Text(body, fontSize = 16.sp, color = SeifaColors.Muted, lineHeight = 22.sp)
            Spacer(Modifier.height(4.dp))
            if (askName && (addingPhone || ready) && !codeStage) {
                androidx.compose.material3.OutlinedTextField(
                    name, { name = it },
                    label = { Text(stringResource(R.string.home_name)) },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            when {
                codeStage -> {
                    Text(stringResource(R.string.verify_code_sent, sentTo), fontSize = 15.sp, color = SeifaColors.Ink)
                    androidx.compose.material3.OutlinedTextField(
                        code, { v -> code = v.filter { it.isDigit() }.take(6) },
                        label = { Text(stringResource(R.string.verify_code_label)) },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(stringResource(R.string.verify_code_auto), fontSize = 13.sp, color = SeifaColors.Muted)
                }
                firstStep -> {
                    OutlinedButton(
                        onClick = { context.findActivity()?.let(viewModel::signInWithGoogle) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.5.dp, SeifaColors.Line)
                    ) {
                        Text("G", color = SeifaColors.Blue, fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.auth_google), color = SeifaColors.Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        HorizontalDivider(Modifier.weight(1f), color = SeifaColors.Line)
                        Text(stringResource(R.string.auth_or), color = SeifaColors.Muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 12.dp))
                        HorizontalDivider(Modifier.weight(1f), color = SeifaColors.Line)
                    }
                    androidx.compose.material3.OutlinedTextField(
                        email, { email = it.trim() },
                        label = { Text(stringResource(R.string.auth_email)) },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth()
                    )
                    androidx.compose.material3.OutlinedTextField(
                        password, { password = it },
                        label = { Text(stringResource(R.string.auth_password)) },
                        singleLine = true,
                        enabled = !busy,
                        visualTransformation = if (showPassword) androidx.compose.ui.text.input.VisualTransformation.None
                            else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { showPassword = !showPassword }) {
                                Text(stringResource(if (showPassword) R.string.auth_hide else R.string.auth_show), fontSize = 13.sp)
                            }
                        },
                        supportingText = if (creating) {
                            { Text(stringResource(R.string.auth_password_hint, com.seifa.cloud.SignInStages.minPassword)) }
                        } else null,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (emailSent?.reset == true) {
                        CheckLine(stringResource(R.string.auth_reset_sent, emailSent?.email.orEmpty()), ok = true)
                    }
                }
                stage == com.seifa.cloud.SignInStage.VERIFY_EMAIL -> {
                    if (emailSent != null) CheckLine(stringResource(R.string.auth_verify_sent), ok = true)
                }
                addingPhone -> {
                    CountryPicker(country, enabled = !busy) { countryIso = it.iso; badNumber = false }
                    androidx.compose.material3.OutlinedTextField(
                        phone, { phone = it; badNumber = false },
                        label = { Text(stringResource(R.string.home_phone)) },
                        singleLine = true,
                        enabled = !busy,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth()
                    )
                    // Show exactly what will be sent to Google, with the country code.
                    viewModel.internationalNumber(phone, country)?.let { full ->
                        Text(stringResource(R.string.verify_will_send, full), color = SeifaColors.Muted, fontSize = 14.sp)
                    }
                    if (badNumber) Text(stringResource(R.string.verify_err_number), color = SeifaColors.Red, fontSize = 14.sp)
                }
                stage == com.seifa.cloud.SignInStage.FINISHING -> {
                    if (finishFailed) Text(stringResource(R.string.auth_err_server), color = SeifaColors.Red, fontSize = 14.sp)
                    else LinearProgressIndicator(Modifier.fillMaxWidth(), color = SeifaColors.Blue)
                }
                ready -> {
                    CheckLine(stringResource(R.string.auth_signed_in, viewModel.accountEmail ?: stringResource(R.string.auth_google_account)), ok = true)
                    CheckLine(stringResource(R.string.verify_done, confirmed.orEmpty()), ok = true)
                }
            }

            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = SeifaColors.Blue)
                Text(
                    stringResource(
                        when (step) {
                            is com.seifa.cloud.SignInStep.Sending -> R.string.verify_sending
                            is com.seifa.cloud.SignInStep.Verifying -> R.string.verify_checking
                            else -> R.string.auth_working
                        }
                    ),
                    fontSize = 14.sp, color = SeifaColors.Muted
                )
            }
            failed?.let { f ->
                val msg = when (f.reason) {
                    com.seifa.cloud.SignInProblem.BAD_NUMBER -> R.string.verify_err_number
                    com.seifa.cloud.SignInProblem.BAD_CODE -> R.string.verify_err_code
                    com.seifa.cloud.SignInProblem.TOO_MANY_TRIES -> R.string.verify_err_too_many
                    com.seifa.cloud.SignInProblem.NO_INTERNET -> R.string.verify_err_internet
                    com.seifa.cloud.SignInProblem.OTHER -> R.string.verify_err_other
                    com.seifa.cloud.SignInProblem.BAD_EMAIL -> R.string.auth_err_email
                    com.seifa.cloud.SignInProblem.WRONG_PASSWORD -> R.string.auth_err_wrong
                    com.seifa.cloud.SignInProblem.EMAIL_IN_USE -> R.string.auth_err_in_use
                    com.seifa.cloud.SignInProblem.WEAK_PASSWORD -> R.string.auth_err_weak
                    com.seifa.cloud.SignInProblem.NO_GOOGLE_ACCOUNT -> R.string.auth_err_no_google
                    com.seifa.cloud.SignInProblem.EMAIL_NOT_CONFIRMED -> R.string.auth_verify_not_yet
                    com.seifa.cloud.SignInProblem.SIGN_IN_AGAIN -> R.string.auth_err_again
                    com.seifa.cloud.SignInProblem.SERVER -> R.string.auth_err_server
                }
                Text(stringResource(msg, com.seifa.cloud.SignInStages.minPassword), color = SeifaColors.Red, fontSize = 14.sp)
                if ((f.reason == com.seifa.cloud.SignInProblem.OTHER || f.reason == com.seifa.cloud.SignInProblem.BAD_NUMBER) && !f.detail.isNullOrBlank()) {
                    Text(f.detail.orEmpty(), color = SeifaColors.Muted, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        when {
            codeStage -> {
                PrimaryButton(stringResource(R.string.verify_confirm), { viewModel.confirmSignInCode(code) }, enabled = code.length == 6 && !busy)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { code = ""; if (finishing) viewModel.cancelSignIn() else viewModel.changeSignInNumber() }, enabled = !busy) {
                        Text(stringResource(if (finishing) R.string.auth_other_account else R.string.verify_change), color = SeifaColors.Muted)
                    }
                    TextButton(
                        onClick = { code = ""; context.findActivity()?.let(viewModel::resendSignInCode) },
                        enabled = canResend && !busy
                    ) { Text(stringResource(R.string.verify_resend)) }
                }
            }
            firstStep -> {
                PrimaryButton(
                    stringResource(if (creating) R.string.auth_create else R.string.auth_sign_in), {
                        if (creating) viewModel.createAccount(email, password) else viewModel.signInWithEmail(email, password)
                    },
                    enabled = email.isNotBlank() && password.isNotEmpty() && !busy
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { creating = !creating }, enabled = !busy) {
                        Text(stringResource(if (creating) R.string.auth_to_sign_in else R.string.auth_to_create))
                    }
                    if (!creating) {
                        TextButton(onClick = { viewModel.sendPasswordReset(email) }, enabled = !busy && email.isNotBlank()) {
                            Text(stringResource(R.string.auth_forgot), color = SeifaColors.Muted)
                        }
                    }
                }
            }
            stage == com.seifa.cloud.SignInStage.VERIFY_EMAIL -> {
                PrimaryButton(stringResource(R.string.auth_verify_check), { viewModel.checkEmailConfirmed() }, enabled = !busy)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = viewModel::cancelSignIn, enabled = !busy) {
                        Text(stringResource(R.string.auth_other_account), color = SeifaColors.Muted)
                    }
                    TextButton(onClick = viewModel::sendConfirmationEmail, enabled = !busy) {
                        Text(stringResource(R.string.auth_verify_resend))
                    }
                }
            }
            addingPhone -> {
                PrimaryButton(
                    stringResource(R.string.verify_send), {
                        val activity = context.findActivity()
                        val intl = viewModel.internationalNumber(phone, country)
                        if (intl != null && askName) viewModel.saveProfile(name, intl)
                        if (activity == null || !viewModel.sendSignInCode(activity, phone, country)) badNumber = true
                    },
                    enabled = phone.isNotBlank() && (!askName || name.isNotBlank()) && !busy
                )
                if (com.seifa.rules.SeifaRules.DEFAULT.account.allowSkipPhoneStep) {
                    // Temporary while real texts can't be sent (SeifaRules → account).
                    TextButton(
                        onClick = { saveDetails(); viewModel.skipPhoneStep(); onDone() },
                        enabled = !busy, modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.verify_skip)) }
                    Text(
                        stringResource(R.string.auth_skip_phone_note), fontSize = 13.sp, color = SeifaColors.Muted,
                        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()
                    )
                }
                TextButton(onClick = viewModel::cancelSignIn, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.auth_other_account), color = SeifaColors.Muted)
                }
            }
            stage == com.seifa.cloud.SignInStage.FINISHING -> {
                if (finishFailed) PrimaryButton(stringResource(R.string.auth_retry), viewModel::retryFinishSignIn)
            }
            ready -> {
                PrimaryButton(
                    stringResource(R.string.ob_continue), { saveDetails(); onDone() },
                    enabled = !askName || name.isNotBlank()
                )
                if (allowSignOut) {
                    TextButton(onClick = { askSignOut = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.auth_sign_out), color = SeifaColors.Red)
                    }
                }
            }
        }
        // No "Skip for now" (decided 23 Nov 2026): signing in comes before everything else.
        Spacer(Modifier.height(16.dp))
    }

    if (askSignOut) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { askSignOut = false },
            title = { Text(stringResource(R.string.auth_sign_out_title)) },
            text = { Text(stringResource(R.string.auth_sign_out_body)) },
            confirmButton = {
                TextButton(onClick = { askSignOut = false; viewModel.signOut() }) {
                    Text(stringResource(R.string.auth_sign_out), color = SeifaColors.Red)
                }
            },
            dismissButton = { TextButton(onClick = { askSignOut = false }) { Text(stringResource(R.string.auth_cancel)) } }
        )
    }
}

/** The country of the number: flag, name and code; tap to choose another. */
@Composable
internal fun CountryPicker(selected: com.seifa.cloud.Country, enabled: Boolean, onPick: (com.seifa.cloud.Country) -> Unit) {
    val context = LocalContext.current
    val locale = remember { java.util.Locale(AppLanguage.current(context)) }
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
            .border(1.dp, SeifaColors.Muted, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled) { open = true }
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(selected.flag, fontSize = 20.sp)
        Spacer(Modifier.width(10.dp))
        Text(selected.name(locale), Modifier.weight(1f), fontSize = 16.sp, color = SeifaColors.Ink)
        Text("+${selected.dial}", fontSize = 16.sp, color = SeifaColors.Muted)
        Spacer(Modifier.width(6.dp))
        Text("▾", color = SeifaColors.Muted)
    }
    if (open) {
        val sorted = remember(locale) {
            val first = com.seifa.cloud.Countries.guess(context)
            listOf(first) + com.seifa.cloud.Countries.all.filter { it != first }.sortedBy { it.name(locale) }
        }
        val shown = sorted.filter { c ->
            query.isBlank() || c.name(locale).contains(query.trim(), ignoreCase = true) ||
                c.dial.startsWith(query.trim().removePrefix("+")) || c.iso.equals(query.trim(), ignoreCase = true)
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { open = false; query = "" },
            title = { Text(stringResource(R.string.verify_country)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.OutlinedTextField(
                        query, { query = it },
                        label = { Text(stringResource(R.string.verify_country_search)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.height(360.dp)) {
                        items(shown.size) { i ->
                            val c = shown[i]
                            Row(
                                Modifier.fillMaxWidth().clickable { onPick(c); open = false; query = "" }
                                    .padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(c.flag, fontSize = 20.sp)
                                Spacer(Modifier.width(10.dp))
                                Text(c.name(locale), Modifier.weight(1f), fontSize = 16.sp, color = SeifaColors.Ink)
                                Text("+${c.dial}", fontSize = 15.sp, color = SeifaColors.Muted)
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { open = false; query = "" }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
}

// ---------------------------------------------------------------- circle-member mode

/** First choice in setup: the driver's app, or only receiving a driver's alerts. */
@Composable
private fun RoleStep(onDriver: () -> Unit, onMember: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Spacer(Modifier.height(32.dp))
        Text(stringResource(R.string.role_title), fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, lineHeight = 31.sp)
        Text(stringResource(R.string.role_body), fontSize = 16.sp, color = SeifaColors.Muted, lineHeight = 22.sp)
        Spacer(Modifier.height(6.dp))
        RoleCard("🚗", stringResource(R.string.role_driver_title), stringResource(R.string.role_driver_body), onDriver)
        RoleCard("🤝", stringResource(R.string.role_member_title), stringResource(R.string.role_member_body), onMember)
        Text(stringResource(R.string.role_change_later), fontSize = 13.sp, color = SeifaColors.Muted)
    }
}

@Composable
private fun RoleCard(icon: String, title: String, body: String, onClick: () -> Unit) {
    WhiteCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(icon, fontSize = 34.sp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
                Text(body, fontSize = 14.sp, color = SeifaColors.Muted, lineHeight = 19.sp)
            }
            Chevron()
        }
    }
}

@Composable
private fun MemberCirclesCard(viewModel: MainViewModel) {
    val memberOf by viewModel.memberOf.collectAsState()
    val phone by viewModel.accountPhone.collectAsState()
    WhiteCard {
        Text(stringResource(R.string.circle_member_of), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = SeifaColors.Ink)
        if (memberOf.isEmpty()) {
            Text(stringResource(R.string.member_waiting, phone.orEmpty()), color = SeifaColors.Muted, fontSize = 14.sp, lineHeight = 20.sp)
        } else {
            Text(stringResource(R.string.circle_member_of_hint), color = SeifaColors.Muted, fontSize = 14.sp)
            memberOf.forEach { m -> CheckLine(stringResource(R.string.circle_member_of_line, m.ownerName.ifBlank { m.ownerPhone }), ok = true) }
        }
    }
}

@Composable
private fun MemberAllSetStep(viewModel: MainViewModel, onFinish: () -> Unit) {
    val perms = rememberPermissionSteps()
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(0.5f))
        Box(Modifier.size(120.dp).clip(CircleShape).background(SeifaColors.GreenSoft), contentAlignment = Alignment.Center) {
            CheckBadge(true, 88.dp)
        }
        Spacer(Modifier.height(20.dp))
        Text(stringResource(R.string.member_done_title), fontSize = 28.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.member_done_body), fontSize = 16.sp, color = SeifaColors.Muted, textAlign = TextAlign.Center, lineHeight = 22.sp)
        Spacer(Modifier.height(16.dp))
        MemberCirclesCard(viewModel)
        if (perms.missing.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            CheckLine(stringResource(R.string.ob_done_perms_some, perms.done, perms.total), ok = false)
        }
        Spacer(Modifier.weight(1f))
        PrimaryButton(stringResource(R.string.ob_go_home), onFinish)
        Spacer(Modifier.height(16.dp))
    }
}

/** Home for a circle member: whose circles they're in, any alert, and nothing about driving. */
@Composable
private fun MemberHomeTab(viewModel: MainViewModel, onSwitchToFull: () -> Unit) {
    val profile by viewModel.profile.collectAsState()
    val alerts by viewModel.memberAlerts.collectAsState()
    val perms = rememberPermissionSteps()
    TabPage(null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SeifaBadge(44.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                "Seifa", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Navy,
                fontStyle = androidx.compose.ui.text.font.FontStyle.Italic, modifier = Modifier.weight(1f)
            )
            Pill(
                text = stringResource(R.string.member_pill),
                fg = SeifaColors.Blue, bg = SeifaColors.BlueSoft, dot = false, onClick = null
            )
        }
        Column {
            Text(stringResource(greetingRes()), color = SeifaColors.Muted, fontSize = 15.sp)
            val first = profile.name.trim().split(" ").firstOrNull().orEmpty()
            if (first.isNotBlank()) Text(first, fontSize = 26.sp, fontWeight = FontWeight.Bold, color = SeifaColors.Ink)
        }
        MemberAlertBanner(viewModel)
        WhiteCard {
            Text(stringResource(R.string.member_home_title), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = SeifaColors.Ink)
            Text(stringResource(R.string.member_home_body), color = SeifaColors.Muted, fontSize = 14.sp, lineHeight = 20.sp)
            if (perms.missing.isNotEmpty()) {
                Text(
                    "⚠️ " + stringResource(R.string.member_perms_missing, perms.missing.size),
                    color = SeifaColors.Amber, fontSize = 14.sp
                )
            }
        }
        MemberCirclesCard(viewModel)
        val past = alerts.filter { !it.active }
        if (past.isNotEmpty()) {
            WhiteCard {
                Text(stringResource(R.string.member_recent), fontWeight = FontWeight.Bold, fontSize = 17.sp, color = SeifaColors.Ink)
                past.take(5).forEach { a ->
                    CheckLine(stringResource(R.string.member_alert_clear_notif, a.ownerName), ok = true)
                }
            }
        }
        WhiteCard(onClick = onSwitchToFull) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.member_switch_full), fontWeight = FontWeight.Bold, fontSize = 16.sp, color = SeifaColors.Ink)
                    Text(stringResource(R.string.member_switch_full_body), color = SeifaColors.Muted, fontSize = 14.sp)
                }
                Chevron()
            }
        }
    }
}
