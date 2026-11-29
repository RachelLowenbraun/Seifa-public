package com.seifa.safety.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.seifa.R
import com.seifa.SeifaColorScheme
import com.seifa.SeifaColors
import com.seifa.cloud.CircleAlertWatcher
import com.seifa.cloud.MemberAlert
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import javax.inject.Inject

/**
 * What a Safety Circle member sees when a driver in their circle may have
 * left a child in the car: who, how long ago, and one tap to call the
 * driver, navigate to the car, tell the circle "I'm on my way", or call
 * emergency services. Shows the all-clear when the driver confirms.
 */
@AndroidEntryPoint
class MemberAlertActivity : ComponentActivity() {

    @Inject lateinit var watcher: CircleAlertWatcher

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        val alertId = intent.getStringExtra(EXTRA_ALERT_ID)
        setContent {
            MaterialTheme(colorScheme = SeifaColorScheme) {
                val alerts by watcher.alerts.collectAsState()
                val alert = alerts.firstOrNull { it.id == alertId } ?: alerts.firstOrNull()
                val notesFlow = remember(alert?.id) { alert?.id?.let { watcher.notes(it) } }
                val notes by (notesFlow ?: kotlinx.coroutines.flow.flowOf(emptyList())).collectAsState(initial = emptyList())
                MemberAlertScreen(
                    notes = notes,
                    onPostNote = { text -> alert?.let { watcher.postNote(it.id, text) } },
                    alert = alert,
                    iResponded = alert?.let { watcher.iResponded(it) } == true,
                    onCall = { alert?.let { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${it.ownerPhone}"))) } },
                    onNavigate = { alert?.let { a -> CircleAlertWatcher.mapsIntent(a)?.let { runCatching { startActivity(it) } } } },
                    onRespond = { alert?.let { watcher.respond(it.id) } },
                    onEmergency = { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:112"))) },
                    onClose = { finish() }
                )
            }
        }
    }

    companion object {
        const val EXTRA_ALERT_ID = "alert_id"
    }
}

@Composable
private fun MemberAlertScreen(
    notes: List<com.seifa.cloud.AlertNote>,
    onPostNote: (String) -> Unit,
    alert: MemberAlert?,
    iResponded: Boolean,
    onCall: () -> Unit,
    onNavigate: () -> Unit,
    onRespond: () -> Unit,
    onEmergency: () -> Unit,
    onClose: () -> Unit
) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(15_000) } }

    val active = alert?.active == true
    val bg = if (active) SeifaColors.Red else SeifaColors.Green
    Column(
        Modifier.fillMaxSize().background(bg).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        if (alert == null) {
            Text(stringResource(R.string.member_alert_none), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            WhiteButton(stringResource(R.string.member_alert_close), onClose)
            return@Column
        }
        if (alert.test) Text(stringResource(R.string.member_alert_test_banner), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(if (active) "⚠️" else "✅", fontSize = 44.sp)
        Text(
            if (active) stringResource(R.string.member_alert_title, alert.ownerName)
            else stringResource(R.string.member_alert_clear_title),
            color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, lineHeight = 36.sp
        )
        val minutes = ((now - alert.stoppedAtMs) / 60_000L).coerceAtLeast(0).toInt()
        Text(
            if (active) stringResource(R.string.member_alert_body, alert.ownerName, minutes)
            else stringResource(R.string.member_alert_clear_body, alert.ownerName),
            color = Color.White.copy(alpha = 0.95f), fontSize = 17.sp, lineHeight = 24.sp
        )

        if (active) {
            Spacer(Modifier.height(4.dp))
            WhiteButton(stringResource(R.string.member_alert_call, alert.ownerName), onCall, strong = true)
            if (alert.hasLocation) WhiteButton(stringResource(R.string.member_alert_navigate), onNavigate)
            else Text(stringResource(R.string.member_alert_no_location), color = Color.White, fontSize = 14.sp)
            if (iResponded) {
                Text("✓ " + stringResource(R.string.member_alert_on_way_done), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            } else {
                WhiteButton(stringResource(R.string.member_alert_on_way), onRespond)
            }
        }

        // Who's dealing with it, so the circle doesn't all rush or all wait.
        Column(
            Modifier.fillMaxWidth().background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(14.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(stringResource(R.string.member_alert_responders), color = Color.White, fontWeight = FontWeight.Bold)
            if (alert.responders.isEmpty()) {
                Text(stringResource(R.string.member_alert_nobody), color = Color.White.copy(alpha = 0.9f))
            }
            alert.responders.forEach { r ->
                val ago = ((now - r.atMs) / 60_000L).coerceAtLeast(0).toInt()
                Text(stringResource(R.string.member_alert_responder_line, r.name, ago), color = Color.White)
            }
        }

        // Notes between the circle: who's calling whom, what they found.
        Column(
            Modifier.fillMaxWidth().background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(14.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(stringResource(R.string.member_alert_notes), color = Color.White, fontWeight = FontWeight.Bold)
            if (notes.isEmpty()) Text(stringResource(R.string.member_alert_notes_empty), color = Color.White.copy(alpha = 0.9f), fontSize = 14.sp)
            notes.forEach { n ->
                val ago = ((now - n.atMs) / 60_000L).coerceAtLeast(0).toInt()
                Text("${n.authorName} · ${stringResource(R.string.member_alert_ago, ago)}", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                Text(n.text, color = Color.White, fontSize = 15.sp)
            }
            var draft by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.material3.OutlinedTextField(
                    draft, { draft = it.take(500) },
                    placeholder = { Text(stringResource(R.string.member_alert_note_hint), color = Color.White.copy(alpha = 0.7f)) },
                    modifier = Modifier.weight(1f),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                        focusedBorderColor = Color.White, unfocusedBorderColor = Color.White.copy(alpha = 0.6f),
                        cursorColor = Color.White
                    )
                )
                TextButton(onClick = { onPostNote(draft); draft = "" }, enabled = draft.isNotBlank()) {
                    Text(stringResource(R.string.member_alert_note_send), color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }

        if (active) {
            OutlinedButton(
                onClick = onEmergency,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
            ) { Text(stringResource(R.string.member_alert_emergency), fontWeight = FontWeight.Bold) }
        }
        TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.member_alert_close), color = Color.White)
        }
    }
}

@Composable
private fun WhiteButton(text: String, onClick: () -> Unit, strong: Boolean = false) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(if (strong) 60.dp else 54.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = SeifaColors.Ink)
    ) { Text(text, fontSize = if (strong) 18.sp else 16.sp, fontWeight = FontWeight.Bold) }
}
