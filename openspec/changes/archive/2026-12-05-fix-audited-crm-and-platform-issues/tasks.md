# Tasks

## 1. App CRM 写入幂等、跨权限脱敏与登出清理

- [x] 1.1 在 [CrmAppController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmAppController.java) 为 `createBusiness`、`createMembership`、`entitlement` 和 `usage` 接入 `X-Pandora-Write-Key` 与 `WriteReceiptService` 幂等防重保护，并在 `CrmWorkflowTest` 中验证同键重试不重复建单、不重复扣减权益以及不同请求体冲突拦截。
- [x] 1.2 在 [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js) 为业务、会员、权益和核销表单按提交动作与请求体维护并复用 `X-Pandora-Write-Key`，修复跨权限业务详情 `b.customerName || b.customerId` 泄露原始客户 UUID 问题为脱敏文本，补充详情集合字段空安全兜底及核销前置校验的表单内提示，并通过 `pandora-app/tests/crm.ui.mjs` 浏览器验证。
- [x] 1.3 优化 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) 与 `crm.js` 的登出及会话失效流程，确保触发退出时可靠等待或送达 `/api/app/crm/session/revoke` 清理服务端 CRM 会话状态，并补充 `pandora-app/tests/session.ui.mjs` 与 `crm.ui.mjs` 回归验证。

## 2. Web 营收对账、退款口径与人事合同协同

- [x] 2.1 在 [CrmFinanceService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmFinanceService.java) 恢复 `reference_no` 受控非敏流水单号查询与格式白名单校验（禁止混入手机号、汉字等个人隐私），统一手工营收与商城订单在 `REFUNDED` 状态的净额会计口径并更新 `DataSeeder` 与 `CrmWorkflowTest` 断言验证。
- [x] 2.2 更新 [web-admin/crm.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/crm.js) 营收表单与明细列恢复流水单号录入与筛选，将员工详情「业务参与记录」统一展示 `YW-...` 短编号，修正岗位权限配置说明文案，并在营收为空时针对跨月统计区间给出友好提示；同步更新 `web-admin/tests/admin.ui.mjs` 断言并验证通过。
- [x] 2.3 在 [web-admin/app.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/app.js) 与 `web-admin/crm.js` 为 `HR`/`ADMIN`/`FOUNDER` 增加 30 天内劳动合同到期站内提醒入口（附 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) `contract-expiry` 消息详情指引），同时为 Web CRM 列表开放输入即搜索与商城导入未分配客户标识；通过 `admin.ui.mjs` 与 `mobile-details.ui.mjs` 验证。

## 3. 账号变更联动与 Excel 导入体验优化

- [x] 3.1 在 [UserService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/UserService.java) 与 Web 账号编辑交互中增加停用员工时的 CRM 名下客户/待办业务检查与交接提示，并在成员变更部门或角色且未提供新有效直属审核人时自动清理失效 `directReviewerId`；补充 `AdminWorkflowTest` 与 `CrmWorkflowTest` 用例验证。
- [x] 3.2 优化 [CrmExcelImport.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmExcelImport.java) 对非文本格式单元格的错误信息指引（明确工作表、行号、列名及文本/英文单引号操作建议），并评估对 11 位纯数字联系电话单元格的安全兼容读取，补充 `CrmWorkflowTest` 解析单元测试验证。

## 4. 安全文案修正、废弃公告清理与查询性能优化

- [x] 4.1 修改 [SecurityConfig.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/SecurityConfig.java) 区分被 `denyAll()` 禁用的 CRM 子路径与管理后台越权响应文案；清理 [ApiController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/ApiController.java) 中 `/workspace` 已废弃的公告查询及冗余加载，并将申请/日志/评论的用户映射组装重构为批量查询，补充 `SecurityAndConcurrencyTest` 与 `AdminWorkflowTest` 验证。

## 5. 全量回归验证

- [x] 5.1 在仓库根目录执行 `.\server\mvnw.cmd -f server/pom.xml test`，在 `pandora-app` 目录执行 `npm.cmd run check`、`npm.cmd test` 及完整 UI 自动化测试 `scripts/test-ui.mjs`，确认全部新增与既有测试通过且无回归。

## Workflow follow-up

- 待全部修改实现与回归验收完成后，协同 [align-app-directory-permissions](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/align-app-directory-permissions/proposal.md) 与 [optimize-app-crm-ux-and-stability](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md) 统一执行 OpenSpec `sync-specs` 与 `archive`。
