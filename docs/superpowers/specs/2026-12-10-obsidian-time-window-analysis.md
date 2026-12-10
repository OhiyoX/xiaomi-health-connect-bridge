# obsidian admin「分时授权」逻辑与交互分析

> 目的：为 hc-bridge 管理端实现可视化分时授权提供参考基准。本文只描述 **obsidian-mcp-server 当前代码**（`cc0ebb00`，2026-12-10）里已经实现的逻辑与交互，并逐项对照 hc-bridge 的现状。本文不是 hc-bridge 的设计稿，也不替代设计评审。
>
> 读法：第 1–3 章是后端语义，第 4–6 章是管理端与拖拽交互，第 7 章是测试，第 8–9 章是与 hc-bridge 的差异和可复用点。

## 0. 证据与范围

**参考仓库**：`/workspace/projects/obsidian-mcp-server/repo` @ `cc0ebb00`。

已完整阅读的文件：

| 文件 | 行数 | 作用 |
| --- | ---: | --- |
| `app/src/authorization/schema.js` | 496 | 当前授权约束的文档结构；`schedule` 的校验（第 248–307 行） |
| `app/src/access-policy/schema.js` | 304 | 旧 access-policy 文档结构；同一套 `weekly` 规则（第 129–181 行） |
| `app/src/access-policy/time.js` | 269 | 时间判定：时区、日期区间、每周区间、DST、下一次开窗 |
| `app/src/authorization/evaluate.js` | 400+ | 授权决策：约束匹配、窗口外 `suspend` / `revoke`、豁免面 |
| `app/src/admin/pages/authz-constraints.js` | 349 | 定时授权列表页、只读抽屉、当前判定 |
| `app/src/admin/pages/authz-constraints-editor.js` | 339 | 整页编辑器：主体、能力、时间窗、预览 |
| `app/src/admin/assets/admin-feature-authz.js` | 371 | 编辑器的客户端增强：拖拽、缩放、快捷键、搜索 |
| `app/src/admin/pages/authz-window.js` | 102 | “现在是否在窗内”、7×24 时间轴、当前时间标签 |
| `app/src/admin/access-policy-window-presentation.js` | 420 | 窗口摘要、按天视图、无法解析的显式表达 |
| `app/src/admin/window-form.js` | 133 | 表单字段 ↔ `weekly` / `dateRanges`；`datetime-local` → 绝对时刻 |
| `app/src/admin/routes/authz.js` | 400+ | 表单解码、草稿回填、保存路由 |
| `app/src/admin/assets/proto-css.js` / `ssr-css.js` | — | 时间轴与编辑器布局（`.tl`、`.w`、`.h`、`.schedule-*`） |
| `app/src/i18n/admin/zh-CN.policy.js`、`en.policy.js` | — | 编辑器微文案（中英各一套） |
| `app/test/access-policy-schema.test.js`、`access-policy-time.test.js`、`admin-access-policy-window-presentation.test.js`、`admin-authz-constraints-page.test.js` | — | 结构、时间、展示、页面 HTML 的自动化测试 |

**未验证**：真实触屏上的拖拽手感；生产数据是否已有重叠区间；Safari/iOS 的 `Intl` / pointer 行为。本文只对代码负责。

---

## 1. 结论摘要

1. **模型是“按天多段”，不是“一条窗口”**：`weekly = { mon: [["09:00","12:00"], ["14:00","18:00"]], … }`，每天一个区间数组；每天可有任意多段（上限全周 64 段）。
2. **区间不得跨午夜**：schema 明确拒绝 `start >= end`，提示“分两天添加跨午夜的时段”。跨夜 = 前一天 22:00–24:00 + 后一天 00:00–06:00 两段。
3. **`24:00` 只能作结束边界**；开始只允许 `00:00`–`23:59`。全天写作 `["00:00","24:00"]`。
4. **每周网格与日期范围是“缺席 = 不限制”**：`weekly = {}` 表示每天全天；一旦网格里有一天有时段，没列出的日子就是**关闭**，不是全天。这个“未设置”与“该日为空”的区别被展示模型显式区分。
5. **绝对起止是瞬时**：`startsAt` / `expiresAt` 存 UTC ISO；判定 `startsAt <= now < expiresAt`。日期范围是**窗口时区的本地日历日，含两端**。
6. **判定失败关闭**：无法解析的窗口绝不显示成“允许”；`policyNowState()` 返回三态 `true / false / null`，`null` 显示“无法判定”。
7. **授权按“匹配到的约束”逐条判断**：任一条 `suspend` 窗口关闭即拒绝该操作（OAuth 生命周期面例外）；`revoke` 窗口关闭直接撤销主体。管理员操作和公开页面不在时间面内。
8. **可视化分两层**：拖拽画布负责“画/改”，按天手填行负责“精确输入”；两者共用同一份 DOM 行数据，画布永远从行重绘。
9. **重叠只在 UI 层拒绝**：新增时段若与当天已有时段相交，静默放弃；拖端点时向邻居夹紧、最短 15 分钟。**schema 不拒绝已存在数据里的重叠**（导入的旧策略可能重叠）。
10. **为触屏做了取舍**：编辑器不在触屏上开启拖拽画线，改为“轻点日期跳到手填行 + 批量添加按钮”；指针精细时才有画线提示，触屏时换成另一句提示。

