package cn.silverdragon.draarl.poc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class QrCodeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val bgPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = false
    }
    private val fgPaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.FILL
        isAntiAlias = false
    }

    private var lastContent: String = ""
    private var matrix: QrMatrix? = null

    fun setContent(content: String) {
        if (content == lastContent) return
        lastContent = content
        matrix = if (content.isBlank()) null else runCatching { QrCodeGenerator.encode(content) }.getOrNull()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = matrix ?: return
        val side = minOf(width, height)
        if (side <= 0) return
        val leftBase = (width - side) / 2
        val topBase = (height - side) / 2
        canvas.drawRect(
            leftBase.toFloat(),
            topBase.toFloat(),
            (leftBase + side).toFloat(),
            (topBase + side).toFloat(),
            bgPaint
        )
        val quiet = 2
        val totalModules = m.size + quiet * 2
        val cell = side / totalModules
        if (cell <= 0) return
        val drawSize = cell * totalModules
        val offX = leftBase + (side - drawSize) / 2
        val offY = topBase + (side - drawSize) / 2
        for (r in 0 until m.size) {
            val row = m.modules[r]
            for (c in 0 until m.size) {
                if (row[c]) {
                    val x = (offX + (c + quiet) * cell).toFloat()
                    val y = (offY + (r + quiet) * cell).toFloat()
                    canvas.drawRect(x, y, x + cell, y + cell, fgPaint)
                }
            }
        }
    }
}
