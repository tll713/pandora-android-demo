# Design

## Context

本变更围绕甲方二期需求原文中仍存在缺口的 5 大领域展开（背景见 [proposal.md](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/fulfill-crm-phase2-requirements/proposal.md)）。现有系统已完成基础数据库（[crm-schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/crm-schema.sql)）、后端 CRM 接口与 Web/App 双端基础页面，但此前受限于先期交付节奏，Web 端保留严格脱敏列表，App 端与商城/年卡/股东/年终统计能力尚未全部闭环。本设计与已规划的 [fix-audited-crm-and-platform-issues](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/fix-audited-crm-and-platform-issues/proposal.md) 及 [optimize-app-crm-ux-and-stability](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md) 正交互补：前两个变更先解决闪退、遮挡、幂等、对账单号与底层修补，本变更专注补齐二期业务功能深度。

## Goals / Non-Goals

**Goals:**
- 保持既有“Web 不泄露客户个人明文、App 专属设备认证保护私有资料”的安全模型不被破坏，同时解决业务概览缺失与桌面端上传不便的问题。
- 所有数据库表结构变更遵循项目既有 `schema.sql` / `crm-schema.sql` 风格，使用幂等 DDL（先查 `information_schema` 或 `CREATE TABLE IF NOT EXISTS`）实现老库平滑升级零丢数据。
- 让业务运营主管、股权投资股东、财务、人事与普通员工都能以对应粒度看清自己职责内的客情、业务开展、年卡服务完成状态与年度参考数据。

**Non-Goals:**
- 不做“自动化绩效奖金计算公式”或工资核算模块（严格遵守甲方“不直接决定绩效或计算奖金，仅保存与汇总工作参与参考”边界）。
- 不做外部商城双向写回推送（仍保持商城为上游源、Pandora 拉取/导入并整合）。
- 不涉及旧历史 APK 目录清理（留作后续发布流水线治理）。

## Decisions

1. **股权投资股东只读角色建模（`SHAREHOLDER` vs `crm_roles` 扩展）**
   - **决定**：在 `users.role` ENUM 扩展 `'SHAREHOLDER'`（中文显示「股东 / 只读高管」），并在 [schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/schema.sql) 使用与 `change_requests.status` 同款的 `information_schema` 检查 + `ALTER TABLE users MODIFY COLUMN role ENUM(...)` 实现在线升级。
   - **权限行为**：在 Web 管理端与 [CrmAccessService](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmAccessService.java) 中，`Access` 区分 `managementRead`（`ADMIN`, `FOUNDER`, `SHAREHOLDER` 为 `true`）与 `managementWrite`（仅 `ADMIN`, `FOUNDER` 为 `true`）。`SHAREHOLDER` 在 Web 管理端拥有所有看板、摘要、营收汇总、员工档案/参与统计的**只读查询权**，但在所有 `POST`/`PUT`/`DELETE` 写接口、`/crm/store/sync` 触发、`/crm/contracts/*/file` 附件下载（或按敏感策略限制合同 PDF 原件）及个人资料隐私字段上严格拦截。在普通通讯录与任务体系中，决定默认赋予 `SHAREHOLDER` 只看本人或按显式配置，不默认打开全员私密日志，避免越权干扰。
   - **替代方案**：仅在 `crm_roles` 增加 `SHAREHOLDER` 标签而不动 `users.role`。因投资股东可能不隶属于任何业务部门且在「组织与账号」中本身就是一个顶层身份，加入 `users.role` 更自然，且可避免普通员工误被多选叠加成高管。

2. **运营部门团队级协管范围扩展**
   - **决定**：在 `CrmAccessService.Actor` 注入当前用户在 `users` 中的 `role` 与 `department`。当 `OPERATIONS` 员工同时为 `DEPT_MANAGER` 时，可查看本部门在用成员作为 `owner_id` 的客户；当为 `TEAM_LEAD` 时，可查看本部门 `EMPLOYEE` 作为 `owner_id` 的客户（与 [align-app-directory-permissions](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/align-app-directory-permissions/proposal.md) 的组织层级思想完全同源！）。
   - **安全护栏**：`crm_customers` 增加 `tier VARCHAR(20) NOT NULL DEFAULT 'NORMAL'`（`NORMAL` / `VIP` / `CONFIDENTIAL`）。对于标为 `CONFIDENTIAL`（机密核心客户）的档案，仅归属人自身、管理员及创始人可见，部门负责人/团队长亦不可自动穿透查看，满足“不能让随便一个员工知道重要客户信息”。

3. **权益核销关联业务与服务完成态模型扩展**
   - `crm_usage` 表平滑增加可空列：`business_id VARCHAR(36) NULL`（外键 `crm_business.id`）、`service_status VARCHAR(20) NOT NULL DEFAULT 'COMPLETED'`（可选 `SCHEDULED` / `IN_PROGRESS` / `COMPLETED` / `CANCELLED`）、`actor_id VARCHAR(30) NULL`、`voided BOOLEAN NOT NULL DEFAULT FALSE`、`void_reason VARCHAR(200) NULL`。
   - 为避免历史核销记录破坏兼容性，原有无关联字段的数据默认值 `service_status='COMPLETED'`、`voided=FALSE`，计算 `Entitlement.used` 时统一只统计 `WHERE voided = FALSE`。新增接口 `PUT /api/app/crm/customers/{customer}/usage/{usageId}` 用于推进服务完成状态或受控撤销核销。
   - 新增配置化权益包预设表或服务端只读模板列表（`MALL_GOLD`、`TICKET_ANNUAL_STD`、`PRIVATE_SERVICE_ANNUAL` 等），在 App 新建会员表单中选择模板即可前端预填对应初始权益清单并在提交会员时一并创建。