---

## 2. 数据模型与结构校验

### 2.1 两套文档，共享同一个窗口形状

- 当前页面 `/admin/auth/authz` 读写的是**授权约束文档**（`authorization/schema.js`）：每条约束 `{id, label, enabled, subjects, mode, selector, schedule, createdAt, updatedAt}`，`schedule` 固定 5 个键：`timezone`, `weekly`, `dateRanges`, `startsAt`, `expiresAt`（`SCHEDULE_KEYS`，第 66 行）。
- 旧的 access-policy 文档把同样 5 个字段放在策略顶层，字段名与语法一致。展示层用 `windowOf(constraint)` 把 `constraint.schedule` 拍平成 `{timezone, weekly, dateRanges, startsAt, expiresAt}`，同一份展示模型服务两种文档（`authz-constraints.js:27`）。
- **未知键拒绝**：约束文档和 schedule 都做 `assertShape`；旧策略也做 `rejectUnknownKeys`。这与 hc-bridge 的 Kotlin `TimeWindow` 一致，都是“拼错一个键 = 坏数据”，不能静默放宽。

### 2.2 `weekly`

```json
{
  "mon": [["09:00", "12:00"], ["14:00", "18:00"]],
  "sat": [["10:00", "15:00"]]
}
```

规则（`authorization/schema.js:248`，`access-policy/schema.js:129`）：

- 键只能是 `mon`…`sun`；未知星期 = 文档非法。
- 值必须是 `[start, end]` 两元数组；`start` 匹配 `^([01]\d|2[0-3]):[0-5]\d$`，`end` 额外允许 `24:00`。
- **`start < end` 是硬规则**（按字符串比较；定长 `HH:MM` 下成立），不允许跨午夜，也不允许零长度。
- 每天数组内按开始时间排序；重复区间不去重（schema 保留原样）。
- 空数组的日子会被丢掉，`weekly` 最终只保留非空日子。
- 全周上限 64 段（`AUTHORIZATION_LIMITS.weeklyIntervals`）。

### 2.3 `dateRanges`

- `[{from:"2026-11-01", to:"2026-11-30"}]`，`YYYY-MM-DD`，**含两端**，`from <= to`。
- 最多 64 条；顺序与重复在 schema 里保留，展示层会排序去重。
- 一条都没有 = 不限制日期。

### 2.4 `startsAt` / `expiresAt`

- 任意可被 `Date.parse` 解析的 ISO 时刻 → 规范化成 UTC ISO 字符串。
- `startsAt <= now < expiresAt`：开始含、截止不含。
- 两者都有时 `startsAt < expiresAt`，否则文档非法。
- 旧策略 schema 还要求“至少一个时间约束”（weekly/dateRanges/startsAt/expiresAt 不能全空）；当前授权约束的 schedule 允许全空（= 永不因窗口拒绝）。

### 2.5 时区

- `timezone` 必填、必须是 `Intl` 能识别的 IANA 名，长度上限 80；没有“跟随设备”的缺省。
- 判定与展示都用这个时区；绝对时刻用瞬时比较，不受它影响。

### 2.6 标准化产物（canonical）

- 星期键固定顺序输出，区间按开始时间排序，日期范围按 `from` 排序。
- 规范化是存储前做的，因此页面读到的永远是稳定形状；但 schema **不合并相邻区间、不消除重叠**。

---

## 3. 时间判定语义

### 3.1 判定顺序

`evaluatePolicySchedule(policy, nowMs)`（`time.js:161`）：

