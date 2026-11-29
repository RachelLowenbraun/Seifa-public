package com.seifa.safety.ui

import android.content.Context
import android.content.Intent
import android.location.Geocoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.seifa.R
import com.seifa.safety.ConfirmSource
import com.seifa.safety.SafetyContact
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.SafetySession
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyUiState
import com.seifa.safety.data.SafetyContactsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.math.cos
import kotlin.math.sin

private val Blue = Color(0xFF2563EB)
private val BlueMid = Color(0xFFAFC4F2)
private val BlueLight = Color(0xFFE2EAF8)
private val Red = Color(0xFFE11D2A)
private val RedMid = Color(0xFFF6B3B6)
private val RedLight = Color(0xFFFBE3E4)
private val Page = Color(0xFFF5F7FB)
private val Ink = Color(0xFF1B2433)
private val Muted = Color(0xFF5B6475)
private val Green = Color(0xFF2E8B3D)

/**
 * The full-screen driver alert, opened over any app (and the lock screen)
 * from the first alert on (SeifaRules: driverAlert.fullScreenFrom).
 *
 * - **Blue** (first and second alert: Bell A, then the ring): "Child is
 *   Safe" circle — press and hold for 3 seconds to confirm — with one
 *   countdown to the red stage across both.
 * - **Red** (third alert): same screen in red, countdown to the Safety Circle.
 * - **Contacting Safety Circle**: who is being alerted, and a red
 *   "Child is Safe" hold button that ends it and sends the all-clear.
 *
 * There is no dismiss and Back doesn't close it while the check is open.
 */
@AndroidEntryPoint
class AlertActivity : ComponentActivity() {

    @Inject lateinit var coordinator: SafetyCoordinator
    @Inject lateinit var contacts: SafetyContactsRepository
    @Inject lateinit var floatingButton: FloatingButtonController
    @Inject lateinit var circleAlerts: com.seifa.cloud.CircleAlertWatcher

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.seifa.AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onBackPressedDispatcher.addCallback(this) {
            if (coordinator.uiState.value.session == null) finish()
        }

        setContent {
            MaterialTheme {
                val state by coordinator.uiState.collectAsState()
                val circle by contacts.contacts.collectAsState(initial = emptyList())
                // Who in the circle has said "I'm on my way" (members with the Seifa app).
                val own by circleAlerts.ownAlerts.collectAsState()
                val responders = own.flatMap { it.responders }.distinctBy { it.phone }
                var loaded by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    coordinator.refresh()
                    loaded = true
                }
                LaunchedEffect(loaded, state.session) {
                    if (loaded && state.session == null) finish()
                }
                AlertScreen(
                    state = state,
                    contacts = circle,
                    responders = responders,
                    ownAlerts = own,
                    onConfirm = {
                        lifecycleScope.launch {
                            coordinator.confirmAllClear(ConfirmSource.ALERT_SCREEN)
                            floatingButton.dismissUntilNextDrive()
                            finish()
                        }
                    },
                    onOpenMap = ::openMap
                )
            }
        }
    }

    // While this screen is in front, the floating countdown is put away:
    // one countdown on screen, not two. If the phone blocked this screen,
    // onStart never runs and the float stays as the way to confirm.
    override fun onStart() {
        super.onStart()
        floatingButton.setAlertScreenShowing(true)
    }

    override fun onStop() {
        floatingButton.setAlertScreenShowing(false)
        super.onStop()
    }

    private fun openMap() {
        val vehicle = coordinator.uiState.value.session?.vehicle ?: return
        val uri = Uri.parse("geo:0,0?q=${vehicle.location.latitude},${vehicle.location.longitude}(${getString(R.string.your_car)})")
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, AlertActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
}

