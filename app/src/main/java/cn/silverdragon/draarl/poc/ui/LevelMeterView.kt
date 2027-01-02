package cn.silverdragon.draarl.poc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight audio meter optimized for low-spec QVGA/HVGA PoC displays:
 * - TX mode: continuous rounded audio level bar
 * - RX/Idle mode: 9-segment S1..S9 radio S-meter bar
 */
class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_BG }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COLOR_GREEN }
    private val rect = RectF()
    private var level: Float = 0f
    private var segmentedMode: Boolean = true
    private var signalStrength: Int = 0
    private var signalActive: Boolean = false

    fun setLevel(value: Float, color: Int) {
        val clamped = value.coerceIn(0f, 1f)
        if (!segmentedMode && clamped == level && fillPaint.color == color) return
        segmentedMode = false
        level = clamped
        fillPaint.color = color
        invalidate()
    }

    fun setSignalStrength(strength: Int, active: Boolean) {
        val clamped = if (active) strength.coerceIn(0, S_SEGMENTS) else 0
        if (segmentedMode && clamped == signalStrength && active == signalActive) return
        segmentedMode = true
        signalStrength = clamped
        signalActive = active
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (segmentedMode) {
            drawSegmentedSMeter(canvas, w, h)
        } else {
            val radius = h * 0.5f
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            if (level > 0.01f) {
                rect.set(0f, 0f, (w * level).coerceAtLeast(h), h)
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
            }
        }
    }

    private fun drawSegmentedSMeter(canvas: Canvas, w: Float, h: Float) {
        val gap = (h * 0.28f).coerceIn(2f, 6f)
        val totalGap = gap * (S_SEGMENTS - 1)
        val segW = ((w - totalGap) / S_SEGMENTS).coerceAtLeast(2f)
        val radius = minOf(h * 0.35f, segW * 0.35f)
        for (i in 0 until S_SEGMENTS) {
            val left = i * (segW + gap)
            val right = (left + segW).coerceAtMost(w)
            rect.set(left, 0f, right, h)
            if (signalActive && i < signalStrength) {
                fillPaint.color = when {
                    i < 3 -> COLOR_AMBER
                    i < 7 -> COLOR_GREEN
                    else -> COLOR_BRIGHT_GREEN
                }
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
            } else {
                canvas.drawRoundRect(rect, radius, radius, bgPaint)
            }
        }
    }

    companion object {
        private const val S_SEGMENTS = 9
        private const val COLOR_BG = 0xFF21262D.toInt()
        private const val COLOR_AMBER = 0xFFF59E0B.toInt()
        private const val COLOR_GREEN = 0xFF22C55E.toInt()
        private const val COLOR_BRIGHT_GREEN = 0xFF10B981.toInt()
    }
}