1. `startsAt`：早于它 → `not_started`。
2. `expiresAt`：不早于它 → `expired`。
3. 本地日期（窗口时区）不落在任何 `dateRanges` 内 → `date_out_of_range`。
4. 若存在周网格（至少一天有区间），看本地星期的区间：`start <= HH:MM < end`；不在任何一段 → `outside_weekly`。
5. 否则允许。

**关键点**：周网格为空 = 不限制；有网格但当天无区间 = 当天全天关闭。两者在展示层分别是“未设置周约束”和“该日无生效时段”，不可混用。

### 3.2 本地时间与 DST

- 瞬时 → 本地：`Intl.DateTimeFormat(..., { hourCycle:"h23", weekday:"short" })`。
- 本地墙上时间 → 瞬时：冻结的解析器（`resolveLocal`，`time.js:112`）：先猜、回代校验，再处理夏令时边界；重复的墙上时间取**较早**的瞬时，不存在的墙上时间取**间隙结束**。绝不把时区换成固定 UTC 偏移。
- `24:00` 只在区间结束位置表示“次日 00:00”。

### 3.3 下一次开窗 / 下一次变化

- `nextTransition(policy, fromMs)` 返回 `{nextChangeAt, nextAllowedAt}`，给授权拒绝结果带上“下一次允许时间”，也方便页面/客户端解释。
- 查找有 366 天上限与 512 步上限，避免病态数据下的无限循环。

### 3.4 损坏数据的处理

- 结构校验在写入时完成；判定侧对无法读取的 schedule 视为 `broken` → 拒绝（fail closed）。
- 展示侧（`presentAccessPolicyWindow`）对原始/未校验输入也做容错解析：哪个字段坏了就标哪个，摘要显示“无法解析时间窗口”，绝不当成“全天/不限”。

---

## 4. 授权决策里的位置

`authorization/evaluate.js`：

- 一条约束只有在 `enabled === true`、主体命中、`selector.anyOf` 的某个分支命中面/能力/目标时才参与。
- **`suspend`**：窗口外拒绝该操作（`OUTSIDE_WINDOW`），并带上 `nextAllowedAt`；`surfaces` 含 `oauth` 的操作不因 suspend 拒绝（OAuth 生命周期单独处理）。
- **`revoke`**：窗口外直接按主体撤销（第 366 行起），优先于能力判断。
- 管理员会话操作、公开授权页、`session_bootstrap` 等不在时间面内；`vault_select` 受窗口约束。
- 多条约束：匹配到的 suspend 约束里，**任意一条**窗口关闭就拒绝；revoke 优先。
- 总开关 `timeConstraintsEnabled` 关闭时，所有窗口不生效；页面有醒目横幅。

对照 hc-bridge：四层窗口是**交集**（用户、客户端、令牌/静态 key 的窗口都要通过），没有“按主体匹配的约束列表”，也没有 suspend/revoke 两种模式。这一点在 hc-bridge 里更简单，不能直接照搬 obsidian 的约束模型。

---

## 5. 管理端：列表、抽屉、编辑器

### 5.1 列表页

- 列：约束 / 状态 / 主体 / Vault 范围 / 能力 / **允许时间窗口**。
- 时间窗口列 = 摘要文本 + 标记（另有日期范围/开始/截止）+ **当前判定**（允许 / 受限 / 无法判定，颜色区分）。
- 行上有启停按钮（带方向色）和 ⋯ 菜单；启停是真实 POST，带 `expectedRevision` 做 compare-and-swap。
- 页面顶部有“哪个后端在做决定”的横幅：`enforce` 才是这些约束生效；`legacy` / `shadow` 时窗口只是记录。
- 移动端同一份数据渲染卡片列表。

### 5.2 只读抽屉

- 基本信息、主体、能力/范围、**时间窗**：摘要、标记、7×24 时间轴、当前判定（时间标签 + 时区 + 原因）。
- 底部：关闭、编辑、停用/启用、删除。

### 5.3 编辑页（整页，不是抽屉）

结构从上到下：

1. 基本信息：名称、启用、**窗口外处理方式**（暂停 / 撤销）。
2. Vault 范围：全部 / 指定。
3. 主体：可搜索、按类型筛选的复选列表；已消失的主体有危险标记。
4. 能力：分组的操作复选表；可搜索、全选组；已选操作可移除。
5. **时间窗**：
   - 时区下拉；
   - 快捷区：`09:00 – 18:00` 两个下拉 + “添加到工作日 / 周末 / 每天”；
   - **编辑中的每周时段**（拖拽画布）；
   - 按天手填行（周一到周日，每天多行 `HH:MM – HH:MM`，可加/删）；
   - 日期限制（可折叠）：`startsAt` / `expiresAt` 的 `datetime-local`、日期范围行。
