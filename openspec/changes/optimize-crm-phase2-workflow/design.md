# Design

## Context

当前二期 CRM（客户档案、会员与权益核销、业务记录、营收台账、员工档案与劳动合同、商城导入/同步）已落地在 `server/src/main/java/com/pandora/server/crm/*` 与 `web-admin/crm.js`，并配套 `crm-schema.sql` 与 `DataSeeder` 演示数据。但在对比甲方二期业务需求及实际界面（如 `127.0.0.1:8080/#business`）后，暴露出多处体验与权限脱节：
- `web-admin/crm.js` 第 13、241 行将后端上限 `participantLimit = 100` 直接写成 `已选 X / 100 人`；
- `CrmOperationsService.employees()` 对 `OPERATIONS` 账号限制仅返回同部门人员，且未排除 `ADMIN` 账号；
- `CrmOperationsService.saveCustomer()` 强制 `actor.requireManagement()`，导致业务运营无法自助建档与维护自己客户的备注/联系方式；
- `CrmOperationsService.business()` / `businessDetail()` 仅按 `crm_customer_owners` 过滤，忽略了直接担任 `crm_business.owner_id` 或 `crm_participants` 的协作成员；
- `CrmData.Customer` 缺少 `ownerName`；`CrmFinanceService` 选单仅显示裸 UUID；`CrmStaffService.staff()` 缺少合同覆盖状态与 CRM 岗位摘要。

此外，仓库中尚有一份未执行的独立提案 [CRM 手机化与 Excel 导入](../improve-crm-mobile-workflow/proposal.md)，聚焦于 App 端原生鉴权、Web 脱敏摘要及 `.xlsx` 模板导入。本设计定位为**对当前已上线 Web CRM 与后端接口的增量合理化修复**，所有字段扩展保持向后兼容。

## Goals / Non-Goals

- **Goals**：
  - 消除 `0 / 100 人` 带来的实际员工数误解，保留 100 人服务端与前端上限防护。
  - 畅通业务运营的日常建档、跨部门活动协作与客户归属查看。
  - 在不泄露客户隐私的前提下，提升财务选单和人事合同台账的可读性与闭环率。
- **Non-Goals**：
  - 不在本变更中重复实现 `improve-crm-mobile-workflow` 的 Android Keystore 密钥证明与 `.xlsx` 解析（由对应提案独立实施）。
  - 不新增绩效考核/奖金计算模块（符合甲方“现阶段仅留存业务负责人与参与记录作为参考”的边界）。
  - 不更改现有 `crm-schema.sql` 数据库表结构（仅调整查询投影、校验逻辑与前端展示）。

## Decisions

### 1. 参与员工计数与候选列表

- **真实人数展示**：在 `web-admin/crm.js` 的 `businessForm` 中，以当前表单渲染出的可选员工总数 `total = boxes.length` 作为分母：
  - 当 `total <= participantLimit`（如 16 人）时，显示 `已选 ${count} / ${total} 人`；
  - 当 `total > participantLimit` 时，显示 `已选 ${count} / ${total} 人（最多可选 ${participantLimit} 人）`，并在 `count >= participantLimit` 时禁用未勾选项。
- **跨部门与角色过滤**：修改 `CrmOperationsService.employees(Actor)`，向具备 `OPERATIONS` 权限的用户返回所有 `enabled = TRUE AND role <> 'ADMIN'` 的员工，按部门与姓名排序；编辑既有业务时，前端与后端 `validatePeople()` 继续兼容保留已存在于 `existing.business().ownerId()` 或 `existing.participants()` 中的历史账号。

### 2. 业务运营自助建档与业务可见范围

- **客户建档与编辑权限**：
  - 放开 `CrmOperationsService.saveCustomer(Actor, id, input)` 为 `actor.require(Job.OPERATIONS)`；
  - 新增客户（`id == null`）：若 `!actor.management()`，忽略或禁止指定他人作为 `ownerId`（若传入非空且非本人 ID 抛出 `BAD_REQUEST`），自动将该客户归属到 `actor.id()`；若 `actor.management()`，维持现有可选指定 `OPERATIONS` 负责人的规则。
  - 编辑客户（`id != null`）：先通过 `customer(actor, id)` 验证访问权限（运营只能改本人负责的客户），且非管理层不可修改 `ownerId`（或传入原 `ownerId` 保持不变，改派他人需 `actor.management()`）。
  - 对应更新 `web-admin/crm.js`：`primary.customers` 与 `customerDetail` 的「添加客户」「编辑客户」对 `OPERATIONS` 开放，但「业务运营负责人」下拉框仅在 `management()` 时允许改派，非管理层显示只读归属或默认归属本人。
- **客户详情展示负责人**：扩展 `CrmData.Customer` 与 `CUSTOMER_COLUMNS` 关联 `users u ON u.id = o.user_id` 返回 `ownerName`，并在 `customerDetail()` 的 `detailGrid` 中展示「业务运营负责人」。
- **业务记录双重可见范围**：
  - 将 `CrmOperationsService.business(Actor)` 与 `businessDetail(Actor, id)` 的过滤条件扩展为：
    `management = TRUE OR 客户归属本人(crm_customer_owners) OR 业务负责人为本人(b.owner_id = :actor) OR 本人在参与员工中(EXISTS crm_participants)`。
  - 注意写操作边界：仅「客户归属人」或「业务负责人」及管理层可修改业务或维护参与人员；仅作为参与员工但非客户归属人/业务负责人的成员可查看详情但不可越权修改客户档案或他人业务（需在 `saveBusiness` / `assignBusinessStaff` 中核对写权限）。

### 3. 财务可读性与人事列表增强

- **财务非敏短编号**：`CrmFinanceService.businessChoices` 与 `report` 继续不返回 `customerName`、`phone` 或自由文本 `notes`，增加从业务 ID 派生的可读短码或业务序列展示（例如 `BIZ-` 前缀短码 + 业务类型 + 业务日期），并在管理层查看业务详情时提供关联营收汇总。
- **员工档案状态与岗位标签**：扩展 `CrmStaffService.staff(Actor)` 聚合查询每位员工的当前有效合同数、30 天内临期标记以及 `crm_roles` 岗位集合（以向后兼容的可选字段返回），在 `web-admin/crm.js` 的 `staffPage()` 表格中展示「合同状态」和「CRM 岗位」列。

## Risks / Trade-offs

- **商业客户名称与业务标题隐私**：若以后落地 `improve-crm-mobile-workflow`，Web 端客户与业务列表需收敛为脱敏摘要。本次扩展 `ownerName` 与放开运营自助建档均严格遵循“仅返回给已授权的客户归属人或管理层”，且财务接口不新增 `customerName` 或 `title`，与后续脱敏边界无冲突。
- **已有 UI 测试耦合**：`web-admin/tests/admin.ui.mjs` 目前直接断言 `已选 0 / 100 人`（在 101 个 mock 员工下），需同步更新为覆盖“常规 16 人显示 `已选 X / 16 人`”以及“101 人显示 `已选 X / 101 人（最多可选 100 人）`”两类用例。

## Migration Plan

1. 保持数据库表结构不变，先修改后端服务与单元测试并跑通 `CrmWorkflowTest`、`CrmStoreSyncTest`。
2. 更新 `web-admin/crm.js` 与 `web-admin/tests/admin.ui.mjs`，跑通浏览器 UI 回归测试。
3. 使用 `DataSeeder` 本地启动验证 `127.0.0.1:8080/#business`、普通业务运营账号、财务账号、人事账号与管理员账号的完整界面流程。
