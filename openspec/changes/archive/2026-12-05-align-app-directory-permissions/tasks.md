# Tasks

## 1. 后端任务与通讯录权限收敛

- [x] 1.1 修改 `TaskService.canSeeUser` 与 `canAssignTaskTo`，严格区分 `DEPT_MANAGER`（本部门全员）与 `TEAM_LEAD`（仅本部门 `EMPLOYEE` 及本人）。
- [x] 1.2 修改 `TaskRepository` 与 `TaskService` 的 `getVisibleTasks`、`visibleTaskVersion`、`canSeeTask`，确保 `TEAM_LEAD` 仅能获取和查看本人创建/参与或本部门普通员工负责的任务，不向其下发同部门 `DEPT_MANAGER` 或其他 `TEAM_LEAD` 独立负责的任务。
- [x] 1.3 统一 `TaskService.getDirectoryMembers` 对所有启用登录账号返回全公司启用成员基础信息（仍排除 `idNumber` 与 `passwordHash`），并验证 `LogService.canViewLog` 与新规则完全一致。

## 2. 手机 App 前端权限与通讯录视图修正

- [x] 2.1 修改 `pandora-app/src/domain.js` 的 `canSeeUser(u, ownerId)`，与 `canViewLog` 保持同一套层级规则（`FOUNDER`/`ADMIN` 看全部、`DEPT_MANAGER` 看本部门、`TEAM_LEAD` 只看本部门员工及本人、`EMPLOYEE` 只看本人）。
- [x] 2.2 修改 `pandora-app/src/app.js` 的 `directoryPage()`，移除 `canTasks` 中的 `|| tasks.length > 0` 旁路放行，确保「任务清单」「任务月视图」严格受 `canSeeUser` 控制。

## 3. 测试与回归验证

- [x] 3.1 在 `server/src/test/java/com/pandora/server/`（如 `AdminWorkflowTest` 或 `SecurityAndConcurrencyTest`）补充集成测试，覆盖创始人、管理员、部门负责人、团队长、普通员工在 `/api/workspace`、`/api/directory`、`/api/tasks/{id}`、`/api/logs/search` 与 `/api/logs/{id}` 的权限矩阵及共同任务场景。
- [x] 3.2 更新 `pandora-app/tests/domain.test.mjs` 与 `pandora-app/tests/directory.ui.mjs`，验证团队长打开同部门普通员工、部门负责人、其他团队长和外部门成员时任务清单、任务月视图与工作日志的展示与拦截行为。
- [x] 3.3 运行 `pandora-app` 目录下 `npm.cmd run check`、`npm.cmd test`、`npm.cmd run test:ui`，以及根目录 `.\server\mvnw.cmd -f server/pom.xml test`，确保全部通过。

## 验收用例

| 编号 | 怎么测 | 通过标准 |
| --- | --- | --- |
| D1 创始人与管理员 | 分别用 `FOUNDER` 和 `ADMIN` 登录 App，在「公司通讯录」依次打开不同部门的员工、团队长和部门负责人。 | 均能正常查看所有启用成员的「任务清单」「任务月视图」和「工作日志」。 |
| D2 部门负责人 | 用部门 A 的 `DEPT_MANAGER` 登录 App，在通讯录分别打开部门 A 的员工/团队长/另一负责人，以及部门 B 的成员。 | 部门 A 成员的任务清单、任务月视图、工作日志均正常展示；部门 B 成员的三个页签均提示不在查看范围内且无数据返回。 |
| D3 团队长 | 用部门 A 的 `TEAM_LEAD` 登录 App，在通讯录分别打开部门 A 的 `EMPLOYEE`、部门 A 的 `DEPT_MANAGER`、部门 A 的另一位 `TEAM_LEAD`、以及部门 B 的 `EMPLOYEE`。 | 仅部门 A 的 `EMPLOYEE`（及本人）可看任务清单、任务月视图和工作日志；其余成员三个页签均拦截提示，工作区接口亦不返回部门负责人或其他团队长独立负责的任务。 |
| D4 共同任务不越权 | 让部门 A 的 `DEPT_MANAGER` 与 `TEAM_LEAD`（或 `EMPLOYEE`）共同负责一条任务，随后由 `TEAM_LEAD`（或 `EMPLOYEE`）在通讯录打开该 `DEPT_MANAGER`。 | 共同任务仍可在本人「我的任务」查看，但通讯录中对方的「任务清单」「任务月视图」「工作日志」均显示不在查看范围内。 |
| D5 普通员工 | 用 `EMPLOYEE` 登录 App，在通讯录打开本人和其他任意成员。 | 可浏览全公司启用联系人信息；本人三个页签可见，打开其他任何成员均提示不在查看范围内。 |

## 2026-12-04 实施记录

前端语法、单元测试、浏览器回归及配套后端验证通过。覆盖全公司联系人列表、五种岗位的任务与日志范围，以及共同任务在本人任务中可见且不放开对方的通讯录工作视图。
