## Context

P0 安全与桥接修复（`fix-p0-security-and-android-bridge`）已实施并通过全量测试。按公司实际运行风险排序，P1 分三批推进：本变更对应 **P1 第一批（#5、#6、#7、#8、#12、#14、#17）**，聚焦财务资金一致性与权限、商城多页同步稳定性、SSE 实时连接吊销、部门主管角色层级与移动端账号切换隔离。

## Goals / Non-Goals

- **Goals**: 解决 7 项 P1 高危缺陷，补齐对应后端 JUnit、前端单测及浏览器 UI 回归测试，保持现有合规流程与数据库结构向后兼容。
- **Non-Goals**: 不改动数据库表结构；不涉及 P1 第二批（#9–#11、#13、#15–#16）、P1 第三批（#18–#22）、P2/P3 清单或重打包交付 APK。

## Decisions

1. **财务写入幂等与删后重录（P1-#5）**
   - `CrmController.createRevenue` 当客户端传入非空 `X-Pandora-Write-Key` 时，始终使用 `operation = "crm-revenue"` 与该 `X-Pandora-Write-Key` 作为幂等键（即使填写了 `referenceNo`），使同一表单重试保持幂等而新表单以同批次号登记二次部分退款可正常入账。
   - 仅当未传 `X-Pandora-Write-Key`（兼容旧客户端）且 `referenceNo` 非空时，沿用 `crm-revenue-reference` 请求体哈希去重。
   - `CrmFinanceService.deleteRevenue` 在同一事务内执行 `DELETE FROM write_receipts WHERE resource_id = ?`，避免删除待收款后 7 天内重录命中已删除回执导致静默丢账。

2. **Web 财务零 PII 与写入范围校验（P1-#6）**
   - `CrmFinanceService.businessChoices` 不再返回明文 `title`（置为 `null`，`web-admin/crm.js` 已按编号+类型+日期展示），且按 `FINANCE_MANAGE` 的 `DataScope`（含非全局机密客户屏障）过滤可选事项。
   - `CrmFinanceService.save` 在新增时校验 `FINANCE_MANAGE` 的 `DataScope`：`OTHER` 来源要求 `ALL` 范围；`SERVICE_ITEM` / `MEMBERSHIP_FEE` 校验关联事项或客户落在调用者范围与机密边界内。编辑时同步校验 `!Objects.equals(prev.customerId(), customerId)`，禁止更换关联客户。
   - `web-admin/crm.js` 权限矩阵中首次勾选全局性财务/人事/导入/抽奖权限时，若 `ALL` 在可选范围中则默认选中 `ALL`。

3. **返还/抽奖字段按 DataScope 生效与会员保存防篡改/防 500（P1-#7）**
   - 在 `CrmAccessService.Actor` 暴露 `rebateScope()` 与 `lotteryScope()`，在 `CrmOperationsService` 的 `customerDetail`、`businessDetail`、`mallOrderSummariesPage`、`businessSummaries`、`businessSummariesPage`、`memberMetricsOverview`、`mallOrdersPage`（支付状态筛选）与 `appMallOrdersForExport` 逐行按对应 `DataScope` 评估可见性（导出列由权限开关控制，越出范围的行字段置空）。
   - `saveMembership` 在更新前判空 `if (input.startsOn() != null && input.endsOn() != null) dates(...)` 修复 `NullPointerException`（500）。
   - 新建/更新会员时按目标客户的返还/抽奖权限校验 `savedAmount` / `activityCount` / `missedPrizeCount`：无权且试图修改为非零（新建）或与原值不同（更新）时返回 403；未传或未变时保留原库值。