@Composable
private fun AlertScreen(
    state: SafetyUiState,
    contacts: List<SafetyContact>,
    responders: List<com.seifa.cloud.Responder>,
    ownAlerts: List<com.seifa.cloud.MemberAlert>,
    onConfirm: () -> Unit,
    onOpenMap: () -> Unit
) {
    val session = state.session ?: return
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now.longValue = System.currentTimeMillis()
            delay(250)
        }
    }
    val red = session.stage == SafetyStage.FINAL_COUNTDOWN || session.stage == SafetyStage.CIRCLE_ALERTED
    val accent = if (red) Red else Blue

    Column(
        Modifier.fillMaxSize().background(Page).padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Seifa", color = accent, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic)
        Spacer(Modifier.height(16.dp))
        VehicleCard(session, accent, onOpenMap)

        if (session.stage == SafetyStage.CIRCLE_ALERTED) {
            CircleAlertedContent(state, contacts, onConfirm, responders, ownAlerts, now.longValue)
        } else {
            Spacer(Modifier.weight(0.3f))
            HoldCircle(
                label = stringResource(R.string.alert_child_safe),
                accent = accent,
                mid = if (red) RedMid else BlueMid,
                light = if (red) RedLight else BlueLight,
                onConfirmed = onConfirm
            )
            Text(stringResource(R.string.alert_hold_hint), color = Muted, fontSize = 14.sp)
            Spacer(Modifier.weight(0.3f))
            WarningIcon(accent, Modifier.size(40.dp))
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (red) R.string.alert_red_warning else R.string.alert_no_action),
                color = Ink, fontSize = 18.sp, textAlign = TextAlign.Center
            )
            Spacer(Modifier.weight(0.2f))
            // One blue screen for the first two alerts: count down to the red screen.
            val shownMs = session.remainingMs(now.longValue)?.let {
                if (session.stage == SafetyStage.GENTLE) it + state.config.driverAlert.urgentSeconds * 1000L else it
            }
            shownMs?.let { Countdown(it, accent) }
            Spacer(Modifier.weight(0.2f))
        }
    }
}

@Composable
private fun VehicleCard(session: SafetySession, accent: Color, onOpenMap: () -> Unit) {
    val context = LocalContext.current
    val vehicle = session.vehicle
    val address by produceState<String?>(null, vehicle) {
        value = vehicle?.let { v ->
            withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    Geocoder(context, Locale.getDefault()).getFromLocation(v.location.latitude, v.location.longitude, 1)
                        ?.firstOrNull()?.let { a ->
                            listOfNotNull(
                                listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").ifBlank { null },
                                a.locality
                            ).joinToString(", ").ifBlank { null }
                        }
                }.getOrNull()
            }
        }
    }
    val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(session.stoppedAtMs))
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE1E5EC), RoundedCornerShape(16.dp))
            .clickable(enabled = vehicle != null, onClick = onOpenMap)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(48.dp).clip(CircleShape).background(accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            PinIcon(accent, Modifier.size(24.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.alert_vehicle_stopped), color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                address ?: if (vehicle != null) stringResource(R.string.alert_location_saved) else "",
                color = Muted, fontSize = 14.sp
            )
        }
        Text(time, color = Muted, fontSize = 12.sp, textAlign = TextAlign.End)
    }
}

