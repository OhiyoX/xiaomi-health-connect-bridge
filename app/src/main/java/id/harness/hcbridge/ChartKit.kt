package id.harness.hcbridge

import android.content.Context
import android.graphics.Color
import android.graphics.Paint

/**
 * 图表共用画法（参考 hallmark `data-viz.md`、designer-skills `data-visualization`）：
 * - 所有尺寸按 dp/sp 换算：自绘 Paint 的 px 不随屏幕密度缩放，640dpi 上会细到看不见；
 * - 网格/基线 1dp 实线（不画虚线网格），刻度 11sp 等宽数字（tnum）；
 * - 数据线 2dp 圆角；文字只用 onSurface / onSurfaceVariant，不穿数据色。
 */
internal class ChartKit(ctx: Context) {
    val d: Float = ctx.resources.displayMetrics.density
    val sd: Float = ctx.resources.displayMetrics.scaledDensity

    fun dp(v: Float): Float = v * d
    fun sp(v: Float): Float = v * sd

    fun grid(color: Int, alpha: Int = 32, widthDp: Float = 1f): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(widthDp)
        this.color = tint(color, alpha)
        strokeCap = Paint.Cap.BUTT
    }

    fun text(color: Int, sizeSp: Float = 11f, align: Paint.Align = Paint.Align.LEFT): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sp(sizeSp)
            this.color = color
            textAlign = align
            fontFeatureSettings = "tnum"
        }

    companion object {
        fun tint(color: Int, alpha: Int): Int =
            Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }
}