6. 右侧预览卡：**已保存规则**的摘要、7 天时间轴、当前是否在窗内、判定时间、时区；草稿有改动时显示“有未保存的改动”，但预览仍显示已保存值。
7. 固定底栏：保存 / 取消；删除在底栏的弹出层里，带二次说明。

> 注意：预览不预演草稿。这是有意的——预览由服务端按已保存 schedule 计算，避免页面自己算一套。hc-bridge 没有服务端渲染，若要“当前是否在窗内”只能浏览器算；这是差异点，见 §9。

---

## 6. 交互实现细节

### 6.1 先手填、后增强（progressive enhancement）

- 服务端先输出所有按天行（每天至少一行空行 + 隐藏的“添加”按钮）；时间轴容器 `hidden`。
- 客户端 `enhanceSchedule()` 才：移除备用空行、显示加/删按钮、建立行索引、接上快捷键；`enhanceTimeline()` 才显示画布。
- **没有 JS 时，按天手填行仍然可以提交**；画布和批量按钮不出现。这保证了表单在脚本失败时仍可用。

### 6.2 手填行

- 字段名 `w_<day>_from_<index>` / `w_<day>_to_<index>`；日期范围是 `range_from_<index>` / `range_to_<index>`。
- 输入框是文本 `HH:MM`，不是 `type=time`：允许 `24:00` 作结束，也便于统一格式。
- `change` 时自动补零：`9:00` / `900` / `1800` → `09:00` / `09:00` / `18:00`；非法值不动，交给服务端拒绝。
- 删除行后焦点落到下一行（或“添加”按钮）。
- 快捷键批量添加：先校验起止（结束必须晚于开始），再把同一区间加到目标天；已有时段保留；**重叠的当天会被 `addInterval` 拒绝，但其它天仍会添加**；焦点落到第一个真正加上的行。

### 6.3 拖拽画布

- 7 行（周一…周日），每行一条 24 小时轨道；轨道左侧 28px 是日名；顶部/底部有 `00 06 12 18 24` 刻度。
- **画**：在空白处按下指针 → 预览绿色色块（带 `HH:MM–HH:MM` 文本）→ 移动 → 松开时创建。按 15 分钟对齐：`round((x - left) / width * 96) * 15`。
- **改**：已有色条两端各有一个 8px 的抓手，`ew-resize`；拖动端点按 15 分钟步进，且：
  - 不与**当天**其它区间重叠；
  - 最短 15 分钟；
  - `end` 可以到 `24:00`。
- **不许重叠**：`addInterval` 检查 `from < existing.end && to > existing.start`，命中就放弃（不裁剪、不提示）；重复区间同样放弃。
- **点**：点色条 → 焦点跳到该区间的开始输入框；点空白日行 → 焦点到当天第一行或“添加”按钮。
- 拖拽结束后**吞掉紧随其后的 click**，避免松手又触发“跳到编辑”。
- 触屏：`pointerType === "touch"` 不开画线；文案换成“轻点日期编辑当天，或用按钮批量添加”。指针精度为粗时，时间轴行与按钮的**可点区域**增高到 44px（文本行本身仍按 `--authz-row` 34px 排版）。
- 画布只在有 JS 时出现；没有 JS 不影响手填。

### 6.4 画布与行数据的同步

- 行是唯一数据源。任何 `input`/`change` 都触发 `sync()`：读每行两个输入框 → 重画所有色条、`aria-label`、`title`。
- `<span class="w">` 的 `left/width` 直接按分钟百分比定位；`data-name` 记录开始字段名，缩放时据此找到同行的结束字段。
- 整周为空时画布显示“全天”的整条，而不是空白；有任一时段后，空的日子显示“无时段”。
- 今天是周几由服务端渲染时给定（列表/抽屉的时间轴有当前时刻竖线）；编辑器的草稿时间轴没有“现在”竖线。

### 6.5 服务端表单解码

`window-form.js` / `routes/authz.js:87`：

- 结构化字段与旧文本语法都接受（`mon 09:00-18:00` 每行）。
- `datetime-local` 按**窗口时区**解释成绝对时刻；解析器迭代三次校准，失败就原样交给 schema 报错。
- 保存失败时路由用 `withDraft` 把用户填的草稿重新渲染，输入不丢——比“报错回到空白”好。
- 服务端是唯一校验者；客户端只做交互便利，不拥有规则。

