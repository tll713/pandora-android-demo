# Design

## Context

本变更集中修复两阶段真实浏览器全流程实测发现的 7 项 App/Web/后端缺陷（问题动机见 `proposal.md`，外部行为契约见 `specs/` 下两份规范）。

关键约束：
- **权限边界不变**：`TaskService.canManageTask` / `canDeleteTask` 与 `pandora-app/src/domain.js` 中的对应角色判断保持现状，普通员工仍不可发起任务编辑/删除申请。
- **数据平滑兼容**：`change_requests` 已有历史记录与现有 `reason` 列（用于审核驳回/撤回原因），新增申请原因字段需采用幂等 DDL 迁移并兼容旧记录与旧客户端（`proposeReason` 允许为空）。
- **离线退出兜底不退化**：此前在 `improve-pandora-reliability` 中已落地 `pendingLogoutPrefix` 离线退出队列机制，修复 `net::ERR_ABORTED` 时必须保留离线补办能力。

## Goals / Non-Goals

**Goals:**
- 消除退出登录时 `POST /api/auth/logout` 被中止和重复调用 `/api/app/crm/session/revoke` 的问题。
- 统一「带入当日事项」文案与行为、补齐任务编辑/删除申请的申请原因字段、实现任务详情「保存进展 / 关注重点」就地刷新、对齐通讯录任务行整行点击与审核弹窗固定操作区。
- 修复 App 端 6 态状态筛选换行、跨浏览器 `<select>` 双箭头重叠、后端审批审计日志可读标题以及 Web 管理端单 `<main>` 地标与商城上传区排版。

**Non-Goals:**
- 不放宽普通员工的任务编辑/删除权限。
- 不在 Web 管理端新增「任务/申请」侧边栏模块（任务审批仍留在 App 端）。
- 不调整本地数据库既有测试账号（如 `沈知夏`）密码。

## Decisions

### 1. 退出登录可靠性：合并单次 CRM 会话撤销 + `keepalive` 优先等待短超时注销
- **选择**：
  - 在 `logoutOnDevice()` 中先记录 `pendingLogoutPrefix + token`，调用一次 `await crm.revokeSession()`，并将 `logout(skipCrmRevoke = false)` 增加参数（或让 `crm.reset()` 仅在 `authorized === true` 时发送撤销，且 `revokeSession()` 已置 `authorized = false`，确保绝不重复发送）。
  - 在 `logoutOnDevice()` 清除本地登录态前（或同步使用 `keepalive: true` 且短超时 1500ms）优先完成 `POST /api/auth/logout`；请求成功后立即清除 `pendingLogoutPrefix` 并提示「已退出登录」，若离线/超时则立刻完成本机退出并保留 `pendingLogoutPrefix` 待联网恢复后由 `revokePendingSessions()` 补办。
- **备选方案**：完全同步阻塞等待 8 秒注销超时。放弃原因：弱网/离线时点击退出登录会卡住 8 秒，破坏已有的离线快速退出体验。

### 2. 任务编辑/删除申请原因：独立 `propose_reason` 列与 `reason`（审核/撤回理由）分离
- **选择**：
  - 在 `schema.sql` 中通过既有的 `information_schema` + `PREPARE/EXECUTE` 幂等迁移为 `change_requests` 增加 `propose_reason VARCHAR(500) NULL` 列，并在 `ChangeRequest` 实体与 `ApiController.requestToMap()` 暴露 `proposeReason`。
  - `TaskService.requestTaskChange()` 新增可选 `proposeReason` 参数（trim 后最长 500 字），编辑与删除申请表单均增加 `<textarea name="proposeReason">`（选填），在 `requestCard()` 与 `requestDetail()` 中分别渲染「申请原因（`proposeReason`）」与「审核/撤回备注（`reason`）」。
- **备选方案**：复用现有 `change_requests.reason` 列存申请原因。放弃原因：`reviewTaskChange()` 驳回和 `withdrawTaskChange()` 撤回都会覆写 `req.setReason(...)`，复用会导致审批驳回后覆盖掉申请人最初填写的申请原因。

