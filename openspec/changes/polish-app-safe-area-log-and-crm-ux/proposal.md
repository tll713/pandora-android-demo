# Proposal

## Why

在当前手机 App 端的实际使用中，存在四类影响阅读与操作体验的问题：
1. **顶部安全区下移回归与弹窗顶部遮挡**：近期未提交的 `MainActivity.java` 改动将原本基于 `status_bar_height + 8dp` 的安全区内边距替换为未包含挖孔屏（`displayCutout`）且额外留白缩减至 `4dp` 的 `WindowInsets` 监听，并直接作用在 `WebView` 上，导致页面整体上移、重新被状态栏/挖孔区遮挡；同时所有模态弹窗（`<dialog>`，包括「事件纪」及写日志、任务详情、消息、每日事项、日期选择等全部白框）在移动端高度较长时仅留极小顶部边距，存在顶部遮挡感。
2. **写日志界面信息冗余**：写日志弹窗顶部的绿色说明条（“已自动带入当天 X 项事项，可直接补充进展或删改 · 每人每天一篇，可补写或编辑最近三天”）占用首屏空间且无需反复解释；底部折叠区中的「自定义标题」与「日志标签」不在 PDR 验收范围内，仅「关联任务」属于 PDR 验收核心闭环（任务与日志双向关联跳转）。
3. **客户档案与业务记录列表点击热区过窄**：当前 `.crm-item` 仅第一行按钮（客户名/业务标题）可点击，点击摘要信息或板块空白区域无响应，不符合移动端卡片操作习惯。
4. **客户与业务筛选区视觉风格不统一**：CRM 搜索与筛选区使用裸露原生输入框与下拉框，与 App 内「任务列表」「我的日志」采用的白色圆角筛选卡片、带图标 `.search-field`、统一单箭头下拉框及底部统计/清除栏风格割裂。

## What Changes

- **修复并稳固 Android App 页面顶部下移与全站弹窗白框安全留白**：
  - 在 `MainActivity.java` 中改为通过外层 `FrameLayout` 容器承载 `WebView` 并应用系统安全区留白，合并 `WindowInsets.Type.systemBars() | displayCutout() | ime()`，同时以 `systemBarHeight("status_bar_height", 24dp)` 作为下限兜底并增加充足顶部呼吸留白（`10dp`），避免任何机型或 Android 15 edge-to-edge 场景下页面顶部被遮挡。
  - 在 `mobile.css` 中统一优化移动端所有 `<dialog>` 弹窗（覆盖事件纪、写日志、任务详情、消息中心、每日事项、日期选择器等全部白框）的顶部偏移与 `max-height`，确保弹窗整体略微下移、顶部留白舒适不压边。
- **精简写日志弹窗界面（保留 PDR 必测的关联任务）**：
  - 移除写日志/编辑日志表单顶部的 `.form-tip` 绿色提示条，保持自动带入当天事项至「今日完成」与编辑态「补入当日事项」功能不变。
  - 将底部折叠区精简为仅保留「关联任务（可选）」，移除「自定义标题」和「日志标签」表单控件；编辑历史日志时透传保留其原有 `title`（未改标题场景）与 `tagId`，确保历史数据与后端兼容。
- **优化客户档案与业务记录列表整块点击与统一筛选风格**：
  - 将 `.crm-item` 改造为整张卡片可点击（整块 button 或等效可访问交互卡片），点击任意位置均可打开对应客户档案或业务记录详情。
  - 重构客户档案与业务记录的搜索与筛选区结构和样式，全面对齐「任务列表 / 我的日志」的统一视觉规范（白色圆角筛选卡片、带 `⌕` 图标的 `.search-field`、统一单箭头圆角 `<select>` 与日期框、统一的底部数量与清除筛选栏），并保留所有既有筛选功能与 DOM 契约。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `app-and-web-ui-polish`: 补充 Android App 顶部安全区容器化下移与全站移动端 `<dialog>` 白框顶部留白规范。
- `worklog-and-calendar-consistency`: 精简写日志界面（移除 `.form-tip` 说明条、折叠区仅保留「关联任务（可选）」）并明确编辑历史日志时对原有 `tagId` / 标题的兼容保留行为。
- `crm-business-overview-and-filters`: 明确客户档案与业务记录列表项整块卡片可点击规范，以及 CRM 搜索筛选区与 App 全局筛选组件保持一致的视觉与布局要求。

## Impact

- **Android 壳工程**：`pandora-app/android/src/com/pandora/demo/MainActivity.java`。
- **App 前端**：`pandora-app/src/app.js`、`pandora-app/src/crm.js`、`pandora-app/src/mobile.css`。
- **自动化测试**：更新并补充 `pandora-app/tests/directory.ui.mjs`、`pandora-app/tests/crm.ui.mjs`、`pandora-app/tests/ui.layout.smoke.mjs`（以及 Android 资源校验 `pandora-app/tests/android-assets.mjs`），验证顶部留白、弹窗下移、写日志精简表单、CRM 整卡点击与统一筛选体验。
