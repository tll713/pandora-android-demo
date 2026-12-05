# Tasks

## 1. 利益相关者角色、团队视野与客户分级模型（第 2 项）

- [x] 1.1 在 [schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/schema.sql)、[crm-schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/crm-schema.sql) 与 `User` 实体中添加平滑幂等 DDL 扩展：`users.role` 支持 `'SHAREHOLDER'`，`crm_customers` 增加客户等级 `tier`（默认 `'NORMAL'`）及可选合并状态列，`crm_usage` 增加 `business_id`、`service_status`、`actor_id`、`voided`、`void_reason`，`crm_staff` 增加入职日期 `hired_on`，并新增 `crm_membership_reminders` 与多附件/续签支撑列；验证新旧库启动自动升级成功且原有数据无损失。
- [x] 1.2 更新 `CrmAccessService`、`UserService`、`SecurityConfig` 与 Web「组织与账号」表单，区分只读高管/股东（`managementRead` vs `managementWrite`）、开放股东查看全盘非敏摘要与汇总报表而严格拦截写接口，并实现部门负责人（本部门全员）与团队长（本部门普通员工）在 `OPERATIONS` 岗位下的团队级非机密客户协管范围；在 `CrmWorkflowTest` 和 `AdminWorkflowTest` 补充股东只读与机密大客户 `CONFIDENTIAL` 隔离矩阵测试。
- [x] 1.3 实现客户分级（`NORMAL` / `VIP` / `CONFIDENTIAL`）与建档同手机号/企业名称查重检测接口及 App 建档表单实时提示（有查看权引导打开原档，无查看权提示防重复），并同步更新 `pandora-app/tests/crm.ui.mjs` 与 `CrmWorkflowTest` 验证。

## 2. 六大业务线开展概览与手机端多维筛选（第 1 项）

- [x] 2.1 在 `CrmOperationsService`、`CrmController` 与 `CrmAppController` 新增按权限作用域统计各业务类型与交付状态的开展概览聚合接口（`businessOverview`），并在 Web [web-admin/crm.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/crm.js) 与 App [pandora-app/src/crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js) 渲染六大业务线开展统计卡片；在 `CrmWorkflowTest`、`admin.ui.mjs` 验证股东/创始人全局统计与运营按范围统计均严格隔离隐私。
- [x] 2.2 在 App [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js)「客户档案」与「业务记录」增加多维条件筛选栏（客户类型/重要分级/会员有效预警；业务类型/交付状态/日期范围）并增强本地与服务端关键词检索以兼容业务类型中文名称与负责人姓名，通过 `pandora-app/tests/crm.ui.mjs` 验证组合筛选与清除重置。

## 3. 会员权益模板、服务完成度追踪与年卡到期预警（第 3 项）

- [x] 3.1 扩展 `CrmOperationsService` 与 `CrmAppController` 的核销读写接口支持关联可选 `businessId`、更新核销服务状态（待交付/服务中/已完成）及记录执行人；同步在 App `entitlementForm` 与客户详情展示关联活动与完成状态，并补充客户详情维度的累计场次/回款汇总展示，通过 `CrmWorkflowTest` 与 `crm.ui.mjs` 验证闭环追踪。
- [x] 3.2 在服务端与 App `membershipForm` 引入常用会员等级权益模板预设（如票务年卡、商城金卡、私宴年度服务）一键带入默认值，新增 `crm_membership_reminders` 30 天内会员/年卡到期定时提醒任务（复用 `NotificationService` 向负责人及管理员发送 `membership-expiry` 提醒）及 App 到期筛选条件，并补充集成测试覆盖。

## 4. 线上商城同步控制台、手机号智能关联、客户合并与 Web 脱敏导入（第 4 项）

- [x] 4.1 在 Web 管理端 [web-admin/crm.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/crm.js) 与 `web-admin/app.js` 接入 `/api/crm/store/sync` 状态面板（启用状态、最近批次列表、脱敏失败摘要、手工立即同步与 `FAILED` 批次重试按钮，仅管理员/创始人可操作、股东只读），并通过 `web-admin/tests/admin.ui.mjs` 验证。
- [x] 4.2 增强 `CrmStoreService` 会员导入匹配规则：未填系统客户编号时按标准手机号自动绑定唯一既有客户、命中多条时返回行号定位提示，并在 `CrmAppController`、`CrmOperationsService` 与 App `crm.js` 实现管理员重复客户合并接口与界面流程（记审计日志）；补充 `CrmStoreSyncTest` 与 `CrmWorkflowTest` 验证合并后订单/会员/权益完整性。
- [x] 4.3 在 `CrmController` 与 Web 管理端新增管理员专属的无回显 `.xlsx` 脱敏直传导入端点与上传入口，确保接口响应体与前端页面仅返回新增/更新计数与脱敏规则报错（绝不出现客户姓名和手机号原文），通过 `CrmWorkflowTest` 隐私响应断言与 `admin.ui.mjs` 验证。

## 5. 年终业务回顾统计、误操作撤销、报表导出与人事扩展（第 5 项）

- [x] 5.1 扩展 `CrmStaffService`、`CrmOperationsService.participation` 与 Web 员工详情 / App [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js) & [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) 的「我的业务参与」，支持按年度/季度/起止日期筛选及非奖金化工作量汇总统计，开放 H5 浏览器与 Android 客户端共同访问，展示有权业务标题并支持直达业务详情；补充前后端测试验证。
- [x] 5.2 实现核销撤销/冲正返还可用次数、未结算手工营收删除、空置业务与草稿合同作废/删除等受控纠错接口（全链路写入 `OperationLogService` 审计记录，拦截关联下游单据的非法删改），并完善前端对应操作入口，通过 `CrmWorkflowTest` 与 UI 测试验证撤销后余额恢复与防误删约束。
- [x] 5.3 基于 Apache POI 为 Web 财务营收台账、人事员工参与汇总与 App 客户业务清单增加按各自权限和脱敏边界隔离的 `.xlsx` 报表导出（同步扩展 `CrmDeviceBridge` 导出保存能力），以及扩展 HR 员工入职日期、授权联系电话展示、合同续签归档流转、补充附件与可配置提前提醒天数；补充前后端导出与合同续签测试。

## 6. 全量系统集成回归与桌面/移动打包准备

- [x] 6.1 在仓库根目录执行 `.\server\mvnw.cmd -f server/pom.xml test`，在 `pandora-app` 目录运行 `npm.cmd run check`、`npm.cmd test` 及全套 UI 测试 `scripts/test-ui.mjs`，并使用 `build_android.py` 打包验证新原生桥接无回归，输出真机及桌面验证清单。

## Workflow follow-up

- 待所有开发与验收完成并确认后，配合 [fix-audited-crm-and-platform-issues](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/fix-audited-crm-and-platform-issues/proposal.md) 与 [optimize-app-crm-ux-and-stability](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md) 按依赖顺序执行 `openspec sync-specs` 与 `openspec archive`。