### 3. 任务详情就地刷新与通讯录/审核弹窗交互优化
- **任务详情就地刷新**：在 `pandora-app/src/app.js` 中，为 `save(fn, msg, { keepOpen = false })` 增加可选项；`pin`（关注/取消重点）与 `note`（保存进展）提交成功后设置 `keepOpen: true`，完成 `loadWorkspace()` 与背景 `render(true)` 后直接调用 `taskDetail(id)` 原地重绘弹窗，避免关闭弹窗打断查看上下文。
- **通讯录任务行整行可点**：统一使用与公司任务列表一致的行点击委托（点击 `tr[data-task-row]` 或整行按钮均触发 `taskDetail(id)`，同时保留键盘 `Enter`/`Space` 访问性）。
- **审核弹窗操作区可达性**：为 `requestDetail()` 弹窗启用内部 flex 纵排布局：顶部标题固定、中间 `.request-content` + 审核进度列表作为 `overflow-y: auto` 滚动区、底部审核表单（`审核备注` + `驳回 / 审核通过` 按钮）使用 `position: sticky; bottom: 0` 或独立底部容器固定在视口内。

### 4. 审计日志任务标题解析策略
- **选择**：在 `ApiController.java` 中抽取 `requestTitle(ChangeRequest req)` 辅助方法：按优先级从 `afterJson.title` → `beforeJson.title` → `taskRepository.findById(req.getTaskId()).map(Task::getTitle)` → `req.getTaskId()` 提取可读标题，统一用于 `提交任务申请`、`通过任务申请`、`驳回任务申请` 与 `撤回任务申请` 的 `audit(...)` 目标字段。

### 5. App 样式与 Web 管理端结构/排版修复
- **6 态任务筛选**：将 `pandora-app/src/mobile.css` 中 `.task-filter-bar .task-status-filters` 的 `repeat(5, minmax(0, 1fr))` 调整为 `repeat(6, minmax(0, 1fr))`（桌面及常规手机屏一行 6 列均匀展示，极窄屏 `@media (max-width: 390px)` 均匀折为 `repeat(3, minmax(0, 1fr))` 两行 3 列，消除单颗按钮孤立换行）。
- **单下拉箭头**：为 `.picker-month select`、`.task-search select` 统一设置 `-webkit-appearance: none; appearance: none;`，并为 `.task-search select` 明确绑定与日期选择器一致的单 SVG 箭头与右侧 `padding-right: 32px`。
- **Web 管理端**：将 `web-admin/index.html` 登录视图中的 `<main class="login-main">` 改为 `<section class="login-main">`，确保整页仅工作区保留唯一 `<main id="main">`；在 `web-admin/style.css` 中为 `#crm-store-upload` 使用 `flex-wrap: wrap` + 合理最小宽度与 `white-space: nowrap` 标签排版，避免 `MiB）` 折行与原生文件控件过度压缩截断。

## Risks / Trade-offs

- **[Risk] 既有测试中可能按按钮文字「带入今日完成」定位元素** → Mitigation：实施前全文检索 `带入今日完成`，同步更新对应 UI 测试断言为「带入当日事项」。
- **[Risk] `pin` 与 `note` 改为就地刷新后，若有旧 UI 测试断言提交后 `modal.open === false` 可能受影响** → Mitigation：核查 `pandora-app/tests/` 中全部任务进展与重点相关用例并同步更新断言为验证弹窗内最新进展与按钮文案。
- **[Risk] 审核弹窗底部固定操作区在极矮移动屏幕下可能压缩中间对比内容高度** → Mitigation：为中间滚动区设置合理 `min-height` 并在极矮视口（`max-height: 560px`）自动回退为整体弹窗滚动。

## Migration Plan

1. 后端启动时通过 `schema.sql` 幂等为 `change_requests` 新增 `propose_reason VARCHAR(500) NULL`，既有待审/历史申请无需数据回填，展示时做空值判断。
2. 静态前端资源（`pandora-app/` 与 `web-admin/`）刷新即生效；Android 演示包按需重新构建即可包含本次 App 前端修复。
