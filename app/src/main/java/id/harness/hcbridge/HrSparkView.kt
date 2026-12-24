package id.harness.hcbridge

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 24h 心率折线：
 * - 卡片/概览是 sparkline：无轴无网格，2dp 折线 + 渐变面积 + 末端圆点；
 * - 详情（高 ≥110dp）补 3 条 1dp 实线网格与 min/mid/max 刻度、首尾时间；
 * - 触摸：竖向 1dp 引导线 + 吸附圆点，松手 140ms 淡出；拖动连续跟手（不抢 ACTION_DOWN）。
 */
class HrSparkView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var raw: List<Pair<Long, Long>> = emptyList()
    private var pts: List<Pair<Long, Long>> = emptyList()
    private var accent = Color.parseColor("#8FB3FF")
    private var labelColor = Color.parseColor("#9AA4AB")
    private var lo = 40f
    private var hi = 160f
    private var sel = -1
    private var fade = 1f
    private var fadeAnim: ValueAnimator? = null
    private val longPressRunnable = Runnable { performLongClick() }
    private var downX = 0f
    private var downT = 0L

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1.6f)
    }
    private val guide = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = kit.dp(1f)
    }
    private val grid = kit.grid(labelColor, 32)
    private val label = kit.text(labelColor, 11f)
    private val path = Path()
    private val areaPath = Path()

    /** 选中值变化回调：由卡片把文字放到标题行，不压在曲线上。 */
    var onSelect: ((String?) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun setData(rawData: List<Pair<Long, Long>>, accentColor: Int) {
        raw = rawData
        accent = accentColor
        line.color = accent
        dot.color = accent
        ring.color = accent
        bounds()
        rebuild()
        fadeAnim?.cancel()
        fadeAnim = null
        fade = 1f
        sel = -1
        contentDescription = if (rawData.isEmpty()) context.getString(R.string.cd_hr_empty)
        else context.getString(R.string.cd_hr, rawData.last().second.toInt(), rawData.size)
        invalidate()
    }

    fun setLabelColor(c: Int) {
        labelColor = c
        grid.color = ChartKit.tint(c, 32)
        label.color = c
        guide.color = c
        invalidate()
    }

    private val compact: Boolean get() = height < kit.dp(110f)
    // 刻度宽于固定 30dp 时（大字体）按实际文字宽度留白，避免左侧刻度被裁
    private fun plotLeft(): Float =
        if (compact) kit.dp(4f) else maxOf(kit.dp(30f), label.measureText("000") + kit.dp(10f))
    // 右侧留 4dp：末端圆点半径 2.6dp 不被视图边界裁掉
    private fun plotRight(): Float = width - kit.dp(4f)
    private fun plotTop(): Float = if (compact) kit.dp(4f) else kit.dp(8f)
    private fun plotBottom(): Float = height - if (compact) kit.dp(4f) else kit.dp(16f)

    private fun bounds() {
        if (raw.isEmpty()) return
        lo = (raw.minOf { it.second } - 5).coerceAtLeast(30).toFloat()
        hi = (raw.maxOf { it.second } + 5).coerceAtMost(210).toFloat()
        if (hi - lo < 10f) hi = lo + 10f
    }

    private fun rebuild() {
        val target = ((width - kit.dp(30f)) / kit.dp(5f)).toInt().coerceIn(24, 96)
        pts = if (raw.isEmpty()) emptyList() else downsample(raw, target)
        gradient()
    }

    private fun gradient() {
        val top = plotTop()
        val bottom = plotBottom()
        if (bottom <= top) return
        fill.color = accent
        fill.shader = LinearGradient(
            0f, top, 0f, bottom,
            ChartKit.tint(accent, 44), ChartKit.tint(accent, 0), Shader.TileMode.CLAMP
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
    }

    private fun downsample(src: List<Pair<Long, Long>>, target: Int): List<Pair<Long, Long>> {
        if (src.size <= target) return src
        val t0 = src.first().first
        val t1 = src.last().first.coerceAtLeast(t0 + 1)
        val span = (t1 - t0).toDouble()
        val sumT = HashMap<Int, Long>()
        val sumB = HashMap<Int, Long>()
        val cnt = HashMap<Int, Int>()
        for ((t, b) in src) {
            val idx = (((t - t0) / span) * target).toInt().coerceIn(0, target - 1)
            sumT[idx] = (sumT[idx] ?: 0L) + t
            sumB[idx] = (sumB[idx] ?: 0L) + b
            cnt[idx] = (cnt[idx] ?: 0) + 1
        }
        return sumT.keys.sorted().map { i -> (sumT[i]!! / cnt[i]!!) to (sumB[i]!! / cnt[i]!!) }
    }

    private fun xOf(i: Int): Float {
        val t0 = pts.first().first.toFloat()
        val t1 = pts.last().first.toFloat().coerceAtLeast(t0 + 1f)
        return plotLeft() + (pts[i].first - t0) / (t1 - t0) * (plotRight() - plotLeft())
    }

    private fun yOf(bpm: Long): Float {
        val top = plotTop()
        val bottom = plotBottom()
        val f = ((bpm - lo) / (hi - lo)).coerceIn(0f, 1f)
        return bottom - f * (bottom - top)
    }

    private fun pickAt(x: Float) {
        if (pts.isEmpty()) return
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in pts.indices) {
            val d = abs(xOf(i) - x)
            if (d < bestD) { bestD = d; best = i }
        }
        if (best != sel) {
            sel = best
            fadeAnim?.cancel()
            fadeAnim = null
            fade = 1f
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onSelect?.invoke(
                "%s · %d bpm".format(
                    SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(pts[best].first * 1000)),
                    pts[best].second
                )
            )
            invalidate()
        }
    }

    private fun fadeOut() {
        fadeAnim?.cancel()
        var cancelled = false
        val a = ValueAnimator.ofFloat(fade, 0f).setDuration(140)
        a.addUpdateListener { fade = it.animatedValue as Float; invalidate() }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                fadeAnim = null
                sel = -1
                fade = 1f
                onSelect?.invoke(null)
                invalidate()
            }
        })
        fadeAnim = a
        a.start()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (pts.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downT = System.currentTimeMillis()
                fadeAnim?.cancel()
                fadeAnim = null
                fade = 1f
                postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                // 注意：不要在这里 requestDisallowInterceptTouchEvent —— 会让父容器无法识别长按拖动
                pickAt(e.x)
                return true
            }
            MotionEvent.ACTION_MOVE -> { pickAt(e.x); return true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                removeCallbacks(longPressRunnable)
                val quick = System.currentTimeMillis() - downT < 260 && abs(e.x - downX) < 18f
                if (quick) performClick()
                fadeOut()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pts.size < 2) return
        val left = plotLeft()
        val right = plotRight()
        val top = plotTop()
        val bottom = plotBottom()

        if (!compact) {
            val mid = (lo + hi) / 2f
            label.textAlign = Paint.Align.RIGHT
            for (v in listOf(hi, mid, lo)) {
                val y = yOf(v.toLong())
                canvas.drawLine(left, y, right, y, grid)
                canvas.drawText("%.0f".format(v), left - kit.dp(6f), y + label.textSize * 0.36f, label)
            }
        }

        path.reset()
        areaPath.reset()
        areaPath.moveTo(xOf(0), bottom)
        pts.forEachIndexed { i, p ->
            val x = xOf(i)
            val y = yOf(p.second)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            areaPath.lineTo(x, y)
        }
        val lastX = xOf(pts.lastIndex)
        areaPath.lineTo(lastX, bottom)
        areaPath.close()
        canvas.drawPath(areaPath, fill)
        canvas.drawPath(path, line)

        // 末端标记：只有一个点，避免"线断了"的观感
        dot.alpha = 255
        canvas.drawCircle(lastX, yOf(pts.last().second), kit.dp(2.6f), dot)

        if (!compact) {
            val fmt = SimpleDateFormat("HH:mm", Locale.CHINA)
            label.textAlign = Paint.Align.LEFT
            canvas.drawText(fmt.format(Date(pts.first().first * 1000)), left, height - kit.dp(3f), label)
            label.textAlign = Paint.Align.RIGHT
            canvas.drawText(fmt.format(Date(pts.last().first * 1000)), right, height - kit.dp(3f), label)
        }

        if (sel in pts.indices && fade > 0.02f) {
            val x = xOf(sel)
            val y = yOf(pts[sel].second)
            guide.alpha = (110 * fade).toInt()
            canvas.drawLine(x, top, x, bottom, guide)
            ring.alpha = (255 * fade).toInt()
            canvas.drawCircle(x, y, kit.dp(7.5f), ring)
            dot.alpha = (255 * fade).toInt()
            canvas.drawCircle(x, y, kit.dp(4f), dot)
            guide.alpha = 110
            ring.alpha = 255
            dot.alpha = 255
        }
    }
}
