package id.harness.hcbridge

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.navigation.NavigationBarView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import id.harness.hcbridge.auth.McpConfig
import id.harness.hcbridge.logic.BackupCryptoException
import id.harness.hcbridge.logic.BackupFormatException
import id.harness.hcbridge.logic.BodyMath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 单 Activity 外壳：底栏切换三个视图（概览 / 数据 / 设置），不重建窗口。
 * 详情仍是二级 Activity（带返回）。
 */
class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** In-memory state survives configuration changes while the system file picker is open. */
    private val backupPasswords get() = ViewModelProvider(this)[BackupPasswords::class.java]

    private val exportBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument(Backup.MIME)) { uri ->
        if (uri == null) backupPasswords.cancel(true)
        else backupPasswords.start(applicationContext, true, uri,
            AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    private val importBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) backupPasswords.cancel(false)
        else backupPasswords.start(applicationContext, false, uri)
    }

    /** 迁移提示的视图引用（`bindSettings` 之后才有效；`onResume` 用它刷新）。 */
    private var mcpAuthNotice: TextView? = null
    private var mcpNoticeBar: View? = null
    private var snap: Snapshot? = null
    private lateinit var container: FrameLayout
    private lateinit var nav: NavigationBarView
    private lateinit var topBar: com.google.android.material.appbar.MaterialToolbar

    private lateinit var overview: View
    private lateinit var data: View
    private lateinit var settings: View
    private var current = R.id.nav_overview
    private var paneMetric = "heart_rate"

    // 概览
    private lateinit var statusChip: Chip
    private lateinit var spark: HrSparkView
    private lateinit var sparkCaption: TextView
    private lateinit var needsBox: LinearLayout
    private lateinit var todaySteps: TextView
    private lateinit var todaySleep: TextView
    private lateinit var todayHr: TextView
    private lateinit var syncLine: TextView

    // 数据
    private lateinit var dataSub: TextView

    // 设置
    private lateinit var intervalGroup: ChipGroup
    private lateinit var tokenInput: TextInputEditText
    private lateinit var remoteState: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        applySystemBarAppearance()
        setContentView(R.layout.activity_shell)
        container = findViewById(R.id.container)
        nav = findViewById(R.id.nav)
        topBar = findViewById(R.id.topBar)

        overview = layoutInflater.inflate(R.layout.view_overview, container, false)
        data = layoutInflater.inflate(R.layout.view_data, container, false)
        settings = layoutInflater.inflate(R.layout.view_settings, container, false)
        for (v in listOf(overview, data, settings)) {
            container.addView(v, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            v.visibility = View.GONE
        }
        bindOverview()
        bindData()
        bindSettings()
        observeBackup()

        topBar.inflateMenu(R.menu.top_actions)
        topBar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_refresh) {
                SyncWorker.runNow(this@MainActivity)
                toast(getString(R.string.toast_sync_queued))
                scope.launch { load(deep = current != R.id.nav_overview) }
                true
            } else false
        }

        val initialTab = b?.getInt("selectedTab", R.id.nav_overview)
            ?.takeIf { it in setOf(R.id.nav_overview, R.id.nav_data, R.id.nav_settings) }
            ?: R.id.nav_overview
        nav.selectedItemId = initialTab
        nav.setOnItemSelectedListener { item ->
            show(item.itemId)
            true
        }
        show(initialTab)

        if (Prefs.mcpEnabled(this)) {
            runCatching { startForegroundService(Intent(this, McpService::class.java)) }
        }
    }

    private fun show(id: Int) {
        current = id
        topBar.title = getString(when (id) {
            R.id.nav_data -> R.string.nav_data
            R.id.nav_settings -> R.string.nav_settings
            else -> R.string.nav_overview
        })
        overview.visibility = if (id == R.id.nav_overview) View.VISIBLE else View.GONE
        data.visibility = if (id == R.id.nav_data) View.VISIBLE else View.GONE
        settings.visibility = if (id == R.id.nav_settings) View.VISIBLE else View.GONE
        // 立刻用已有快照铺一次（切 tab 不再等查询）
        snap?.let { renderFor(id, it) }
        scope.launch { load(deep = id != R.id.nav_overview) }
    }

    override fun onResume() {
        super.onResume()
        scope.launch { load(deep = current != R.id.nav_overview) }
        renderMigrationNotice()   // 配完鉴权/静态 key 回来，一次性提示要立刻消失
    }

    // ------------------------------------------------------------- 概览

    private fun bindOverview() {
        statusChip = overview.findViewById(R.id.statusChip)
        spark = overview.findViewById(R.id.spark)
        sparkCaption = overview.findViewById(R.id.sparkCaption)
        needsBox = overview.findViewById(R.id.needsBox)
        todaySteps = overview.findViewById(R.id.todaySteps)
        todaySleep = overview.findViewById(R.id.todaySleep)
        todayHr = overview.findViewById(R.id.todayHr)
        syncLine = overview.findViewById(R.id.syncLine)

        overview.findViewById<View>(R.id.cardSpark).setOnClickListener {
            startActivity(Intent(this, MetricDetailActivity::class.java).putExtra("metric", "heart_rate"))
        }
        overview.findViewById<View>(R.id.cardToday).setOnClickListener { nav.selectedItemId = R.id.nav_data }
        overview.findViewById<View>(R.id.btnSync).setOnClickListener {
            SyncWorker.runNow(this); toast(getString(R.string.toast_sync_queued)); scope.launch { load() }
        }
        overview.findViewById<View>(R.id.btnDump).setOnClickListener {
            DumpWorker.runNow(this); toast(getString(R.string.toast_dump_queued))
        }
    }

    private fun need(msg: String, action: String? = null, act: (() -> Unit)? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = msg
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null && act != null) {
            row.addView(MaterialButton(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = action
                textSize = 13f
                isAllCaps = false
                setOnClickListener { act() }
            })
        }
        needsBox.addView(row)
    }

    private fun renderOverview(s: Snapshot) {
        val remoteBad = s.remote?.let { !it.reachable || it.code >= 500 } ?: true
        val secondary = Prefs.role(this) == "secondary"
        // 副机不写云端，max_ts/last_ts 是主机的口径，拿它算落后会报出假问题。
        val lagMin = if (!secondary && s.cloudMaxTs > 0 && s.lastWriteTs > 0) (s.cloudMaxTs - s.lastWriteTs) / 60 else 0

        needsBox.removeAllViews()
        var issues = 0
        if (!s.hcOk) { issues++; need(getString(R.string.needs_hc_unavailable)) }
        if (s.missingPerms > 0) {
            issues++
            need(getString(R.string.needs_hc_permissions, s.missingPerms), getString(R.string.need_action_restore)) {
                startActivity(Intent(this, FixActivity::class.java))
            }
        }
        // 副机从自建服务拉数据，不需要小米账号
        if (!s.hasCreds && Prefs.role(this) == "primary") {
            issues++
            need(getString(R.string.needs_xiaomi_unconfigured), getString(R.string.need_action_login)) {
                startActivity(Intent(this, LoginActivity::class.java))
            }
        }
        if (remoteBad) {
            issues++; need(getString(R.string.needs_remote_unreachable), getString(R.string.need_action_retry)) {
                scope.launch { load() }
            }
        }
        if (lagMin > 30) {
            issues++
            need(getString(R.string.needs_behind_cloud, lagMin), getString(R.string.need_action_sync)) {
                SyncWorker.runNow(this); toast(getString(R.string.toast_sync_queued))
            }
        }
        // 上游（小米运动健康）自己没同步：桥已经催过但数据还没到 —— 给人一个一键唤醒
        val upStale = Prefs.upstreamStale(this)
        if (upStale.isNotEmpty()) {
            issues++
            need(getString(R.string.needs_upstream_stale, upstreamLabels(upStale)), getString(R.string.need_action_wake)) {
                UpstreamKick.openMiFitness(this)
                SyncWorker.runKick(this)
                toast(getString(R.string.toast_upstream_kicked))
            }
        }
        if (issues == 0) {
            needsBox.addView(TextView(this).apply {
                text = getString(R.string.needs_none)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(0, dp(4), 0, 0)
            })
        }

        statusChip.text = if (issues == 0) getString(R.string.chip_status_ok)
        else getString(R.string.chip_status_issues, issues)
        val bg = if (issues == 0) com.google.android.material.R.attr.colorPrimaryContainer
        else com.google.android.material.R.attr.colorErrorContainer
        val fg = if (issues == 0) com.google.android.material.R.attr.colorOnPrimaryContainer
        else com.google.android.material.R.attr.colorOnErrorContainer
        statusChip.chipBackgroundColor = android.content.res.ColorStateList.valueOf(statusChip.color(bg))
        statusChip.setTextColor(statusChip.color(fg))

        spark.setData(s.hr, MetricStyle.accent(spark, "heart_rate"))
        spark.setLabelColor(MetricStyle.label(spark, "heart_rate"))
        val ovTip = overview.findViewById<TextView>(R.id.ovTip)
        styleTooltip(ovTip, ovTip.m3("colorInverseSurface"), ovTip.m3("colorInverseOnSurface"))
        spark.onSelect = { t ->
            ovTip.text = t
            ovTip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE
        }
        spark.visibility = if (s.hr.size >= 2) View.VISIBLE else View.GONE
        sparkCaption.text = if (s.hr.isEmpty()) getString(R.string.spark_caption_empty)
        else getString(R.string.spark_caption, s.hr.last().second, s.hr.size)

        todaySteps.text = if (s.steps > 0) "%,d".format(s.steps) else "—"
        todaySleep.text = hhmm(s.sleepMin)
        todayHr.text = s.hrAvg?.toString() ?: "—"

        // 副机（平板）不该显示“云端”那行——它根本没有云端凭据，显示的是主机的字段。
        syncLine.text = if (secondary) {
            val hint = s.status?.optString("hint").orEmpty()
            when {
                hint.isNotBlank() -> getString(R.string.sync_secondary_failed, hint)
                s.status == null -> getString(R.string.sync_secondary_never)
                else -> getString(
                    R.string.sync_secondary_ok,
                    ts(s.status.optLong("at_ts", s.lastWriteTs)),
                    s.status.optInt("count", 0),
                )
            }
        } else when {
            s.cloudMaxTs == 0L -> s.status?.optString("state")?.takeIf { it.isNotBlank() }
                ?.let { getString(R.string.sync_cloud_none_known, it) } ?: getString(R.string.sync_cloud_none)
            s.lastWriteTs == 0L -> getString(R.string.sync_cloud_not_written, ts(s.cloudMaxTs))
            else -> getString(R.string.sync_cloud_ok, ts(s.cloudMaxTs), lagMin, s.fails)
        }
    }

    // ------------------------------------------------------------- 数据

    private fun metricKeyOf(tipId: Int) = when (tipId) {
        R.id.hrTip -> "heart_rate"
        R.id.spo2Tip -> "spo2"
        R.id.sleepTip -> "sleep"
        else -> "steps"
    }

    private fun bindData() {
        dataSub = data.findViewById(R.id.dataSub)
        // 卡片打 tag（供拖拽排序读取顺序）。用**资源键 tag**，别用 View.tag——它会被别的用途覆盖。
        for ((k, id) in cardIds) data.findViewById<View>(id)?.setTag(R.id.tag_reorder_key, k)
        applyCardOrder()
        (data.findViewById<View>(R.id.cardsBox) as? ReorderLinearLayout)?.onOrderChanged = { order ->
            if (order.size == cardIds.size) {
                Prefs.setCardOrder(this, order)
                AppLog.log(this, "ui", "卡片顺序 → ${order.joinToString(",")}")
            }
        }
        // 点图表区域也能进详情（图表消费触摸，之前点在图上没反应）
        data.findViewById<View>(R.id.hrChart)?.setOnClickListener { open("heart_rate") }
        data.findViewById<View>(R.id.spo2Chart)?.setOnClickListener { open("spo2") }
        data.findViewById<View>(R.id.sleepChart)?.setOnClickListener { open("sleep") }
        data.findViewById<View>(R.id.stepsChart)?.setOnClickListener { open("steps") }
        data.findViewById<View>(R.id.bodyChart)?.setOnClickListener { open("body") }

        data.findViewById<View>(R.id.cardHr)?.setOnClickListener { open("heart_rate") }
        data.findViewById<View>(R.id.cardSleep)?.setOnClickListener { open("sleep") }
        data.findViewById<View>(R.id.cardSpo2)?.setOnClickListener { open("spo2") }
        data.findViewById<View>(R.id.cardSteps)?.setOnClickListener { open("steps") }
        data.findViewById<View>(R.id.cardBody)?.setOnClickListener { open("body") }
    }

    private fun open(metric: String) {
        val pane = data.findViewById<View>(R.id.detailPane)
        if (pane != null) {                       // 平板：list-detail，就地渲染
            paneMetric = metric
            snap?.let { MetricDetailBinder.render(this, pane, metric, it) }
        } else {
            startActivity(Intent(this, MetricDetailActivity::class.java).putExtra("metric", metric))
        }
    }



    /** 卡片统一中性容器（colorSurfaceContainer）；数值 onSurface，副文 onSurfaceVariant。 */
    private fun tintCard(cardId: Int, valueId: Int, subId: Int, metric: String) {
        val card = data.findViewById<com.google.android.material.card.MaterialCardView>(cardId)
        card.setCardBackgroundColor(MetricStyle.container(card, metric))
        data.findViewById<TextView>(valueId).setTextColor(MetricStyle.onContainer(card, metric))
        data.findViewById<TextView>(subId).setTextColor(card.m3("colorOnSurfaceVariant"))
    }

    private val cardIds = mapOf(
        "steps" to R.id.cardSteps, "hr" to R.id.cardHr,
        "spo2" to R.id.cardSpo2, "sleep" to R.id.cardSleep,
        "body" to R.id.cardBody,
    )
    /** 上游过期项的本地化名称（`UpstreamFreshness` 的 label 是中文日志/状态用）。 */
    private fun upstreamLabels(keys: List<String>): String =
        keys.joinToString(getString(R.string.upstream_separator)) { k ->
            val res = when (k) {
                id.harness.hcbridge.logic.UpstreamFreshness.SLEEP -> R.string.upstream_sleep
                id.harness.hcbridge.logic.UpstreamFreshness.HEART_RATE -> R.string.upstream_heart_rate
                id.harness.hcbridge.logic.UpstreamFreshness.STEPS -> R.string.upstream_steps
                id.harness.hcbridge.logic.UpstreamFreshness.SPO2 -> R.string.upstream_spo2
                id.harness.hcbridge.logic.UpstreamFreshness.CLOUD_EMPTY -> R.string.upstream_cloud_empty
                else -> 0
            }
            if (res != 0) getString(res) else k
        }

    /** 按 Prefs 里的顺序重排四张卡（长按可调）。 */
    private fun applyCardOrder() {
        val box = data.findViewById<LinearLayout>(R.id.cardsBox) ?: return
        val views = cardIds.mapNotNull { (k, id) -> data.findViewById<View>(id)?.let { k to it } }.toMap()
        box.removeAllViews()
        for (k in Prefs.cardOrder(this)) views[k]?.let { box.addView(it) }
    }


    private fun renderData(s: Snapshot) {
        dataSub.text = if (s.missingPerms > 0) getString(R.string.data_sub_missing_perms, s.missingPerms)
        else getString(R.string.data_sub_local, s.hcRecords)

        data.findViewById<TextView>(R.id.hrValue).text = getString(R.string.hr_value,
            s.hr.lastOrNull()?.second?.let { "$it bpm" } ?: "—")
        data.findViewById<TextView>(R.id.hrSub).text =
            if (s.hrAvg != null) getString(R.string.hr_sub_avg, s.hrAvg.toString(), s.hrMin?.toString() ?: "—", s.hrMax?.toString() ?: "—", s.hr.size)
            else getString(R.string.hr_sub_samples, s.hr.size)

        data.findViewById<TextView>(R.id.sleepValue).text = getString(R.string.sleep_value, hhmm(s.sleepMin))
        val stageLine = s.nightStages?.takeIf { it.hasData }?.let { st ->
            " · " + st.rows.joinToString(" ") { getString(R.string.detail_stage_line_short, stageName(it.stage), it.minutes) }
        } ?: ""
        data.findViewById<TextView>(R.id.sleepSub).text =
            if (s.sleepWeek.isNotEmpty())
                getString(R.string.sleep_sub_nights, s.sleepWeek.map { it.label }.distinct().size, s.sleepWeek.size, stageLine)
            else getString(R.string.sleep_sub_no_data)

        val spo2Last = s.spo2.lastOrNull()
        data.findViewById<TextView>(R.id.spo2Value).text =
            getString(R.string.spo2_value, spo2Last?.let { "%.0f%%".format(it) } ?: "—")
        data.findViewById<TextView>(R.id.spo2Sub).text =
            if (s.spo2.isEmpty()) getString(R.string.spo2_sub_no_samples)
            else {
                val sorted = s.spo2.sorted()
                val base = sorted[sorted.size / 2]
                val dips = s.spo2.count { it <= base - 3.0 }
                getString(R.string.spo2_sub, s.spo2.size, "%.0f".format(s.spo2.min()), dips)
            }

        data.findViewById<TextView>(R.id.stepsValue).text =
            getString(R.string.steps_value, if (s.steps > 0) "%,d".format(s.steps) else "—")
        data.findViewById<View>(R.id.detailPane)?.let { pane ->
            MetricDetailBinder.render(this, pane, paneMetric, s)
        }

        data.findViewById<TextView>(R.id.stepsSub).text =
            if (s.steps > 0) getString(R.string.steps_sub_today, s.distanceKm, s.kcal)
            else getString(R.string.steps_sub_none)


        val latest = s.bodyLatest
        data.findViewById<TextView>(R.id.bodyValue).text =
            getString(R.string.body_value, latest?.let { "%.1f kg".format(it.kg) } ?: "—")
        data.findViewById<TextView>(R.id.bodySub).text = when {
            latest == null -> getString(R.string.body_sub_none)
            else -> getString(R.string.body_sub_records,
                BodyMath.summaryLine(latest, fatLabel = getString(R.string.body_fat_short)), s.bodySeries.size)
        }
        val bodyChart = data.findViewById<BodyTrendView>(R.id.bodyChart)
        bodyChart.setData(s.bodySeries, MetricStyle.accent(bodyChart, "body"))
        bodyChart.setLabelColor(MetricStyle.label(bodyChart, "body"))
        bodyChart.visibility = if (s.bodySeries.size >= 2) View.VISIBLE else View.GONE
        bodyChart.contentDescription = if (latest == null) getString(R.string.cd_body_empty)
        else getString(R.string.cd_body, s.bodySeries.size, latest.kg, latest.day)

        tintCard(R.id.cardHr, R.id.hrValue, R.id.hrSub, "heart_rate")
        tintCard(R.id.cardBody, R.id.bodyValue, R.id.bodySub, "body")
        tintCard(R.id.cardSleep, R.id.sleepValue, R.id.sleepSub, "sleep")
        tintCard(R.id.cardSpo2, R.id.spo2Value, R.id.spo2Sub, "spo2")
        tintCard(R.id.cardSteps, R.id.stepsValue, R.id.stepsSub, "steps")

        // 五种指标各用各的可视化；卡片中性底、每个指标一条 accent
        val hrChart = data.findViewById<HrSparkView>(R.id.hrChart)
        hrChart.setData(s.hr, MetricStyle.accent(hrChart, "heart_rate"))
        hrChart.setLabelColor(MetricStyle.label(hrChart, "heart_rate"))
        val sleepChart = data.findViewById<SleepBarsView>(R.id.sleepChart)
        sleepChart.setData(s.sleepWeek, MetricStyle.accent(sleepChart, "sleep"))
        sleepChart.setLabelColors(MetricStyle.label(sleepChart, "sleep"), 0)
        val spo2Chart = data.findViewById<Spo2RangeView>(R.id.spo2Chart)
        spo2Chart.setData(s.spo2, MetricStyle.accent(spo2Chart, "spo2"))
        spo2Chart.setWarnColor(spo2Chart.m3("colorError"))
        spo2Chart.setLabelColor(MetricStyle.label(spo2Chart, "spo2"))
        val stepsChart = data.findViewById<StepsRingView>(R.id.stepsChart)
        stepsChart.setData(s.steps, Snapshot.STEP_GOAL, MetricStyle.accent(stepsChart, "steps"))
        stepsChart.setLabelColors(stepsChart.m3("colorOnSurface"), stepsChart.m3("colorOnSurfaceVariant"))

        // 触摸选中值 → 卡片顶部的 M3 tooltip（4dp 圆角、inverseSurface 底 + inverseOnSurface 字）
        fun wireTip(v: android.view.View, tipId: Int) {
            val tip = data.findViewById<TextView>(tipId)
            styleTooltip(tip, tip.m3("colorInverseSurface"), tip.m3("colorInverseOnSurface"))
            when (v) {
                is HrSparkView -> v.onSelect = { t -> tip.text = t; tip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE }
                is Spo2RangeView -> v.onSelect = { t -> tip.text = t; tip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE }
                is SleepBarsView -> v.onSelect = { t -> tip.text = t; tip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE }
            }
        }
        wireTip(hrChart, R.id.hrTip)
        val bodyTip = data.findViewById<TextView>(R.id.bodyTip)
        styleTooltip(bodyTip, bodyTip.m3("colorInverseSurface"), bodyTip.m3("colorInverseOnSurface"))
        bodyChart.onSelect = { t -> bodyTip.text = t; bodyTip.visibility = if (t == null) View.INVISIBLE else View.VISIBLE }
        wireTip(spo2Chart, R.id.spo2Tip)
        wireTip(sleepChart, R.id.sleepTip)

        // 无数据时不显示空图表（避免大片空白）
        hrChart.visibility = if (s.hr.size >= 2) View.VISIBLE else View.GONE
        spo2Chart.visibility = if (s.spo2.isNotEmpty()) View.VISIBLE else View.GONE
        sleepChart.visibility = if (s.sleepWeek.isNotEmpty()) View.VISIBLE else View.GONE

        // 无障碍：图表给文本替代（M3 数据可视化要求"给出图表想表达什么"）
        hrChart.contentDescription = if (s.hr.isEmpty()) getString(R.string.cd_hr_empty)
            else getString(R.string.cd_hr, s.hr.last().second, s.hr.size)
        spo2Chart.contentDescription = if (s.spo2.isEmpty()) getString(R.string.cd_spo2_empty)
            else getString(R.string.cd_spo2, "%.0f".format(s.spo2.min()))
        sleepChart.contentDescription = if (s.sleepWeek.isEmpty()) getString(R.string.cd_sleep_empty)
            else getString(R.string.cd_sleep, (s.sleepMin / 60).toInt(), (s.sleepMin % 60).toInt())
        stepsChart.contentDescription = getString(R.string.cd_steps,
            "%,d".format(s.steps), "%,d".format(Snapshot.STEP_GOAL))
    }

    // ------------------------------------------------------------- 设置

    private fun bindSettings() {
        intervalGroup = settings.findViewById(R.id.intervalGroup)
        tokenInput = settings.findViewById(R.id.tokenInput)
        remoteState = settings.findViewById(R.id.remoteState)

        settings.findViewById<TextInputEditText>(R.id.urlInput).setText(Prefs.remoteUrl(this))
        settings.findViewById<MaterialButton>(R.id.btnBackupExport).setOnClickListener { promptBackupPassword(export = true) }
        settings.findViewById<MaterialButton>(R.id.btnBackupImport).setOnClickListener { promptBackupPassword(export = false) }
        settings.findViewById<MaterialButton>(R.id.btnHeroSync).setOnClickListener {
            SyncWorker.runNow(this)
            toast(getString(R.string.toast_sync_started))
            settings.postDelayed({ renderSettingsStatus() }, 800)
        }
        settings.findViewById<View>(R.id.diagHeader).setOnClickListener {
            val body = settings.findViewById<View>(R.id.diagBody)
            val open = body.visibility != View.VISIBLE
            body.visibility = if (open) View.VISIBLE else View.GONE
            settings.findViewById<TextView>(R.id.diagChevron).text =
                getString(if (open) R.string.diag_collapse else R.string.action_expand)
        }
        tokenInput.setText(Prefs.remoteToken(this) ?: "")
        val about = BuildInfo.aboutText(this)
        settings.findViewById<TextView>(R.id.about).text = about
        AppLog.log(this, "ui", "关于：" + about.replace("\n", " | "))

        val roleGroup = settings.findViewById<ChipGroup>(R.id.roleGroup)
        for ((id, labelRes) in listOf("primary" to R.string.role_primary, "secondary" to R.string.role_secondary)) {
            roleGroup.addView(Chip(this).apply {
                text = getString(labelRes)
                isCheckable = true
                chipCornerRadius = 20f * resources.displayMetrics.density
                isChecked = Prefs.role(this@MainActivity) == id
                setOnClickListener {
                    Prefs.setRole(this@MainActivity, id)
                    AppLog.log(this@MainActivity, "ui", "设备角色 → $id")
                    SyncWorker.runNow(this@MainActivity)
                    settings.findViewById<TextView>(R.id.roleHint).text = getString(
                        if (id == "secondary") R.string.role_hint_secondary else R.string.role_hint_primary)
                    toast(getString(if (id == "secondary") R.string.toast_role_secondary else R.string.toast_role_primary))
                }
            })
        }

        for (m in listOf(15, 30, 60, 120)) {
            intervalGroup.addView(Chip(this).apply {
                text = getString(R.string.interval_minutes, m)
                isCheckable = true
                chipCornerRadius = 20f * resources.displayMetrics.density
                isChecked = Prefs.interval(this@MainActivity) == m
                setOnClickListener {
                    Prefs.setInterval(this@MainActivity, m)
                    SyncWorker.schedule(this@MainActivity)
                    AppLog.log(this@MainActivity, "ui", "同步间隔 → $m 分钟")
                    toast(getString(R.string.toast_interval_set, m))
                }
            })
        }
        bindLanguageGroup()

        settings.findViewById<MaterialButton>(R.id.btnBackfill90).setOnClickListener { backfill(90) }
        settings.findViewById<MaterialButton>(R.id.btnBackfill365).setOnClickListener { backfill(365) }
        settings.findViewById<MaterialButton>(R.id.btnSaveToken).setOnClickListener { saveToken() }
        settings.findViewById<MaterialButton>(R.id.btnSaveFile).setOnClickListener {
            val f = java.io.File("/sdcard/Download/hc-bridge/remote-token.txt")
            if (f.exists()) { tokenInput.setText(f.readText().trim()); saveToken() } else toast(getString(R.string.toast_no_file, f.toString()))
        }
        settings.findViewById<MaterialButton>(R.id.btnMcpAdmin).setOnClickListener { openMcpAdmin() }
        settings.findViewById<MaterialButton>(R.id.btnFix).setOnClickListener {
            startActivity(Intent(this, FixActivity::class.java))
        }
        settings.findViewById<MaterialButton>(R.id.btnLogin).setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        settings.findViewById<MaterialButton>(R.id.btnExport).setOnClickListener {
            val n = DumpWorker.exportLogs(this)
            toast(if (n != null) getString(R.string.toast_exported, n) else getString(R.string.toast_export_failed))
        }
        settings.findViewById<MaterialButton>(R.id.btnClearLog).setOnClickListener {
            AppLog.clear(this); renderSettings()
        }

        settings.findViewById<MaterialSwitch>(R.id.switchDyn).apply {
            isChecked = Prefs.dynColorOn(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setDynColorOn(this@MainActivity, on)
                AppLog.log(this@MainActivity, "ui", "跟随系统配色 → $on")
                toast(getString(if (on) R.string.toast_dyn_on else R.string.toast_dyn_off))
            }
        }
        settings.findViewById<MaterialSwitch>(R.id.switchAllowShot).apply {
            visibility = if (BuildConfig.DEBUG) View.VISIBLE else View.GONE
            isChecked = Prefs.adminAllowScreenshot(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setAdminAllowScreenshot(this@MainActivity, on)
                AppLog.log(this@MainActivity, "ui", "管理页截屏 → $on")
                toast(getString(if (on) R.string.toast_shot_on else R.string.toast_shot_off))
            }
        }

        settings.findViewById<MaterialSwitch>(R.id.switchMcp).apply {
            isChecked = Prefs.mcpEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setMcpEnabled(this@MainActivity, on)
                AppLog.log(this@MainActivity, "ui", "本机 MCP → $on")
                if (on) runCatching { startForegroundService(Intent(this@MainActivity, McpService::class.java)) }
                else runCatching { stopService(Intent(this@MainActivity, McpService::class.java)) }
                toast(getString(if (on) R.string.toast_mcp_on else R.string.toast_mcp_off))
                settings.postDelayed({ renderSettingsStatus() }, 500)
            }
        }
        bindAuthMigrationNotice()
    }

    /**
     * 打开 MCP 管理页（0.9.0 起默认是共享前端 `McpWebAdminActivity`）。
     *
     * 选路（`web` / `native`）在 [AdminEntry] 里，读一次 `settings.adminUiMode`；
     * 原生页只是隐藏回退，没有设置界面。
     */
    private fun openMcpAdmin() = AdminEntry.open(this)

    /**
     * 默认鉴权迁移提示（计划 Task 9）：MCP 从「无鉴权」改成「默认要 Bearer」，
     * 老装机的本机客户端升级后会 401。这里只**提示** —— 不自动打开回环豁免。
     *
     * 显示条件在 [McpConfig.shouldShowMigrationNotice]（纯 JVM、有单测）：
     * 没提示过 **且** 还没配成「两个开关都关掉」的完整豁免。
     */
    private fun bindAuthMigrationNotice() {
        mcpAuthNotice = settings.findViewById(R.id.mcpAuthNotice)
        mcpNoticeBar = settings.findViewById(R.id.mcpNoticeBar)
        renderMigrationNotice()
        settings.findViewById<MaterialButton>(R.id.btnMcpNoticeAdmin).setOnClickListener { openMcpAdmin() }
        settings.findViewById<MaterialButton>(R.id.btnMcpNoticeDismiss).setOnClickListener {
            scope.launch {
                withContext(Dispatchers.IO) {
                    runCatching { McpConfig(Store.of(this@MainActivity)).migrationNoticeSeen = true }
                }
                renderMigrationNotice()
            }
            toast(getString(R.string.toast_mcp_notice_dismissed))
        }
    }

    /**
     * 刷新迁移提示。**不在主线程开库**：`McpConfig` 要读 `mcp.db` 的 settings，
     * 冷启动时那是第一次打开数据库（I/O）。读失败（库坏/没权限）按"不提示"处理，
     * 不能让设置页因为一条提示崩掉。
     *
     * `onResume` 也会调：从「MCP 管理」配完回来，提示要立刻消失（不留过期状态）。
     */
    private fun renderMigrationNotice() {
        val notice: TextView = mcpAuthNotice ?: return
        val bar: View = mcpNoticeBar ?: return
        scope.launch {
            val show = withContext(Dispatchers.IO) {
                runCatching { McpConfig(Store.of(this@MainActivity)).shouldShowMigrationNotice() }
                    .getOrDefault(false)
            }
            notice.visibility = if (show) View.VISIBLE else View.GONE
            bar.visibility = if (show) View.VISIBLE else View.GONE
        }
    }

    /** 切回设置页时重读远端配置：广播/文件导入的 token 不该等 Activity 重建才显示（不覆盖正在输入的内容）。 */
    private fun refreshRemoteInputs() {
        settings.findViewById<TextInputEditText>(R.id.urlInput)?.takeIf { !it.isFocused }
            ?.setText(Prefs.remoteUrl(this))
        tokenInput.takeIf { !it.isFocused }?.setText(Prefs.remoteToken(this) ?: "")
    }

    private fun renderSettingsStatus() {
        val status = SyncStatus.read(this)
        val fails = status?.optInt("fails", 0) ?: Prefs.fails(this)
        val state = status?.optString("state", "") ?: ""
        val at = status?.optString("at", "")?.take(16) ?: "—"
        val bad = fails > 0 || state in setOf("fail", "error", "no_token")
        val warn = state in setOf("net_wait", "no_new")
        settings.findViewById<TextView>(R.id.settingsStatus).text = getString(
            when { bad -> R.string.settings_status_bad; warn -> R.string.settings_status_warn; else -> R.string.settings_status_ok })
        settings.findViewById<TextView>(R.id.settingsTitle).text = getString(
            when { bad -> R.string.settings_title_bad; warn -> R.string.settings_title_warn; else -> R.string.settings_title_ok })
        settings.findViewById<TextView>(R.id.settingsSummary).text =
            getString(R.string.settings_summary, at, fails)

        val mcpOn = Prefs.mcpEnabled(this) && McpService.RUNNING
        settings.findViewById<TextView>(R.id.mcpStatus).text =
            getString(if (mcpOn) R.string.mcp_status_on else R.string.mcp_status_off)
        settings.findViewById<TextView>(R.id.mcpEndpoint).text =
            getString(if (mcpOn) R.string.mcp_endpoint_on else R.string.mcp_endpoint_off)
    }

    private fun renderSettings() {
        refreshRemoteInputs()
        renderSettingsStatus()
        settings.findViewById<TextView>(R.id.historyBody).text = SyncHistory.all(this).take(5).joinToString("\n") {
            getString(R.string.history_row, it.optString("at").take(16), it.optString("result"), it.optInt("samples"))
        }.ifBlank { getString(R.string.placeholder_no_history) }
        settings.findViewById<TextView>(R.id.logBody).text =
            AppLog.tail(this, 20).joinToString("\n").ifBlank { getString(R.string.placeholder_no_logs) }
    }

    private suspend fun checkRemote() {
        remoteState.text = getString(R.string.remote_checking)
        val tok = Prefs.remoteToken(this)
        android.util.Log.i("HCBridge", "remote token len=${tok?.length ?: 0} url=${Prefs.remoteUrl(this)}")
        val r = withContext(Dispatchers.IO) {
            Remote.check(Prefs.remoteUrl(this@MainActivity), Prefs.remoteToken(this@MainActivity))
        }
        remoteState.text = when {
            !r.reachable -> getString(R.string.remote_unreachable, remoteNote(r))
            r.tools > 0 -> getString(R.string.remote_reachable_tools, r.ms, r.tools)
            else -> getString(R.string.remote_reachable_note, r.ms, remoteNote(r))
        }
    }

    private fun remoteNote(r: Remote.Check): String = when {
        r.code in 200..299 && r.tools > 0 -> getString(R.string.remote_tools_note, r.tools)
        r.code == 401 -> getString(R.string.remote_need_token)
        r.code == 403 -> getString(R.string.remote_forbidden)
        r.code in 500..599 -> getString(R.string.remote_server_error, r.code)
        r.code > 0 -> getString(R.string.remote_http_code, r.code)
        else -> r.note
    }

    private fun backfill(days: Int) {
        AppLog.log(this, "ui", "回补 $days 天")
        SyncWorker.runBackfill(this, days)
        settings.findViewById<TextView>(R.id.backfillState).text = getString(R.string.backfill_queued_state, days)
        toast(getString(R.string.backfill_queued_toast, days))
    }

    private fun saveToken() {
        // 地址与 token 一起保存（都不写死）
        settings.findViewById<TextInputEditText>(R.id.urlInput)?.text?.toString()?.trim()?.ifBlank { null }
            ?.let { Prefs.setRemoteUrl(this, it) }
        Prefs.setRemoteToken(this, tokenInput.text?.toString()?.ifBlank { null })
        toast(getString(R.string.toast_saved))
        scope.launch { checkRemote() }
    }

    // ------------------------------------------------------------- 加载

    private fun renderFor(id: Int, s: Snapshot) {
        when (id) {
            R.id.nav_overview -> renderOverview(s)
            R.id.nav_data -> renderData(s)
            else -> { renderSettings(); scope.launch { checkRemote() } }
        }
    }

    private suspend fun load(deep: Boolean = false) {
        val t0 = System.currentTimeMillis()
        try {
            // 所有快照读取都离开主线程：健康数据/文件状态再慢也不能让返回原生页卡住。
            val s = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Snapshot.load(this@MainActivity, wantDetails = deep || current == R.id.nav_data)
            }
            snap = s
            renderFor(current, s)
            android.util.Log.i("HCBridge", "load ${System.currentTimeMillis() - t0}ms deep=$deep tab=$current")
        } catch (t: Throwable) {
            android.util.Log.e("HCBridge", "load failed deep=$deep current=$current", t)
            AppLog.log(this, "ui", "刷新失败：${t.javaClass.simpleName}: ${t.message}")
            statusChip.text = getString(R.string.chip_refresh_failed)
            statusChip.chipBackgroundColor = android.content.res.ColorStateList.valueOf(
                statusChip.m3("colorErrorContainer"))
            statusChip.setTextColor(statusChip.m3("colorOnErrorContainer"))
        }
    }

    private fun ts(epoch: Long) =
        if (epoch <= 0) "—" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epoch * 1000))

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selectedTab", current)
        super.onSaveInstanceState(outState)
    }

    private fun backupError(t: Throwable): String = when (t) {
        is BackupFormatException -> getString(R.string.backup_err_format)
        is BackupCryptoException -> getString(R.string.backup_err_decrypt)
        else -> t.message?.take(120) ?: t.javaClass.simpleName
    }

    private fun observeBackup() {
        backupPasswords.busy.observe(this) { busy ->
            settings.findViewById<View>(R.id.btnBackupExport).isEnabled = !busy
            settings.findViewById<View>(R.id.btnBackupImport).isEnabled = !busy
        }
        backupPasswords.result.observe(this) {
            val result = backupPasswords.consumeResult() ?: return@observe
            if (result.expired) {
                toast(getString(R.string.backup_err_session_expired))
            } else if (result.error != null) {
                AppLog.log(this, "backup", "${if (result.exporting) "导出" else "导入"}失败：${result.error.javaClass.simpleName}")
                toast(getString(if (result.exporting) R.string.backup_export_failed else R.string.backup_import_failed,
                    backupError(result.error)))
            } else if (result.exporting) {
                AppLog.log(this, "backup", "导出成功")
                toast(getString(R.string.backup_export_ok))
            } else {
                AppLog.log(this, "backup", "导入成功")
                result.locale?.let { locale ->
                    if (locale != AppCompatDelegate.getApplicationLocales().toLanguageTags()) {
                        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(locale))
                    }
                }
                toast(getString(R.string.backup_import_ok))
                recreate()
            }
        }
    }

    /** 导出/导入前输入备份口令（导出要输两次，至少 8 位）。 */
    private fun promptBackupPassword(export: Boolean) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun field(hintRes: Int): TextInputLayout {
            val wrap = TextInputLayout(this)
            wrap.hint = getString(hintRes)
            wrap.addView(TextInputEditText(wrap.context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
            })
            return wrap
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        val p1 = field(if (export) R.string.hint_backup_password else R.string.hint_backup_passphrase)
        box.addView(p1, lp)
        val p2 = if (export) field(R.string.hint_backup_password_confirm).also { box.addView(it, lp) } else null
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (export) R.string.backup_dialog_export_title else R.string.backup_dialog_import_title)
            .setMessage(if (export) R.string.backup_dialog_export_msg else R.string.backup_dialog_import_msg)
            .setView(box)
            .setPositiveButton(if (export) R.string.action_export_backup else R.string.action_import_backup, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pw = p1.editText?.text?.toString().orEmpty()
                if (export) {
                    if (pw.length < 8) return@setOnClickListener toast(getString(R.string.backup_err_short))
                    if (pw != p2?.editText?.text?.toString().orEmpty()) {
                        return@setOnClickListener toast(getString(R.string.backup_err_mismatch))
                    }
                } else if (pw.isEmpty()) {
                    return@setOnClickListener toast(getString(R.string.backup_err_password_required))
                }
                val chars = pw.toCharArray()
                dialog.dismiss()
                if (export) {
                    if (!backupPasswords.put(true, chars)) return@setOnClickListener
                    exportBackupLauncher.launch(Backup.suggestedName())
                } else {
                    if (!backupPasswords.put(false, chars)) return@setOnClickListener
                    importBackupLauncher.launch(arrayOf("*/*"))
                }
            }
        }
        dialog.show()
    }

    /** 应用内语言切换（Android 标准 per-app language，AppCompatDelegate）。 */
    private fun bindLanguageGroup() {
        val group = settings.findViewById<com.google.android.material.button.MaterialButtonToggleGroup>(R.id.languageGroup)
        val tags = AppCompatDelegate.getApplicationLocales().toLanguageTags().lowercase(Locale.ROOT)
        val current = when {
            tags.startsWith("zh") -> R.id.langZh
            tags.startsWith("en") -> R.id.langEn
            else -> R.id.langSystem
        }
        group.check(current)
        group.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val loc = when (checkedId) {
                R.id.langZh -> "zh-CN"
                R.id.langEn -> "en"
                else -> ""
            }
            if (loc.isEmpty()) AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            else AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(loc))
        }
    }

    private fun hhmm(mins: Double): String {
        if (mins <= 0) return "—"
        return "${(mins / 60).toInt()}h${(mins % 60).toInt()}m"
    }
}
