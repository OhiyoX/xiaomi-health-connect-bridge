package id.harness.hcbridge

import android.content.Context
import android.view.View
import com.google.android.material.color.MaterialColors

/** 跨页小工具：取主题色、dp、顶级目的地切换。 */
private val attrIds = HashMap<String, Int>()

/** 按 M3 角色名取色（colorPrimary / colorSurfaceContainer…），运行时解析 attr，不依赖库 R 符号。 */
fun View.m3(role: String): Int {
    // 运行时资源已合并到 app 包名，库包名查不到（曾导致全部回落 colorAccent）
    val id = attrIds.getOrPut(role) {
        resources.getIdentifier(role, "attr", context.packageName)
    }
    if (id == 0) {
        android.util.Log.w("HCBridge", "m3($role) 未解析，回落 colorAccent")
        return MaterialColors.getColor(this, android.R.attr.colorAccent)
    }
    return MaterialColors.getColor(this, id)
}

fun View.color(attr: Int): Int = MaterialColors.getColor(this, attr)
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** 透明状态栏/导航栏时，图标明暗必须跟随主题，否则浅色下白图标不可见。 */
fun androidx.appcompat.app.AppCompatActivity.applySystemBarAppearance() {
    val night = (resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = !night
        isAppearanceLightNavigationBars = !night
    }
}

fun Context.toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

/** 睡眠分期阶段的本地化名称（`StageMath` 的 `STAGE_NAMES` 供逻辑/测试用）。 */
/** Health Connect 权限的本地化短名（逻辑层 `HcPermissions` 的文案仅供日志/测试）。 */
fun Context.hcPermissionLabel(perm: String): String {
    val k = perm.substringAfterLast('.')
    val write = k.startsWith("WRITE_")
    val what = k.removePrefix("READ_").removePrefix("WRITE_")
    if (what == "HEALTH_DATA_IN_BACKGROUND") return getString(R.string.perm_background)
    if (what == "HEALTH_DATA_HISTORY") return getString(R.string.perm_history)
    val noun = when (what) {
        "HEART_RATE" -> R.string.perm_noun_heart_rate
        "STEPS" -> R.string.perm_noun_steps
        "SLEEP" -> R.string.perm_noun_sleep
        "OXYGEN_SATURATION" -> R.string.perm_noun_oxygen
        "DISTANCE" -> R.string.perm_noun_distance
        "ACTIVE_CALORIES_BURNED" -> R.string.perm_noun_active_calories
        "TOTAL_CALORIES_BURNED" -> R.string.perm_noun_total_calories
        "WEIGHT" -> R.string.perm_noun_weight
        "BODY_FAT" -> R.string.perm_noun_body_fat
        "RESPIRATORY_RATE" -> R.string.perm_noun_resp_rate
        "HEART_RATE_VARIABILITY" -> R.string.perm_noun_hrv
        "EXERCISE" -> R.string.perm_noun_exercise
        "BASAL_METABOLIC_RATE" -> R.string.perm_noun_bmr
        "BONE_MASS" -> R.string.perm_noun_bone_mass
        "LEAN_BODY_MASS" -> R.string.perm_noun_lean_mass
        "BODY_WATER_MASS" -> R.string.perm_noun_body_water
        "HEIGHT" -> R.string.perm_noun_height
        else -> 0
    }
    if (noun != 0) return getString(if (write) R.string.perm_write else R.string.perm_read, getString(noun))
    return if (write) getString(R.string.perm_write, what.lowercase()) else getString(R.string.perm_read, what.lowercase())
}

fun Context.hcPermissionsDescribe(missing: List<String>, max: Int = 4): String {
    val head = missing.take(max).joinToString(getString(R.string.list_separator)) { hcPermissionLabel(it) }
    return if (missing.size > max) getString(R.string.perm_more, head, missing.size) else head
}

/** 同步失败的可读诊断（界面/通知用，逻辑层 `SyncDiagnosis` 保留给日志与测试）。 */
fun Context.syncDiagnosis(t: Throwable): String {
    val cls = t.javaClass.simpleName
    val msg = t.message
    return when (t) {
        is java.net.UnknownHostException -> getString(R.string.diag_describe_with_hint, "$cls: $msg", getString(R.string.diag_no_network))
        is java.net.ConnectException -> getString(R.string.diag_describe_with_hint, "$cls: $msg", getString(R.string.diag_timeout))
        is java.net.SocketTimeoutException -> getString(R.string.diag_describe_with_hint, cls, getString(R.string.diag_timeout))
        is javax.net.ssl.SSLException -> getString(R.string.diag_describe_with_hint, "$cls: $msg", getString(R.string.diag_tls))
        else -> if (msg != null) "$cls: $msg" else cls
    }
}

fun Context.stageName(stage: Int): String {
    val res = when (stage) {
        id.harness.hcbridge.logic.StageMath.AWAKE -> R.string.stage_awake
        id.harness.hcbridge.logic.StageMath.SLEEPING -> R.string.stage_sleeping
        id.harness.hcbridge.logic.StageMath.OUT_OF_BED -> R.string.stage_out_of_bed
        id.harness.hcbridge.logic.StageMath.LIGHT -> R.string.stage_light
        id.harness.hcbridge.logic.StageMath.DEEP -> R.string.stage_deep
        id.harness.hcbridge.logic.StageMath.REM -> R.string.stage_rem
        id.harness.hcbridge.logic.StageMath.UNKNOWN -> R.string.stage_unknown
        else -> R.string.stage_fallback
    }
    return if (res == R.string.stage_fallback) getString(res, stage) else getString(res)
}

/** 按底色亮度选可读前景（tooltip/浮层用），避免角色解析失败导致同色不可见。 */
/** 全 app 唯一的 tooltip 样式：md_inverse_surface 底 + md_inverse_on_surface 字 + 4dp 圆角。 */
fun styleTooltip(tip: android.widget.TextView, background: Int, foreground: Int) {
    val ctx = tip.context
    tip.background = android.graphics.drawable.GradientDrawable().apply {
        cornerRadius = 4f * ctx.resources.displayMetrics.density
        setColor(background)
    }
    // 先设文字外观，再设颜色（顺序反了颜色会被 textAppearance 覆盖）
    tip.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
    tip.setTextColor(id.harness.hcbridge.logic.Contrast.readable(foreground, background))
}

// 对比度数学在 logic/Contrast.kt（纯函数，JVM 单测直接覆盖）；这里只留 View 侧的薄封装。
fun contrastRatio(a: Int, b: Int): Double = id.harness.hcbridge.logic.Contrast.ratio(a, b)

fun readableOn(bg: Int): Int = id.harness.hcbridge.logic.Contrast.readableOn(bg)