4. **商城多页同步游标回退修正（P1-#8）**
   - 在 `CrmStoreSyncClient` 增加默认方法 `fetch(Cursor cursor, boolean initialPage)`（默认委托 `fetch(cursor)` 以兼容既有单参 mock 测试），`CrmStoreSyncService.poll` 传入 `fetched == 0`。
   - `HttpCrmStoreSyncClient` 仅在 `initialPage == true` 且 `overlapSeconds > 0` 时将 `updatedSince` 前移 `overlapSeconds` 且不携带与原时刻绑定的 `afterId`；后续页（`initialPage == false`）严格携带上一页返回的精确 `(updatedAt, externalId)` 不再回退时间。

5. **SSE 实时连接会话级/用户级即时吊销（P1-#12）**
   - `NotificationStreamRegistry` 为票据与连接记录 `sessionId`，设置单用户最大并发连接数上限（`MAX_EMITTERS_PER_USER = 5`，超出淘汰最旧连接），提供 `disconnectSession(sessionId)` 与 `disconnectUser(userId)`（同时清理活跃 `SseEmitter` 与未消费票据）。
   - `AuthService` 暴露 JWT `sessionId` 提取方法，并令 `revoke` 返回被吊销的 `sessionId`。
   - `ApiController.logout` 断开对应会话 SSE；`UserService` 在 `changePassword`、`resetPassword`、`disableMemberAccount` 及 `applyUserUpdate`（停用或组织变更）事务提交后调用 `disconnectUser(userId)`。
   - `ApiController.notificationStream` 消费票据时二次核验用户仍为启用组织成员且会话未出现在 `revoked_sessions` 中。

6. **部门主管角色层级边界收紧（P1-#14）**
   - 保持与现有 `directory-member-visibility` 规范一致（允许部门负责人查看同部门员工、团队长及另一部门负责人）。
   - 将 `DEPT_MANAGER` 在 `TaskService`（`canSeeUser`、`visibleTaskVersion`、`appendVisibleTaskClause`）、`TaskRepository.findVisibleToCreatorOrDepartmentOwner`、`LogService`（`canViewLog`、`visibleAuthorIds`）及前端 `pandora-app/src/domain.js`（`canViewLog` / `canSeeUser`）中的同部门目标角色严格限定为 `DEPT_MANAGER`、`TEAM_LEAD`、`EMPLOYEE`（含本人），彻底排除 `ADMIN`、`FOUNDER`、`SHAREHOLDER`、`PARTNER`、`OPERATIONS_PARTNER`、`RESOURCE_PARTNER`。

7. **移动端退出清空 CRM 权限与设备密钥（P1-#17）**
   - 修正 `pandora-app/src/app.js` 中 `logout()` 参数取反问题，任何退出路径（主动退出、401 失效、修改密码）均强制调用 `crm.reset(true)` 清空内存 `accessInfo` 与 `PandoraCrmDevice.clear()`。
   - `loadWorkspace()` 同步等待或回调刷新 `crm.updateAccess()`，且在用户切换或首次拉取 `/crm/access` 失败时不沿用旧账号 `accessInfo`。

## Risks / Trade-offs

- 若既有调用方依赖“同表单不传 `X-Pandora-Write-Key` 但重复提交同一笔带流水号退款”仍沿用哈希去重兼容路径；传入新 `X-Pandora-Write-Key` 时允许登记同批次号的两笔独立部分退款，前端需确保单次表单提交复用同一提交键直到成功或放弃。
- `DEPT_MANAGER` 角色层级收紧后，若部门主管此前与同部门合伙人/创始人共用任务，仍可通过共同负责/创建人身份在“我的任务”看到该共同任务，但无法在通讯录查看对方独立任务或评论其日志；需回归 `AdminWorkflowTest`、`SecurityAndConcurrencyTest` 及 `domain.test.mjs`。
- `saveMembership` 对无权字段的修改返回 403，前端需避免在无权查看时将字段重置为 `0` 回传（后端对 `null`/未传/与原值一致予以放行保留原值）。

## Migration Plan

纯代码与测试变更，无数据库表结构迁移。实施并完成全部前后端回归测试后，可归档本变更并按计划推进 P1 第二批（#9–#11、#13、#15–#16）。