### 6.6 展示与文案

- 摘要把“星期集合 + 同一组区间”合并：`工作日 09:00–18:00`、`周末 10:00–16:00`、`每天 00:00–24:00`。
- 超过 2 组或 48 个码点 → `自定义 · N 个时段`，避免摘要撑破列宽。
- 日期范围/开始/截止永远以标记出现，不塞进摘要正文。
- “每天 00:00–24:00”不等于“永久有效”或“当前允许”，页面上有固定免责句。
- 中英双语；hc-bridge 目前只有中文。

### 6.7 无障碍与可测性

- 每个输入有 `aria-label`（“周一 开始”等）；每天的时间轴链接带 `aria-label="周一 · 09:00–18:00"`，读屏能读出当天窗口。
- 按钮有可读名称；删除按钮有“移除此行”。
- 拖拽是增强：所有操作都能通过手填行完成（键盘可达）。
- 页面带 `data-*` 钩子（`data-schedule-rows`、`data-timeline-day`、`data-draft-timeline`），测试和客户端增强都依赖这些契约。
- 页面测试断言“无内联事件处理器”（`on*=` 为空），符合 CSP。

---

## 7. 测试与证据

- `app/test/access-policy-schema.test.js`：星期键、`start < end`、`24:00`、日期范围、绝对时刻、未知键、上限、canonical。
- `app/test/access-policy-time.test.js`：同日/跨日边界、日期范围、绝对起止、时区、DST（重复/缺失墙上时间）、次日开窗。
- `app/test/admin-access-policy-window-presentation.test.js`：摘要矩阵（无周约束、工作日、周末、每天全天、多段、重复/乱序、可读性预算、日期/边界标记、不可解析数据、原型链键）。
- `app/test/admin-authz-constraints-page.test.js`：列表/抽屉/编辑页 HTML、无内联事件、启停方向色、总开关、草稿回填；**没有**对拖拽 JS 的自动化测试。
- 拖拽逻辑（`admin-feature-authz.js`）在参考仓库里没有 DOM/浏览器测试；它依赖人工浏览器验收。

对 hc-bridge 的含义：拖拽必须在自己的 e2e（Playwright）里覆盖，不能只靠“看代码正确”。

---

## 8. 与 hc-bridge 的差异

| 维度 | obsidian（参考） | hc-bridge（现状） |
| --- | --- | --- |
| 窗口数量 | 每条约束一个窗口；每天可多段 | 每层一个窗口：`{tz, days, start, end, from, until}`；只有一段 |
| 存储 | `weekly` 映射（天 → 区间数组） | SQLite JSON 列；Kotlin `TimeWindow` / Python `_window` 解析 |
| 跨午夜 | **禁止**；跨夜拆两天 | **支持**；`days` 指开始日 |
| 全天 | `["00:00","24:00"]` | `{}` 或 `00:00–00:00`；`start`/`end` 可省略（单边开放） |
| 星期 | 每天独立 | `days` 一个集合，所有天共享同一时段 |
| 时区 | 必填 IANA | 可选；缺省用调用方/设备时区 |
| 绝对起止 | 只接受瞬时（UTC ISO），`startsAt < expiresAt` | 日期（本地日）或瞬时；**Kotlin** 拒绝两种混用、`until` 日含整日、`until` 瞬时不含端点；**Python** 两种都能解析、不拒绝混用、`until` 比较用 `>`（端点含）。两端目前不一致，见 §9.3 |
| 未知键 | 拒绝 | Kotlin 拒绝；**Python 目前忽略**（需改） |
| 重叠 | schema 不拒绝；UI 拒绝新建/夹紧缩放 | 目前不存在（单段）；新多段需要定义 |
| 判定 | 约束匹配 + 模式（暂停/撤销）；多层取任意拒绝 | 四层取交集；任一层窗外即拒绝；admin 豁免 |
| 展示 | 服务端渲染 + 独立 feature JS | 单页字符串渲染 + 委托事件；无服务端渲染 |
| 编辑器容器 | 整页 + 右侧预览 + 固定底栏 | 抽屉（560px；手机底部 92dvh） |
| 当前判定 | 服务端算，三态 | 需浏览器算（无服务端渲染） |
| 语言 | 中英 i18n | 仅中文 |
| 表单提交 | 表单 POST + 服务端回填草稿 | JSON → `AdminAPI.act()`；失败 toast，抽屉重载后回到已保存值 |
| 测试 | schema/time/展示/页面 HTML；拖拽无自动化 | Node 冒烟 + Playwright e2e + Kotlin 单测 + Python 单测 |

