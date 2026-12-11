# 分时授权可视化编辑器（每周时段）设计

- 状态：已批准（2026-12-10）
- 日期：2026-12-10
- 目标仓库：`example-user/hc-bridge`（Gitea），公开同步 `OhiyoX/xiaomi-health-connect-bridge`（GitHub）
- 参考分析：`docs/superpowers/specs/2026-12-10-obsidian-time-window-analysis.md`
- 影响面：共享管理前端（`admin-ui/`）、Android 时间窗判定（`TimeWindow.kt`）、NAS 时间窗判定（`deploy/nas/hcb/policy.py`）、两端测试与文档

## 1. 意图

hc-bridge 的「分时授权」现在只能在一个文本框里写 JSON，每层时间窗只有一段连续时段（`days` + `start`/`end` + `from`/`until`）。业主需要像 obsidian admin 那样可视化地按天安排多个时段：手填区 + 拖拽区，时段不可重叠。协议要真正支持“一天多段”，并在 Android 与 NAS 两端一致生效。

## 2. 目标 / 非目标 / 反目标

**目标**

- 时间窗新增 `weekly` 形态：星期 → 时段数组，每段 `[start, end]`；一天可多段。
- 两端（Kotlin / Python）用同一套语义解析、判定、规范化与描述；未知键、重叠、坏边界一律 fail closed。
- 管理端提供可视化编辑器：7×24 拖拽画布 + 按天手填行 + 快捷添加 + 日期限制 + 实时摘要 + JSON 预览。
- 旧的单段窗口继续可用；打开旧窗口时无损转换成按天视图，保存时写成新形态（页面明确提示）。
- 拖拽/手填都不允许重叠；后端也拒绝重叠（不只是 UI）。
- 测试覆盖协议、判定、UI 交互（Playwright）与视觉截图。

**非目标**

- 不引入 obsidian 的约束模型（主体、能力、`suspend`/`revoke`、总开关）；hc-bridge 的四层窗口与交集语义不变。
- 不新增 API 动作；仍用 `token.window` / `oauth.window`（NAS 与 App 都实现）。
- 不做服务端渲染的“当前是否允许”判定卡；编辑器只显示摘要、时间轴与“现在”竖线。
- 不做多语言；文案中文。
- 不新增第三方依赖。
- 本次不部署 NAS、不装 APK；只提交代码与测试证据。

**反目标**

- 任何情况下把坏窗口当成“全天/不限”。
- 存储重叠时段，或把重叠“自动合并”成别的窗口。
- 打开旧窗口后不保存也静默改写后端数据。
- 为了编辑方便而放宽后端的校验（客户端可以更严，不能更松）。

## 3. 约束

- 现有协议与数据不能破坏：无 `weekly` 的窗口按旧语义解析，旧记录继续生效。
- Kotlin `TimeWindow` 禁止 `android.*`；纯 JVM 可测。
- NAS 只用 Python 标准库；`deploy/nas/tests` 用 `unittest`。
- 管理端是单页、字符串渲染、事件委托；不能有内联脚本/内联事件/外链资源（`scripts/check-admin-ui.sh` 会查）。
- 管理端只经 `AdminAPI.state()` / `AdminAPI.act()` 读写；`admin-ui/data.js` 不放 IO 与 HTML，`render.js` 不放 IO 与事件，`app.js` 不放 HTML 拼接以外的新架构。
- 手机端：抽屉是底部弹层（`92dvh`），必须在触屏上可用；画布横向拖拽、纵向滚动不能互相打架。
- 公开仓只追加提交，不 rebase；公开副本不写内网域名与私有组织名。

## 4. 方案与取舍

**A. 平铺 `slots`（未选）**：`{"slots":[{"days":[1,2],"start":"09:00","end":"12:00"}]}`。存储紧凑、延续 `days` 概念；但和 obsidian 的按天模型不同，拖动一个 5 天的段会一起改。

