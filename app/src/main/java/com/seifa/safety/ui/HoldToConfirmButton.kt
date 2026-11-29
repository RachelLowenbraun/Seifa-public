package com.seifa.safety.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How long the button must be held. Long enough that it can't happen by reflex. */
/** Set in SeifaRules (driverAlert.holdToConfirmSeconds). */
val HOLD_TO_CONFIRM_MS: Int get() = com.seifa.rules.SeifaRules.DEFAULT.driverAlert.holdToConfirmSeconds * 1000

/**
 * A button that only fires after being held for [HOLD_TO_CONFIRM_MS]. The
 * fill sweeps across while held and drains back if released early, so the
 * driver sees exactly what's happening. Used for confirming everyone is
 * out and for Solo Drive — actions that switch protection off.
 */
@Composable
fun HoldToConfirmButton(
    label: String,
    onConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    background: Color = MaterialTheme.colorScheme.primary,
    fill: Color = Color.White.copy(alpha = 0.35f),
    contentColor: Color = Color.White,
    hint: String? = null
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val confirm by rememberUpdatedState(onConfirmed)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(background)
            .semantics {
                role = Role.Button
                // Accessibility services can't press-and-hold; let them activate directly.
                onClick(label = label) { confirm(); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    val job = scope.launch {
                        // The hold is timed on the clock, not by the animation: with
                        // system animations switched off an animation finishes
                        // instantly, which would turn the hold into a tap.
                        val remainingMs = ((1f - progress.value) * HOLD_TO_CONFIRM_MS).toLong()
                        val fill = launch { progress.animateTo(1f, tween(remainingMs.toInt(), easing = LinearEasing)) }
                        delay(remainingMs)
                        fill.cancel()
                        confirm()
                        progress.snapTo(0f)
                    }
                    // Wait for release (or cancellation) of every pointer.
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
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxHeight()
                .fillMaxWidth(progress.value)
                .background(fill)
        )
        Text(
            text = if (progress.value > 0f) (hint ?: androidx.compose.ui.res.stringResource(com.seifa.R.string.hold_keep_holding)) else label,
            color = contentColor,
            fontSize = 20.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}
