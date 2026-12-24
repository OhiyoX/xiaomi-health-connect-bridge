package id.harness.hcbridge

import android.app.Activity
import android.view.View
import android.widget.TextView
import id.harness.hcbridge.logic.BodyMath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 指标详情的渲染逻辑（手机=二级页面，平板=右栏就地渲染）。
 * 传入 root，按 id 找控件；两套布局用同一批 id，所以逻辑只写一份。
 */
object MetricDetailBinder {

    fun render(activity: Activity, root: View, metric: String, s: Snapshot) {
        val ctx = activity
        val big = root.findViewById<TextView>(R.id.valueBig)
        val sub = root.findViewById<TextView>(R.id.valueSub)
        val stats = root.findViewById<TextView>(R.id.statsBody)
        val detail = root.findViewById<TextView>(R.id.detailBody)
        val caption = root.findViewById<TextView>(R.id.chartCaption)

        big.setTextColor(big.m3("colorOnSurface"))
        sub.setTextColor(sub.m3("colorOnSurfaceVariant"))
        tintChartCard(root, metric)

        for (v in listOf(R.id.chart, R.id.chartSleep, R.id.chartSpo2, R.id.chartSteps,
                         R.id.chartBody, R.id.stageBar)) {
            root.findViewById<View>(v)?.visibility = View.GONE
        }

        when (metric) {
            "heart_rate" -> {
                big.text = s.hr.lastOrNull()?.second?.toString() ?: "—"
                sub.text = ctx.getString(R.string.detail_sub_bpm)
                root.findViewById<View>(R.id.chart)?.visibility = View.VISIBLE
                caption.text = ctx.getString(R.string.detail_caption_hr)
                val ch = root.findViewById<HrSparkView>(R.id.chart)
                ch.setData(s.hr, MetricStyle.accent(ch, "heart_rate"))
                ch.setLabelColor(MetricStyle.label(ch, "heart_rate"))
                wireTip(root, ch)
                stats.text = buildString {
                    append(ctx.getString(R.string.detail_stats_hr_avg, s.hrAvg?.toString() ?: "—")).append("\n")
                    append(ctx.getString(R.string.detail_stats_hr_minmax, s.hrMin?.toString() ?: "—", s.hrMax?.toString() ?: "—")).append("\n")
                    append(ctx.getString(R.string.detail_stats_hc, s.hcRecords)).append("\n")
                    append(ctx.getString(R.string.detail_stats_hr_samples, s.hr.size))
                }
                val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                detail.text = if (s.hr.isEmpty()) ctx.getString(R.string.detail_no_data)
                else s.hr.takeLast(8).reversed().joinToString("\n") {
                    "${fmt.format(Date(it.first * 1000))}   ${it.second} bpm"
                }
            }
            "body" -> {
                val latest = s.bodyLatest
                big.text = latest?.let { "%.1f".format(it.kg) } ?: "—"
                sub.text = if (latest != null) ctx.getString(R.string.detail_sub_body_date, latest.day)
                else ctx.getString(R.string.detail_sub_body)
                root.findViewById<View>(R.id.chartBody)?.visibility = View.VISIBLE
                val lo = s.bodySeries.minOfOrNull { it.kg }
                val hi = s.bodySeries.maxOfOrNull { it.kg }
                caption.text = if (lo != null && hi != null)
                    ctx.getString(R.string.detail_caption_body_range, s.bodySeries.size, lo, hi)
                else ctx.getString(R.string.detail_caption_body, s.bodySeries.size)
                val ch = root.findViewById<BodyTrendView>(R.id.chartBody)
                ch.setData(s.bodySeries, MetricStyle.accent(ch, "body"))
                ch.setLabelColor(MetricStyle.label(ch, "body"))
                wireTip(root, ch)
                stats.text = if (latest == null) ctx.getString(R.string.detail_body_empty)
                else buildString {
                    append(ctx.getString(R.string.detail_stats_body_latest, latest.kg)).append("\n")
                    latest.bmi?.let { append("BMI %.1f\n".format(it)) }
                    latest.fatPct?.let { append(ctx.getString(R.string.detail_stats_body_fat, it)).append("\n") }
                    BodyMath.change(s.bodySeries)?.let { append(ctx.getString(R.string.detail_stats_body_change, it)).append("\n") }
                    append(ctx.getString(R.string.detail_stats_body_days, s.bodySeries.size))
                }
                detail.text = if (s.bodySeries.isEmpty()) ctx.getString(R.string.detail_no_data)
                else s.bodySeries.takeLast(8).reversed().joinToString("\n") { p ->
                    "${p.day}  %.1f kg".format(p.kg) +
                        (p.fatPct?.let { ctx.getString(R.string.detail_detail_body_fat, it) } ?: "") +
                        (p.bmi?.let { "  BMI %.1f".format(it) } ?: "")
                }
            }
            "sleep" -> {
                big.text = hhmm(s.sleepMin)
                sub.text = ctx.getString(R.string.detail_sub_sleep)
                root.findViewById<View>(R.id.chartSleep)?.visibility = View.VISIBLE
                caption.text = ctx.getString(
                    R.string.detail_caption_sleep,
                    s.sleepWeek.map { it.label }.distinct().size, s.sleepWeek.size)
                val ch = root.findViewById<SleepBarsView>(R.id.chartSleep)
                ch.setData(s.sleepWeek, MetricStyle.accent(ch, "sleep"))
                ch.setLabelColors(MetricStyle.label(ch, "sleep"), 0)
                wireTip(root, ch)
                val st = s.nightStages
                val bar = root.findViewById<StageBarView>(R.id.stageBar)
                if (st != null && st.hasData) {
                    bar.visibility = View.VISIBLE
                    bar.contentDescription = ctx.getString(R.string.cd_stage_bar)
                    bar.setData(st.rows.associate { it.stage to it.minutes }, MetricStyle.accent(bar, "sleep"))
                }
                stats.text = buildString {
                    if (s.sleepWeek.isNotEmpty()) {
                        append(ctx.getString(R.string.detail_stats_sleep_nights, s.sleepWeek.map { it.label }.distinct().size)).append("\n")
                        append(ctx.getString(R.string.detail_stats_sleep_longest, hhmm(s.sleepWeek.maxOf { dur(it) }))).append("\n")
                        append(ctx.getString(R.string.detail_stats_sleep_avg, hhmm(s.sleepWeek.map { dur(it) }.average()))).append("\n")
                    }
                    if (st != null && st.hasData) {
                        append("\n").append(ctx.getString(R.string.detail_stats_stages_header, st.totalMinutes, st.efficiency)).append("\n")
                        for (r in st.rows) {
                            append(ctx.getString(R.string.detail_stage_line, ctx.stageName(r.stage), r.minutes, Math.round(r.pct))).append("\n")
                        }
                    } else {
                        append("\n").append(ctx.getString(R.string.detail_stats_stages_none)).append("\n")
                    }
                    append("\n")
                    val rr = s.respRateLatest?.let { "%.0f/min".format(it) } ?: "—"
                    val hv = s.hrvLatest?.let { "%.0fms".format(it) } ?: "—"
                    append(ctx.getString(R.string.stage_night_line, rr, hv))
                    if (s.respRateLatest == null && s.hrvLatest == null) append(ctx.getString(R.string.detail_device_not_provided))
                }
                detail.text = if (s.sleepWeek.isEmpty()) ctx.getString(R.string.detail_no_data)
                else s.sleepWeek.reversed().joinToString("\n") { n ->
                    "${n.label}  ${clock(n.start)} → ${clock(n.end)}  ${hhmm(dur(n))}"
                }
            }
            "spo2" -> {
                big.text = s.spo2.lastOrNull()?.let { "%.0f".format(it) } ?: "—"
                sub.text = ctx.getString(R.string.detail_sub_spo2)
                root.findViewById<View>(R.id.chartSpo2)?.visibility = View.VISIBLE
                caption.text = ctx.getString(R.string.detail_caption_spo2)
                val ch = root.findViewById<Spo2RangeView>(R.id.chartSpo2)
                ch.setData(s.spo2, MetricStyle.accent(ch, "spo2"))
                ch.setWarnColor(ch.m3("colorError"))
                ch.setLabelColor(MetricStyle.label(ch, "spo2"))
                wireTip(root, ch)
                stats.text = if (s.spo2.isEmpty()) ctx.getString(R.string.detail_stats_spo2_none)
                else buildString {
                    val sorted = s.spo2.sorted()
                    val base = sorted[sorted.size / 2]
                    append(ctx.getString(R.string.detail_stats_spo2_samples, s.spo2.size)).append("\n")
                    append(ctx.getString(R.string.detail_stats_spo2_base_min, base, s.spo2.min())).append("\n")
                    append(ctx.getString(R.string.detail_stats_spo2_below, s.spo2.count { it < 90 }))
                }
                detail.text = if (s.spo2.isEmpty()) ctx.getString(R.string.detail_no_data)
                else ctx.getString(R.string.detail_detail_spo2_note)
            }
            else -> {
                big.text = if (s.steps > 0) "%,d".format(s.steps) else "—"
                sub.text = ctx.getString(R.string.detail_sub_steps, "%,d".format(Snapshot.STEP_GOAL))
                root.findViewById<View>(R.id.chartSteps)?.visibility = View.VISIBLE
                caption.text = ctx.getString(R.string.detail_caption_steps)
                val stepsChart = root.findViewById<StepsRingView>(R.id.chartSteps)
                stepsChart.setData(s.steps, Snapshot.STEP_GOAL, MetricStyle.accent(stepsChart, "steps"))
                stepsChart.setLabelColors(
                    MetricStyle.onContainer(stepsChart, "steps"),
                    MetricStyle.label(stepsChart, "steps"),
                )
                val pct = (s.steps.toDouble() / Snapshot.STEP_GOAL * 100).toInt()
                stats.text = buildString {
                    append(ctx.getString(R.string.detail_stats_steps_done, pct)).append("\n")
                    append(ctx.getString(R.string.detail_stats_steps_km, s.distanceKm)).append("\n")
                    append(ctx.getString(R.string.detail_stats_steps_kcal, s.kcal)).append("\n")
                    append(ctx.getString(R.string.detail_stats_steps_left, "%,d".format((Snapshot.STEP_GOAL - s.steps).coerceAtLeast(0))))
                }
                detail.text = ctx.getString(R.string.detail_detail_steps_note)
            }
        }
    }

