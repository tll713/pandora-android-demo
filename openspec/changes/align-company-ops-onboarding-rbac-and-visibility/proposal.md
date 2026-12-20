# Proposal

## Why

在最近一次产品与业务流程检查中，当前系统暴露出四类不符合正常企业实际运转逻辑的结构性问题：

1. **账号创建与入职签合同割裂**：目前 `web-admin/app.js` 的「组织与账号」创建成员（`POST /api/admin/users`）与 `web-admin/crm.js` 的「员工档案」岗位补充、劳动合同登记（`crm_contracts`）、合同 PDF 上传及岗位权限分配被拆散在四个独立步骤与两个菜单中。按照正常公司的运转流程，员工或合作方应先签妥合同再办理入职建号，建号时必须一次录齐身份、岗位、合同信息与已签合同扫描件并原子生效。
2. **硬造抽象的“业务 / 业务记录”概念**：当前系统将「线上商城导入订单」与「线下高端私宴、企业参访、沙龙、票务、会员服务」混为一谈，统称为「客户与业务 / 业务记录（`crm_business` / `YW-...`）」，甚至强迫财务在「营收台账」记账前必须先选一条「业务记录」，员工回顾页也称为「我的业务参与」。这不符合真实企业中“客户档案 / 线下服务与活动事项 / 线上商城订单 / 财务营收”各司其职的日常运作语义。
3. **固定负责人与写死角色权限违背动态轮岗与交接需求**：现有客户表 `crm_customer_owners` 与 `crm_business.owner_id` 强绑定单一固定负责人，同时 `CrmAccessService` 对 `OPERATIONS_PARTNER` 和 `RESOURCE_PARTNER` 写死了硬编码权限（且 `FOUNDER` 无法自主配置岗位权限、管理员停用名下仍有客户的离职成员时会被强制报错阻断）。真实公司业务中，某类工作或某些客户本次由 A 经办、下次由 B 接手，应当采用“负责部门 + 动态功能权限与数据范围授权”的模式，支持管理员/创始人全局分配、部门主管本部门转授以及一键权限交接（A → B）。
4. **商城会员“活动/抽奖次数”与“返还/已省金额”缺乏角色与权限级字段隔离**：20 列线上商城导入表格中已包含 `activity_count`（活动参与次数）、`missed_prize_count`（未中奖次数）与 `saved_amount`（会员权益已省金额），但当前所有 `OPERATIONS` 权限人员在手机 App 端均可无差别查看全部数值，而创始人在 Web 管理端却缺少脱敏经营概览入口。按正常公司职责分离，抽奖/活动次数类核心经营数据应仅对创始人（及显式授权者）可见，返还/已省金额与订单资金数据应向获授对应职责的负责人员开放，普通一线经办人员仅看履约所需基础信息。

此外，本提案对未归档变更 `openspec/changes/harden-scale-storage-push-and-partner-rbac/specs/crm-stakeholder-roles-and-tiers/spec.md` 中关于 `OPERATIONS_PARTNER` 与 `RESOURCE_PARTNER` 硬编码固定权限的规范进行明确替代（supersede），统一收口为“组织身份与工作权限解耦 + 动态双层授权”。

## What Changes

- **合并「人事与账号」中心并实施建号即录齐合同（原子入职）**：
  - 将 Web 管理端「组织与账号」与「员工档案」合并为统一的「人事与账号」中心。
  - 创始人、系统管理员及具备「人事入职与合同管理（`HR_ONBOARDING`）」权限的成员可通过统一表单办理入职建号，在单事务中原子录入：完整基本身份（姓名、手机号、性别、18 位身份证号）、组织岗位（部门、组织身份、岗位名称、入职日期、直属审核人、职责）、首份合同（合同类型支持「劳动合同 / 劳务协议 / 实习协议 / 合伙协议 / 股东协议」，支持勾选「无固定期限/长期有效」，且**必须上传已签合同 PDF**）以及初始功能权限与数据范围；HR 建号受权限边界约束（不可建高管或授出全局/高危权限）。
  - 存量历史无合同或无 PDF 账号继续可用并标记「待补录合同 / 缺扫描件」；账号停用时不再被客户归属阻断，改为提供可选“一键交接后停用”，停用即自动收回全部功能权限、客户授权与下属转授权限，并提示归档有效合同。

