# Proposal

## Why

当前手机 App 端「公司通讯录」中员工工作数据的查看权限存在前后端不一致和越权漏洞：

1. **团队长与部门负责人权限未区分**：虽然工作日志（`LogService.canViewLog` 与 `domain.js` 的 `canViewLog`）已限制 `TEAM_LEAD` 只能查看本部门 `EMPLOYEE` 和自己的日志，但任务体系中的 `TaskService.canSeeUser`、`getVisibleTasks`、`visibleTaskVersion`、`canSeeTask`、`TaskRepository` 以及前端 `domain.js` 的 `canSeeUser` 仍统一按 `isManager` 判断，导致团队长在通讯录中也能看到同部门「部门负责人」和其他「团队长」的任务清单与任务月视图，服务端也会下发这些任务数据。
2. **通讯录详情页按共同任务放行视图**：`pandora-app/src/app.js` 使用 `canSeeUser(user(), member.id) || tasks.length > 0` 判断是否有权查看成员任务，导致即使对方不在查看范围内，只要存在一条共同参与的任务，就会放开对方的「任务清单」与「任务月视图」。
3. **通讯录成员列表可见性不对称**：`TaskService.getDirectoryMembers` 对 `ADMIN`、`FOUNDER` 和 `EMPLOYEE` 返回全公司启用成员，却对 `DEPT_MANAGER` 和 `TEAM_LEAD` 做了部门/下属过滤，使得管理角色反而无法在通讯录中查看其他部门同事或上级的联系方式，且前端 `USERS` 映射在跨部门任务场景下缺失成员姓名。

## What Changes

- **统一按角色层级控制任务清单、任务月视图与工作日志权限**：
  - `FOUNDER`（创始人）与 `ADMIN`（系统管理员）：可查看**所有启用成员**的任务清单、任务月视图与工作日志。
  - `DEPT_MANAGER`（部门负责人）：仅可查看**自己部门所有成员**（含同部门部门负责人、团队长与普通员工）的任务清单、任务月视图与工作日志。
  - `TEAM_LEAD`（团队长）：仅可查看**自己部门普通员工成员（`EMPLOYEE`）**及本人的任务清单、任务月视图与工作日志，不可查看部门负责人、其他团队长及其他部门成员的上述信息。
  - `EMPLOYEE`（普通员工）：仅可查看本人的任务与日志，不可查看其他成员的任务清单、任务月视图与工作日志。
- **收紧前后端任务查询与通讯录视图边界**：
  - 后端 `TaskService`、`TaskRepository` 与前端 `domain.js` 同步区分 `DEPT_MANAGER` 与 `TEAM_LEAD`；`app.js` 通讯录成员页去除 `|| tasks.length > 0` 的兜底放行，严格按 `canSeeUser` 控制「任务清单」「任务月视图」标签页。
  - 统一 `TaskService.getDirectoryMembers` 返回全公司启用成员的基础通讯录信息（不含身份证号、密码等敏感字段），使各角色均可在通讯录查找同事联络方式，同时在点开成员详情后严格拦截无权限的工作数据。

## Capabilities

### New Capabilities

- `directory-member-visibility` 定义手机 App 公司通讯录的成员列表可见性，以及不同角色查看成员任务清单、任务月视图与工作日志的权限边界。

### Modified Capabilities

无。项目当前尚未归档相关规范。

## Impact

- 涉及后端 `TaskService`、`TaskRepository`（`LogService` 已符合日志边界，保持一致校验），以及前端 `pandora-app/src/domain.js`、`pandora-app/src/app.js`。
- 涉及更新或补充 `pandora-app/tests/domain.test.mjs`、`pandora-app/tests/directory.ui.mjs`、`server/src/test/java/com/pandora/server/AdminWorkflowTest.java` 与 `SecurityAndConcurrencyTest.java`。
- 需确保本人作为共同负责人的跨权限任务仍可在「我的任务 / 我的日历」查看，但不会因此在通讯录打开无权查看成员的任务清单或任务月视图。
