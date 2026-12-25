## Context

基于公司全流程只读审查，已确认 4 项 P0 级缺陷：`CrmOperationsService` 跨权限串权与客户 PII 泄露、`CONFIDENTIAL` 机密客户隔离缺口、`HrOnboardingService.updateMember` 缺少自我修改与启停保护，以及 `pandora-app/src/crm.js` 与 `CrmDeviceBridge.java` 的 `saveTemplate` 参数个数不匹配。相关逻辑涉及 `CrmOperationsService`、`CrmAccessService`、`CrmFinanceService`、`HrOnboardingService`、`pandora-app/src/crm.js`、`web-admin/crm.js` 及对应自动化测试。

## Goals / Non-Goals

- **Goals**: 彻底堵住跨权限串权与客户姓名/会员备注泄露、机密客户跨模块击穿、普通人事自我提权与擅自复权、Android 实机模板下载桥接崩溃；保持现有合规用例与数据库结构不变。
- **Non-Goals**: 不改动数据库 Schema；不处理 P1/P2/P3 审查清单；不在本次变更中重新构建交付 APK。

## Decisions

1. **权限域与客户姓名解耦（P0-1）**
   - 移除 `CrmOperationsService.customerScopeForBusiness()` 跨权限取最高范围的做法。
   - 在 `bindServiceScope`、`bindMallScope`、`bindAllBizScope` 中分别绑定 `:hasCustomerPerm` / `:custScope`（仅来自 `CUSTOMER_MANAGE`，只读管理视角视为 `ALL`）、`:hasServicePerm` / `:itemScope`、`:hasMallPerm` / `:orderScope`。
   - 定义 `CUSTOMER_PII_VISIBLE_COND` 统一约束 `customer_name` 投影与 `c.name` 模糊搜索，仅当 `:allAccess = TRUE` 或（`:hasCustomerPerm = TRUE` 且满足 `CUSTOMER_ACCESS_COND`）时放行。
   - 在 `LEGACY_BUSINESS_SCOPE` 的非商城服务事项分支和商城订单分支分别强制要求 `:hasServicePerm = TRUE` 与 `:hasMallPerm = TRUE`。
   - `appMallOrdersForExport` 改用 `customerScope(actor)` 绑定，并在 `!canView` 时置空 `memberNotes`。
   - `memberMetricsOverview` 不再受 `SERVICE_ITEM_MANAGE` 范围抬升：持有 `CUSTOMER_MANAGE` 时取 `CUSTOMER_MANAGE` 范围，否则取 `MALL_ORDER_VIEW` 范围（只读管理视角视为 `ALL`）。

2. **统一机密客户屏障（P0-2）**
   - 在 `SERVICE_ITEM_SCOPE` 与 `MALL_ORDER_SCOPE` 外层增加 `b.customer_id IS NULL OR :canSeeConfidential = TRUE OR NOT EXISTS (SELECT 1 FROM crm_customers c_conf WHERE c_conf.id = b.customer_id AND c_conf.tier = 'CONFIDENTIAL')`，并在 `businessDetail.canEdit` 中同步校验机密权限，防止无机密权限者查看、修改或删除机密客户事项与订单。
   - `remindExpiringMemberships` 一并读取 `c.tier`，当客户为 `CONFIDENTIAL` 时仅通知管理员、创始人以及同时持有 `CONFIDENTIAL_CUSTOMER_VIEW` 的已授权或同部门客户管理人员。
   - `CrmAccessService.applyInitialOnboardingPermissions` 对非全局写管理身份校验其具备 `CUSTOMER_MANAGE` 且可访问目标客户（同部门且符合 `CUSTOMER_ACCESS_COND` 与机密分级）。
   - `CrmFinanceService.scopeCondition` 在 `DEPARTMENT` / `ASSIGNED` 分支增加 `:canSeeConfidential` 屏障；`ALL` 范围保持公司总账全量汇总准确。

3. **HR 更新成员硬约束（P0-3）**
   - `HrOnboardingService.updateMember` 增加 `actor.id().equals(targetUserId)` 返回 403，以及 `!actor.managementWrite() && target.isEnabled() != enabled` 返回 403。
   - `web-admin/crm.js` 在非 `isMgmtWrite()` 时隐藏本人行的编辑、临时停用与办理离职入口，并仅向 `isMgmtWrite()` 渲染「重新启用此账号」复选框。

4. **Android 模板下载单参桥接契约（P0-4）**
   - 保持 `CrmDeviceBridge.saveTemplate(String base64)` 单一明确签名（避免部分 Android WebView 版本对重载 `@JavascriptInterface` 方法名存在兼容风险）。
   - 将 `pandora-app/src/crm.js` 调用改为 `bridge.saveTemplate(encodeBase64Chunks(bytes))`，并在 `pandora-app/tests/crm.ui.mjs` 的 `PandoraCrmDevice.saveTemplate` mock 中增加 `arguments.length === 1` 断言。

## Risks / Trade-offs

- 若既有调用依赖“仅持 `MALL_ORDER_VIEW(ALL)` 即可查看/检索客户姓名”或“通过旧 `/business` 拉取跨权限类型记录”，收紧后将按最小权限原则返回脱敏或空结果；需完整回归 `CrmWorkflowTest`、`CrmPhase2WorkflowTest`、`ScaleStoragePushAndPartnerRbacTest` 与 `CompanyOpsOnboardingRbacAndVisibilityTest`。
- 源码修复完成后，已安装的旧版 Android APK 仍需在后续发布流程中重新构建才能获得 `crm.js` 修复。

## Migration Plan

纯代码与测试变更，无数据库迁移。实施并完成全部前后端回归测试后，可归档本变更并视需要安排后续 P1 修复与 APK 重建。
