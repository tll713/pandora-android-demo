# Design

## Context

本次优化聚焦手机 App 端（Android 壳工程 + 前端 UI）的四项高频体验问题：
1. **Android 顶部安全区回归**：当前工作区未提交的 `MainActivity.java` 改动移除了原有的 `systemBarHeight("status_bar_height", 24 * density) + 8 * density`，改用直接挂在 `WebView` 上的 `OnApplyWindowInsetsListener` 且只读取 `systemBars() | ime()`（漏掉挖孔屏 `displayCutout()`）并把额外顶部留白缩减到 `4dp`。同时，直接对 `WebView` 调用 `setPadding` 在部分 Android 15/Chromium WebView 机型上无法可靠偏移 Web 视口与 top-layer `<dialog>`。
2. **全站弹窗白框（`<dialog>`）顶部偏高**：`mobile.css` 中移动端 `dialog` 仅设置 `max-height: calc(100dvh - 32px)`，配合原生 `margin: auto` 在内容较长时顶边仅距视口 `16px`，事件纪、写日志、消息、每日事项等白框都会显得贴顶甚至受遮挡。
3. **写日志弹窗冗余信息**：`app.js` 中写日志弹窗顶部有绿色 `.form-tip` 说明条；底部 `<details>` 包含「自定义标题、关联任务与标签（可选）」。对照《潘多拉智能掌上工作系统 PDR 需求评审稿》，「关联任务」是中期验收必测项（任务与日志互相跳转），而「自定义标题」与「日志标签」不在 PDR 要求范围内。
4. **CRM 列表点击热区与筛选区风格**：`crm.js` 中 `item()` 仅把首行标题渲染成 `<button class="crm-item-button">`，徽章和 `<p>` 摘要行均在按钮外；搜索框和 `.crm-filters` 使用裸露原生控件，与「任务列表（`.task-filter-bar`）」「我的日志（`.log-filter`）」的白色圆角卡片、`.search-field`、自定义单箭头 `<select>` 风格不一致。

## Goals / Non-Goals

**Goals:**
- 通过外层 `FrameLayout` 容器稳固 Android 端页面顶部与底部安全区下移，兼容 Android 15 edge-to-edge、刘海/挖孔屏与软键盘。
- 统一所有移动端 `<dialog>` 白框的顶部下移留白与滚动高度限制（涵盖事件纪及全部其他弹窗）。
- 精简写日志界面：移除 `.form-tip` 绿色提示条，折叠区仅保留「关联任务（可选）」，并在编辑历史日志时无损保留原有的 `title` 与 `tagId`。
- 客户档案与业务记录列表项改为整张卡片可点击；筛选区与搜索框对齐 App 内统一组件风格，同时保持所有既有筛选功能和测试选择器兼容。

**Non-Goals:**
- 不修改后端 API 路由、权限边界或数据库表结构（`log.title`、`log.tagId` 字段在后端与历史详情展示中保持向后兼容）。
- 不改动 Web 管理端（`web-admin/`）的页面布局。
- 不改变每日事项自动带入「今日完成」文本框的业务逻辑。

## Decisions

### 1. Android 顶部安全区：外层 `FrameLayout` 容器 + `systemBars | displayCutout | ime` + `status_bar_height` 下限兜底
- **做法**：在 `pandora-app/android/src/com/pandora/demo/MainActivity.java` 中创建一个 `FrameLayout` 根容器（背景色与页面底色 `Color.rgb(247, 249, 246)` 一致），将 `WebView` 以 `MATCH_PARENT` 放入容器内。
- 将 `OnApplyWindowInsetsListener` 绑定在外层容器上：
  - API 30+ 读取 `WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime()`；
  - 恢复 `systemBarHeight("status_bar_height", Math.round(24 * density))` 辅助方法作为顶部安全区下限：`topInset = Math.max(bars.top, statusBarHeight) + Math.round(10 * density)`；
  - 底部 `bottomInset = bars.bottom + Math.round(4 * density)`；
  - 在 `onCreate` 首次布局前也先赋予基于 `status_bar_height + 10dp` 的初始顶部 padding，防止首帧闪烁上移。
- **理由**：给父容器 `FrameLayout` 设置 padding 会真实收缩并下移 `WebView` 的窗口边界，Web 视口（`100dvh`）和 HTML top-layer `<dialog>` 都会自动落在安全区下方，彻底规避 `WebView.setPadding` 在部分机型失效的问题。

### 2. 全站移动端 `<dialog>` 白框统一下移
- **做法**：在 `pandora-app/src/mobile.css` 的 `@media (max-width: 780px)` 规则中，统一为 `dialog`、`dialog.todo-dialog`、`dialog.date-picker`、`dialog[data-messages="list"]`、`dialog.request-dialog--review` 设置顶部下移留白：
  - 定义 `--dialog-top-offset: max(36px, calc(env(safe-area-inset-top) + 24px));` 与 `--dialog-bottom-offset: max(20px, calc(env(safe-area-inset-bottom) + 12px));`；
  - 移动端 `dialog` 使用 `inset-block: var(--dialog-top-offset) var(--dialog-bottom-offset)` 划出可用区域，配合 `margin-block: auto` 与 `max-height`。长弹窗在区域内滚动，短弹窗在区域内居中。
  - 每日事项与日期选择器使用相同的边距规则，每日事项保留自身的 `750px` 高度上限。