**B. `weekly` 映射（已选）**：`{"weekly":{"mon":[["09:00","12:00"],["14:00","18:00"]], ...}}`。与参考实现同构，按天独立，编辑器行与画布一一对应；代价是同一窗口出现两种表示（旧单段 + weekly），需要转换与明确的兼容规则。

选择 B 的理由：业主明确选择；交互最接近参考；按天独立让拖拽与手填语义最直接。兼容成本用“旧形态继续可读、保存时转换”控制。

## 5. 协议（冻结）

### 5.1 形状

```json
{
  "tz": "Asia/Shanghai",
  "weekly": {
    "mon": [["09:00", "12:00"], ["14:00", "18:00"]],
    "tue": [["09:00", "12:00"], ["14:00", "18:00"]],
    "sat": [["10:00", "15:00"]]
  },
  "from": "2026-11-01",
  "until": "2026-11-30"
}
```

- `weekly` 可选；存在时必须是对象，键只能是 `mon`、`tue`、`wed`、`thu`、`fri`、`sat`、`sun`。
- 每天的值是 `[start, end]` 两元数组的数组；`start` 匹配 `^([01]\d|2[0-3]):[0-5]\d$`，`end` 额外允许 `24:00`；`start < end`（**不跨午夜、不允许零长度**）。
- 同一天内不允许重叠或重复：按 `start` 排序后，`前一段.end > 后一段.start` 即非法；相邻（`12:00` 结束、`12:00` 开始）合法。
- 全周最多 64 段；空数组的日子忽略；`weekly: {}` = 每天全天。
- `weekly` 与 `days` / `start` / `end` **互斥**；同时出现即非法。
- `weekly` 存在时 `tz` 必填；`tz` 必须是 `Intl` / `ZoneInfo` / `ZoneId` 能识别的 IANA 名。
- 不跨午夜；跨夜 = 前一天 `22:00–24:00` + 后一天 `00:00–06:00` 两段。旧单段窗口的跨午夜语义保留（`days` 指开始日）。
- `from` / `until` 仍为顶层：
  - 两者都是 `YYYY-MM-DD`：按窗口时区的本地日，含两端（`from` 当日 00:00 起，`until` 当日 24:00 止）。
  - 两者都是带 `T` 的 ISO 时刻（含偏移或 `Z`）：`from` 含、`until` 不含（`now >= until` 即关闭）。
  - 两种混用非法；`from` 晚于/等于 `until` 非法（日期可以相等 = 那一天；瞬时必须严格早于）。
  - `tz` 参与日期解释。
- 未知键一律拒绝（Kotlin 已经是；Python 本次改成同样）。
- 旧形态（无 `weekly`）完全按旧规则：`days` 1–7、`start`/`end` 可单边、`start==end` 仅 `00:00` 是全天、跨午夜、`{}` 全天、`days: []` 永不。

### 5.2 规范化（canonical）

- 输出键顺序：`tz`、`weekly`、`from`、`until`；旧形态仍是 `tz`、`days`、`start`、`end`、`from`、`until`。
- `weekly` 内：`mon`…`sun` 顺序，只输出非空日子；每天按 `start` 排序；`24:00` 原样保留。
- 空的 `weekly`（没有段）规范化为省略 `weekly`；语义等于每天全天。`weekly: {}` 与 `{"tz":...}` 规范化后相同。
- 绝对时刻按窗口 `tz` 渲染为带偏移的 ISO（沿用现有 Kotlin 行为），不改写成 UTC。
- 归一化必须幂等。
- canonical 的产出者是**写入路径**：App 的 `AdminActions` 调 `TimeWindow.canonical`；编辑器只为“未改动就不发请求”的比较多做一份同形输出（键序与排序同上）。若两侧暂时格式不同，最多多发一次写；保存后重拉即稳定。NAS 也有 window 动作：服务端用 `policy.window_description` 校验后存 JSON 文本，Python 不产 canonical。

### 5.3 判定

