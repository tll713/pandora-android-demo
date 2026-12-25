## 1. P0-1 消除 CRM 跨权限串权与客户 PII 泄露

- [x] 1.1 在 `CrmOperationsService` 中拆分 `:hasCustomerPerm` / `:custScope`、`:hasServicePerm` / `:itemScope`、`:hasMallPerm` / `:orderScope`，移除 `customerScopeForBusiness()` 跨权限抬升，并在 `LEGACY_BUSINESS_SCOPE` 两分支分别强校验对应权限
- [x] 1.2 在 `serviceItems`、`business`、`queryBusinessTable` 中使用 `CUSTOMER_PII_VISIBLE_COND` 控制 `customer_name` 投影与 `c.name` 搜索；修复 `appMallOrdersForExport` 改用 `customerScope(actor)` 并在无权看客户时置空 `memberNotes`；修复 `memberMetricsOverview` 范围取值

## 2. P0-2 补齐 CONFIDENTIAL 机密客户全链路隔离

- [x] 2.1 在 `CrmOperationsService` 的 `SERVICE_ITEM_SCOPE`、`MALL_ORDER_SCOPE` 与 `businessDetail` 的 `canEdit` 中补齐 `CONFIDENTIAL` 屏障，防止无机密权限成员查看/编辑/删除机密客户关联事项或商城订单
- [x] 2.2 在 `CrmOperationsService.remindExpiringMemberships` 中按 `c.tier` 过滤机密客户到期提醒接收人；在 `CrmAccessService.applyInitialOnboardingPermissions` 中禁止无权或非全局 HR 授予机密/无权客户；在 `CrmFinanceService.scopeCondition` 的 `DEPARTMENT` / `ASSIGNED` 分支补齐机密客户隔离（保留 `ALL` 全局总账完整）

## 3. P0-3 封堵普通人事自我提权与擅自复权

- [x] 3.1 在 `HrOnboardingService.updateMember` 中禁止修改本人账号（403）并禁止非全局写权限切换目标账号 `enabled` 状态（403）
- [x] 3.2 在 `web-admin/crm.js` 中对非全局写管理身份隐藏本人行的编辑/临时停用/办理离职入口，并仅向全局写管理身份显示「重新启用此账号」复选框

## 4. P0-4 修复 Android 商城导入模板下载桥接参数不匹配

- [x] 4.1 修改 `pandora-app/src/crm.js` 中 `downloadTemplate()` 为单参数调用 `bridge.saveTemplate(encodeBase64Chunks(bytes))`，与 `CrmDeviceBridge.saveTemplate(String)` 保持严格一致
- [x] 4.2 在 `pandora-app/tests/crm.ui.mjs` 的 `PandoraCrmDevice.saveTemplate` mock 中增加 `arguments.length === 1` 断言防止再次出现参数数量偏差

## 5. 回归测试与验收

- [x] 5.1 在后端测试（`CompanyOpsOnboardingRbacAndVisibilityTest` 等）补充 P0-1、P0-2、P0-3 的正反例回归测试并运行 `.\mvnw.cmd -f server/pom.xml test` 全部通过
- [x] 5.2 在 `web-admin/tests/admin.ui.mjs` 与 `pandora-app/tests/crm.ui.mjs` 补充对应回归断言，运行 `npm.cmd test`、`npm.cmd run check`、`node pandora-app/tests/crm.ui.mjs`、`node web-admin/tests/admin.ui.mjs` 全部通过
