# Proposal

## Why

通过对线上运行环境以普通员工（`林予安`）、团队长审核人（`周一鸣`）及 Web 管理员（`系统管理员`）身份开展真实浏览器全流程实测，发现 7 项影响日常使用体验、会话可靠性与管理审计可读性的缺陷，包括退出登录请求被中断、写日志带入按钮文案与行为不符、任务筛选与下拉框样式错乱、编辑/删除申请缺少申请原因、任务操作后弹窗误关及 Web 审计日志仅显示任务原始 ID 等问题。需在不改变现有角色权限边界的前提下集中修复，提升端到端产品完成度。

## What Changes

- **修复退出登录会话撤销竞态与中断**：
  - 梳理 App 端退出登录流程，避免 `POST /api/auth/logout` 在本地清理或快速切号时出现 `net::ERR_ABORTED`，消除退出时对 `/api/app/crm/session/revoke` 的重复调用，确保服务端会话稳定撤销。
- **统一写日志带入按钮文案与行为**：
  - 将写日志弹窗中的「带入今日完成」按钮文案改为「带入当日事项」，保持带入所选日期全部每日事项（含待完成与已完成）的既有行为，与使用说明保持一致。
- **完善任务编辑/删除申请原因、详情就地刷新与通讯录/审核交互**：
  - 维持现有任务编辑/删除角色权限不变（仅管理角色可发起编辑与删除申请）；在「申请编辑任务」与「申请删除任务」表单中补充可选的「申请原因」输入框，服务端持久化申请原因（与审核驳回理由分离存储）并在审核卡片与申请详情中展示。
  - 任务详情弹窗执行「保存进展」或「关注为重点 / 取消重点」后改为就地刷新弹窗内容，不再自动关闭弹窗。
  - 通讯录成员详情的「任务清单」支持整行点击打开任务详情，与公司任务列表交互保持一致；优化「待我审核」弹窗布局，使「审核备注」与「驳回 / 审核通过」按钮更易触达。
- **修复 App 端样式与 Web 管理端审计/结构缺陷**：
  - 修复 App 端任务列表状态筛选胶囊固定 5 列导致第 6 项「已完成」强制换行的问题；修复日期选择器「月份」与任务「优先级」`<select>` 出现原生箭头与自定义箭头重叠的问题。
  - 修复后端审核通过、驳回与撤回任务申请写入系统日志时对象列记录原始 `taskId`（如 `task-xxx`）的问题，改为优先记录可读任务标题。
  - 修复 Web 管理端 `index.html` 登录页与主工作区同时存在两个 `<main>` 地标的问题，并优化「商城同步与导入」上传区工具栏样式，消除标签折行与文件选择控件文字截断。

## Capabilities

### New Capabilities

- `app-session-and-task-ux`: 定义 App 端可靠退出登录、写日志「带入当日事项」语义统一、任务编辑/删除申请说明的提交与展示、任务详情就地刷新、通讯录任务行整行交互与审核弹窗操作可达性。
- `app-and-web-ui-polish`: 定义 App 端任务状态筛选单行排版与 `<select>` 单箭头渲染，以及 Web 管理端任务审批审计日志的可读标题展示、页面单 `<main>` 地标规范与商城上传工具栏防截断排版。

### Modified Capabilities

无。项目当前尚未归档主规范（`openspec/specs/` 为空）。本次变更仅修复实测发现的交互、会话、审计与排版缺陷，不改变既有角色权限边界（普通员工仍不可发起任务编辑/删除申请）。

## Impact

- **后端**：`server/src/main/resources/schema.sql`（为 `change_requests` 幂等增补申请原因字段）、`server/src/main/java/com/pandora/server/model/ChangeRequest.java`、`server/src/main/java/com/pandora/server/service/TaskService.java`、`server/src/main/java/com/pandora/server/controller/ApiController.java`。
- **App 端**：`pandora-app/src/app.js`、`pandora-app/src/crm.js`、`pandora-app/src/mobile.css`。
- **Web 管理端**：`web-admin/index.html`、`web-admin/style.css`。
- **测试**：同步更新并补充后端单测与前后端 Playwright UI 回归测试（`BackendE2eTest`、`CoreLogsAuditAndRetentionTest`、`pandora-app/tests/*.ui.mjs`、`web-admin/tests/admin.ui.mjs`）。