1. `from`：早于 → 关闭。
2. `until`：早于或等于（瞬时分界）/ 晚于（日期分界）→ 关闭。
3. 有 `weekly`：取窗口时区的本地星期；该天没有段 → 关闭；有时段且 `start <= HH:MM < end` → 打开；否则关闭。
4. 无 `weekly`：按旧单段逻辑（含跨午夜、`days`、单边起止）。
5. 任一层窗口关闭 → 拒绝；四层仍是交集；`admin` 仍豁免。

## 6. 后端改动

### 6.1 Kotlin `app/src/main/java/id/harness/hcbridge/auth/TimeWindow.kt`

- `WINDOW_KEYS` 增加 `"weekly"`。
- 内部新增 `weekly: Map<Int, List<Span>>?`（`Span(startMin, endMin)`，end 不含；day 1–7）；无 `weekly` 时保持现有字段。
- 解析：
  - `weekly` 存在 → 拒绝 `days`/`start`/`end`；`tz` 必填；按 §5.1 校验；重叠/重复/未知键/上限都抛 `IllegalArgumentException`（消息只含常量文本）。
  - `weekly` 不存在 → 现有解析不变。
- `activeAt`：先判 `from/until`（差值逻辑不变）；有 `weekly` 时只看当天区间；否则旧逻辑。
- `canonical` / `describe`：按 §5.2、§5.3；`describe` 把相同区间的天合并成“工作日/周末/每天/周X、周Y …”，超过约 80 字退化为“自定义 N 个时段”。
- KDoc 更新：新格式、互斥、跨午夜限制、`24:00`、重叠拒绝、边界规则。
- 现有测试全部保留；新增 §8 的用例。

### 6.2 Python `deploy/nas/hcb/policy.py`

- `_window`：
  - 严格未知键（`set(parsed) - WINDOW_KEYS` → invalid）。
  - `weekly` 解析同 §5.1（返回 `{day: [(start_min, end_min), ...]}`）；`weekly` 存在时拒绝 `days/start/end`，`tz` 必填。
  - 旧形态不变。
  - 重叠/重复/未知星期/坏时间/超上限 → invalid（`(None, False)`，调用方按坏数据拒绝）。
  - `from/until`：
    - 日期与瞬时混用 → invalid。
    - 日期：`from` 本地 00:00；`until` 取**次日**本地 00:00（内部统一成不含端点）。
    - 瞬时：`from` 含；`until` 不含。
- `_in_window`：先比 `from/until`（`now < from` / `now >= until` 关闭）；有 `weekly` 时按本地星期与 `start <= minutes < end`；否则旧逻辑。
- `window_description`：`weekly` 输出 `mon 09:00-12:00,14:00-18:00; sat 10:00-15:00` 这类文本；`from/until` 用原始文本（日期就显示日期，不显示“次日 00:00”）。
- 保持 `windows_allow` 的“列表 = 交集”语义不变。
- 这是**行为修正**：`until` 的瞬时端点从“含”改为“不含”，日期型 `until` 从“只到当日 00:00”改为“含整日”，混用从“接受”改为“拒绝”。现有 NAS 数据需要在部署前用 SQL 核一遍（本任务不连生产）。

### 6.3 Android 原生后台

- `McpAdminActivity.kt` 的 JSON 提示补一句 `weekly` 示例；不新增原生编辑器（共享 SPA 是主入口）。

## 7. 管理端

### 7.1 分层

- `admin-ui/data.js`：新增纯函数（无 DOM/IO）：
  - 常量：`WIN_DAYS = ["mon",...,"sun"]`、`WIN_DAY_LABELS`、`WIN_TZ`。
  - `winParse(text)` → `{kind:"none"|"weekly"|"legacy"|"invalid", ...}`。
  - `winDraft(text, fallbackTz)` → `{tz, days:{mon:[{from,to}],...}, from, until, converted, error}`；旧形态在这里无损转换；无法表示的旧形态（`days: []`、非午夜的 `start==end`）返回 `unrepresentable`。`from`/`until` **原样保留**（字符串），不在日期与瞬时之间转换；编辑器用文本输入显示原值。
  - `winBuild(days, tz, from, until)` → `{ok, value, error, field}`；校验重叠、时间、时区、边界、上限。
  - `winSummary(draft)` → 人读摘要（分组、预算、空网格=“每天全天”）。
  - `winSnap(minutes)`、`winClock(text)`、`winHHMM(min)`。
