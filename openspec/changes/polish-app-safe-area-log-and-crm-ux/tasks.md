# Tasks

## 1. Android 顶部安全区与全站弹窗白框下移优化

- [x] 1.1 修改 `pandora-app/android/src/com/pandora/demo/MainActivity.java`：使用外层 `FrameLayout` 容器承载 `WebView`，恢复 `systemBarHeight("status_bar_height", ...)` 兜底辅助方法，并在 `OnApplyWindowInsetsListener` 中合并 `WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime()`，确保顶部留白不低于 `Math.max(bars.top, statusBarHeight) + 10dp`、底部留白 `bars.bottom + 4dp`
- [x] 1.2 修改 `pandora-app/src/mobile.css`：在移动端视口下统一为所有 `<dialog>` 弹窗（包括事件纪、写日志、任务详情、消息中心、每日事项 `dialog.todo-dialog`、日期选择器 `dialog.date-picker` 与审核弹窗 `dialog.request-dialog--review`）增加舒适的顶部安全偏移与 `max-height` 约束，确保弹窗白框整体下移不贴顶、不被遮挡

## 2. 写日志界面精简与历史数据兼容

- [x] 2.1 修改 `pandora-app/src/app.js` 的 `logForm()`：移除顶部 `.form-tip` 绿色说明条（保留当天事项自动预填至「今日完成」与编辑态「补入当日事项」入口）；将底部 `<details>` 精简为仅保留「关联任务（可选）」，移除「自定义标题」与「日志标签」可见输入框，并在编辑已有日志时通过隐藏字段透传保留原有 `title` 与 `tagId`
- [x] 2.2 更新 `pandora-app/tests/directory.ui.mjs`：更新原 `.form-tip` 断言，验证写日志弹窗不再渲染 `.form-tip`、仍自动带入当天事项、底部仅保留「关联任务（可选）」且不含自定义标题与日志标签输入框，同时验证编辑历史日志时不丢失原有标题与标签

## 3. 客户档案与业务记录整块点击及筛选风格统一

- [x] 3.1 修改 `pandora-app/src/crm.js` 与 `pandora-app/src/mobile.css`：将客户档案与业务记录列表项 `item()` 改为整张卡片可点击的 `<button class="crm-item crm-item-card">` 结构与样式，点击标题、徽章、摘要行或卡片空白处均可进入详情
- [x] 3.2 修改 `pandora-app/src/crm.js` 与 `pandora-app/src/mobile.css`：重构客户档案与业务记录的搜索与筛选区域为统一的白色圆角筛选卡片（对齐「任务列表 / 我的日志」风格），使用带 `⌕` 图标的 `.search-field`、统一单箭头圆角 `<select>` 与日期框，以及统一的底部结果摘要与「清除筛选」操作栏（保留 `data-crm-query`、`data-crm-filters`、`data-crm-reset-filters` 及既有字段 `name`）

## 4. 自动化回归验证与真机/视口检查

- [x] 4.1 补充并运行 `pandora-app/tests/crm.ui.mjs`、`pandora-app/tests/directory.ui.mjs`、`pandora-app/tests/ui.layout.smoke.mjs` 与 `pandora-app/tests/android-assets.mjs`，验证弹窗顶部留白、写日志精简表单、CRM 整卡点击与统一筛选交互全部通过
- [x] 4.2 如需产出新版安装包，验证 Android 工程可正常编译并通过构建脚本检查，确认 `MainActivity.java` 安全区逻辑无编译错误

## Workflow follow-up

- 实施完成并通过验证后，可将 `openspec/changes/polish-app-safe-area-log-and-crm-ux/` 归档并同步 delta specs 至 `openspec/specs/`。
