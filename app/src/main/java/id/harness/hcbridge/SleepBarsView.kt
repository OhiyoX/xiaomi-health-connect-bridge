package id.harness.hcbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import id.harness.hcbridge.logic.SleepMath
import kotlin.math.abs

/**
 * 睡眠时间轴（actogram）：纵轴钟点 18:00→次日 12:00。
 * - 一晚一列（按醒来日期分组，见 SleepMath）；同一晚多段并排画（不重叠），按真实起止时间上下定位；
 * - 刻度 11sp（labelSmall 量级）、1dp 实线网格（4 条：18:00 / 00:00 / 06:00 / 12:00）；
 * - 柱子 2.5dp 圆角、2dp 间隙由列宽自然留出；选中列加一层浅底；
 * - 点选某天 → 卡片标题行的 tooltip 显示当天起止与总时长。
 */
class SleepBarsView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val kit = ChartKit(ctx)
    private var nights: List<SleepMath.Seg> = emptyList()
    private var accent = Color.parseColor("#8FB3FF")
    private var labelColor = Color.parseColor("#9AA4AB")
    private var sel = -1
    private val hide = Runnable { sel = -1; onSelect?.invoke(null); invalidate() }
    private var downX = 0f
    private var downT = 0L

    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val grid = kit.grid(labelColor, 28)
    private val tick = kit.text(labelColor, 11f, Paint.Align.LEFT)
    private val dayLabel = kit.text(labelColor, 11f, Paint.Align.CENTER)
    private val rect = RectF()

    var onSelect: ((String?) -> Unit)? = null

    private val compact: Boolean get() = height < kit.dp(110f)
    private fun gutter(): Float = tick.measureText("00:00") + kit.dp(10f)
    private fun plotTop(): Float = kit.dp(6f)
    private fun plotBottom(): Float = height - kit.dp(if (compact) 6f else 18f)

    init {
        isClickable = true
        isFocusable = true
    }

    fun setData(list: List<SleepMath.Seg>, accentColor: Int) {
        nights = list
        accent = accentColor
        bar.color = accent
        selBg.color = ChartKit.tint(accent, 26)
        removeCallbacks(hide)
        sel = -1
        val last = SleepMath.byDay(list).values.lastOrNull()
        val mins = last?.maxOfOrNull { if (it.end > it.start) it.end - it.start else it.end + 1440 - it.start } ?: 0.0
        contentDescription = if (list.isEmpty()) context.getString(R.string.cd_sleep_empty)
        else context.getString(R.string.cd_sleep, (mins / 60).toInt(), (mins % 60).toInt())
        invalidate()
    }

    fun setLabelColors(label: Int, @Suppress("UNUSED_PARAMETER") tooltipBackground: Int) {
        labelColor = label
        tick.color = label
        dayLabel.color = label
        grid.color = ChartKit.tint(label, 28)
        invalidate()
    }

    private fun yOf(minute: Double, top: Float, bottom: Float): Float =
        top + (SleepMath.yFraction(minute) * (bottom - top)).toFloat()

    /** 按天分组（保持出现顺序） */
    private fun dayGroups(): LinkedHashMap<String, List<SleepMath.Seg>> = SleepMath.byDay(nights)

    private fun selectAt(x: Float, groups: Map<String, List<SleepMath.Seg>>, left: Float, slot: Float) {
        val i = (((x - left) / slot).toInt()).coerceIn(0, groups.size - 1)
        if (i != sel) {
            sel = i
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val (label, list) = groups.entries.elementAt(i)
            onSelect?.invoke(SleepMath.tooltip(label, list, context.getString(R.string.sleep_tooltip_multi)))
            invalidate()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (nights.isEmpty()) return false
        val groups = dayGroups()
        val left = gutter()
        // 左侧刻度栏不参与选日（否则点刻度会被当成第一晚）
        if (e.actionMasked == MotionEvent.ACTION_DOWN && e.x < left) return false
        val slot = (width - left) / groups.size
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downT = System.currentTimeMillis()
                removeCallbacks(hide)
                // 注意：不要在这里 requestDisallowInterceptTouchEvent —— 会让父容器无法识别长按拖动
                selectAt(e.x, groups, left, slot)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                removeCallbacks(hide)
                selectAt(e.x, groups, left, slot)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val quick = System.currentTimeMillis() - downT < 260 && abs(e.x - downX) < 18f
                if (quick) performClick()
                postDelayed(hide, 1800)
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = gutter()
        val top = plotTop()
        val bottom = plotBottom()
        val w = width.toFloat()

        // 4 条 1dp 实线：18:00 / 00:00 / 06:00 / 12:00
        for ((hour, m) in listOf(18 to 18 * 60.0, 0 to 24 * 60.0, 6 to 30 * 60.0, 12 to 36 * 60.0)) {
            val y = yOf(m, top, bottom)
            canvas.drawLine(left, y, w, y, grid)
            val ty = (y + tick.textSize * 0.36f).coerceIn(tick.textSize, height - kit.dp(1f))
            canvas.drawText("%02d:00".format(hour), 0f, ty, tick)
        }
        if (nights.isEmpty()) return

        val groups = dayGroups()
        val slot = (w - left) / groups.size
        val bw = (slot * 0.6f).coerceAtMost(kit.dp(18f))

        groups.entries.forEachIndexed { di, (_, list) ->
            val cx = left + di * slot + slot / 2f
            if (di == sel) {
                rect.set(left + di * slot + kit.dp(1f), top, left + (di + 1) * slot - kit.dp(1f), bottom)
                canvas.drawRoundRect(rect, kit.dp(6f), kit.dp(6f), selBg)
            }
            // 同一晚多段并排：均分该列柱宽，之间留 2dp 缝，避免叠在一起看不清
            val n = list.size
            val gap = if (n > 1) kit.dp(2f) else 0f
            val subW = if (n == 1) bw else ((bw - gap * (n - 1)) / n).coerceAtLeast(kit.dp(2f))
            val totalW = subW * n + gap * (n - 1)
            var x0 = cx - totalW / 2f
            bar.alpha = when {
                di == sel -> 255
                di == groups.size - 1 -> 230
                else -> 150
            }
            for (night in list) {
                val y0 = yOf(night.start, top, bottom)
                val y1 = yOf(night.end, top, bottom)
                rect.set(x0, y0, x0 + subW, maxOf(y1, y0 + kit.dp(2f)))
                val r = minOf(subW / 2f, kit.dp(2.5f))
                canvas.drawRoundRect(rect, r, r, bar)
                x0 += subW + gap
            }
        }
        bar.alpha = 255

        if (!compact) {
            val first = groups.keys.first()
            val last = groups.keys.last()
            val baseY = height - kit.dp(3f)
            canvas.drawText(first, left + slot / 2f, baseY, dayLabel)
            if (first != last) {
                canvas.drawText(last, left + (groups.size - 0.5f) * slot, baseY, dayLabel)
            }
        }
    }
}