- `admin-ui/render.js`：
  - 只读区：时间窗摘要 + 只读 7 天时间轴（有 `weekly` 或旧窗口时）；坏数据回退 JSON。
  - 编辑区（表单内）：
    - 模式：`不限时` / `分时`。
    - 时区下拉（`WIN_TZ` + 已存值）。
    - 画布：7 行 × 24h，色条、`现在` 竖线、今日高亮、小时刻度。
    - 快捷区：`09:00`–`18:00` + 工作日/周末/每天。
    - 手填区：7 天分组，每组多行 `HH:MM`–`HH:MM` + 删除 + “添加时段”。
    - 错误行、摘要行、日期限制（`details`）、JSON 预览（`details`）。
    - 坏数据：危险提示 + 可编辑原始 JSON 文本框（修复模式），保留旧 JSON 逃生口。
- `admin-ui/app.js`：
  - `syncDrawer()` 末尾调用 `bindWindowEditor(el)`；抽屉每次重建都重新绑定（旧 DOM 丢弃，无泄漏）。
  - 行是唯一数据源：输入/增删 → 重画色条、摘要、JSON、错误。
  - 拖拽用 pointer events；`touch-action: pan-y`；15 分钟吸附；最短 15 分钟；端点夹紧到当天邻居；新增拒绝重叠/重复；拖拽结束吞掉 click。
  - 点色条 → 聚焦对应行的开始输入；点空白/日名 → 滚动到当天分组并聚焦；轻点空白不创建时段（手机另有手填与快捷区）。
  - 输入 `change` 自动补零（`9:00`/`900`/`1800` → `09:00`/`18:00`；`24:00` 只允许结束）。
  - `submitForm("token-policy"/"oauth-policy")`：policy 仍走 JSON 校验；window 由编辑器生成；客户端校验失败就地报错、不发请求；成功/失败沿用现有 `mutateSeq` 与 toast。
  - “旧格式转换”提示：打开旧窗口时显示一句话；保存即写新形态。
- `admin-ui/admin.css`：新增 `.wtl`（画布）、`.wtl .tr/.wb/.h/.now`、`.wrows`、`.wnote`、`.werr` 等；全部用现有 CSS 变量；粗指针下可点区域 ≥44px；手机抽屉内可纵向滚动。

### 7.2 编辑器布局（抽屉内，自上而下）

1. 模式切换（不限时 / 分时）。
2. 时区 + 摘要（如“工作日 09:00–12:00、14:00–18:00；周六 10:00–15:00”）。
3. 画布 + 提示（“空白处拖动创建；拖两端调整；点色条编辑；整周留空 = 每天全天，一旦有时段，没列出的日子关闭”）。
4. 快捷区。
5. 7 天手填分组。
6. 错误行。
7. 日期限制（折叠）。
8. JSON 预览（折叠，只读）。
9. 保存（表单底部的现有按钮）。

### 7.3 交互细节（冻结）