    private fun tintChartCard(root: View, metric: String) {
        val card = root.findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardChart) ?: return
        card.setCardBackgroundColor(MetricStyle.container(card, metric))
        root.findViewById<TextView>(R.id.chartCaption)?.setTextColor(MetricStyle.onContainer(card, metric))
    }

    private fun metricOf(v: View) = when (v) {
        is HrSparkView -> "heart_rate"
        is Spo2RangeView -> "spo2"
        is SleepBarsView -> "sleep"
        is BodyTrendView -> "body"
        else -> "steps"
    }

    private fun wireTip(root: View, v: View) {
        val tip = root.findViewById<TextView>(R.id.metricTip) ?: return
        styleTooltip(tip, tip.m3("colorInverseSurface"), tip.m3("colorInverseOnSurface"))
        val show = { t: String? ->
            tip.text = t
            tip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE
        }
        when (v) {
            is HrSparkView -> v.onSelect = show
            is Spo2RangeView -> v.onSelect = show
            is SleepBarsView -> v.onSelect = show
            is BodyTrendView -> v.onSelect = show   // 体成分详情页的 tooltip（2026-10-21：漏了这一支，点了没反应）
        }
    }

    fun dur(n: id.harness.hcbridge.logic.SleepMath.Seg): Double =
        if (n.end > n.start) n.end - n.start else (n.end + 1440 - n.start)

    fun clock(minute: Double): String {
        val m = ((minute % 1440) + 1440) % 1440
        return "%02d:%02d".format((m / 60).toInt(), (m % 60).toInt())
    }

    fun hhmm(mins: Double): String {
        if (mins <= 0) return "—"
        return "${(mins / 60).toInt()}h${(mins % 60).toInt()}m"
    }
}
