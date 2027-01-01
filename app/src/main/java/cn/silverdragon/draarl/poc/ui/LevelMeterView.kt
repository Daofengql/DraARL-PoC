package cn.silverdragon.draarl.poc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight audio level bar optimized for low-spec QVGA PoC displays.
 */
class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF21262D.toInt() }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF22C55E.toInt() }
    private val rect = RectF()
    private var level: Float = 0f

    fun setLevel(value: Float, color: Int) {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped == level && fillPaint.color == color) return
        level = clamped
        fillPaint.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h * 0.5f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        if (level > 0.01f) {
            rect.set(0f, 0f, (w * level).coerceAtLeast(h), h)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
        }
    }
}