- 吸附：`Math.round((x - left) / width * 96) * 15`，范围 0–1440。**只有被拖动的端点吸附**；画布按分钟精确渲染，旧值 `08:07` 打开时不会跳位，另一端也保持原值；新建时段才整体吸附。
- 画：按下空白 → 预览色条（带 `HH:MM–HH:MM`）→ 松开创建；`from < to` 才创建。
- 改：两侧各 10px 抓手；左侧夹在 `[0, to-15]` 与当天前一段的 `end` 之间；右侧夹在 `[from+15, 1440]` 与当天后一段的 `start` 之间。
- 重叠：新增与拖动都检查；重叠时不落库、显示“与已有时间段重叠”，不改动原行。
- 点：色条主体 → 对应行开始输入；空白/日名 → 当天分组。
- 触屏：`touch-action: pan-y`；横向拖拽画/改，纵向滚动抽屉；粗指针按钮 ≥44px。
- 上限：全周 64 段；达到后禁用“添加”。
- 键盘：所有操作都能通过手填行完成；画布是增强，不是唯一入口。

### 7.4 旧形态转换

- `{days:[...],start,end,from,until,tz}`：
  - `days` 省略 = 每天；`days: []` = 永不 → 修复模式（JSON）。
  - `start<end`：每天一段。
  - `start>end`：每天 `[start,24:00]` + 次日 `[00:00,end]`（`sun` 的次日是 `mon`）。
  - 仅 `start`：`[start,24:00]`；仅 `end`：`[00:00,end]`；都没有：空网格（= 每天全天）。
  - `start==end==0`：空网格（= 每天全天）；非午夜 `start==end`：永不 → 修复模式。
  - `tz` 缺失：用设备时区并提示；保存后写显式 `tz`。
- 旧形态跨午夜拆成两天后，若同一天出现两段相邻/不重叠，按开始时间排序；重叠（理论上不会）→ 修复模式并提示。
- 只读展示与编辑使用同一份转换；保存时写 `weekly`。

### 7.5 保存

- 模式“不限时” → `window: null`。
- 模式“分时” → `winBuild` 的 `{tz, weekly?, from?, until?}`；`JSON.stringify` 后交给 `token.window` / `oauth.window`。
- `from`/`until` 保持用户/已存值的形态：日期仍是日期，瞬时仍是瞬时；保存时只校验“两者同类、顺序合法”，不做日期↔瞬时转换。
- 空的 `weekly` 不写 `weekly`（等于每天全天）；无 `from/until` 时保存 `null`。
- 与已存值比较：客户端输出按 §5.2 的键序与排序（`tz`、`weekly`、`from`、`until`；`mon`…`sun`；段按 `start` 排序），字符串不同才发动作（旧窗口保存会转换，属预期）。
- 失败：后端错误 toast；表单不额外清空（现有 `mutateSeq` 会重拉，未保存草稿可能丢——客户端已先校验，剩余失败属于边缘；本次不改 `mutateSeq`）。

## 8. 测试与验证

**Kotlin（`app/src/test/java/.../auth/TimeWindowTest.kt`）**

- 每天多段：周一 09–12、14–18；12:00 边界；14:00 边界；其它天关闭。
- `weekly:{}` = 全天；`weekly` + `days` 冲突；`weekly` 缺 `tz`；未知星期；坏时间；`start>=end`；重叠；重复；上限。
- 旧形态全部原测试通过；跨午夜、`days`、单边、`{}`、`days:[]` 不变。
- `canonical` 幂等、排序、空周省略；`describe` 分组。
- `from/until`：日期含端点、瞬时不含端点、混用拒绝（Kotlin 现有行为 + 新断言）。
- 运行：`./gradlew :app:testDebugUnitTest --tests 'id.harness.hcbridge.auth.TimeWindowTest'`（若任务名不同，按仓库现有 Gradle 任务）。

**Python（`deploy/nas/tests/test_policy.py`）**

- 同上 weekly 用例；`window_description`；`windows_allow` 列表交集仍成立。
- `until` 行为修正：瞬时端点拒绝、日期含整日、混用拒绝；更新旧断言。
- 未知键拒绝。
- 运行：`python3 -m unittest deploy.nas.tests.test_policy`（按仓库现有方式；也可跑完整 `deploy/nas/tests`）。

**管理端**

