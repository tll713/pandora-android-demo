# Proposal

## Why

全项目排查（结合 [app-crm-ux](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md) 之外的现有遗留缺陷）暴露出跨端数据一致性、防重提交、Web 财务与人事细节以及后端接口冗余方面的多处问题：App 端除客户建档外其余写操作缺少幂等保护且跨权限业务详情泄露原始客户 UUID；Web 营收台账屏蔽了支付流水号、两种来源退款净额口径不统一、员工页编号与文案过期且缺少合同到期站内提醒；员工停用/调岗未联动处理 CRM 客户与旧审核人；Excel 纯数字单元格校验与 Demo 默认日期导致操作受阻；同时后端仍留存已下线公告接口、误导性 403 提示与 N+1 查询。本变更用于将这批已排查出的存量工程与一致性问题统一纳入规范修复。

## What Changes

- **补充 App CRM 写操作幂等性与跨权限脱敏**：
  - 为 App 端新建业务、创建会员、添加权益以及特别是**核销权益**接口增加 `X-Pandora-Write-Key` 与 `WriteReceiptService` 幂等防重保护，防止弱网重试导致重复建单或权益多扣。
  - 修复 `CrmOperationsService.businessDetail()` 中“业务负责人非客户归属人”时前端 [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js#L219) 回退展示原始 `customerId`（UUID）的问题，改为展示非敏脱敏文案（如“受保护客户”），并确保 App 登出时可靠清理服务端内存 CRM 会话。
- **修复 Web 营收对账、退款口径与人事协同体验**：
  - 在 `CrmFinanceService` 与 Web 营收台账表单/明细中恢复受控的非敏交易流水号（`referenceNo`）录入、展示与查询（禁止填写客户手机号等个人隐私并做长度与格式约束），并统一手动营收与商城导入订单在 `REFUNDED` 状态下的净额（`net`）会计口径。
  - 将 Web 员工详情「业务参与记录」统一为 `YW-...` 短业务编号；更新过期岗位权限提示文案；为 Web 管理端 `HR`/`ADMIN`/`FOUNDER` 增加 30 天内劳动合同到期站内提醒横幅（App 消息中心补充明确提示）；为 Web CRM 各列表补充输入即搜索体验，并对商城导入未分配负责人客户与 Demo 跨月演示区间增加直观提示。
- **补齐账号变更联动与 Excel 导入容错**：
  - Web 端停用员工账号时，若该员工名下仍分配有 `crm_customer_owners` 客户或待办负责业务，提示/要求先行交接或提供一键查明提示，防止客户对业务运营“隐身”；调部门/岗位未重选直属审核人时清理已失效的 `directReviewerId`。
  - 优化 `CrmExcelImport` 对纯数字文本列的单元格报错与兼容说明（明确行号、列名与处理方式）。
- **清理后端安全提示与冗余代码**：
  - 区分 `SecurityConfig` 中禁用 CRM 子路径（`denyAll()`）与后台管理越权的 403 错误返回文案；清理或下线前端已移除的公司公告（`announcements`）接口与 `/workspace` 载荷查询；消除 `ApiController` 在请求/日志/评论组装中的 N+1 用户查询。

## Capabilities

### New Capabilities

- `app-crm-write-idempotency-and-masking`: 定义手机 App 端 CRM 写操作（建业务、建会员、加权益、核销）的幂等键保护规则，以及跨权限业务详情的客户标识脱敏与登出清理行为。
- `web-crm-finance-and-staff-consistency`: 定义 Web 端营收流水号录入/查询、跨来源退款净额统一口径、员工参与业务短编号展示、合同到期 Web 提醒、CRM 列表即时搜索及 Demo 默认提示。
- `crm-account-lifecycle-and-import-ux`: 定义组织成员停用/调岗与 CRM 客户归属/直属审核人的一致性校验，以及 Excel 导入纯数字单元格校验提示改进。
- `platform-security-messages-and-cleanup`: 定义 `SecurityConfig` 禁用路由响应语义、已下线公告功能清理与 `ApiController` 用户组装查询优化。

### Modified Capabilities

无。项目当前尚未归档相关规范（`openspec/specs/` 为空）。

## Impact

- 涉及后端：`SecurityConfig.java`、`ApiController.java`、`UserService.java`、`CrmAppController.java`、`CrmOperationsService.java`、`CrmFinanceService.java`、`CrmExcelImport.java`、`DataSeeder.java` 与相关测试（`CrmWorkflowTest.java`、`AdminWorkflowTest.java`、`SecurityAndConcurrencyTest.java`）。
- 涉及前端：`pandora-app/src/crm.js`、`pandora-app/src/app.js`、`web-admin/crm.js`、`web-admin/app.js`、`web-admin/tests/admin.ui.mjs`、`pandora-app/tests/crm.ui.mjs`。
- 兼容 [optimize-app-crm-ux-and-stability](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md) 与 [align-app-directory-permissions](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/align-app-directory-permissions/proposal.md)，边界清晰无职责重叠。
