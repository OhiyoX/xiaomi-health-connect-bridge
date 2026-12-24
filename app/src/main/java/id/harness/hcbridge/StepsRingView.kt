package id.harness.hcbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** 步数专属可视化：目标圆环 + 居中数字（配额型指标，进度比趋势更有意义）。 */
class StepsRingView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var steps = 0L
    private var goal = 8000L
    private var accent = Color.parseColor("#8FB3FF")
    private var ink = Color.parseColor("#E6E8EB")
    private var muted = Color.parseColor("#9AA4AB")

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = kit.dp(9f)
        color = ChartKit.tint(ink, 30)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = kit.dp(9f)
    }
    private val big = kit.text(ink, 22f, Paint.Align.CENTER)
    private val small = kit.text(muted, 11f, Paint.Align.CENTER)
    private val box = RectF()

    fun setData(stepsToday: Long, goalSteps: Long, accentColor: Int) {
        steps = stepsToday
        goal = goalSteps.coerceAtLeast(1)
        accent = accentColor
        arc.color = accentColor
        contentDescription = context.getString(
            R.string.cd_steps, "%,d".format(stepsToday), "%,d".format(goalSteps))
        invalidate()
    }

    /** 数字用 onSurface、目标用 onSurfaceVariant；环轨道取 ink 的 12%。 */
    fun setLabelColors(inkColor: Int, mutedColor: Int) {
        ink = inkColor
        muted = mutedColor
        big.color = inkColor
        small.color = mutedColor
        track.color = ChartKit.tint(inkColor, 30)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = minOf(width, height).toFloat()
        if (d <= 0f) return
        // 线宽随视图尺寸缩放（卡片 72/88dp，详情 140/180dp）
        val stroke = (d * 0.1f).coerceIn(kit.dp(5f), kit.dp(12f))
        track.strokeWidth = stroke
        arc.strokeWidth = stroke
        val x0 = (width - d) / 2f
        val y0 = (height - d) / 2f
        val pad = kit.dp(6f) + stroke / 2f
        box.set(x0 + pad, y0 + pad, x0 + d - pad, y0 + d - pad)
        val cx = x0 + d / 2f
        val cy = y0 + d / 2f

        canvas.drawArc(box, 0f, 360f, false, track)
        val sweep = (steps.toFloat() / goal).coerceIn(0f, 1f) * 360f
        if (sweep > 0f) canvas.drawArc(box, -90f, sweep, false, arc)

        val bigText = if (steps > 0) "%,d".format(steps) else "—"
        val goalText = "/ ${"%,d".format(goal)}"
        // 字号随环尺寸缩放，再按环内宽/高自适应：否则 72dp 环里的 22sp 数字会压到环上甚至被裁
        val scale = d / (88f * kit.d)
        val avail = (box.width() - stroke).coerceAtLeast(1f)
        fit(big, bigText, 22f * scale, avail)
        fit(small, goalText, 11f * scale, avail)
        val gap = kit.dp(2f)
        val totalH = (big.fontMetrics.descent - big.fontMetrics.ascent) + gap +
            (small.fontMetrics.descent - small.fontMetrics.ascent)
        if (totalH > avail) {
            val k = avail / totalH
            big.textSize *= k
            small.textSize *= k
        }
        val bm = big.fontMetrics
        val sm = small.fontMetrics
        val bigH = bm.descent - bm.ascent
        val smallH = sm.descent - sm.ascent
        val top = cy - (bigH + gap + smallH) / 2f
        canvas.drawText(bigText, cx, top - bm.ascent, big)
        canvas.drawText(goalText, cx, top + bigH + gap - sm.ascent, small)
    }

    private fun fit(p: Paint, text: String, sizeSp: Float, maxWidth: Float) {
        p.textSize = kit.sp(sizeSp)
        val w = p.measureText(text)
        if (w > maxWidth && w > 0f) p.textSize *= maxWidth / w
    }
}