- `scripts/admin-ui-smoke.mjs`：两种状态形状都能渲染；给一个 token/oauth 加 weekly 窗口；坏窗口走修复模式；断言关键 `data-*` 与摘要。
- `scripts/admin-ui-e2e.mjs`（Playwright）：
  - 打开令牌抽屉 → 编辑 → 旧窗口转换为按天视图。
  - 输入一行、保存 → `token.window` 载荷是 weekly JSON。
  - 画布拖动创建一段 → 载荷含该段；拖端点改变起止。
  - 与已有时段重叠 → 不创建/不改变，显示错误。
  - 模式“不限时” → `window: null`。
  - 手机视口（如 390×844）下画布可见、横向拖拽生效、抽屉可纵向滚动。
- `scripts/check-admin-ui.sh`（静态 + 冒烟 + 生成物 + e2e）。
- 视觉验证：用 Playwright 截图（桌面/手机、浅色/深色），人工看过后存 `scratch/time-window/`；不只看断言。

**构建**

- `python3 scripts/build-admin-ui.py` 生成两端资源；`--check` 通过。
- Android 单元测试编译即覆盖 Kotlin；是否 `assembleDebug` 视本机工具链而定，若未跑要在报告里写明。

## 9. 文档

- `docs/superpowers/specs/2026-11-02-oauth-admin-design.md` §8.3：新格式、互斥、跨午夜限制、重叠、边界规则、旧形态兼容。
- `admin-ui/API.md`：`window` 形态说明与 UI 行为（NAS 与 App 都支持）。
- `OPERATIONS.md` 的 key/window 段落：补一句 weekly 与跨夜拆两天。
- `TimeWindow.kt` KDoc、`McpAdminActivity` 提示。
- 本设计、分析报告、实施计划。

## 10. 发布与公开仓

- Gitea：在 `main` 上提交（按任务分提交），推送 `origin`。
- GitHub 公开仓：临时 clone 到 `scratch/`，只拷贝本次改动的文件；保留公开版脱敏（`health.example.com`、`example-user/`）；公开版已有的差异文件逐处编辑，不整文件覆盖；在 `main` 上**追加提交**，不 rebase、不 force push。
- 公开版需要同步的文件：SPA（`admin-ui/*`）、`TimeWindow.kt`/测试、`policy.py`/测试、`admin-ui/API.md`、设计/分析/计划文档、smoke/e2e 脚本（保留其脱敏差异）。
- 验证：`git log -1`、`git status`、Gitee/GitHub 页面可读；公开仓不出现内网域名。

## 11. 风险

1. **两端漂移**：Kotlin 与 Python 的边界规则（尤其 `until`）必须同一批测试钉住；Python 行为修正是有意的，部署前要核现有数据。
2. **未知键放宽**：Python 以前忽略未知键；改成拒绝后，坏数据从“可能放宽”变“拒绝”，是安全方向，但要在部署说明里写清。
3. **手机拖拽 vs 滚动**：`touch-action: pan-y` 与 pointer capture 的实现细节要用真机/移动视口验证。
4. **抽屉空间**：7 天分组 + 画布在 560px/手机宽度内要可读；分组可折叠或滚动。
5. **旧窗口转换**：`days: []`、零长度等“永不”形态无法用 `weekly` 表达，必须走修复模式，不能静默改成全天。
6. **公开仓脱敏**：整文件覆盖会带出内网域名；必须逐处编辑并复核 diff。
7. **e2e 适配器状态**：适配器要能存/回读 weekly 窗口，否则保存后的重绘测不到。

## 12. 留给 builder 的决定

- CSS 具体数值、颜色深浅（用现有 token）。
- 摘要的截断阈值（建议 2 组/48 码点，参考实现）。
- 画布行高（建议 28–32px；粗指针 44px 可点区）。
- 快捷区默认时间（09:00–18:00）。
- 分组是否默认展开（建议全部展开；手机可折叠）。
- 提交拆分与提交信息（按仓库现有风格）。
- 测试命令的具体任务名以仓库为准。
