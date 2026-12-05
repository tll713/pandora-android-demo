# Design

## Context

当前系统中日志与任务两条线的可见范围并不对齐：
- **日志侧**（`LogService.java` 与 `pandora-app/src/domain.js` 的 `canViewLog`）：已经区分 `FOUNDER`/`ADMIN`（全部）、`DEPT_MANAGER`（本部门）、`TEAM_LEAD`（仅本部门 `EMPLOYEE` + 自己）、`EMPLOYEE`（仅自己）。
- **任务侧**（`TaskService.java`、`TaskRepository.java` 与 `domain.js` 的 `canSeeUser`）：仅使用 `user.isManager()`（等价于 `role != EMPLOYEE`）+ `同部门`，未将 `TEAM_LEAD` 与 `DEPT_MANAGER` 区分开，导致 `TEAM_LEAD` 能拉取并查看同部门 `DEPT_MANAGER` 与其他 `TEAM_LEAD` 的任务清单和任务月视图。
- **前端通讯录详情**（`pandora-app/src/app.js` 第 835 行）：`canTasks = canSeeUser(user(), member.id) || tasks.length > 0` 会在存在共同任务时绕过 `canSeeUser` 检查，放开对方任务清单与月视图。
- **通讯录成员列表**（`TaskService.getDirectoryMembers`）：对 `ADMIN`/`FOUNDER`/`EMPLOYEE` 返回全公司启用成员，却仅对 `DEPT_MANAGER`/`TEAM_LEAD` 过滤了列表，造成管理层看不到外部门/上级联系人和 `USERS` 姓名映射缺失。

## Goals / Non-Goals

- **Goals**：
  - 让手机 App「公司通讯录」中「任务清单、任务月视图、工作日志」三项工作视图在不同角色下的权限规则完全统一、前后端一致执行。
  - 修复团队长越权查看部门负责人与其他团队长任务的后端数据下发与前端展示漏洞。
  - 统一全员的通讯录基础联系人列表范围，保持敏感字段（身份证号、密码哈希）不泄露。
- **Non-Goals**：
  - 不修改任务审批流（新建/编辑/删除审核人指定规则保持现有 `TaskService.getDirectReviewers` 逻辑）。
  - 不修改 Web 管理端功能与接口权限。

## Decisions

### 1. 统一前后端成员可见判定 `canSeeUser`

- **后端 `TaskService.canSeeUser(User user, String targetId)`**：
  - `user == null || target == null` -> `false`
  - `user.isGlobal() || user.getId().equals(targetId)` -> `true`
  - `user.getRole() == User.Role.DEPT_MANAGER` -> `Objects.equals(user.getDepartment(), target.getDepartment())`
  - `user.getRole() == User.Role.TEAM_LEAD` -> `Objects.equals(user.getDepartment(), target.getDepartment()) && target.getRole() == User.Role.EMPLOYEE`
  - 其他（`EMPLOYEE`） -> `false`
- **前端 `pandora-app/src/domain.js` 的 `canSeeUser(u, ownerId)`**：同步改为按 `isGlobal(u)`、`u.id === ownerId`、`isDeptManager(u)`（同部门）、`isTeamLead(u)`（同部门且 `isEmployee(owner)`）判断，与同文件中的 `canViewLog` 保持同一套规则。

### 2. 收紧任务查询、版本计算与详情鉴权

- **`TaskService.getVisibleTasks` / `visibleTaskVersion` / `canSeeTask`**：
  - `user.isGlobal()`：全部未删除任务；
  - `user.getRole() == User.Role.DEPT_MANAGER`：本人创建、本人负责、或任意负责人属于本部门的任务；
  - `user.getRole() == User.Role.TEAM_LEAD`：本人创建、本人负责、或任意负责人属于本部门**且角色为 `EMPLOYEE`**的任务（对应调整 `TaskRepository` 查询条件，避免拉取同部门 `DEPT_MANAGER` 或其他 `TEAM_LEAD` 独立负责的任务）；
  - `user.getRole() == User.Role.EMPLOYEE`：本人创建或本人负责的任务。
- **`canAssignTaskTo(proposer, owner)`**：`DEPT_MANAGER` 可分配给本部门成员（不含 `ADMIN`）；`TEAM_LEAD` 仅可分配给本人或本部门 `EMPLOYEE`，防止团队长把任务派发给部门负责人或其他团队长后反向获得管理/编辑权。

### 3. 通讯录联系人列表与详情页门禁分离

- **`TaskService.getDirectoryMembers(User user)`**：对所有已登录启用账号返回 `userRepository.findAll().stream().filter(User::isEnabled).toList()`（接口仍通过 `userToMap` / `/api/directory` 裁剪掉 `idNumber` 与 `passwordHash`），使 `DEPT_MANAGER` 与 `TEAM_LEAD` 也能在通讯录查看同事联系方式，且 `USERS` 映射完整。
- **`pandora-app/src/app.js` `directoryPage()`**：将第 835 行改为 `const canTasks = canSeeUser(user(), member.id);`，移除 `|| tasks.length > 0`。即使查看人与被查看人存在共同参与的任务，只要无权查看该成员的工作数据，在通讯录点开对方时「任务清单」「任务月视图」「工作日志」均统一显示无权查看提示。

## Risks / Trade-offs

- **已有测试断言调整**：需核查 `pandora-app/tests/directory.ui.mjs`、`scheduling.ui.mjs` 等用例中对 `DEPT_MANAGER`/`TEAM_LEAD` 权限的假定（如确保 `TEAM_LEAD` 视角用例只断言对普通员工有效、对同部门部门负责人/团队长被拒绝）。
- **版本兼容**：旧版 APK 若仍保留旧的 `domain.js` 前端判定，因为后端 `/api/workspace` 与 `/api/tasks/{id}` 已同步收紧 `TEAM_LEAD` 下发范围，不会造成越权数据泄露；新版构建发版后前端提示与月视图展示将完全对齐。

## Migration Plan

1. 修改 `TaskRepository`、`TaskService`、`pandora-app/src/domain.js` 与 `pandora-app/src/app.js`。
2. 补充后端单元测试（覆盖 `FOUNDER`/`ADMIN`/`DEPT_MANAGER`/`TEAM_LEAD`/`EMPLOYEE` 五种角色组合与跨部门/共同任务边界）与前端单元/UI 回归测试。
3. 执行前后端全量测试验证后，重新打包并验证 Android App 产物。
