package com.seifa.safety.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.Toast
import com.seifa.R
import com.seifa.journey.JourneyPhase
import com.seifa.safety.ConfirmSource
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.CountdownTone
import com.seifa.safety.SafetyStage
import com.seifa.rules.SeifaRules
import com.seifa.rules.secondsMs
import com.seifa.safety.stageMs
import com.seifa.safety.SafetyUiState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.min

private const val TAG = "FloatingButton"

/**
 * The floating Seifa button: a small draggable bubble over other apps
 * (navigation, music) for as long as a journey is in progress.
 *
 * | Journey state         | Shows             | Tap                     | Press and hold          |
 * |-----------------------|-------------------|-------------------------|-------------------------|
 * | Driving, protected    | logo (navy)       | reminder how to use it  | Solo Drive on           |
 * | Driving, Solo Drive   | "Solo" (grey)     | protection back on      | —                       |
 * | Stopped, silent buffer| navy + white tab  | reminder to hold        | everyone's out          |
 * | Driver alert running  | red + white tab   | opens the alert screen  | everyone's out          |
 *
 * Switching protection *off* always takes a hold; switching it back on is
 * a single tap. Needs "Display over other apps" — without it, the ongoing
 * notification carries the same countdown and button instead.
 */
@Singleton
class FloatingButtonController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val coordinator: SafetyCoordinator
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var scope: CoroutineScope? = null
    private var view: FloatingSafetyButton? = null
    private var params: WindowManager.LayoutParams? = null
    private var lastState: SafetyUiState? = null
    private var dismissedUntilNextDrive = false
    /** Turned on from the app, before (or without) a detected drive. */
    private var shownFromApp = false
    /** The full-screen alert is in front: the float steps aside. */
    private var alertScreenShowing = false
    /** "Deactivate or Close?" while the car is stopped; null when not open. */
    private var stopChoice: StopChoiceOverlay? = null
    private val positionPrefs = context.getSharedPreferences("seifa_bubble", Context.MODE_PRIVATE)

    fun start() {
        if (scope != null) return
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope
        newScope.launch { coordinator.uiState.collect { render(it) } }
        newScope.launch {
            // Countdown refresh; cheap no-op when nothing is shown.
            while (isActive) {
                view?.let { it.update(coordinator.uiState.value, System.currentTimeMillis()) }
                delay(500)
            }
        }
    }

    /** Called by the alert screen as it comes to the front and leaves it. */
    fun setAlertScreenShowing(showing: Boolean) {
        if (alertScreenShowing == showing) return
        alertScreenShowing = showing
        if (scope != null) lastState?.let { render(it) }
    }

    /** The driver confirmed (bubble, alert screen): remove the bubble until the next drive. */
    fun dismissUntilNextDrive() {
        dismissedUntilNextDrive = true
        hide()
    }

    /** "Turn protection back on" / Activate in the app: bring the bubble back now. */
    fun restore() {
        dismissedUntilNextDrive = false
        shownFromApp = true
        if (scope != null) render(coordinator.uiState.value)
    }

    fun stop() {
        stopChoice?.dismiss()
        scope?.let { it.coroutineContext[Job]?.cancel() }
        scope = null
        hide()
    }

    private fun render(state: SafetyUiState) {
        // Shown whenever Seifa is on: as "Activate" between drives, so a
        // trip automatic detection misses can still be protected manually.
        // After the driver confirms (at a stop or on an alert), the bubble goes
        // away until the next drive starts.
        val previous = lastState
        lastState = state
        if (previous?.session != null && state.session == null && state.phase == JourneyPhase.IDLE) dismissedUntilNextDrive = true
        // Only a *new* drive brings it back (not one that was already under way).
        // (Standing at a stop is still the same drive.)
        if (state.onTrip && previous != null && !previous.onTrip && previous.session == null) {
            dismissedUntilNextDrive = false
        }
        // A drive (or a manual activation) that ends puts the bubble away.
        if (previous != null && previous.phase != JourneyPhase.IDLE && state.phase == JourneyPhase.IDLE) shownFromApp = false
        // Shown only during a drive, or after "Turn protection back on" / Activate in the app.
        val inDrive = state.phase != JourneyPhase.IDLE || state.session != null
        val wanted = state.monitoring && !dismissedUntilNextDrive && (inDrive || shownFromApp) &&
            !(alertScreenShowing && SeifaRules.DEFAULT.driverAlert.hideFloatDuringFullScreenAlert)
        // The stop choices only make sense while the car stands still and no alert runs.
        val choiceStillValid = state.phase == JourneyPhase.STOPPED ||
            (state.phase == JourneyPhase.PARKED && state.session?.stage == SafetyStage.BUFFER)
        if (stopChoice != null && (!wanted || !choiceStillValid)) stopChoice?.dismiss()
        if (!wanted || !Settings.canDrawOverlays(context)) {
            hide()
            return
        }
        val button = view ?: show() ?: return
        button.update(state, System.currentTimeMillis())
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(): FloatingSafetyButton? {
        val button = FloatingSafetyButton(context)
        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Reopen where the driver last left it (kept on screen).
            val dm = context.resources.displayMetrics
            x = positionPrefs.getInt("x", 24).coerceIn(0, (dm.widthPixels - 100).coerceAtLeast(0))
            y = positionPrefs.getInt("y", dm.heightPixels / 3).coerceIn(0, (dm.heightPixels - 100).coerceAtLeast(0))
        }
        button.listener = object : FloatingSafetyButton.Listener {
            override fun onDrag(dx: Float, dy: Float) {
                layoutParams.x += dx.toInt()
                layoutParams.y += dy.toInt()
                runCatching { windowManager.updateViewLayout(button, layoutParams) }
                positionPrefs.edit().putInt("x", layoutParams.x).putInt("y", layoutParams.y).apply()
            }

            override fun onTap(mode: FloatingSafetyButton.Mode) = handleTap(mode)
            override fun onHold(mode: FloatingSafetyButton.Mode) = handleHold(mode)

            override fun onResize(dw: Int, dh: Int) {
                // Grow and shrink around the centre, and stay on screen.
                val dm = context.resources.displayMetrics
                layoutParams.x = (layoutParams.x - dw / 2).coerceIn(0, (dm.widthPixels - button.width).coerceAtLeast(0))
                layoutParams.y = (layoutParams.y - dh / 2).coerceIn(0, (dm.heightPixels - button.height).coerceAtLeast(0))
                runCatching { windowManager.updateViewLayout(button, layoutParams) }
            }
        }
        return try {
            windowManager.addView(button, layoutParams)
            view = button
            params = layoutParams
            button
        } catch (e: Exception) {
            Log.e(TAG, "Couldn't show floating button", e)
            null
        }
    }

    private fun hide() {
        stopChoice?.dismiss()
        val button = view ?: return
        runCatching { windowManager.removeView(button) }
        view = null
        params = null
    }

    private fun handleTap(mode: FloatingSafetyButton.Mode) {
        when (mode) {
            FloatingSafetyButton.Mode.SOLO -> scope?.launch { coordinator.setSolo(false) }
            FloatingSafetyButton.Mode.ALERT -> {
                // Some phones (Xiaomi and others) silently block opening a
                // screen from the background, so always say how to confirm here.
                toast(R.string.floating_hint_confirm)
                runCatching { context.startActivity(AlertActivity.intent(context)) }
            }
            FloatingSafetyButton.Mode.BUFFER -> toast(R.string.floating_hint_confirm)
            FloatingSafetyButton.Mode.ACTIVE ->
                toast(if (offersStopChoice()) R.string.floating_hint_stopped else R.string.floating_hint_solo)
            FloatingSafetyButton.Mode.ACTIVATE -> scope?.launch {
                if (coordinator.activateManually()) toast(R.string.floating_activated)
            }
        }
    }

    private fun handleHold(mode: FloatingSafetyButton.Mode) {
        when (mode) {
            FloatingSafetyButton.Mode.ACTIVE ->
                if (offersStopChoice()) showStopChoice() else scope?.launch { deactivateThisTrip() }
            FloatingSafetyButton.Mode.ACTIVATE -> {
                // Turned on from the app while parked: holding deactivates and removes it.
                shownFromApp = false
                dismissUntilNextDrive()
                toast(R.string.floating_solo_on)
            }
            FloatingSafetyButton.Mode.BUFFER, FloatingSafetyButton.Mode.ALERT -> scope?.launch {
                if (coordinator.confirmAllClear(ConfirmSource.FLOATING_BUTTON)) {
                    dismissUntilNextDrive()
                    toast(R.string.floating_confirmed)
                }
            }
            else -> Unit
        }
    }

    /** Stopped, parking not confirmed: a hold asks "Deactivate or Close?" (ButtonRules). */
    private fun offersStopChoice(): Boolean {
        val s = coordinator.uiState.value
        return s.config.button.stoppedHoldOffersChoice && s.phase == JourneyPhase.STOPPED && s.session == null && !s.solo
    }

    private fun showStopChoice() {
        val anchor = view ?: return
        stopChoice?.dismiss()
        val choice = StopChoiceOverlay(
            context, windowManager,
            autoCloseMs = coordinator.uiState.value.config.button.choiceAutoCloseSeconds.secondsMs,
            onDeactivate = { scope?.launch { deactivateThisTrip() } },
            onClose = {
                scope?.launch {
                    if (coordinator.closeAtStop()) {
                        dismissUntilNextDrive()
                        toast(R.string.floating_closed)
                    }
                }
            },
            onDismissed = { stopChoice = null }
        )
        stopChoice = choice
        choice.show(anchor)
    }

    private suspend fun deactivateThisTrip() {
        if (coordinator.setSolo(true)) {
            toast(R.string.floating_solo_on)
            // Turned on from the app but the car never moved: deactivating removes the bubble.
            val s = coordinator.uiState.value
            if (shownFromApp && !s.movementSeen) dismissUntilNextDrive()
        }
    }

    private fun toast(res: Int) = Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
}