### 3. 写日志界面精简与历史数据无损兼容
- **做法**：在 `pandora-app/src/app.js` 的 `logForm()` 中：
  - 删除 `<p class="form-tip">${tip}</p>` 及仅用于拼装该提示文案的变量；保留 `autoTodos` 自动预填「今日完成」与编辑时的 `补入当日事项` 按钮。
  - 将 `<details><summary>自定义标题、关联任务与标签（可选）</summary>...</details>` 精简为：
    - `<details><summary>关联任务（可选）</summary>${taskOptions}</details>`（若编辑已有日志时本来就关联了任务，可加上 `open` 或保持折叠但已选中）。
  - 删除 `自定义标题` 输入框与 `日志标签` 下拉框；但当编辑已有日志（`l` 存在）时，通过隐藏字段 `<input type="hidden" name="title" value="${esc(l.title || '')}">` 与 `<input type="hidden" name="tagId" value="${esc(l.tagId || '')}">` 透传原值（新建时不传，后端自动按日期生成标题且无标签）。
  - 任务详情从当前已加载的日志中展示有权查看的关联日志。新保存的近期日志会随工作区刷新出现，可从任务详情点回该日志。
- **理由**：既完全精简前端界面、消除多余字段干扰，又 100% 满足 PDR 验收的“日志关联任务、互相跳转”及既有规范中“编辑历史日志不丢失原有标签与标题快照”的要求。

### 4. 客户档案 / 业务记录整块卡片可点击 + 筛选区风格统一
- **整卡可点击（`pandora-app/src/crm.js` + `pandora-app/src/mobile.css`）**：
  - 将 `item(id, label, note, action, badgeHtml='')` 改为整块 `<button type="button" class="crm-item crm-item-card" data-action="crm-${action}" data-id="${esc(id)}">`（内部包含标题行 `.crm-item-head`（标题 + `badgeHtml`）与摘要行 `<span class="crm-item-note">`）。
  - 因为内部不含嵌套按钮，整张卡片本身就是原生 `<button>`，天然支持整块点击、触控高亮、键盘 Tab/Enter/Space 触发与屏幕阅读器语义，视觉上采用与 App 其余卡片一致的白色圆角边框卡片（`border: 1px solid var(--line); border-radius: 12px; background: #fff; padding: 12px 14px;`），点击/悬浮有轻量反馈。
- **筛选区风格统一（`pandora-app/src/crm.js` + `pandora-app/src/mobile.css`）**：
  - 将搜索框与 `.crm-filters` 合并放入统一的白色圆角筛选卡片 `.crm-filter-card`（视觉对齐 `.log-filter`：`background: #fff; border: 1px solid var(--line); border-radius: 12px; padding: 14px;`）。
  - 搜索框改为统一 `.search-field` 结构（`<label class="search-field"><span aria-hidden="true">⌕</span><input type="search" data-crm-query ...></label>`）。
  - 下拉框（`customerType`、`customerTier`、`businessKind`、`businessStatus`）与日期框（`dateFrom`、`dateTo`）统一采用 `min-height: 42px`、圆角 `10px`、`border: 1px solid #dbe4dc`、`background-color: #fbfcfa`，且 `<select>` 复用与 `.task-search select` 相同的 `appearance: none` + 单自定义 SVG 箭头样式。
  - 复选框「仅看 30 天内到期会员」改为清晰的胶囊切换样式或整洁标签行；筛选卡片底部使用 `.crm-filter-summary`（对齐 `.log-filter-summary`）左侧展示筛选状态/记录数、右侧展示 `清除筛选` 按钮（保留 `data-crm-reset-filters`、`data-crm-filters`、`[name=...]` 等既有选择器以保证自动化测试与行为兼容）。

## Risks / Trade-offs

- **不同 Android 机型状态栏高度差异**：部分全面屏手势机型在首帧 `onCreate` 时 `WindowInsets` 尚未派发完毕。通过 `FrameLayout` 初始值先按 `status_bar_height + 10dp` 兜底、收到 `WindowInsets` 后取 `Math.max(bars.top, status_bar_height) + 10dp` 动态更新，可兼顾首帧稳定与挖孔屏/软键盘动态变化。
- **现有 UI 测试断言变更**：`pandora-app/tests/directory.ui.mjs` 第 117 行断言了 `.form-tip` 文本（`/已自动带入当天 1 项事项/`）。实施时需同步更新该断言，改为验证 `.form-tip` 不再渲染且 `[name=content]` 仍自动带入当天事项，并补充验证写日志表单仅保留「关联任务（可选）」。