---

## 9. 对 hc-bridge 的可复用点与不可直接复用点

### 9.1 可直接复用（改写成 hc-bridge 的写法）

1. **两区结构**：拖拽画布 + 按天手填行；画布从行数据重绘，不另存状态。
2. **15 分钟吸附、最短 15 分钟、端点夹紧到邻居**；新增时拒绝重叠与重复。
3. **点击色条跳到可编辑输入框**；拖拽结束吞掉 click。
4. **输入自动补零**（`9:00` / `900` → `09:00`）与批量添加（工作日/周末/每天）。
5. **空周 = 全天**、有周网格后空天 = 关闭的文案区分；摘要合并同表达式的天，预算截断。
6. **无 JS 时手填仍可用**；画布/批量按钮后出。
7. **无障碍**：每行输入有可读标签；每天色条有当天摘要；粗指针增大目标。
8. **失败不静默**：无法解析就显示“无法解析时间窗口”，绝不显示“允许”。
9. **时钟与判定分开**：判定函数给定 `now`，便于测试与“下一次开窗”。

### 9.2 不能照搬

1. **`weekly` 存储**：hc-bridge 已有 `days + start/end` 协议与两端判定；是否改成 `slots`/`weekly` 要单独决定（见下一轮方案评审）。
2. **禁止跨午夜**：hc-bridge spec §8.3 明确支持跨午夜；多段协议必须保留它，并定义 `days` 指开始日。
3. **触屏不画线**：业主明确要拖拽；hc-bridge 应在手机上让画布可拖（例如 `touch-action: pan-y`，横向拖画、纵向滚动），不能只留手填。
4. **整页 + 服务端预览**：hc-bridge 是抽屉 + 静态 SPA；“当前是否在窗内”只能浏览器按 `Intl` 算，或干脆不显示。
5. **约束模型（主体/能力/模式/总开关）**：hc-bridge 的窗口挂在用户/客户端/令牌/key 四层上，没有这些字段；不要把 obsidian 的授权模型带进来。
6. **`weekly` 的空日语义**：hc-bridge 的 `days` 集合语义不同（未列出的天 = 不匹配），映射时不能混。

### 9.3 已知风险（实现前必须处理）

1. **协议扩展的“旧读者放宽”风险**：NAS 的 `policy.py` 目前忽略未知键；如果新窗口用新键而 NAS 未更新，旧 NAS 会把窗口读成“全天”。新格式上线必须让 NAS 与 App 同步更新，或让新键在旧读者里变成“坏数据”（Kotlin 已如此，Python 需要改成拒绝未知键）。
2. **重叠的判定单位**：多段 + 跨午夜 + 星期集合时，“重叠”不能只按同一天比较；要按整周分钟掩码检查（含跨午夜落到次日）。
3. **绝对起止的两种写法**：日期（本地日）与瞬时不能混用；可视化输入若统一用 `datetime-local`，要像参考那样按窗口时区换算并保留原语义。
4. **抽屉内滚动 vs 拖拽**：手机抽屉本身要滚动；画布必须区分横向拖拽（画）与纵向手势（滚）。
5. **保存后的 canonical 回显**：hc-bridge 写操作成功后重拉 state；抽屉会重建。未保存的草稿不应因为一次失败而丢（要么前端先校验，要么保留草稿）。
6. **重叠数据的迁移**：现有数据都是单段，理论上无重叠；但一旦允许导入/手写 JSON，schema 层也要拒绝重叠（参考实现没做，hc-bridge 应做）。
7. **两端判定已有的不一致**：`until` 的端点与“日期 vs 瞬时”混用，Kotlin 与 Python 现在不同（见 §8 表）。多段协议落地时要把这两条一起定死并补测试；否则同一份窗口在手机与 NAS 上会有不同结果。

---

## 10. 待确认 / 未证实

- obsidian 生产库中是否已存在重叠的 `weekly`（schema 允许，UI 只挡新建）。
- 参考实现的拖拽在真实触屏上的表现（代码明确跳过 touch，未实测）。
- `datetime-local` 在 Android WebView 的取值格式与桌面 Chromium 是否完全一致（hc-bridge 若采用，需要 e2e 覆盖）。
- hc-bridge 的 NAS 侧是否已有任何非 `null` 的窗口数据（需要部署侧查库确认；本次未连接生产）。
