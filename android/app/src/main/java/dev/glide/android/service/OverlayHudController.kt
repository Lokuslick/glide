package dev.glide.android.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.glide.android.model.AgentState
import dev.glide.android.model.PendingConfirmation
import dev.glide.android.model.UiBounds

/**
 * Draws Glide's lightweight floating HUD directly via `TYPE_ACCESSIBILITY_OVERLAY`
 * (zero extra SYSTEM_ALERT_WINDOW permission required when Accessibility is enabled):
 * - Compact floating Voice Pill with state color and instant STOP control
 * - Guide Mode target highlight reticle drawn over `#N` element bounds
 * - Safety Confirmation Card for `CONFIRM_REQUIRED` actions
 */
class OverlayHudController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onStopRequested: () -> Unit,
    private val onPillTapped: () -> Unit,
    private val onConfirmApprove: () -> Unit,
    private val onConfirmDeny: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pillView: LinearLayout? = null
    private var pillStatusText: TextView? = null
    private var pillDot: View? = null
    private var reticleView: ReticleOverlayView? = null
    private var confirmView: LinearLayout? = null

    fun attachPill() {
        mainHandler.post {
            if (pillView != null) return@post
            val dp = context.resources.displayMetrics.density
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 24 * dp
                    setColor(Color.parseColor("#E6111827"))
                    setStroke((1 * dp).toInt(), Color.parseColor("#3338BDF8"))
                }
            }
            val dot = View(context).apply {
                layoutParams = LinearLayout.LayoutParams((10 * dp).toInt(), (10 * dp).toInt()).apply {
                    marginEnd = (8 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#38BDF8"))
                }
            }
            val label = TextView(context).apply {
                text = "Glide"
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setOnClickListener { onPillTapped() }
            }
            val stopBtn = TextView(context).apply {
                text = "STOP"
                setTextColor(Color.parseColor("#FCA5A5"))
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding((12 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
                setOnClickListener { onStopRequested() }
            }

            container.addView(dot)
            container.addView(label)
            container.addView(stopBtn)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (12 * dp).toInt()
                y = (56 * dp).toInt()
            }
            runCatching {
                windowManager.addView(container, params)
                pillView = container
                pillStatusText = label
                pillDot = dot
            }
        }
    }

    fun updateState(state: AgentState, subtitle: String = "") {
        mainHandler.post {
            val colorHex = when (state) {
                AgentState.IDLE -> "#64748B"
                AgentState.LISTENING -> "#22D3EE"
                AgentState.THINKING -> "#A78BFA"
                AgentState.SPEAKING -> "#34D399"
                AgentState.ACTING -> "#38BDF8"
                AgentState.AWAITING_CONFIRM -> "#FBBF24"
                AgentState.PAUSED -> "#F87171"
                AgentState.ERROR -> "#EF4444"
            }
            (pillDot?.background as? GradientDrawable)?.setColor(Color.parseColor(colorHex))
            pillStatusText?.text = if (subtitle.isNotBlank()) subtitle.take(20) else state.label
        }
    }

    fun showTargetHighlight(bounds: UiBounds, label: String, durationMs: Long = 1600L) {
        mainHandler.post {
            clearReticleInternal()
            val overlay = ReticleOverlayView(context, bounds, label)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            )
            runCatching {
                windowManager.addView(overlay, params)
                reticleView = overlay
                mainHandler.postDelayed({ clearReticleInternal() }, durationMs)
            }
        }
    }

    fun showConfirmation(pending: PendingConfirmation) {
        mainHandler.post {
            dismissConfirmationInternal()
            val dp = context.resources.displayMetrics.density
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 18 * dp
                    setColor(Color.parseColor("#F2111827"))
                    setStroke((1.5f * dp).toInt(), Color.parseColor("#FBBF24"))
                }
            }
            card.addView(TextView(context).apply {
                text = "Confirm Sensitive Action"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(TextView(context).apply {
                text = "${pending.command.toDsl()}\n${pending.decision.reason}"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(0, (6 * dp).toInt(), 0, (12 * dp).toInt())
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val denyBtn = Button(context).apply {
                text = "Deny"
                setTextColor(Color.parseColor("#FCA5A5"))
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    dismissConfirmationInternal()
                    onConfirmDeny()
                }
            }
            val approveBtn = Button(context).apply {
                text = "Allow"
                setTextColor(Color.parseColor("#0B0F17"))
                setBackgroundColor(Color.parseColor("#34D399"))
                setOnClickListener {
                    dismissConfirmationInternal()
                    onConfirmApprove()
                }
            }
            row.addView(denyBtn)
            row.addView(approveBtn)
            card.addView(row)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM
                y = (40 * dp).toInt()
            }
            runCatching {
                windowManager.addView(card, params)
                confirmView = card
            }
        }
    }

    fun dismissConfirmation() {
        mainHandler.post { dismissConfirmationInternal() }
    }

    fun detachAll() {
        mainHandler.post {
            pillView?.let { runCatching { windowManager.removeView(it) } }
            pillView = null
            pillStatusText = null
            pillDot = null
            clearReticleInternal()
            dismissConfirmationInternal()
        }
    }

    private fun clearReticleInternal() {
        reticleView?.let { runCatching { windowManager.removeView(it) } }
        reticleView = null
    }

    private fun dismissConfirmationInternal() {
        confirmView?.let { runCatching { windowManager.removeView(it) } }
        confirmView = null
    }

    private class ReticleOverlayView(
        context: Context,
        private val target: UiBounds,
        private val label: String,
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2622D3EE")
            style = Paint.Style.FILL
        }
        private val chipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E60F172A")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E0F2FE")
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val rect = RectF(
                target.left.toFloat(),
                target.top.toFloat(),
                target.right.toFloat(),
                target.bottom.toFloat(),
            )
            canvas.drawRoundRect(rect, 18f, 18f, fillPaint)
            canvas.drawRoundRect(rect, 18f, 18f, strokePaint)

            val shortLabel = label.take(28)
            val textWidth = textPaint.measureText(shortLabel)
            val chipLeft = rect.left.coerceAtLeast(16f)
            val chipTop = (rect.top - 52f).coerceAtLeast(16f)
            val chipRect = RectF(chipLeft, chipTop, chipLeft + textWidth + 28f, chipTop + 44f)
            canvas.drawRoundRect(chipRect, 12f, 12f, chipPaint)
            canvas.drawText(shortLabel, chipLeft + 14f, chipTop + 31f, textPaint)
        }
    }
}
