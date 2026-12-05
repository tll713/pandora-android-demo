# Tasks

## 1. 后端申请原因持久化与审批审计日志标题优化

- [x] 1.1 在 `server/src/main/resources/schema.sql` 中为 `change_requests` 表增加幂等迁移列 `propose_reason VARCHAR(500) NULL`，更新 `ChangeRequest.java`、`TaskService.requestTaskChange()` 与 `ApiController.createRequest()`/`requestToMap()` 支持可选 `proposeReason`（最长 500 字）独立持久化且不被驳回/撤回 `reason` 覆盖；补充后端单元测试验证编辑/删除申请携带与省略 `proposeReason` 及驳回后两字段互不覆盖
- [x] 1.2 在 `ApiController.java` 新增 `requestTitle(ChangeRequest)` 辅助方法，更新 `reviewRequest`（「通过任务申请」「驳回任务申请」）与 `withdrawRequest`（「撤回任务申请」）写入操作流水时记录可读任务标题（`afterJson.title` → `beforeJson.title` → 查库标题 → `taskId` 兜底）；在 `CoreLogsAuditAndRetentionTest` 或 `BackendE2eTest` 中补充断言验证系统日志对象列返回任务标题而非 `task-xxx` ID

## 2. App 端退出登录可靠性与工作流交互修复

- [x] 2.1 修复 `pandora-app/src/app.js` 与 `pandora-app/src/crm.js` 中的退出登录链路：`logoutOnDevice()` 先记录离线待撤销键、单次调用 `crm.revokeSession()`（确保 `crm.reset()` 不再重复发 `/session/revoke`），并使用 `keepalive: true` 短超时优先完成 `POST /api/auth/logout` 后清理待撤销键（离线时保留待联网补办）；更新 `pandora-app/tests/session.ui.mjs` 验证正常退出与快速切号时 `/api/auth/logout` 无 `ERR_ABORTED` 且离线退出补办不退化
- [x] 2.2 更新 `pandora-app/src/app.js` 写日志弹窗将「带入今日完成」文案统一改为「带入当日事项」（保持带入所选日期全部事项行为），并全文检索更新相关 UI 测试断言；验证 `pandora-app/tests/todo-sync.ui.mjs` 与相关日志 UI 测试通过
- [x] 2.3 在 `pandora-app/src/app.js` 中为「申请编辑任务」与「申请删除任务」弹窗增加可选「申请原因（`proposeReason`）」输入域并在 `requestCard()`/`requestDetail()` 中独立展示，同时将任务详情的「保存进展」与「关注为重点 / 取消重点」改为提交后就地刷新弹窗不自动关闭；更新 `pandora-app/tests/reviewers.ui.mjs` 与 `workspace.ui.mjs` 验证申请原因展示与弹窗就地刷新
- [x] 2.4 在 `pandora-app/src/app.js` 与 `pandora-app/src/mobile.css` 中实现「通讯录 → 成员详情 → 任务清单」整行点击与键盘回车打开任务详情，并优化「待我审核 → 查看申请」弹窗的滚动区与固定底部审核操作栏布局；更新 `pandora-app/tests/directory.ui.mjs` 与 `reviewers.ui.mjs` 验证整行点击及审核按钮在首屏可达

## 3. App 样式细节与 Web 管理端结构/排版修复

- [x] 3.1 修复 `pandora-app/src/mobile.css` 中任务状态筛选网格 `.task-status-filters`（由 5 列改为 6 列等分，极窄屏均匀折为 3×2）以及 `.picker-month select`、`.task-search select` 统一 `-webkit-appearance: none; appearance: none;` 与单自定义箭头样式；运行 `pandora-app/tests/ui.layout.smoke.mjs` 与日期选择器测试并检查桌面/移动端视口无孤立折行与双箭头叠影
- [x] 3.2 修复 `web-admin/index.html` 登录视图中的重复 `<main>` 标签（改为 `<section class="login-main">` 确保整页仅 1 个 `<main>`），并优化 `web-admin/style.css` 中 `#crm-store-upload` 工具栏标签与文件输入框换行/宽度样式防止 `MiB）` 折行与文件选择文字截断；更新并运行 `web-admin/tests/admin.ui.mjs` 验证单 `<main>` 地标与商城上传面板排版正常

## 4. 全链路回归验证

- [x] 4.1 运行后端全量单元测试（`mvn test`）与前后端 UI 自动化测试（`pandora-app` 与 `web-admin`），确认全部通过且既有角色权限边界（普通员工不可编辑/删除任务）与隐私脱敏约束无回归

## Workflow follow-up

- 实施完成并通过评审后，执行 `openspec archive` 归档本变更并同步主规范到 `openspec/specs/`。
