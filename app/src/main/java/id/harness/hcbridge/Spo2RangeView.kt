package id.harness.hcbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import id.harness.hcbridge.logic.GestureArbitration
import id.harness.hcbridge.logic.Spo2Math
import kotlin.math.abs
import kotlin.math.roundToInt

private typealias Bucket = Spo2Math.Bucket

/**
 * 血氧 24h 视图（参考 hallmark `data-viz.md`）：
 * - 降采样用 **min–max decimation**（每桶保留最小/最大；均值会吃掉短时掉点）；
 * - 每个桶：2.2dp 圆点 + 桶内跨度 ≥1% 时画 2.4dp 竖条；
 * - 90% 基线画 1dp 实线（参考线不是虚线网格），标签放在右侧留白里，不压在点阵上；
 * - 掉点（<90%）用**菱形 + colorError**（不只靠颜色区分）；
 * - 触摸：1dp 引导线 + 放大标记，抬手 1.5s 后自动消除。
 */
class Spo2RangeView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var buckets: List<Bucket> = emptyList()
    private var accent = Color.parseColor("#8FB3FF")
    private var labelColor = Color.parseColor("#9AA4AB")
    private var warn = Color.parseColor("#E06C5A")
    private var sel = -1
    private val longPressRunnable = Runnable { performLongClick() }
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L
    private val slopPx = GestureArbitration.SLOP_DP * resources.displayMetrics.density
    // 自动消除：也要把卡片上的 tooltip 文字清掉（只清自己的 sel 会留下一个"永不消失的 98%"）
    private val hide = Runnable { sel = -1; onSelect?.invoke(null); invalidate() }

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val band = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(2.4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1f)
    }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1f)
    }
    private val text = kit.text(labelColor, 11f, Paint.Align.LEFT)
    private val diamond = Path()

    /** 选中值变化回调：由卡片把文字放到标题行，不压在曲线上。 */
    var onSelect: ((String?) -> Unit)? = null

    private val compact: Boolean get() = height < kit.dp(110f)
    private fun plotLeft(): Float = kit.dp(4f)
    // 右侧留给 90% 标签：按实际文字宽度取（大字体下固定 30dp 会把标签裁掉）
    private fun plotRight(): Float = width - maxOf(kit.dp(30f), text.measureText("90%") + kit.dp(10f))
    private fun plotTop(): Float = kit.dp(4f)
    private fun plotBottom(): Float = height - if (compact) kit.dp(4f) else kit.dp(14f)

    init {
        isClickable = true
        isFocusable = true
        axis.color = ChartKit.tint(labelColor, 96)
        guide.color = labelColor
    }

    fun setData(raw: List<Double>, accentColor: Int) {
        accent = accentColor
        buckets = Spo2Math.bucketize(raw)
        dot.color = accent
        band.color = ChartKit.tint(accent, 64)
        removeCallbacks(hide)
        sel = -1
        contentDescription = if (raw.isEmpty()) context.getString(R.string.cd_spo2_empty)
        else context.getString(R.string.cd_spo2, "%.0f".format(raw.minOrNull() ?: 0.0))
        invalidate()
    }

    fun setWarnColor(c: Int) {
        warn = c
        invalidate()
    }

    /** 刻度/参考线/引导线颜色（onSurfaceVariant），不跟数据同色。 */
    fun setLabelColor(c: Int) {
        labelColor = c
        text.color = c
        axis.color = ChartKit.tint(c, 96)
        guide.color = c
        invalidate()
    }

    private fun xOf(i: Int): Float {
        val left = plotLeft()
        val right = plotRight()
        return if (buckets.size > 1) left + i * (right - left) / (buckets.size - 1) else (left + right) / 2f
    }

    private fun yOf(v: Double): Float {
        val top = plotTop()
        val bottom = plotBottom()
        return bottom - Spo2Math.yFraction(v).toFloat() * (bottom - top)
    }

    private fun marker(canvas: Canvas, x: Float, y: Float, r: Float, dip: Boolean, color: Int) {
        dot.color = color
        if (dip) {
            diamond.reset()
            diamond.moveTo(x, y - r)
            diamond.lineTo(x + r, y)
            diamond.lineTo(x, y + r)
            diamond.lineTo(x - r, y)
            diamond.close()
            canvas.drawPath(diamond, dot)
        } else {
            canvas.drawCircle(x, y, r, dot)
        }
    }

    private fun pickAt(x: Float) {
        if (buckets.isEmpty()) return
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in buckets.indices) {
            val d = abs(xOf(i) - x)
            if (d < bestD) { bestD = d; best = i }
        }
        if (best != sel) {
            sel = best
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onSelect?.invoke(Spo2Math.label(buckets[best]))
            invalidate()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (buckets.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; downT = System.currentTimeMillis()
                postDelayed(longPressRunnable, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                removeCallbacks(hide)
                // 注意：不要在这里 requestDisallowInterceptTouchEvent —— 会让父容器无法识别长按拖动
                pickAt(e.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // 只有明显横向拖动才抢手势；竖向留给滚动与长按拖动（见 GestureArbitration 的注释）
                if (GestureArbitration.chartClaimsHorizontal(e.x - downX, e.y - downY, slopPx))
                    parent?.requestDisallowInterceptTouchEvent(true)
                pickAt(e.x)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                removeCallbacks(longPressRunnable)
                val quick = System.currentTimeMillis() - downT < 260 && abs(e.x - downX) < 18f
                if (quick) performClick()
                postDelayed(hide, 1500)
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = plotLeft()
        val right = plotRight()
        val top = plotTop()
        val bottom = plotBottom()

        // 90% 参考线（1dp 实线）+ 右侧留白里的标签
        val baseY = yOf(90.0)
        canvas.drawLine(left, baseY, right, baseY, axis)
        text.textAlign = Paint.Align.LEFT
        canvas.drawText("90%", right + kit.dp(6f), baseY + text.textSize * 0.36f, text)
        if (buckets.isEmpty()) return

        buckets.forEachIndexed { i, b ->
            val x = xOf(i)
            val dip = Spo2Math.isDip(b)
            if (Spo2Math.hasBand(b)) {
                band.color = if (dip) ChartKit.tint(warn, 120) else ChartKit.tint(accent, 64)
                canvas.drawLine(x, yOf(b.max), x, yOf(b.min), band)
            }
            marker(canvas, x, yOf(b.mean), kit.dp(2.2f), dip, if (dip) warn else accent)
        }

        if (sel in buckets.indices) {
            val b = buckets[sel]
            val x = xOf(sel)
            val dip = Spo2Math.isDip(b)
            guide.alpha = 110
            canvas.drawLine(x, top, x, bottom, guide)
            guide.alpha = 255
            marker(canvas, x, yOf(b.mean), kit.dp(4.6f), dip, if (dip) warn else accent)
        }
    }
}
