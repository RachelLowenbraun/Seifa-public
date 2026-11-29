package com.seifa.safety.ui

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.seifa.R

/**
 * The two choices that open beside the floating button when the driver
 * holds it while the car is STOPPED (parking not confirmed):
 *
 *  - **Deactivate**: no child on this trip; the drive goes on unchecked.
 *  - **Close**: arrived, everyone is out; the trip ends now, confirmed.
 *
 * Shown in its own full-screen overlay window with a light dim, so a tap
 * anywhere outside the choices cancels. Closes by itself after
 * [autoCloseMs]. Plain Android views: the floating button lives outside
 * any Activity, where Compose has no lifecycle to attach to.
 */
internal class StopChoiceOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val autoCloseMs: Long,
    private val onDeactivate: () -> Unit,
    private val onClose: () -> Unit,
    private val onDismissed: () -> Unit
) {
    private var root: FrameLayout? = null
    private val density = context.resources.displayMetrics.density
    private val autoClose = Runnable { dismiss() }

    val showing: Boolean get() = root != null

    private fun dp(v: Float): Int = (v * density).toInt()

    /** Opens the choices next to [anchor] (the floating button). */
    fun show(anchor: View) {
        if (root != null) return
        val frame = FrameLayout(context).apply {
            setBackgroundColor(0x610A1428) // about 38% dark blue: the screen behind stays visible
            isClickable = true
            setOnClickListener { dismiss() } // a tap outside the choices cancels
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.INVISIBLE // placed once its size is known
        }
        column.addView(
            option(R.string.choice_deactivate_title, R.string.choice_deactivate_body, "⊘", primary = false, action = onDeactivate),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        column.addView(
            option(R.string.choice_close_title, R.string.choice_close_body, "✓", primary = true, action = onClose),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) }
        )
        column.addView(
            cancelPill(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
                gravity = Gravity.START
            }
        )
        frame.addView(column, FrameLayout.LayoutParams(dp(236f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.LEFT))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        try {
            windowManager.addView(frame, params)
        } catch (e: Exception) {
            Log.e("StopChoice", "Couldn't show the choices", e)
            return
        }
        root = frame
        frame.post { place(frame, column, anchor) }
        frame.postDelayed(autoClose, autoCloseMs)
    }

    fun dismiss() {
        val frame = root ?: return
        root = null
        frame.removeCallbacks(autoClose)
        runCatching { windowManager.removeView(frame) }
        onDismissed()
    }

    /** Beside the button: to its right when there is room, otherwise to its left; level with it. */
    private fun place(frame: FrameLayout, column: View, anchor: View) {
        if (root !== frame) return
        val a = IntArray(2).also { anchor.getLocationOnScreen(it) }
        val f = IntArray(2).also { frame.getLocationOnScreen(it) }
        val gap = dp(10f)
        val ax = a[0] - f[0]
        val ay = a[1] - f[1]
        val w = column.width
        val h = column.height
        val right = ax + anchor.width + gap
        val x = when {
            right + w + gap <= frame.width -> right
            ax - gap - w >= gap -> ax - gap - w
            else -> (frame.width - w) / 2
        }
        val y = (ay + anchor.height / 2 - h / 2).coerceIn(gap, (frame.height - h - gap).coerceAtLeast(gap))
        column.x = x.toFloat()
        column.y = y.toFloat()
        column.visibility = View.VISIBLE
    }

    private fun option(title: Int, body: Int, icon: String, primary: Boolean, action: () -> Unit): View {
        val ink = if (primary) 0xFFFFFFFF.toInt() else 0xFF14213D.toInt()
        val quiet = if (primary) 0xE6FFFFFF.toInt() else 0xFF5B6478.toInt()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(14f), dp(10f))
            background = GradientDrawable().apply {
                cornerRadius = dp(16f).toFloat()
                setColor(if (primary) 0xFF2E8B3D.toInt() else 0xFFFFFFFF.toInt())
            }
            elevation = dp(6f).toFloat()
            isClickable = true
            contentDescription = context.getString(title) + ". " + context.getString(body)
            setOnClickListener {
                dismiss()
                action()
            }
        }
        val badge = TextView(context).apply {
            text = icon
            gravity = Gravity.CENTER
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (primary) 0xFFFFFFFF.toInt() else 0xFF6B6F76.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (primary) 0x38FFFFFF else 0xFFE9EAEE.toInt())
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        row.addView(badge, LinearLayout.LayoutParams(dp(32f), dp(32f)).apply { marginEnd = dp(10f) })
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(context).apply {
            setText(title)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ink)
        })
        texts.addView(TextView(context).apply {
            setText(body)
            textSize = 12.5f
            setTextColor(quiet)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun cancelPill(): View = TextView(context).apply {
        text = "✕  " + context.getString(R.string.choice_cancel)
        textSize = 13f
        setTextColor(0xFF5B6478.toInt())
        setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
        background = GradientDrawable().apply {
            cornerRadius = dp(14f).toFloat()
            setColor(0xEBFFFFFF.toInt())
        }
        isClickable = true
        setOnClickListener { dismiss() }
    }
}
