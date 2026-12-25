## Why

公司全流程只读审查发现 4 项 P0 级阻断与越权隐患：

1. `CrmOperationsService` 中 `customerScopeForBusiness()` 跨权限取最高范围且 `LEGACY_BUSINESS_SCOPE` 缺少分支权限校验，导致仅持 `MALL_ORDER_VIEW(ALL)` 的成员可绕过 `SERVICE_ITEM_MANAGE` 与 `CUSTOMER_MANAGE` 查看全公司关联客户的服务事项、明文客户姓名及导出 `member_notes`。
2. `CONFIDENTIAL` 机密客户隔离存在多处缺口：`SERVICE_ITEM_SCOPE` / `businessDetail.canEdit`、`MALL_ORDER_SCOPE`、`remindExpiringMemberships`、`CrmAccessService.applyInitialOnboardingPermissions` 及非全局 `CrmFinanceService.scopeCondition` 未统一拦截机密客户，导致无机密权限的部门成员可读取、修改甚至删除机密客户的服务事项。
3. `HrOnboardingService.updateMember` 未校验自我修改与非管理员启停切换，仅持 `HR_ONBOARDING` 的普通员工可通过 `PUT /api/hr/users/{id}` 给自己升职为 `TEAM_LEAD` / `PARTNER`、停用自己或重新启用已离职账号（且 Web 端也向本人展示了编辑/停用按钮和启停复选框）。
4. `pandora-app/src/crm.js` 调用 `bridge.saveTemplate(base64, 'mall-orders-template.xlsx')` 传入 2 个参数，与 Android 原生 `CrmDeviceBridge.saveTemplate(String base64)` 的 1 参数签名不匹配，导致所有 Android 实机下载商城导入模板必败。

## What Changes

- 拆分 `CrmOperationsService` 各域权限与数据范围绑定（`:hasCustomerPerm` / `:custScope`、`:hasServicePerm` / `:itemScope`、`:hasMallPerm` / `:orderScope`），彻底消除跨权限串权，并对无客户管理权的导出隐藏 `memberNotes`。
- 在服务事项可见性与可编辑判定、商城订单查询与导出、30 天会员到期提醒、非全局财务查询范围及入职初始客户授权中补齐统一的 `CONFIDENTIAL` 机密隔离。
- 在 `HrOnboardingService.updateMember` 禁止任何调用方通过该接口修改本人账号，禁止非管理写权限（`!actor.managementWrite()`）通过该接口切换账号 `enabled` 状态（防止重新启用已离职账号或绕过离职校验停用），并同步收紧 Web 管理端人事列表与编辑表单显隐。
- 修正 `pandora-app/src/crm.js` 中 `bridge.saveTemplate(...)` 调用为单参数，并在 `pandora-app/tests/crm.ui.mjs` 的桥接 mock 中增加参数个数断言以防回退。
- **Out of Scope**：P1/P2/P3 审查项及重新构建交付 APK 留待后续独立变更处理。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `mall-order-domain-and-visibility`: 细化商城订单与兼容业务接口的跨权限隔离、客户姓名/会员备注裁剪及机密客户屏蔽规则。
- `crm-stakeholder-roles-and-tiers`: 补全 `CONFIDENTIAL` 机密客户在服务事项读写删、会员到期提醒、入职初始授权及非全局财务视图中的隔离要求。
- `crm-account-lifecycle-and-import-ux`: 明确非管理员人事（`HR_ONBOARDING`）成员维护接口的防自改、防自提权与禁启停边界。
- `android-native-file-and-export`: 约束 Android JS Bridge `saveTemplate` 单参数调用契约与前端测试参数数量校验。

## Impact

- `server`：`CrmOperationsService`、`CrmAccessService`、`CrmFinanceService`、`HrOnboardingService` 及对应 JUnit 回归测试。
- `pandora-app`：`src/crm.js`、`tests/crm.ui.mjs`。
- `web-admin`：`crm.js`、`tests/admin.ui.mjs`。
- 不涉及数据库表结构迁移，不修改 Android 原生 Java 源码。