/** The big pulsing circle: press and hold 3 seconds to confirm. */
@Composable
internal fun HoldCircle(
    label: String,
    accent: Color,
    mid: Color,
    light: Color,
    onConfirmed: () -> Unit,
    outer: androidx.compose.ui.unit.Dp = 300.dp,
    inner: androidx.compose.ui.unit.Dp = 170.dp,
    labelSize: androidx.compose.ui.unit.TextUnit = 30.sp,
    subLabel: String? = null
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val confirm by rememberUpdatedState(onConfirmed)
    val haptics = LocalHapticFeedback.current
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0.94f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse), label = "pulse"
    )
    Box(Modifier.size(outer), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(light, r * pulse)
            drawCircle(mid, r * 0.78f * (0.98f + 0.02f * pulse))
        }
        Box(
            Modifier.size(inner).clip(CircleShape).background(accent)
                .semantics {
                    role = Role.Button
                    onClick(label = label) { confirm(); true }
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown()
                        val job = scope.launch {
                            val remainingMs = ((1f - progress.value) * HOLD_TO_CONFIRM_MS).toLong()
                            val fill = launch { progress.animateTo(1f, tween(remainingMs.toInt(), easing = LinearEasing)) }
                            delay(remainingMs)
                            fill.cancel()
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            confirm()
                        }
                        do {
                            val event = awaitPointerEvent()
                        } while (event.changes.any { it.pressed })
                        if (job.isActive) {
                            job.cancel()
                            scope.launch { progress.animateTo(0f, tween(250)) }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.fillMaxSize().padding(6.dp)) {
                if (progress.value > 0f) {
                    drawArc(
                        Color.White, -90f, 360f * progress.value, false,
                        style = Stroke(7.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, color = Color.White, fontSize = labelSize, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, lineHeight = labelSize * 1.2f)
                subLabel?.let { Text(it, color = Color.White.copy(alpha = 0.9f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun Countdown(ms: Long, accent: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(44.dp)) {
            val r = size.minDimension / 2f
            val w = 4.dp.toPx()
            drawCircle(accent, r - w / 2, style = Stroke(w))
            drawLine(accent, center, Offset(center.x, center.y - r * 0.55f), w, StrokeCap.Round)
            drawLine(accent, center, Offset(center.x + r * 0.4f, center.y + r * 0.25f), w, StrokeCap.Round)
        }
        Spacer(Modifier.width(12.dp))
        val s = ((ms + 999) / 1000).coerceAtLeast(0)
        Text(
            String.format(Locale.US, "%02d:%02d", s / 60, s % 60),
            color = accent, fontSize = 64.sp, fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CircleAlertedContent(
    state: SafetyUiState,
    contacts: List<SafetyContact>,
    onConfirm: () -> Unit,
    responders: List<com.seifa.cloud.Responder>,
    ownAlerts: List<com.seifa.cloud.MemberAlert>,
    nowMs: Long
) {
    val dispatch = state.circle
    val total = dispatch?.contactsAttempted?.takeIf { it > 0 } ?: contacts.size
    // Google Play builds: who was really reached, live from the cloud.
    val live = dispatch?.viaServer == true
    val reach: List<com.seifa.cloud.ContactReach> = contacts.map { c ->
        com.seifa.cloud.CircleReach.of(
            c.phone,
            received = ownAlerts.flatMap { it.received }.toSet(),
            smsTo = ownAlerts.flatMap { it.smsTo },
            textsSent = ownAlerts.mapNotNull { it.textsSent }.maxOrNull(),
            textsFailed = ownAlerts.mapNotNull { it.textsFailed }.maxOrNull()
        )
    }
    val sent = if (live) reach.count { it != com.seifa.cloud.ContactReach.NOT_YET }.coerceAtLeast(dispatch?.contactsSent ?: 0)
        else dispatch?.contactsSent ?: 0
    Spacer(Modifier.height(20.dp))
    Text(stringResource(R.string.alert_circle_title), color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    Spacer(Modifier.height(6.dp))
    Text(stringResource(R.string.alert_contacting_sub), color = Muted, fontSize = 15.sp, textAlign = TextAlign.Center)
    if (dispatch?.problem != null && dispatch.contactsSent == 0 && !live) {
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.alert_circle_failed, dispatch.problem), color = Red, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
    if (live && !com.seifa.rules.SeifaRules.DEFAULT.circle.serverTextsSetUp) {
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.alert_app_only), color = Red, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
    responders.forEach { r ->
        val ago = ((nowMs - r.atMs) / 60_000L).coerceAtLeast(0).toInt()
        Spacer(Modifier.height(4.dp))
        Text(
            "✓ " + stringResource(R.string.member_alert_responder_line, r.name, ago),
            color = Green, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center
        )
    }
    Spacer(Modifier.weight(0.2f))

    val pulse by rememberInfiniteTransition(label = "glow").animateFloat(
        initialValue = 0.85f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700, easing = LinearEasing), RepeatMode.Reverse), label = "glow"
    )
    Box(Modifier.fillMaxWidth().height(320.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2f
            drawCircle(RedLight, r * pulse)
            drawCircle(RedMid.copy(alpha = 0.6f), r * 0.62f * pulse)
        }
        // Same 3-second hold as on the earlier alert screens, right in the middle.
        HoldCircle(
            label = stringResource(R.string.alert_child_safe),
            accent = Red,
            mid = Color.White,
            light = Color.Transparent,
            onConfirmed = onConfirm,
            outer = 158.dp,
            inner = 138.dp,
            labelSize = 20.sp,
            subLabel = "$sent/$total"
        )
        val radius = 132.dp
        contacts.take(4).forEachIndexed { i, c ->
            val angle = Math.toRadians(-135.0 + i * 90.0)
            Column(
                Modifier.offset(x = radius * cos(angle).toFloat(), y = radius * sin(angle).toFloat()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(Modifier.size(34.dp).clip(CircleShape).background(Color.White).border(1.dp, Color(0xFFE1E5EC), CircleShape), contentAlignment = Alignment.Center) {
                    PersonIcon(Muted, Modifier.size(20.dp))
                }
                Text(c.name.uppercase(Locale.getDefault()).take(10), color = Muted, fontSize = 11.sp)
                val reached = if (live) reach[i] != com.seifa.cloud.ContactReach.NOT_YET else i < sent
                Text(
                    stringResource(
                        when {
                            !live -> if (i < sent) R.string.alert_notified else R.string.alert_sending
                            reach[i] == com.seifa.cloud.ContactReach.SEEN_IN_APP -> R.string.alert_seen_app
                            reach[i] == com.seifa.cloud.ContactReach.TEXTED -> R.string.alert_texted
                            else -> R.string.alert_not_yet
                        }
                    ),
                    color = if (reached) Green else Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
    Spacer(Modifier.weight(0.2f))
    HoldToConfirmButton(
        label = stringResource(R.string.action_everyone_out_hold),
        onConfirmed = onConfirm,
        background = Red,
        fill = Color.White.copy(alpha = 0.35f),
        contentColor = Color.White,
        hint = stringResource(R.string.alert_hold_hint)
    )
}

@Composable
private fun WarningIcon(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(w / 2f, h * 0.06f)
            lineTo(w * 0.97f, h * 0.92f)
            lineTo(w * 0.03f, h * 0.92f)
            close()
        }
        drawPath(path, color)
        drawLine(Color.White, Offset(w / 2f, h * 0.36f), Offset(w / 2f, h * 0.64f), w * 0.1f, StrokeCap.Round)
        drawCircle(Color.White, w * 0.055f, Offset(w / 2f, h * 0.79f))
    }
}

@Composable
private fun PinIcon(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(w / 2f, h * 0.98f)
            cubicTo(w * 0.1f, h * 0.55f, w * 0.12f, h * 0.38f, w * 0.12f, h * 0.38f)
            cubicTo(w * 0.12f, h * 0.15f, w * 0.3f, h * 0.02f, w / 2f, h * 0.02f)
            cubicTo(w * 0.7f, h * 0.02f, w * 0.88f, h * 0.15f, w * 0.88f, h * 0.38f)
            cubicTo(w * 0.88f, h * 0.38f, w * 0.9f, h * 0.55f, w / 2f, h * 0.98f)
            close()
        }
        drawPath(path, color)
        drawCircle(Color.White, w * 0.14f, Offset(w / 2f, h * 0.38f))
    }
}

@Composable
private fun PersonIcon(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawCircle(color, w * 0.2f, Offset(w / 2f, h * 0.3f))
        drawArc(color, 180f, 180f, true, topLeft = Offset(w * 0.15f, h * 0.58f), size = androidx.compose.ui.geometry.Size(w * 0.7f, h * 0.7f))
    }
}

internal fun formatCountdown(ms: Long): String {
    val totalSeconds = ((ms + 999) / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", totalSeconds / 60, totalSeconds % 60)
}
