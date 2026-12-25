## 1. P1-#5 财务记账删后重录与同批次号退款防丢账

- [x] 1.1 修改 `CrmController.createRevenue`，当客户端传入非空 `X-Pandora-Write-Key` 时始终使用 `operation = "crm-revenue"` 与该提交键去重；仅未传提交键且 `referenceNo` 非空时保留请求体哈希兼容去重
- [x] 1.2 修改 `CrmFinanceService.deleteRevenue`，在同一事务内清理指向该待收款 ID 的 `write_receipts` 回执

## 2. P1-#6 Web 财务零 PII 脱敏与写入范围校验

- [x] 2.1 修改 `CrmFinanceService.businessChoices` 不返回明文 `title`（置空），并按 `FINANCE_MANAGE` 的 `DataScope` 与非全局机密客户屏障过滤可选事项
- [x] 2.2 修改 `CrmFinanceService.save`，新增时按 `FINANCE_MANAGE` 范围校验（`OTHER` 要求 `ALL`，`SERVICE_ITEM`/`MEMBERSHIP_FEE` 须在范围与机密边界内）；编辑时禁止更换 `MEMBERSHIP_FEE` 的 `customerId`
- [x] 2.3 修改 `web-admin/crm.js` 权限分配表单，首次勾选全局性财务/人事/导入/抽奖权限且 `ALL` 可选时默认预选 `ALL`

## 3. P1-#7 返还/抽奖 DataScope 与会员保存防篡改/防 500

- [x] 3.1 在 `CrmAccessService.Actor` 增加 `rebateScope()` 与 `lotteryScope()`，并在 `CrmOperationsService` 各详情、摘要、概览、支付状态筛选与 App 导出中逐行按范围生效
- [x] 3.2 修改 `CrmOperationsService.saveMembership`，更新前对可空 `startsOn`/`endsOn` 判空防 NPE 500，并阻止无对应权限者新建或篡改 `savedAmount`/`activityCount`/`missedPrizeCount`

## 4. P1-#8 商城多页自动同步游标修复

- [x] 4.1 在 `CrmStoreSyncClient` 增加默认方法 `fetch(cursor, initialPage)`，并在 `HttpCrmStoreSyncClient` 仅对 `initialPage == true` 应用 `overlapSeconds` 前移且不携带错位 `afterId`
- [x] 4.2 修改 `CrmStoreSyncService.poll` 传入 `fetched == 0`

## 5. P1-#12 SSE 实时推送即时吊销与票据复核

- [x] 5.1 修改 `NotificationStreamRegistry`，绑定 `sessionId`、限制单用户最大并发连接数（超出淘汰最旧连接），提供 `disconnectSession(sessionId)` 与 `disconnectUser(userId)` 并同步清理关联未消费票据
- [x] 5.2 在 `AuthService`、`ApiController` 与 `UserService` 中接入退出断开当前会话 SSE、改密/重置密码/停用/组织变更事务提交后断开用户全部 SSE，并在 `GET /api/notifications/stream` 消费票据时复核账号状态与撤销会话表

## 6. P1-#14 收紧部门主管任务与日志可见角色边界

- [x] 6.1 更新 `TaskService`、`TaskRepository` 与 `LogService`，限定 `DEPT_MANAGER` 的同部门目标角色仅含 `DEPT_MANAGER`、`TEAM_LEAD`、`EMPLOYEE`，排除 `FOUNDER`/`ADMIN`/`SHAREHOLDER`/各类 `PARTNER`
- [x] 6.2 同步更新 `pandora-app/src/domain.js` 的 `canViewLog` / `canSeeUser` 与后端保持一致

## 7. P1-#17 修复 App 退出不清空 CRM 权限与设备密钥

- [x] 7.1 修改 `pandora-app/src/app.js`，任意退出路径（主动退出、401、改密）均强制调用 `crm.reset(true)`，并在 `loadWorkspace()` 中同步等待/刷新 `crm.updateAccess()`
- [x] 7.2 修改 `pandora-app/src/crm.js`，确保新账号或首次拉取 `/crm/access` 失败时不沿用旧账号 `accessInfo`

## 8. 回归测试与验收

- [x] 8.1 在后端测试中补充 P1-#5、#6、#7、#8、#12、#14 的正反例回归测试，并运行 `.\server\mvnw.cmd -f server/pom.xml test` 全部通过
- [x] 8.2 在 `pandora-app/tests/domain.test.mjs`、`pandora-app/tests/crm.ui.mjs` 与 `web-admin/tests/admin.ui.mjs` 补充 P1-#6、#14、#17 回归断言，运行 `npm.cmd test`、`npm.cmd run check` 及对应浏览器 UI 测试全部通过
