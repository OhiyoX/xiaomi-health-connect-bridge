package id.harness.hcbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import id.harness.hcbridge.logic.BodyMath
import kotlin.math.abs

/**
 * 体成分专属可视化：**稀疏时间序列**的点 + 连线（5 年约 29 次称重，不是连续曲线）。
 *
 * 规则（docs/UI.md §3、hallmark data-viz）：
 * - x 轴按真实时间比例（BodyMath.normX），不按等距下标；
 * - 网格 1dp 实线 3 条（max / mid / min），刻度 11sp 等宽数字，写的是**真实数据值**；
 * - 线 1.8dp、点 2.8dp；选中：1dp 引导线 + 放大圆点；
 * - 全部尺寸走 dp/sp（旧实现用裸 px，640dpi 上点细到几乎看不见）；
 * - onDraw 内不分配 Paint/Path（文本格式化沿用原实现）。
 */
class BodyTrendView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var points: List<BodyMath.Point> = emptyList()
    private var bounds: BodyMath.Bounds? = null
    private var selected: BodyMath.Point? = null
    private var accent = Color.parseColor("#8FB3FF")
    private var labelColor = Color.parseColor("#9AA4AB")

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1.5f)
    }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1f)
    }
    private val grid = kit.grid(labelColor, 32)
    private val label = kit.text(labelColor, 11f, Paint.Align.RIGHT)
    private val path = Path()

    var onSelect: ((String?) -> Unit)? = null

    private val compact: Boolean get() = height < kit.dp(110f)
    // 刻度留白按实际文字宽度算（大字体下固定 34dp 会把左侧数字裁掉）
    private val gutter: Float get() = maxOf(kit.dp(34f), label.measureText("000.0") + kit.dp(10f))
    private fun plotLeft(): Float = paddingLeft + gutter
    private fun plotRight(): Float = width - paddingRight - kit.dp(6f)
    // 上下留 8dp：选中环半径 7.5dp 不被视图边界裁掉
    private fun plotTop(): Float = paddingTop + kit.dp(8f)
    private fun plotBottom(): Float = height - paddingBottom - kit.dp(8f)
    private var downX = 0f
    private var downT = 0L
    private val hide = Runnable {
        selected = null
        onSelect?.invoke(null)
        invalidate()
    }

    fun setData(list: List<BodyMath.Point>, accentColor: Int) {
        points = list
        bounds = BodyMath.bounds(list)
        accent = accentColor
        line.color = accentColor
        dot.color = accentColor
        ring.color = accentColor
        removeCallbacks(hide)
        selected = null
        val latest = list.maxByOrNull { it.t }
        contentDescription = if (latest == null) context.getString(R.string.cd_body_empty)
        else context.getString(R.string.cd_body, list.size, latest.kg, latest.day)
        invalidate()
    }

    fun setLabelColor(c: Int) {
        labelColor = c
        label.color = c
        grid.color = ChartKit.tint(c, 32)
        guide.color = c
        invalidate()
    }

    private fun px(fx: Double): Float = plotLeft() + fx.toFloat() * (plotRight() - plotLeft())
    private fun py(fy: Double): Float = plotTop() + fy.toFloat() * (plotBottom() - plotTop())

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val b = bounds ?: return
        if (points.isEmpty() || plotRight() <= plotLeft() || plotBottom() <= plotTop()) return

        val minKg = points.minOf { it.kg }
        val maxKg = points.maxOf { it.kg }
        val midKg = (minKg + maxKg) / 2.0
        val rows = if (compact) listOf(maxKg, minKg) else listOf(maxKg, midKg, minKg)
        for ((i, v) in rows.withIndex()) {
            val y = py(BodyMath.normY(v, b))
            canvas.drawLine(plotLeft(), y, plotRight(), y, grid)
            canvas.drawText("%.1f".format(v), plotLeft() - kit.dp(6f), y + label.textSize * 0.36f, label)
        }

        path.reset()
        var first = true
        for (p in points) {
            val x = px(BodyMath.normX(p.t, b))
            val y = py(BodyMath.normY(p.kg, b))
            if (first) { path.moveTo(x, y); first = false } else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)

        for (p in points) {
            canvas.drawCircle(px(BodyMath.normX(p.t, b)), py(BodyMath.normY(p.kg, b)), kit.dp(2.8f), dot)
        }

        selected?.let { p ->
            val x = px(BodyMath.normX(p.t, b))
            val y = py(BodyMath.normY(p.kg, b))
            guide.alpha = 110
            canvas.drawLine(x, plotTop(), x, plotBottom(), guide)
            guide.alpha = 255
            canvas.drawCircle(x, y, kit.dp(7.5f), ring)
            canvas.drawCircle(x, y, kit.dp(4f), dot)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = bounds ?: return false
        val pw = plotRight() - plotLeft()
        if (points.isEmpty() || pw <= 0f) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    downX = e.x
                    downT = System.currentTimeMillis()
                }
                removeCallbacks(hide)
                val fx = ((e.x - plotLeft()) / pw).toDouble()
                val hit = BodyMath.nearest(points, b, fx)
                if (hit != selected) {
                    selected = hit
                    onSelect?.invoke(hit?.let { BodyMath.tooltip(it) })
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val quick = System.currentTimeMillis() - downT < 260 && abs(e.x - downX) < 18f
                if (quick) performClick()
                postDelayed(hide, 1500)
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