4. **商城按手机号匹配、客户合并与 Web 脱敏导入平衡**
   - **按手机号关联**：`CrmStoreService` 引入规范化手机号对比（去除空格、短横线、+86 前缀）。若某导入会员未填 `customerId` 但提供了有效手机号，查询 `crm_customers` 匹配同规范化手机号的客户：恰好命中 1 条时自动绑定该 `customer_id`；命中 0 条时建新客户；命中 >= 2 条时返回具体行级警告（要求管理员先在 App 合并或手工填写目标 `系统客户编号`）。
   - **App 端客户合并**：提供 `POST /api/app/crm/customers/{targetId}/merge`（仅 `ADMIN`/`FOUNDER`），事务内将源客户名下的 `crm_memberships`、`crm_business`、`crm_store_members`、`crm_customer_owners`（若目标无归属可继承）迁移至目标客户，并将源客户标为已合并归档（或删除空壳记录），同步记录 `operation_logs`。
   - **Web 脱敏直传导入**：为解决电脑端整理表格痛点同时守住“Web 不泄露姓名电话”底线，新增 `POST /api/crm/store/import`（`ADMIN`/`FOUNDER` 专属，注意此前 `SecurityConfig` 禁用了旧 JSON `/api/crm/store/import`，此处采用 `consumes = MULTIPART_FORM_DATA` 或 `.xlsx` 二进制上传），**服务端解析与报错时对 `CrmExcelImport` 产生的错误信息执行脱敏**（仅保留工作表名、行号、列名与规则原因，不返回客户手机号和姓名原文），前端只弹出导入结果计数框，不缓存、不渲染明文客户数据。

5. **年卡到期提醒机制复用 `NotificationService`**
   - 复用 `crm_contract_reminders` 同构模式，新增 `crm_membership_reminders (membership_id, ends_on)` 与每日定时扫描任务，筛选 `active = TRUE AND ends_on BETWEEN today AND today + 30` 且未发送提醒的会员，向客户负责运营及管理层发送 `membership-expiry` 提醒，支持在 App 列表一键筛选即将到期年卡客户。

6. **可控撤销作废与导出策略**
   - 对未产生下游绑定/结算的单据提供软撤销或受控删除（`usage` 设 `voided=TRUE`、`revenue` 若非商城导入可删除并记录操作日志、`business` 仅当无关联 `crm_revenue` 且非商城订单可作废、`contract` 仅限无关联签章或未激活草稿允许删除或全部归档留痕）。
   - `.xlsx` 导出基于项目已引入的 Apache POI (`XSSFWorkbook`) 生成内存流返回 `Content-Disposition: attachment`，严格遵循双端隐私边界：Web 导出的营收/员工参与汇总表仅含 `YW-` 编号与统计金额，不含客户名称/手机号；完整客户与会员台账导出仅开放给已通过设备授权校验的 App 端导出接口（Android `CrmDeviceBridge` 扩展复用现有 `saveTemplate` 类似机制保存导出 `.xlsx`）。

## Risks / Trade-offs

- **旧 MySQL 库平滑升级 ENUM 与新增列风险**：线上若已有旧版 `users` 或 `crm_*` 表，`ALTER TABLE users MODIFY COLUMN role ENUM(...)` 需严格兼容既有 5 个枚举值且不锁表过久；H2 测试库兼容性也需注意。→ **Mitigation**：按项目现有方式：MySQL `schema.sql`/`crm-schema.sql` 使用 `information_schema` 条件执行动态 SQL；同步检查测试环境 H2 schema 或 JPA 实体字段对齐，跑通全部 `mvnw test` 与 Docker MySQL 验证。
- **团队级可见范围扩大可能引起越权担忧**：运营主管能看本部门下属客户后，需明确机密客户边界。→ **Mitigation**：引入 `CONFIDENTIAL` 分级与精确查询条件隔离，并在 `CrmWorkflowTest` 中补充跨部门、同部门普通 vs 机密客户的多角色穿透测试。
- **Web 开放 Excel 直传可能被误解为回退脱敏策略**：→ **Mitigation**：明确区分“输入流上传入库”与“输出响应不回显”，API 返回结构只含四个计数 int 字段与规则级错误文本，做集成测试校验返回体绝不含上传文件里的客户姓名/手机号字符串。

## Migration Plan

1. 先落地或同步完本变更前置的稳定性与幂等基础（`optimize-app-crm-ux-and-stability` 与 `fix-audited-crm-and-platform-issues`）。
2. 数据库 DDL 通过幂等脚本在服务启动时自动完成字段补充，原有存量客户自动默认为 `tier='NORMAL'`，存量核销默认 `service_status='COMPLETED'`、`voided=FALSE`。
3. 如发生回归问题，新增列均具备默认值或可空设计，代码层可安全回退而不会破坏既有历史数据读写。
