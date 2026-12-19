package com.etv.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * 类似手机信号的 4 格阶梯网络质量图标（矢量自绘，4K/1080p 电视锐利不发虚）。
 * level:
 *  4 = 4格翠绿（流畅极佳）
 *  3 = 3格黄绿（良好正常）
 *  2 = 2格橙黄（缓冲/波动）
 *  1 = 1格亮红（卡顿/断流）
 *  0 = 全暗灰（初始化）
 */
class SignalBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var level: Int = 0

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_INACTIVE
    }
    private val rect = RectF()

    fun setLevel(newLevel: Int) {
        val clamped = newLevel.coerceIn(0, 4)
        if (level != clamped) {
            level = clamped
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return

        activePaint.color = colorForLevel(level)

        val barCount = 4
        val gap = w * 0.11f
        val barWidth = (w - gap * (barCount - 1)) / barCount
        val radius = barWidth * 0.42f
        val heightRatios = floatArrayOf(0.36f, 0.56f, 0.78f, 1.0f)

        val baseBottom = height - paddingBottom.toFloat()
        var left = paddingLeft.toFloat()

        for (i in 0 until barCount) {
            val barH = (h * heightRatios[i]).coerceAtLeast(barWidth)
            rect.set(left, baseBottom - barH, left + barWidth, baseBottom)
            val paint = if (i < level) activePaint else inactivePaint
            canvas.drawRoundRect(rect, radius, radius, paint)
            left += barWidth + gap
        }
    }

    companion object {
        const val COLOR_GOOD = 0xFF22C55E.toInt()     // 翠绿
        const val COLOR_OK = 0xFF84CC16.toInt()       // 黄绿
        const val COLOR_WARN = 0xFFF59E0B.toInt()     // 橙黄
        const val COLOR_BAD = 0xFFEF4444.toInt()      // 亮红
        private const val COLOR_INACTIVE = 0x45FFFFFF // 暗灰底格

        fun colorForLevel(level: Int): Int = when (level) {
            4 -> COLOR_GOOD
            3 -> COLOR_OK
            2 -> COLOR_WARN
            1 -> COLOR_BAD
            else -> Color.parseColor("#94A3B8")
        }
    }
}
