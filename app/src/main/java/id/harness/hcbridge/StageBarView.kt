package id.harness.hcbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import id.harness.hcbridge.logic.StageMath

/**
 * 睡眠分期堆叠条：深睡 → 浅睡 → REM → 清醒，宽度按分钟占比。
 *
 * 颜色只用睡眠 accent 的透明度层次（100/70/45/25%），不自造 RGB；
 * 段与段之间留 2dp 间隙（不只靠颜色区分，色弱也能看出分段），圆角 2.5dp。
 */
class StageBarView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var parts: List<Pair<Int, Float>> = emptyList()
    private var baseColor = Color.parseColor("#8FB3FF")
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val box = RectF()

    private val alphas = mapOf(
        StageMath.DEEP to 255, StageMath.LIGHT to 180, StageMath.REM to 120, StageMath.AWAKE to 64
    )

    fun setData(minutesByStage: Map<Int, Long>, color: Int) {
        parts = StageMath.fractions(minutesByStage)
        baseColor = color
        track.color = ChartKit.tint(color, 28)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = height.toFloat()
        if (width <= 0 || h <= 0f) return
        val r = h / 2f
        box.set(0f, 0f, width.toFloat(), h)
        canvas.drawRoundRect(box, r, r, track)
        if (parts.isEmpty()) return

        val gap = kit.dp(2f)
        val usable = width - gap * (parts.size - 1)
        var x = 0f
        for ((stage, frac) in parts) {
            val w = (usable * frac).coerceAtLeast(0f)
            if (w > 0f) {
                paint.color = ChartKit.tint(baseColor, alphas[stage] ?: 150)
                box.set(x, 0f, x + w, h)
                val rr = minOf(r, w / 2f, kit.dp(2.5f))
                canvas.drawRoundRect(box, rr, rr, paint)
                x += w + gap
            }
        }
    }
}
