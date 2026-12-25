## Why

在完成 P0 安全与阻断项修复后，按公司日常运营风险排序，第一批 P1（#5、#6、#7、#8、#12、#14、#17）仍存在多处高危资金/数据失真、跨角色越权与实时通道泄露问题：

1. **P1-#5（财务静默丢账）**：`CrmController.createRevenue` 在填写 `referenceNo` 时丢弃客户端 `X-Pandora-Write-Key`，改用请求体哈希写入 `write_receipts`（保留 7 天），而 `deleteRevenue` 不清理回执，导致待收款删后 7 天内重录或同批次号登记两笔等额部分退款返回 `200 OK` 却未写入数据库。
2. **P1-#6（财务明文泄露与写入越权）**：`GET /api/crm/revenue/business` 无范围/机密过滤并在 Web 端直接返回明文 `b.title`；`CrmFinanceService.save()` 未校验 `FINANCE_MANAGE` 的 `DataScope` 且 `PUT` 漏检 `customerId` 变更；Web 端授权矩阵默认勾选 `ASSIGNED` 导致登记“其他经营收入”后立即从台账消失。
3. **P1-#7（返还/抽奖字段权限失效与 500 崩溃）**：`CrmAccessService.actor()` 将 `REBATE_AMOUNT_VIEW` 与 `LOTTERY_METRICS_VIEW` 压缩为全局布尔值而忽略其 `DataScope`；`saveMembership` 未校验字段写入权限且在编辑可空 `startsOn`/`endsOn` 会员时直接抛出 `NullPointerException`（HTTP 500）。
4. **P1-#8（商城多页同步死循环）**：`HttpCrmStoreSyncClient.fetch()` 在每一页分页请求中均回退 `overlapSeconds`（默认 60 秒）并携带旧 `afterId`，高峰期 60 秒内超过 200 条更新时触发游标未推进失败并永久卡死。
5. **P1-#12（SSE 实时通道未吊销）**：`NotificationStreamRegistry` 无会话/用户断开能力且无单用户连接数上限，退出登录、改密/重置密码、停用/离职后原 SSE 连接最长仍可接收 30 分钟实时通知，且消费票据未二次核验账号启用状态与会话撤销表。
6. **P1-#14（部门主管越权高层与合伙人）**：`DEPT_MANAGER` 在任务与日志可见性及分派判断中仅校验部门相等，未限制目标角色层级，可查看、派发/编辑任务或评论同部门 `FOUNDER`、`ADMIN`、`SHAREHOLDER` 及各类 `PARTNER` 的工作日志。
7. **P1-#17（移动端退出不清空 CRM 权限与设备密钥）**：`pandora-app/src/app.js` 中 `logout(crmRevoked = false)` 参数语义取反，401 过期或改密退出未清空内存 `accessInfo` 和 `PandoraCrmDevice.clear()`；`loadWorkspace()` 未同步等待 `crm.updateAccess()` 且失败时保留旧账号权限。

## What Changes

- 财务写入幂等逻辑改为优先信任非空 `X-Pandora-Write-Key`，并在删除待收款时同步清理对应 `write_receipts`。
- `GET /api/crm/revenue/business` 移除明文 `title` 并按 `FINANCE_MANAGE` 范围与机密分级过滤；`CrmFinanceService.save()` 强制校验写入范围与禁止更换 `customerId`；Web 端授权矩阵为全局性财务/人事/导入/抽奖权限默认预选 `ALL`（当可选时）。
- `CrmAccessService.Actor` 保留 `rebateScope()` / `lotteryScope()` 并在各详情、摘要、筛选与导出中逐行生效；`saveMembership` 兼容可空起止日并阻止无权篡改返还/抽奖字段。
- `CrmStoreSyncClient` 区分首页与后续页，仅在首页应用 `overlapSeconds` 且不拼入错位 `afterId`。
- `NotificationStreamRegistry` 绑定 `sessionId`、限制单用户最大连接数、提供 `disconnectSession`/`disconnectUser`，接入 `AuthService`、`ApiController` 与 `UserService`，并在消费票据时复核账号状态与撤销表。
- 收紧 `DEPT_MANAGER` 在 `TaskService`、`TaskRepository`、`LogService` 及 `pandora-app/src/domain.js` 的同部门目标角色边界为 `DEPT_MANAGER`、`TEAM_LEAD`、`EMPLOYEE`。
- 修正 `pandora-app/src/app.js` 所有退出路径强制调用 `crm.reset(true)`，并在 `loadWorkspace()` 同步刷新 `crm.updateAccess()`；`pandora-app/src/crm.js` 失败时不沿用前任账号 `accessInfo`。
- **Out of Scope**：P1 第二批（#9、#10、#11、#13、#15、#16）、P1 第三批（#18–#22）、全部 P2/P3 清单及重新构建交付 APK 均留待后续独立变更。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `web-crm-finance-and-staff-consistency`: 明确营收写入幂等键优先与删后清理回执规则，以及 Web 财务可选事项零 PII 脱敏与写入范围校验。
- `crm-stakeholder-roles-and-tiers`: 细化返还金额与抽奖指标的 `DataScope` 逐行生效与会员统计字段防篡改/防空日期报错要求。
- `crm-store-sync-ui-and-matching`: 约束商城多页增量同步仅在首页应用重叠窗口且不回退分页游标。
- `platform-security-messages-and-cleanup`: 增加会话退出、凭据变更与停用时即时断开 SSE、复核票据及限制并发连接数要求。
- `directory-member-visibility`: 补充部门主管不得查看、派发或评论同部门创始人、管理员、股东与合伙人的角色边界。
- `app-crm-stability-and-auth`: 明确所有退出路径清空 CRM 权限缓存与设备会话、并同步加载新账号权限。

## Impact

- `server`：`CrmController`、`CrmFinanceService`、`CrmAccessService`、`CrmOperationsService`、`CrmStoreSyncClient`、`CrmStoreSyncService`、`NotificationStreamRegistry`、`AuthService`、`ApiController`、`UserService`、`TaskService`、`TaskRepository`、`LogService` 及对应 JUnit 回归测试。
- `pandora-app`：`src/domain.js`、`src/app.js`、`src/crm.js` 及 `tests/domain.test.mjs`、`tests/session.ui.mjs`/`tests/crm.ui.mjs`。
- `web-admin`：`crm.js` 及 `tests/admin.ui.mjs`。
- 不涉及数据库表结构迁移，不修改 Android 原生 Java 源码。