/** The bubble itself, drawn by hand so it doesn't need an Activity or Compose host. */
@SuppressLint("ViewConstructor")
class FloatingSafetyButton(context: Context) : View(context) {

    enum class Mode { ACTIVATE, ACTIVE, SOLO, BUFFER, ALERT }

    interface Listener {
        fun onDrag(dx: Float, dy: Float)
        fun onTap(mode: Mode)
        fun onHold(mode: Mode)
        /** The bubble grew or shrank by this much (the countdown circle is larger). */
        fun onResize(dw: Int, dh: Int) {}
    }

    var listener: Listener? = null

    private var mode = Mode.ACTIVE
    private var label = "Seifa"
    /** Share of the current stage still left (1 = just started), for the ring. */
    private var remainingFraction = 1f
    /** Red from the third alert on; blue before. */
    private var redAlert = false
    /** Stopped, but still in the invisible part of the buffer: looks like normal driving. */
    private var hiddenBuffer = false
    /** Countdown colour: blue, yellow, then red for the final minute (SeifaRules: countdown). */
    private var tone = CountdownTone.BLUE
    private var holdProgress = 0f
    private var holdAnimator: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val circlePx = (94 * density).toInt()
    /**
     * DECIDED 23 Nov 2026 (SEIFA-005): while the countdown shows, the bubble
     * itself grows into one larger circle with the time in the middle; no
     * separate tab that can overlap or slip off the screen edge.
     */
    private val countdownCirclePx = (128 * density).toInt()
    private val currentCirclePx get() = if (showsCountdown) countdownCirclePx else circlePx
    /** Clear margin around the bubble where the hold-progress ring is drawn, outside the finger. */
    private val haloPx = (16 * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val showsCountdown get() = (mode == Mode.BUFFER && !hiddenBuffer) || mode == Mode.ALERT

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 0, 0, 0)
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4 * density
        color = Color.argb(70, 255, 255, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
    }
    private val countdownPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 21 * density
        letterSpacing = 0.04f
    }
    private val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = SEIFA_NAVY
    }
    private val oval = RectF()
    private val haloOval = RectF()
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val haloOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val haloTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14 * resources.displayMetrics.density
        color = Color.argb(150, 255, 255, 255)
    }
    private val shield = android.graphics.Path()
    private val markCut = android.graphics.Path()
    private val markCutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    init {
        contentDescription = "Seifa"
    }

    fun update(state: SafetyUiState, nowMs: Long) {
        val session = state.session
        val newMode = when {
            // A Solo Drive trip stays gray while stopped too: its stop has no check to count down.
            session?.solo == true || (session == null && state.solo && state.phase != JourneyPhase.IDLE) -> Mode.SOLO
            session != null && session.stage != SafetyStage.BUFFER -> Mode.ALERT
            session != null -> Mode.BUFFER
            state.phase == JourneyPhase.IDLE -> Mode.ACTIVATE
            state.solo -> Mode.SOLO
            else -> Mode.ACTIVE
        }
        val remaining = session?.remainingMs(nowMs)
        // Only the last minutes of the countdown are shown; before that the float looks as it does while driving.
        val newHidden = session?.countdownHidden(nowMs, state.config) == true
        val newLabel = if (newHidden) "Seifa" else when (newMode) {
            Mode.ACTIVATE -> context.getString(R.string.bubble_activate)
            Mode.ACTIVE -> "Seifa"
            Mode.SOLO -> context.getString(R.string.bubble_deactivated)
            Mode.BUFFER, Mode.ALERT -> remaining?.let { formatCountdown(it) } ?: context.getString(R.string.bubble_sent)
        }
        val total = session?.let { it.visibleCountdownMs(state.config) ?: state.config.stageMs(it.stage) }
        val newTone = session?.takeIf { it.stage == SafetyStage.BUFFER }?.countdownTone(nowMs, state.config) ?: CountdownTone.BLUE
        val newRed = session != null && (session.stage == SafetyStage.FINAL_COUNTDOWN || session.stage == SafetyStage.CIRCLE_ALERTED)
        val newFraction = if (remaining != null && total != null && total > 0) (remaining.toFloat() / total).coerceIn(0f, 1f) else 0f
        val wasCountdown = showsCountdown
        if (newMode != mode) cancelHold()
        if (newMode != mode || newLabel != label || abs(newFraction - remainingFraction) > 0.005f ||
            newHidden != hiddenBuffer || newRed != redAlert || newTone != tone
        ) {
            tone = newTone
            if (newHidden != hiddenBuffer) {
                hiddenBuffer = newHidden
                requestLayout()
            }
            redAlert = newRed
            mode = newMode
            label = newLabel
            remainingFraction = newFraction
            contentDescription = when (mode) {
                Mode.ACTIVATE -> context.getString(R.string.bubble_a11y_activate)
                Mode.ACTIVE -> context.getString(R.string.bubble_a11y_active)
                Mode.SOLO -> context.getString(R.string.bubble_a11y_solo)
                Mode.BUFFER -> context.getString(R.string.bubble_a11y_buffer, label)
                Mode.ALERT -> context.getString(R.string.bubble_a11y_alert)
            }
            if (wasCountdown != showsCountdown) requestLayout()
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = currentCirclePx + 2 * haloPx
        setMeasuredDimension(size, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) listener?.onResize(w - oldw, h - oldh)
    }

    override fun onDraw(canvas: Canvas) {
        val r = currentCirclePx / 2f
        val cx = haloPx + r
        val cy = haloPx + r
        val inset = 2 * density

        // Press-and-hold progress: a thick ring around the outside of the
        // bubble, so it shows past the finger covering the middle.
        if (holdProgress > 0f) {
            val ringR = r + haloPx / 2f
            haloOval.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
            canvas.drawCircle(cx, cy, ringR, haloTrackPaint)
            haloPaint.color = if (redAlert && mode == Mode.ALERT) SEIFA_RED else SEIFA_NAVY
            canvas.drawArc(haloOval, -90f, 360f * holdProgress, false, haloOutlinePaint)
            canvas.drawArc(haloOval, -90f, 360f * holdProgress, false, haloPaint)
        }


        // The circle.
        canvas.drawCircle(cx, cy + 1.5f * density, r - inset, shadowPaint)
        fillPaint.color = when (mode) {
            Mode.ACTIVATE -> Color.WHITE
            Mode.ACTIVE -> SEIFA_NAVY
            Mode.BUFFER -> if (!showsCountdown) SEIFA_NAVY else when (tone) {
                CountdownTone.BLUE -> SEIFA_NAVY
                CountdownTone.YELLOW -> SEIFA_YELLOW
                CountdownTone.RED -> SEIFA_RED
            }
            Mode.SOLO -> Color.parseColor("#6B6F76")
            Mode.ALERT -> if (redAlert) SEIFA_RED else SEIFA_BLUE
        }
        fillPaint.alpha = 255
        canvas.drawCircle(cx, cy, r - inset, fillPaint)
        if (mode == Mode.ACTIVATE) canvas.drawCircle(cx, cy, r - inset - outlinePaint.strokeWidth / 2, outlinePaint)

        // Ring: time left in this stage, or the press-and-hold progress while held.
        val ringInset = inset + ringPaint.strokeWidth / 2 + 1.5f * density
        oval.set(cx - r + ringInset, cy - r + ringInset, cx + r - ringInset, cy + r - ringInset)
        // On the yellow countdown, dark marks instead of white so they stay readable.
        val onYellow = mode == Mode.BUFFER && showsCountdown && tone == CountdownTone.YELLOW
        ringPaint.color = if (onYellow) SEIFA_INK else Color.WHITE
        trackPaint.color = if (onYellow) Color.argb(70, 20, 33, 61) else Color.argb(70, 255, 255, 255)
        when {
            showsCountdown -> {
                canvas.drawCircle(cx, cy, oval.width() / 2, trackPaint)
                if (remainingFraction > 0f) canvas.drawArc(oval, -90f, 360f * remainingFraction, false, ringPaint)
            }
        }

        // The countdown circle: the word Seifa at the top, the time large in the middle.
        if (showsCountdown) {
            val ink = if (onYellow) SEIFA_INK else Color.WHITE
            textPaint.color = ink
            textPaint.textSize = 14f * density
            canvas.drawText("Seifa", cx, cy - r * 0.36f, textPaint)
            countdownPaint.color = ink
            countdownPaint.textSize = (if (label.length > 5) 20f else 31f) * density
            val ty = cy + r * 0.08f - (countdownPaint.descent() + countdownPaint.ascent()) / 2f
            canvas.drawText(label, cx, ty, countdownPaint)
            return
        }

        // Logo: the Seifa mark, and the word underneath.
        val logoColor = if (mode == Mode.ACTIVATE) SEIFA_NAVY else if (onYellow) SEIFA_INK else Color.WHITE
        val inner = if (mode == Mode.ACTIVATE) Color.WHITE else fillPaint.color
        drawShield(canvas, cx, cy - r * 0.18f, r * 0.30f, logoColor, inner)
        textPaint.color = logoColor
        val word = when (mode) {
            Mode.SOLO -> context.getString(R.string.bubble_deactivated)
            Mode.ACTIVATE -> context.getString(R.string.bubble_activate)
            else -> "Seifa"
        }
        textPaint.textSize = (if (word.length > 8) 10f else if (word.length > 5) 12f else 15f) * density
        canvas.drawText(word, cx, cy + r * 0.52f, textPaint)
    }

    /**
     * The Seifa mark (rounded shield, four-point star and its two lines),
     * [size] tall above and below [cy] — same outline as the app icon.
     */
    private fun drawShield(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int, inner: Int) {
        val s = 2f * size / 112.6f
        val ox = cx - 50f * s
        val oy = cy - size
        fun x(v: Float) = ox + v * s
        fun y(v: Float) = oy + v * s
        shield.reset()
        shield.moveTo(x(0f), y(13f))
        shield.cubicTo(x(0f), y(5.82f), x(5.82f), y(0f), x(13f), y(0f))
        shield.lineTo(x(87f), y(0f))
        shield.cubicTo(x(94.18f), y(0f), x(100f), y(5.82f), x(100f), y(13f))
        shield.lineTo(x(100f), y(61f))
        shield.cubicTo(x(100f), y(92f), x(78f), y(112.6f), x(50f), y(112.6f))
        shield.cubicTo(x(22f), y(112.6f), x(0f), y(92f), x(0f), y(61f))
        shield.close()
        shieldPaint.color = color
        canvas.drawPath(shield, shieldPaint)

        markCut.reset()
        markCut.moveTo(x(48.3f), y(0f))
        markCut.lineTo(x(51.7f), y(0f))
        markCut.lineTo(x(51.7f), y(30f))
        markCut.quadTo(x(55.5f), y(49.5f), x(75f), y(53.3f))
        markCut.lineTo(x(75f), y(56.7f))
        markCut.quadTo(x(55.5f), y(60.5f), x(51.7f), y(80f))
        markCut.lineTo(x(48.3f), y(80f))
        markCut.quadTo(x(44.5f), y(60.5f), x(25f), y(56.7f))
        markCut.lineTo(x(0f), y(56.7f))
        markCut.lineTo(x(0f), y(53.3f))
        markCut.lineTo(x(25f), y(53.3f))
        markCut.quadTo(x(44.5f), y(49.5f), x(48.3f), y(30f))
        markCut.close()
        markCutPaint.color = inner
        canvas.drawPath(markCut, markCutPaint)
    }

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var held = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX; downY = event.rawY
                lastX = downX; lastY = downY
                dragging = false
                held = false
                if (mode == Mode.ACTIVE || mode == Mode.BUFFER || mode == Mode.ALERT || mode == Mode.ACTIVATE) startHold()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(event.rawX - downX) > touchSlop || abs(event.rawY - downY) > touchSlop)) {
                    dragging = true
                    cancelHold()
                }
                if (dragging) {
                    listener?.onDrag(event.rawX - lastX, event.rawY - lastY)
                    lastX = event.rawX; lastY = event.rawY
                }
            }
            MotionEvent.ACTION_UP -> {
                val completed = held
                cancelHold()
                if (!dragging && !completed) {
                    performClick()
                    listener?.onTap(mode)
                }
            }
            MotionEvent.ACTION_CANCEL -> cancelHold()
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private companion object {
        val SEIFA_NAVY = Color.parseColor("#1E4A9A")
        val SEIFA_RED = Color.parseColor("#C62828")
        val SEIFA_BLUE = Color.parseColor("#2563EB")
        val SEIFA_YELLOW = Color.parseColor("#F5B700")
        val SEIFA_INK = Color.parseColor("#14213D")
    }

    // TalkBack can't press-and-hold on a custom view; expose tap and hold as
    // the standard click / long-click actions instead.
    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isClickable = true
        if (mode == Mode.ACTIVE || mode == Mode.BUFFER || mode == Mode.ALERT || mode == Mode.ACTIVATE) {
            info.isLongClickable = true
            info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
        }
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
    }

    override fun performAccessibilityAction(action: Int, arguments: android.os.Bundle?): Boolean = when (action) {
        android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK -> { listener?.onTap(mode); true }
        android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK -> { listener?.onHold(mode); true }
        else -> super.performAccessibilityAction(action, arguments)
    }

    private val holdRunnable = Runnable {
        held = true
        holdProgress = 1f
        invalidate()
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        listener?.onHold(mode)
    }

    private fun startHold() {
        cancelHold()
        // The hold is timed with postDelayed (real time); the ring animation
        // is only visual. With system animations off a ValueAnimator ends
        // instantly, which would otherwise turn the hold into a tap.
        postDelayed(holdRunnable, HOLD_TO_CONFIRM_MS.toLong())
        holdAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = HOLD_TO_CONFIRM_MS.toLong()
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (!held) {
                    holdProgress = it.animatedValue as Float
                    invalidate()
                }
            }
            start()
        }
    }

    private fun cancelHold() {
        removeCallbacks(holdRunnable)
        holdAnimator?.cancel()
        holdAnimator = null
        if (holdProgress != 0f) {
            holdProgress = 0f
            invalidate()
        }
    }
}