- **彻底去“业务”化，按真实企业对象拆分四大模块**：
  - 拆分原「客户与业务 / 业务记录」为三个清晰视图：**「客户档案」**、**「事项登记」**、**「商城订单」**。
  - **「事项登记」**专用于线下服务与活动事项（保留既有 5 类：`线下赛演票务`、`高端私宴`、`企业参访`、`线下沙龙`、`会员服务`，新增 **`其他事项`**），关联客户改为可选（兼容公开沙龙/多客活动），编号前缀改为 `SX-`，取消固定负责人限制，记录「归属部门」「经办人」与「协同参与人」作为工作留痕；App 端「我的业务参与」同步改名为「我的事项参与」。
  - **「商城订单」**独立承接 20 列 `.xlsx / .csv` 导入及同步订单，以订单编号为主标识；Web 端维持个人隐私脱敏，App 端走设备密钥签名通道。
  - **「营收台账」**支持按 `sourceType`（`商城订单 / 服务事项 / 客户会员费 / 其他收入`）入账与统计，不再强迫财务必须先建一条事项单据才能登记会员费或其他经营收入。

- **取消固定负责人，建立“功能权限 + 数据范围”双层动态授权与分级交接体系**：
  - 规范组织身份称谓为「创始人 / 系统管理员 / 股东 / 合伙人 / 部门主管 / 团队长 / 员工」（原运营/资源合伙人统一展示为「合伙人」并取消写死权限；原部门负责人规范称呼为「部门主管」，平滑保留内部任务申请审批、日志评语与部门内授权职责）。
  - 用 10 项细粒度功能权限（`CUSTOMER_MANAGE`、`CONFIDENTIAL_CUSTOMER_VIEW`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW`、`MALL_IMPORT`、`REBATE_AMOUNT_VIEW`、`FINANCE_VIEW`、`FINANCE_MANAGE`、`HR_ONBOARDING`、`LOTTERY_METRICS_VIEW`）与 3 级数据范围（`ALL` 全公司、`DEPARTMENT` 本部门、`ASSIGNED` 指定授权客户 `crm_customer_grants`）替代原 3 项粗粒度岗位及 `crm_customer_owners`，并提供预设权限模板一键勾选。
  - 实行分级授权与级联回收：创始人与管理员可全局授权（`LOTTERY_METRICS_VIEW` 由创始人独享掌控）；部门主管可在自身已拥有的权限与本部门数据范围子集内向本部门下属动态转授或收回权限；一旦上级收回主管权限或主管被调离/停用，其转授给下属的对应权限自动级联失效并写入审计日志。
  - 在 Web 管理端与手机 App 端（`客户管理 → 权限交接` 快捷入口，面向管理员/创始人/部门主管）提供一键 **“权限移交（A → B）”**，原子完成“授予接任人 B + 收回原经办人 A”。

- **基于现有 20 列商城字段实施后端四层字段级裁剪与创始人 Web 概览**：
  - 保持现有 20 列线上商城导入模板与数据库导入链路完全兼容，将 `activity_count`、`missed_prize_count` 归为【抽奖/活动类】，将 `saved_amount`（界面标注为「返还/已省金额」）与订单/实付/退款金额归为【返还与资金类】，在 API 响应与 Excel 导出全链路执行四层物理裁剪：
    1. **创始人（`FOUNDER`）**：全局可见抽奖/活动类指标与返还/资金类指标；Web 管理端新增脱敏「会员活动与返还概览」（按脱敏客户编号呈现汇总与明细，零 PII），App 端客户详情完整可见；
    2. **系统管理员（`ADMIN`）**：负责系统管理与商城脱敏导入，默认不返回、不展示、不导出抽奖/活动次数（仅当创始人显式授予 `LOTTERY_METRICS_VIEW` 时可见）；
    3. **获授 `REBATE_AMOUNT_VIEW` 或 `FINANCE_*` 权限的负责人员**：在自身数据范围内可见返还/已省金额及订单实付/退款，服务端置空且导出剔除抽奖/活动次数；
    4. **仅获基础客户/事项/订单权限的普通经办人**：两类敏感指标均置空且导出剔除对应列，仅保留履约与物流所需字段。

## Capabilities

### New Capabilities

- `hr-onboarding-with-contract`: 统一「人事与账号」中心、单事务原子入职建号（强制完整身份、岗位、五类合同协议与已签 PDF 扫描件、无固定期限选项）、HR 建号权限边界及历史账号缺件标记。
- `dynamic-permission-delegation-and-handover`: 组织身份与 10 项细粒度功能权限及 3 级数据范围（`ALL / DEPARTMENT / ASSIGNED`）解耦、负责部门 + 动态客户授权模型、部门主管分级授权与上级收权级联失效、以及 Web/App 一键权限移交（A → B）。

### Modified Capabilities

- `crm-stakeholder-roles-and-tiers`: 规范「合伙人」「部门主管」称谓、解除合伙人硬编码固定权限（取代 `harden-scale-storage-push-and-partner-rbac` 对应段落）、将机密核心客户访问改为由 `CONFIDENTIAL_CUSTOMER_VIEW` 显式授权控制、并保留股东只读脱敏边界与内部任务/日志审批链。
- `crm-account-lifecycle-and-import-ux`: 取消账号停用时因客户归属造成的硬阻断，升级为停用前可选一键交接、停用即自动收回全部功能权限与客户授权（含主管级联回收）及提示归档合同。
- `crm-business-overview-and-filters`: 全面去“业务”化，拆分「事项登记」（6 类、客户可选、无固定负责人、编号 `SX-`）与独立「商城订单」视图，同步调整开展概览、多维筛选、整卡点击交互与统一样式。
- `mall-order-domain-and-visibility`: 维持 20 列模板不变，在 API 与 Excel 导出中实施四层敏感字段裁剪（创始人看抽奖/活动+返还、管理员默认不看抽奖/活动、返还/财务授权人看返还/金额、基础经办人两类隐藏），并为创始人新增 Web 脱敏「会员活动与返还概览」。
- `web-crm-finance-and-staff-consistency`: Web「营收台账」支持按 `商城订单 / 服务事项 / 客户会员费 / 其他收入` 入账与汇总，单据编号同步 `SX-` 与订单编号；原员工档案、合同到期提醒（跳过无固定期限）与列表检索合入「人事与账号」。
- `crm-staff-review-corrections-and-exports`: 「员工业务参与 / 我的业务参与」更名为「员工事项参与 / 我的事项参与」，统计口径调整为经办与协同参与 6 类服务事项；Excel 导出按四层字段权限动态裁剪列；合同管理支持 5 类协议与无固定期限开关。
- `app-crm-navigation-layout`: 手机 App「公司」页子标签由「客户与业务」更名为「客户管理」，按动态权限显示；内部工作区划分为「客户档案」「事项登记」「商城订单」及管理员/创始人/部门主管可见的「权限交接」快捷入口。

## Impact

- **数据库与迁移**：[crm-schema.sql](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/resources/crm-schema.sql)、启动幂等 DDL 与存量迁移脚本、[DataSeeder.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/DataSeeder.java)。
- **后端服务与接口**：[User.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/model/User.java)、[UserService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/UserService.java)、[ApiController.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/ApiController.java)、[SecurityConfig.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/SecurityConfig.java)、[CrmData.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmData.java)、[CrmAccessService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmAccessService.java)、[CrmStaffService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmStaffService.java)、[CrmOperationsService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmOperationsService.java)、[CrmFinanceService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmFinanceService.java)、[CrmExportService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmExportService.java)、[CrmStoreService.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmStoreService.java)、[CrmController.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmController.java)、[CrmAppController.java](file:///D:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmAppController.java)。
- **Web 管理端**：[web-admin/app.js](file:///D:/2026code/pandora/pandora-android-demo/web-admin/app.js)、[web-admin/crm.js](file:///D:/2026code/pandora/pandora-android-demo/web-admin/crm.js)、`web-admin/styles.css`。
- **手机 App 端**：[pandora-app/src/app.js](file:///D:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js)、[pandora-app/src/crm.js](file:///D:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js)、[pandora-app/src/domain.js](file:///D:/2026code/pandora/pandora-android-demo/pandora-app/src/domain.js)、`pandora-app/src/mobile.css`。
- **自动化测试**：后端测试 `server/src/test/java/com/pandora/server/`（含 `AdminWorkflowTest.java`、`CrmWorkflowTest.java`、`CrmPhase2WorkflowTest.java`、`ScaleStoragePushAndPartnerRbacTest.java`、`SecurityAndConcurrencyTest.java` 及新增权限/入职/字段隔离测试）与前端 Playwright 用例 `pandora-app/tests/`（`crm.ui.mjs`、`directory.ui.mjs`、`ui.layout.smoke.mjs`、`reviewers.ui.mjs` 等）。
