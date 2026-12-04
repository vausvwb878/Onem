package com.onetunnel.app.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import com.onetunnel.app.R
import kotlin.math.min

class ConnectOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class OrbState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    private var orbState: OrbState = OrbState.DISCONNECTED
    private var sweepAngle = 0f
    private var pulseFraction = 0f

    private val outerTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val orbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val orbBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val arcRect = RectF()
    private val powerArcRect = RectF()

    private val spinnerAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 1200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            sweepAngle = it.animatedValue as Float
            invalidate()
        }
    }

    private val pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            pulseFraction = it.animatedValue as Float
            invalidate()
        }
    }

    fun setState(state: OrbState) {
        if (orbState == state) return
        orbState = state
        spinnerAnimator.cancel()
        pulseAnimator.cancel()
        when (state) {
            OrbState.CONNECTING -> spinnerAnimator.start()
            OrbState.CONNECTED -> pulseAnimator.start()
            else -> Unit
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        spinnerAnimator.cancel()
        pulseAnimator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxRadius = min(cx, cy) - 16f
        if (maxRadius <= 0f) return

        val strokeColor = ContextCompat.getColor(context, R.color.ot_surface_stroke)
        val surfaceColor = ContextCompat.getColor(context, R.color.ot_surface)
        val goldColor = ContextCompat.getColor(context, R.color.ot_gold)
        val connectedColor = ContextCompat.getColor(context, R.color.ot_status_connected)
        val connectingColor = ContextCompat.getColor(context, R.color.ot_status_connecting)
        val errorColor = ContextCompat.getColor(context, R.color.ot_status_error)
        val idleTextColor = ContextCompat.getColor(context, R.color.ot_text_secondary)

        val ringRadius = maxRadius - 10f
        val orbRadius = maxRadius * 0.72f

        // Subtle pulse ring when connected
        if (orbState == OrbState.CONNECTED) {
            val expanded = ringRadius + pulseFraction * 16f
            pulsePaint.color = connectedColor
            pulsePaint.alpha = ((1f - pulseFraction) * 110).toInt().coerceIn(0, 255)
            pulsePaint.strokeWidth = 3f
            canvas.drawCircle(cx, cy, expanded, pulsePaint)
        }

        // Outer track
        outerTrackPaint.color = strokeColor
        outerTrackPaint.strokeWidth = 8f
        canvas.drawCircle(cx, cy, ringRadius, outerTrackPaint)

        // Status arc
        ringPaint.strokeWidth = 9f
        arcRect.set(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)
        when (orbState) {
            OrbState.DISCONNECTED -> {
                ringPaint.color = goldColor
                ringPaint.alpha = 140
                canvas.drawCircle(cx, cy, ringRadius, ringPaint)
            }
            OrbState.CONNECTING -> {
                ringPaint.color = connectingColor
                ringPaint.alpha = 255
                canvas.drawArc(arcRect, sweepAngle - 90f, 110f, false, ringPaint)
            }
            OrbState.CONNECTED -> {
                ringPaint.color = connectedColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, ringRadius, ringPaint)
            }
            OrbState.ERROR -> {
                ringPaint.color = errorColor
                ringPaint.alpha = 255
                canvas.drawCircle(cx, cy, ringRadius, ringPaint)
            }
        }

        // Inner circular orb
        orbFillPaint.color = surfaceColor
        canvas.drawCircle(cx, cy, orbRadius, orbFillPaint)

        orbBorderPaint.color = when (orbState) {
            OrbState.CONNECTED -> connectedColor
            OrbState.CONNECTING -> connectingColor
            OrbState.ERROR -> errorColor
            OrbState.DISCONNECTED -> goldColor
        }
        orbBorderPaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, orbRadius, orbBorderPaint)

        // Crisp power symbol inside orb
        val iconRadius = orbRadius * 0.36f
        iconPaint.strokeWidth = 9f
        iconPaint.color = when (orbState) {
            OrbState.CONNECTED -> connectedColor
            OrbState.CONNECTING -> connectingColor
            OrbState.ERROR -> errorColor
            OrbState.DISCONNECTED -> goldColor
        }
        if (orbState == OrbState.DISCONNECTED && !isEnabled) {
            iconPaint.color = idleTextColor
        }
        powerArcRect.set(cx - iconRadius, cy - iconRadius, cx + iconRadius, cy + iconRadius)
        canvas.drawArc(powerArcRect, -55f, 290f, false, iconPaint)
        canvas.drawLine(cx, cy - iconRadius * 1.15f, cx, cy - iconRadius * 0.15f, iconPaint)
    }
}
