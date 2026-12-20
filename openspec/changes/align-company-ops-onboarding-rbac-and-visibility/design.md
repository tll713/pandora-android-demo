# Design

## Context

对照真实企业的组织运转与风控边界，当前代码存在四处深层耦合：
1. **入职与账号创建割裂**：`web-admin/app.js` 仅调用 `POST /api/admin/users` 创建登录账号（甚至不要求岗位职责与劳动合同），而 `CrmStaffService` 中的 `crm_staff` 与 `crm_contracts` 在另一页面事后补录。正常企业须先完成签约，在建号瞬间原子落库账号、岗位、合同元数据、已签 PDF 及初始授权。
2. **“业务”概念混淆对象边界**：`crm_business` 将 20 列商城导入订单（`MALL_ORDER`）与线下私宴、沙龙、参访、票务、会员服务混合，所有对外单据强制生成 `YW-` 编号并强制绑死 `customer_id` 与 `owner_id`；`CrmFinanceService` 强迫财务必须先建 `crm_business` 才能入账。
3. **固定负责人与写死权限模型**：`crm_customer_owners` 将每位客户绑定到单个 `user_id`；`CrmAccessService` 把 `OPERATIONS_PARTNER` / `RESOURCE_PARTNER` 硬编码映射为固定 `Job.OPERATIONS` / 范围；`UserService.updateUser` 在停用名下有客户的员工时抛出错误阻断操作；`FOUNDER` 甚至在部分岗位授权上被 `assignJobs` 排除（`role == User.Role.ADMIN`）。这导致无法按“部门主管转授、人员轮岗、一键交接”运转。
4. **商城会员统计字段缺少后端字段级隔离**：`crm_memberships` 已持久化 `saved_amount`、`activity_count`、`missed_prize_count`，但 `CrmOperationsService.customerDetail` 与 `CrmExportService.exportAppCustomersAndBusiness` 对所有 `OPERATIONS` 权限人员原样返回/导出全部字段；同时 Web 管理端没有向 `FOUNDER` 提供脱敏的活动与返还概览。

本设计在**不破坏 20 列线上商城导入模板**及**严守 Web 端零客户明文隐私、App 端设备密钥签名保护**的前提下，从数据库、服务端权限引擎、API 领域模型到 Web/App 双端界面给出完整落地方案。

## Goals / Non-Goals

**Goals:**
- 建立统一的「人事与账号」中心及原子入职建号流水线（身份 + 组织岗位 + 5 类合同与必传 PDF + 初始权限，失败自动清理文件），兼容存量无合同账号并彻底打通离职停用一键交接。
- 彻底去“业务”化，拆分「客户档案」「事项登记（6 类、客户可选、`SX-` 前缀、经办/参与留痕）」「商城订单（独立视图与台账）」「营收台账（支持商城订单、服务事项、客户会员费、其他收入独立入账）」。
- 建立“组织身份（`User.Role`）与功能权限/数据范围解耦”的双层动态 RBAC：10 项细粒度权限 + 3 级数据范围（`ALL / DEPARTMENT / ASSIGNED`）+ `crm_customer_grants` 动态客户授权，支持管理员/创始人全局授权、部门主管本部门转授、上级收权级联失效及 Web/App 一键交接（A → B）。
- 实现抽奖/活动指标（`activity_count`、`missed_prize_count`）与返还/资金指标（`saved_amount`、订单实付/退款/营收）的四层服务端字段级与导出列级物理裁剪，并为创始人在 Web 端新增脱敏「会员活动与返还概览」。

**Non-Goals:**
- 不改变 20 列线上商城 `.xlsx / .csv` 导入与导出模板列定义，不修改 `CrmExcelImport` 解析规则与手机 App 现有 20 列字段映射。
- 不将内部协同任务审批与工作日志评语改为动态权限开关，继续保持现有组织层级（创始人/管理员/部门主管/团队长）与 `directReviewerId` 审批机制。
- 不破坏现有 Android 设备密钥签名保护（`CrmAppRequestFilter`、`CrmAppSessions`、`FLAG_SECURE`）与 Web 端脱敏红线（Web 端继续禁止返回客户姓名、手机号、收货人、收货地址明文）。

## Decisions

### 1. 数据库演进与存量平滑迁移（`server/src/main/resources/crm-schema.sql` + 启动幂等迁移）

所有 Schema 变更必须兼容 MySQL 8.0（生产与基准环境）以及 H2 MySQL 模式（单元测试），通过 `crm-schema.sql` 声明与启动幂等迁移脚本（或 `schema.sql` 条件 `PREPARE` DDL）平滑升级，不删除存量表数据：

- **新增动态权限表 `crm_permission_grants`**：
  ```sql
  CREATE TABLE IF NOT EXISTS crm_permission_grants (
    user_id VARCHAR(30) NOT NULL,
    permission VARCHAR(40) NOT NULL,
    data_scope VARCHAR(20) NOT NULL DEFAULT 'ASSIGNED', -- ALL | DEPARTMENT | ASSIGNED
    granted_by VARCHAR(30),
    grant_source VARCHAR(20) NOT NULL DEFAULT 'GLOBAL', -- GLOBAL | DEPT_DELEGATED
    granted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, permission),
    INDEX idx_crm_perm_granter (granted_by),
    FOREIGN KEY (user_id) REFERENCES users(id)
  );
  ```
- **新增动态客户授权表 `crm_customer_grants`**（替代 `crm_customer_owners` 单一负责人约束）：
  ```sql
  CREATE TABLE IF NOT EXISTS crm_customer_grants (
    customer_id VARCHAR(36) NOT NULL,
    user_id VARCHAR(30) NOT NULL,
    granted_by VARCHAR(30),
    grant_source VARCHAR(20) NOT NULL DEFAULT 'GLOBAL', -- GLOBAL | DEPT_DELEGATED
    granted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (customer_id, user_id),
    INDEX idx_crm_cg_user (user_id),
    INDEX idx_crm_cg_granter (granted_by),
    FOREIGN KEY (customer_id) REFERENCES crm_customers(id),
    FOREIGN KEY (user_id) REFERENCES users(id)
  );
  ```
- **演进 `crm_customers`**：
  - 新增 `department VARCHAR(60) NOT NULL DEFAULT ''` 及索引 `idx_crm_customers_dept (department)`，代表该客户的「负责部门」（默认归属建档人所属部门；商城导入未归属客户置空串表示“公司公共池/待分配部门”）。
  - **幂等存量回填**：将 `crm_customer_owners` 既有记录迁移写入 `crm_customer_grants(grant_source='GLOBAL')`，并按原归属用户的 `users.department` 回填 `crm_customers.department`。旧表 `crm_customer_owners` 在过渡期可保留只读或停止写入，防止回滚风险。
- **演进 `crm_contracts`**：
  - 新增 `contract_type VARCHAR(20) NOT NULL DEFAULT 'LABOR'`（支持 `LABOR` 劳动合同、`SERVICE` 劳务协议、`INTERNSHIP` 实习协议、`PARTNER` 合伙协议、`SHAREHOLDER` 股东协议）。
  - 新增 `indefinite BOOLEAN NOT NULL DEFAULT FALSE`（无固定期限/长期有效标志），放宽 `ends_on DATE NULL`（仅当 `indefinite = TRUE` 时允许为 `NULL`）。
  - 到期预警查询（`CrmStaffService.expiring` 与 `remindExpiringContracts`）增加条件 `indefinite = FALSE AND ends_on IS NOT NULL`。
- **演进 `crm_business`（物理表名保留以零成本保护外键与万级索引，对外全面重塑为服务事项与商城订单）**：
  - 允许 `customer_id VARCHAR(36) NULL`（去掉非空约束，支持公开沙龙/活动事项不绑定单一客户）与 `owner_id VARCHAR(30) NULL`。
  - 新增 `department VARCHAR(60) NOT NULL DEFAULT ''`（用于部门范围隔离）与 `recorded_by VARCHAR(30) NULL`（经办人/登记人留痕），加索引 `idx_crm_business_dept_date (department, business_date)`。
  - 存量回填：`recorded_by = COALESCE(recorded_by, owner_id)`，`department` 按原 `owner_id` 或所属客户 `department` 回填。
  - `BusinessKind` 新增 `OTHER`（其他事项）；`MALL_ORDER` 严格限制仅由商城导入/同步写入，对外仅出现在「商城订单」接口与视图，不再混入「事项登记」。
- **演进 `crm_revenue`**：
  - 允许 `business_id VARCHAR(36) NULL`。
  - 新增 `source_type VARCHAR(20) NOT NULL DEFAULT 'SERVICE_ITEM'`（枚举 `MALL_ORDER`、`SERVICE_ITEM`、`MEMBERSHIP_FEE`、`OTHER`）、`customer_id VARCHAR(36) NULL`、`description VARCHAR(200) NULL`。
  - 存量回填：凡在 `crm_store_orders` 中有对应记录的置 `source_type = 'MALL_ORDER'`，其余存量置 `source_type = 'SERVICE_ITEM'`。
- **存量岗位与合伙人权限迁移**：
  - 仅在 `crm_permission_grants` 为空且存在历史数据时执行一次幂等迁移：
    - 原 `crm_roles` 含 `OPERATIONS` -> 授予 `CUSTOMER_MANAGE`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW`（若为部门主管/团队长取 `DEPARTMENT` 范围，否则 `ASSIGNED`）；
    - 原 `crm_roles` 含 `FINANCE` -> 授予 `FINANCE_VIEW`、`FINANCE_MANAGE`、`REBATE_AMOUNT_VIEW`（范围 `ALL`）；
    - 原 `crm_roles` 含 `HR` -> 授予 `HR_ONBOARDING`（范围 `ALL`）；
    - 原 `OPERATIONS_PARTNER` 用户 -> 授予 `CUSTOMER_MANAGE`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW`（范围 `ALL`）；
    - 原 `RESOURCE_PARTNER` 用户 -> 授予 `CUSTOMER_MANAGE`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW`、`REBATE_AMOUNT_VIEW`、`FINANCE_VIEW`（范围 `ASSIGNED`）。
  - 迁移完成后，合伙人与普通员工完全一致走 `crm_permission_grants` 动态读取，可在后台随时调整或收回。
- **`DataSeeder.java` 同步适配**：演示库初始化同步写入合规合同类型与初始 `crm_permission_grants` / `crm_customer_grants` 数据，且在演示客户会员中补充适量的活动参与、未中奖及已省金额样例以支持双端直观演示。

### 2. 一体化「人事与账号」入职建号与离职闭环（`UserService` + `CrmStaffService` + `ApiController` + `CrmController`）

- **统一入职端点 `POST /api/hr/onboarding`**（`consumes = MULTIPART_FORM_DATA_VALUE`）：
  - 不使用 `/api/admin/**` 前缀，从而允许具备 `HR_ONBOARDING` 权限的普通组织角色（非 `ADMIN`/`FOUNDER`）通过 `SecurityConfig` 鉴权并由后端服务层精准校权。
  - 请求体包含 `payload`（JSON 部分）与 `contractFile`（`MultipartFile`，**强制必填**）：
    - 身份字段：`name`、`phone`、`gender`、`idNumber`（均为必填且校验 18 位身份证格式与唯一性）；
    - 组织岗位字段：`department`（必填，不可为「待分配」）、`role`（必填，允许 `EMPLOYEE`、`TEAM_LEAD`、`DEPT_MANAGER`、`PARTNER`/`OPERATIONS_PARTNER`/`RESOURCE_PARTNER`、`SHAREHOLDER`，禁止传入 `ADMIN`/`FOUNDER`）、`positionName`（必填）、`hiredOn`（必填）、`duties`（选填）、`directReviewerId`（选填）；
    - 首份合同字段：`contractType`（5 选 1 必填）、`contractTitle`（必填）、`startsOn`（必填）、`indefinite`（布尔）、`endsOn`（`indefinite=false` 时必填且不得早于 `startsOn`）、`contractFile`（必传合法 `%PDF-` 且 ≤ 8 MB）。
    - 初始授权字段：`initialPermissions`（可选列表，包含 `permission` + `dataScope`）及可选 `customerIds`。
  - **执行与补偿顺序**：
    1. 前置完成全部入参、组织关系（若传 `directReviewerId` 校验与部门/角色匹配）、唯一性与 PDF 头校验；
    2. 调用 `FileStorageService.put("contracts", ...)` 落盘合同 PDF 获取 `storageKey`；
    3. 在单个 `@Transactional` 事务中依次插入 `users`、`crm_staff`、`crm_contracts`、`crm_permission_grants`、`crm_customer_grants`；
    4. 若数据库写入或唯一索引冲突抛出任何异常，捕获后在 `finally`/catch 中调用 `fileStorage.delete(storageKey)` 清除已上传的 PDF，确保“要么全部成功，要么零残留”。
  - **HR 建号授权边界**：当调用者不是 `ADMIN` / `FOUNDER`（仅持有 `HR_ONBOARDING`）时，初始权限仅允许授予非高危基础权限（`CUSTOMER_MANAGE`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW`）且数据范围仅限 `ASSIGNED` 或 `DEPARTMENT`（不可跨部门或授 `ALL`），不可授予 `LOTTERY_METRICS_VIEW`、`MALL_IMPORT`、`HR_ONBOARDING`、`FINANCE_MANAGE`、`CONFIDENTIAL_CUSTOMER_VIEW` 或 `REBATE_AMOUNT_VIEW`（除非调用者自身拥有且在自身可转授范围内；默认安全基线限定 HR 仅建档+基础运营授权，高敏权限由管理员/创始人补充）。
- **传统纯建号端点收口**：原 `POST /api/admin/users` 在 Web 端完全下线，后端仅可由内部测试过渡或返回明确的引导错误（或保留供极简测试夹具但标记弃用，并在生产校验中引导走 `/api/hr/onboarding`；具体在方案与测试适配中统一让测试与页面全部迁移到 `/api/hr/onboarding`）。
- **离职停用与一键交接（`POST /api/hr/users/{id}/offboard` / `PUT /api/hr/users/{id}`）**：
  - 允许 `ADMIN`、`FOUNDER` 及 `HR_ONBOARDING`（后者仅能维护非全局/非同级权限，且账号启用/停用主控归 `ADMIN`/`FOUNDER`/`HR_ONBOARDING` 按约束执行——明确：`ADMIN`/`FOUNDER` 可编辑/停用所有非受保护账号，`HR_ONBOARDING` 仅可维护员工档案与合同，或按需求限定编辑账号基本身份与停用由 `ADMIN`/`FOUNDER` + 授权 `HR_ONBOARDING` 执行且不可停用主管以上高阶账号）。
  - 停用时不再因“名下有客户”阻断操作，改为接收可选参数 `successorUserId` 与 `archiveActiveContracts`：
    - 若指定 `successorUserId`，事务内先原子执行该成员全部权限与 `crm_customer_grants` 向接任人的交接；
    - 随后删除目标成员全部 `crm_permission_grants` 与 `crm_customer_grants`，并对其曾作为 `granted_by` 的所有 `DEPT_DELEGATED` 授权执行**级联回收**；
    - 若 `archiveActiveContracts = true`，将其当前 `active = TRUE` 的合同更新为 `active = FALSE`；
    - 停用即递增 `auth_version` 使既有 JWT 立即失效并清除 `CrmAppSessions` 设备授权。

### 3. 双层动态权限引擎、分级授权、级联回收与一键交接（`CrmAccessService`）

- **权限枚举 `CrmData.Permission`**：
  | 权限代码 | 中文名称 | 业务含义 | 允许授予者 |
  | :--- | :--- | :--- | :--- |
  | `CUSTOMER_MANAGE` | 客户档案管理 | 查看与维护授权范围内的客户、会员、权益核销 | 创始人 / 管理员 / 部门主管（子集） |
  | `CONFIDENTIAL_CUSTOMER_VIEW` | 机密客户查看 | 查看并编辑授权范围内 `CONFIDENTIAL` 级客户 | 创始人 / 管理员 / 部门主管（若自身拥有） |
  | `SERVICE_ITEM_MANAGE` | 服务事项管理 | 登记与维护服务事项及关联参与人 | 创始人 / 管理员 / 部门主管（子集） |
  | `MALL_ORDER_VIEW` | 商城订单查看 | 查看授权范围内的商城订单与物流明细 | 创始人 / 管理员 / 部门主管（子集） |
  | `MALL_IMPORT` | 商城表格导入 | 上传 20 列模板及触发/重试商城同步 | 仅创始人 / 管理员 |
  | `REBATE_AMOUNT_VIEW` | 返还与资金查看 | 查看客户「返还/已省金额」及订单金额/实付/退款 | 创始人 / 管理员 / 部门主管（若自身拥有） |
  | `FINANCE_VIEW` | 营收台账查看 | 查看营收台账汇总与脱敏流水明细（隐含 `REBATE_AMOUNT_VIEW`） | 创始人 / 管理员 |
  | `FINANCE_MANAGE` | 营收记账与导出 | 新增/修改/删除手工营收及导出营收台账 | 创始人 / 管理员 |
  | `HR_ONBOARDING` | 人事入职与合同 | 办理入职建号、维护员工档案与劳动合同 PDF | 创始人 / 管理员 |
  | `LOTTERY_METRICS_VIEW` | 抽奖/活动数据 | 查看客户「活动参与次数」与「未中奖次数」 | **仅创始人**可拥有或显式授予 |

- **数据范围 `CrmData.DataScope`**：
  - `ALL`：全公司数据；
  - `DEPARTMENT`：仅 `department = actor.department` 的客户/事项及其关联订单（且需 `actor.department` 有效非空、非「待分配」）；
  - `ASSIGNED`：仅显式存在于 `crm_customer_grants(customer_id, actor.id)` 的客户、该客户关联的商城订单/服务事项，以及 `recorded_by = actor.id` 或位于 `crm_participants` 中的服务事项。
  - 为简化用户心智与防止组合爆炸，前端配置界面为每位成员维护“**勾选权限项** + **统一/分域数据范围**（针对客户与事项域选择 `全公司 / 本部门 / 指定授权客户`）+ **指定授权客户多选清单**（当范围为 `ASSIGNED` 时）”。

- **`Actor` 解析逻辑（`CrmAccessService.actor(String userId)`）**：
  - `FOUNDER`：内置全局全权限（含 `LOTTERY_METRICS_VIEW`、`REBATE_AMOUNT_VIEW`、全范围 `ALL`、全部 `CONFIDENTIAL` 与 `canManageGlobalPermissions = true`）。
  - `ADMIN`：内置系统治理权限（账号/人事/商城导入/客户/事项/财务可管理，`ALL` 范围），但**默认不含 `LOTTERY_METRICS_VIEW`**（仅当 `crm_permission_grants` 中存在创始人显式授予该管理员的 `LOTTERY_METRICS_VIEW` 记录时才具备）。
  - `SHAREHOLDER`：默认保留全公司只读脱敏概览（客户数汇总、事项概览、脱敏商城订单非敏概览、营收只读汇总、员工在职统计），不可写、不可看明文 PII、默认不看抽奖数据；如需扩展由创始人显式授权。
  - 其他所有身份（`PARTNER`、`OPERATIONS_PARTNER`、`RESOURCE_PARTNER`、`DEPT_MANAGER`、`TEAM_LEAD`、`EMPLOYEE`）：**100% 由 `crm_permission_grants` 与 `crm_customer_grants` 实时计算有效权限与数据范围**，彻底取消任何角色硬编码。

- **分级授权校验与级联失效算法**：
  - **授权接口**：
    - `GET /api/crm/permissions/meta`：返回权限字典、预设模板（如「一线客服/运营」「返还核对专员」「财务专员」「人事行政」）、当前操作者自身可授出的权限列表与可选范围及可管辖员工列表；
    - `GET /api/crm/permissions/{userId}` & `PUT /api/crm/permissions/{userId}`：读取/更新目标成员的功能权限与数据范围；
    - `PUT /api/crm/customers/{id}/grants` & `GET /api/crm/customers/{id}/grants`：查询/调整单个客户的授权访问人员名单（`crm_customer_grants`）；
    - `POST /api/crm/permissions/handover`：一键移交接口 `{ fromUserId, toUserId, permissions, customerIds, transferAll }`。
    - 同时在 `/api/app/crm/permissions/**` 暴露经过设备密钥过滤保护的对应移动端快捷接口（复用同一 `CrmAccessService` 方法）。
  - **防越权规则**：
    - 仅 `FOUNDER`、`ADMIN`、以及组织角色为 `DEPT_MANAGER` 的启用成员可进入权限管理；
    - `FOUNDER` 可管理除另一 `FOUNDER` 外所有账号及 `LOTTERY_METRICS_VIEW`；
    - `ADMIN` 可管理非 `ADMIN`/`FOUNDER` 账号的权限，但**严禁**授予或撤销 `LOTTERY_METRICS_VIEW`；
    - `DEPT_MANAGER` 仅可管理 `target.department == actor.department` 且 `target.role IN ('TEAM_LEAD', 'EMPLOYEE')` 的启用成员；仅可授出自身当前有效持有的权限的子集；不可授出 `ALL` 范围、不可授出 `LOTTERY_METRICS_VIEW` / `HR_ONBOARDING` / `MALL_IMPORT` / `FINANCE_MANAGE`；仅可分配归属本部门或自己有权限访问的指定客户；写入 `grant_source = 'DEPT_DELEGATED'`、`granted_by = actor.id`。
  - **级联回收（Cascade Revocation）**：
    - 当 `ADMIN` 或 `FOUNDER` 修改某位 `DEPT_MANAGER` 的权限（或将其调离原部门 / 降级 / 停用）时，在同一事务内执行级联清理：
      1. 若被修改者不再是启用状态的当前部门 `DEPT_MANAGER`，删除所有 `grant_source = 'DEPT_DELEGATED' AND granted_by = targetId` 的功能权限与客户授权记录；
      2. 若仍为 `DEPT_MANAGER` 但某些权限被收回，删除 `crm_permission_grants` 中 `granted_by = targetId AND grant_source = 'DEPT_DELEGATED'` 且不在其新权限集合中的行，或将数据范围收缩至不超过主管的新范围；
      3. 若主管某类客户范围从 `DEPARTMENT` 降为 `ASSIGNED` 或失去了某些指定客户访问权，删除 `crm_customer_grants` 中 `granted_by = targetId AND grant_source = 'DEPT_DELEGATED'` 且主管已不再有权访问的客户授权；
      4. 递增受影响下属成员的 CRM 会话校验（或通过下一次请求实时重算 `CrmAccessService.actor`，并向系统日志写入明确中文审计摘要，如「级联回收 2 名下属的转授权限」）。

### 4. 领域拆分：客户档案 / 事项登记 / 商城订单 / 财务营收（`CrmOperationsService` + `CrmFinanceService`）

- **客户档案（Customers）**：
  - 查询与可见条件 `CUSTOMER_ACCESS_COND` 更新为：
    - `ALL` 范围；或
    - `DEPARTMENT` 范围且 `c.department = :actorDept`；或
    - 存在 `crm_customer_grants cg WHERE cg.customer_id = c.id AND cg.user_id = :actorId`；
    - 以上条件均叠加机密过滤：`c.tier <> 'CONFIDENTIAL' OR :canSeeConfidential = TRUE`。
  - 新建客户时自动取建档人部门作为 `c.department`（全局管理权限者可在表单选择负责部门或留空为公共池），取消 `ownerId` 必填或唯一负责人概念，详情页改为展示「负责部门」与「当前已授权跟进人（列表）」，授权管理人员可直接在此增删授权跟进人。
- **事项登记（Service Items）**：
  - 独立服务方法与端点：
    - Web 脱敏分页：`/api/crm/summary/service-items`（及 `/api/crm/overview/service-items` 6 类开展概览，不含 `MALL_ORDER`）；
    - App 端：`/api/app/crm/service-items`、`/api/app/crm/service-items/query`、`/api/app/crm/service-items/{id}`（CRUD 校验 `SERVICE_ITEM_MANAGE`）。
  - 领域语义：`kind` 限定为 `TICKETING / PRIVATE_BANQUET / BUSINESS_VISIT / SALON / MEMBER_SERVICE / OTHER`；禁止在此创建或编辑 `MALL_ORDER`；`customerId` 可选；`department` 默认取登记人部门或关联客户部门；`recordedBy` 记录经办登记人；`participants` 记录协同参与员工。短编号函数更新为 `itemNumber(id)` -> `SX-...`。
  - 员工事项参与（`/api/crm/participation/me` 与 `/api/app/crm/participation/me`、`CrmStaffService.participationSummaries`）：排除 `MALL_ORDER`（仅统计真实服务与活动事项），区分「经办发起（`recorded_by = user`）」与「协同参与（`crm_participants`）」。
- **商城订单（Mall Orders）**：
  - 独立端点：
    - Web 脱敏分页：`/api/crm/summary/mall-orders`（按 `order_no / trade_no / tracking_no` 检索，按订单状态/支付状态/日期筛选，不返回收货人/手机号/地址/客户姓名）；
    - App 端：`/api/app/crm/mall-orders/query`、`/api/app/crm/mall-orders/{id}`（校验 `MALL_ORDER_VIEW` + 订单关联客户的数据范围；若订单所属客户在公共池未分配部门且操作者仅为 `ASSIGNED`/`DEPARTMENT`，则仅持有 `ALL` 范围者可见，防止越权窥探未分配客户订单）。
- **财务营收（Revenue）**：
  - `RevenueInput` 与表结构支持 4 种 `sourceType`：
    - `MALL_ORDER`：仅由导入/同步写入；
    - `SERVICE_ITEM`：关联 `businessId`（须为非 `MALL_ORDER` 的服务事项）；
    - `MEMBERSHIP_FEE`：关联 `customerId`（可选记录会员续费/办卡收入）；
    - `OTHER`：独立填写 `description`（其他经营收入说明，禁止混入手机号），无须关联客户或事项。
  - `totals` 汇总返回按 `sourceType`（以及服务事项细分类型）的实收、已退款、待收款、净额。

### 5. 四层敏感字段裁剪与创始人 Web 脱敏概览（`CrmOperationsService` + `CrmExportService`）

- **DTO 字段可空化（禁止用 0 假冒无权限）**：
  - `CrmData.Membership`：`savedAmount`（`BigDecimal`）、`activityCount`（`Integer`）、`missedPrizeCount`（`Integer`）全部允许为 `null`。
  - `CrmData.StoreOrderDetail` / `StoreOrderMaskedDetail`：`orderAmount`、`paidAmount`、`paymentStatusRaw` 允许为 `null`。
  - 服务端裁剪规则：
    - **抽奖/活动裁剪**：当 `!actor.canSeeLotteryMetrics()`（即非 `FOUNDER` 且未获显式 `LOTTERY_METRICS_VIEW` 授权，包括默认状态下的 `ADMIN`、财务、返还负责人、普通经办人）时，`activityCount = null`、`missedPrizeCount = null`。
    - **返还/资金裁剪**：当 `!actor.canSeeRebateAmount()`（即既非 `FOUNDER` 也未拥有 `REBATE_AMOUNT_VIEW` / `FINANCE_VIEW` / `FINANCE_MANAGE`，且不是默认全局管理资金者——注：`ADMIN` 如被配置了管理权可看财务台账或按显式配置；根据方案第 4 节规范：`ADMIN` 默认可看系统管理与导入但默认不看抽奖/活动；若未禁其财务则看资金或按权限配置；更严谨地：在四层中明确：**创始人**全看；**系统管理员**拥有除 `LOTTERY_METRICS_VIEW` 外的治理权与脱敏台账；**获 `REBATE_AMOUNT_VIEW` / `FINANCE_*` 者**看返还与订单金额、不看抽奖；**基础运营经办人**两类均不返回）时，`savedAmount = null`、`orderAmount = null`、`paidAmount = null`、`paymentStatusRaw = null`、`CustomerStats.receivedTotal = null`、`BusinessDetail.payments = List.of()`。
- **创始人 Web 端脱敏「会员活动与返还概览」**：
  - 新增 `GET /api/crm/overview/member-metrics`（需 `FOUNDER` 或同时/单独具备 `LOTTERY_METRICS_VIEW` / `REBATE_AMOUNT_VIEW` 且具全局或授权范围）：
    - 返回全权限范围内的汇总指标（活跃商城会员数、累计活动参与总次数、累计未中奖总次数、累计返还/已省总金额 — 每项均受对应字段权限裁剪，无权项返回 `null`）；
    - 返回分页脱敏明细列表（字段：`customerId`、`customerType`、`department`、`membershipTier`、`endsOn`、`active`、`activityCount`、`missedPrizeCount`、`savedAmount`），**物理不含任何客户姓名、手机号、微信号、收货人或地址**，严格保持 Web 端脱敏规范。
- **Excel 导出列级动态裁剪（`CrmExportService`）**：
  - **App 端导出**：拆分为三个清晰工作表「客户档案」「服务事项」「线上商城订单」：
    - 「客户档案」列由「归属运营」改为「负责部门」「授权跟进人」；
    - 「服务事项」使用 `SX-...` 编号、「归属部门」「经办人」「协同参与人」；
    - 「线上商城订单」根据调用者字段权限动态构建表头：
      - 若 `!actor.canSeeLotteryMetrics()`，导出表头与行数据**完全省略**「活动参与次数」「未中奖次数」两列；
      - 若 `!actor.canSeeRebateAmount()`，导出表头与行数据**完全省略**「返还/已省金额（原会员权益已省金额）」「订单金额」「实付金额」「支付状态」列；
      - 若具备全部权限（如创始人），导出完整 20 列格式；若具备返还权限但不具备抽奖权限，仅导出含返还/金额列的子集。

### 6. Web 管理端与手机 App 端页面架构

- **Web 管理端（`web-admin/app.js`、`web-admin/crm.js`）**：
  - 左侧主导航调整为：
    1. `人事与账号`（合并原「组织与账号」+「员工档案」：顶部展示 30 天到期合同告警横幅；上方提供筛选与「办理入职建号」主按钮（打开一站式身份+岗位+合同+PDF+初始权限模态框）、员工参与统计年度一键导出；表格行内展示姓名、部门、组织身份、岗位、合同状态/缺件标记、当前权限摘要，以及操作按钮「员工档案与合同」「权限设置」「权限移交」「编辑/停用」「重置密码」；点击人员名可查看完整岗位、合同 PDF 上传/续签/补充协议与 `SX-` 事项参与统计）；
    2. `客户档案`（脱敏：展示客户编号、类型、分级、负责部门、授权状态；若有抽奖或返还权限则呈现「会员活动与返还概览」汇总卡与对应脱敏列，并支持调整客户负责部门与授权人员）；
    3. `事项登记`（6 类事项开展概览卡 + `SX-` 脱敏事项台账）；
    4. `商城订单`（独立承接线上商城脱敏订单明细，按权限显示/隐藏金额列）；
    5. `营收台账`（支持 `商城订单 / 服务事项 / 客户会员费 / 其他收入` 入账、按来源汇总及导出）；
    6. `商城同步与导入`（对具备 `MALL_IMPORT` 权限者开放）；
    7. `十大内容` & `系统日志`（补齐入职建号、权限变更、级联回收、一键移交、事项/订单/财务审计事件组）。
- **手机 App 端（`pandora-app/src/app.js`、`pandora-app/src/crm.js`、`pandora-app/src/domain.js`）**：
  - 「公司」页顶部切换栏：`日历 / 任务列表 / 通讯录 / 客户管理`（替代原「客户与业务」，按当前登录人是否持有任一 CRM 数据或交接权限动态显示）。
  - 「客户管理」内部分段选项卡：
    - `客户档案`：支持按负责部门/客户类型/分级/到期预警筛选，详情页展示「负责部门」与「当前授权跟进人」；会员区按返回字段是否为 `null` 条件渲染「抽奖与活动数据（活动参与次数 / 未中奖次数）」及「返还与已省金额」区块；
    - `事项登记`：6 类开展概览 + 整卡点击列表 + 登记/编辑事项（关联客户改为可选搜索选择器，选择「归属部门」「经办人」「协同参与人」）；
    - `商城订单`：独立订单与物流列表（整卡点击查看 20 列受保护明细，同样按返回非空字段隐藏无权看到的金额或活动指标；若具 `MALL_IMPORT` 权限在顶部或子页提供导入入口）；
    - `权限交接`（仅 `FOUNDER`、`ADMIN`、`DEPT_MANAGER` 可见）：提供极简移动端卡片——①「按人员调权」（选成员 → 勾选模块与数据范围 → 保存）、②「一键权限移交（A → B）」（选原经办人 A → 选接任人 B → 选择全量或指定权限/客户 → 确认移交）。
  - 「我的」页面：「我的业务参与」更名为「我的事项参与」。
  - `domain.js` 与人员角色展示：将 `DEPT_MANAGER` 中文标签从「部门负责人」规范为「部门主管」（兼容后端历史文本解析）。

## Risks / Trade-offs

- **接口与既有测试兼容性风险**：本变更重命名了“业务”概念、收紧了字段级裁剪并调整了新建账号入口，将直接影响现有后端测试（`AdminWorkflowTest`、`CrmWorkflowTest`、`CrmPhase2WorkflowTest`、`ScaleStoragePushAndPartnerRbacTest`、`SecurityAndConcurrencyTest`）及前端 UI 测试（`pandora-app/tests/crm.ui.mjs`、`directory.ui.mjs`）。**缓解措施**：在任务清单中单列全面测试更新与新增验证任务；在后端保留过渡期只读映射的同时将所有前端调用与测试对齐至新领域契约。
- **万级性能回归风险**：权限判定从单一 `crm_customer_owners` 变为 `crm_permission_grants` + `crm_customer_grants` + `department` 组合过滤，若 SQL 未命中索引可能拖慢分页查询。**缓解措施**：在 `crm_customers(department)`、`crm_customer_grants(user_id, customer_id)`、`crm_business(department, business_date)` 上建立联合索引，并通过 `EXISTS` 半连接替代 `JOIN` 膨胀行数，实施后复用 MySQL 基准脚本验证万级查询耗时。
- **无固定期限合同与存量数据兼容性**：老数据中 `ends_on` 均为非空，而新需求允许无固定期限合同 `ends_on` 为空。**缓解措施**：MySQL/H2 迁移脚本放宽 `ends_on` 可空性并在所有日期比较与导出格式化代码（`CrmStaffService`、`CrmExportService`、`web-admin/crm.js`）显式判空处理，无固定期限展示为「长期有效 / 无固定期限」。
- **安全边界误放开风险**：新增 `/api/hr/onboarding` 与 `/api/crm/permissions/**` 路由脱离了 `/api/admin/**` 硬拦截。**缓解措施**：在服务方法入口即执行严格的 `Actor` 身份与范围校验（含跨部门拦截、禁止提升至 `ADMIN`/`FOUNDER`、禁止非创始人接触 `LOTTERY_METRICS_VIEW`），并针对所有越权组合编写专项负面测试（403 验证）。

## Migration Plan

1. **Schema 与幂等升级**：更新 `crm-schema.sql` 及启动迁移逻辑，建新表 `crm_permission_grants`、`crm_customer_grants`，扩展 `crm_customers`、`crm_contracts`、`crm_business`、`crm_revenue` 字段及索引。
2. **存量自动回填**：应用启动后在事务内检查并一次性回填客户部门、历史负责人至 `crm_customer_grants`、历史 `crm_roles` 及合伙人至 `crm_permission_grants`、历史 `crm_business.recorded_by / department` 及 `crm_revenue.source_type`。
3. **契约切换与双端联调**：先后上线权限服务、原子入职服务、拆分后的领域服务与脱敏概览接口，同步切换 Web 管理端与手机 App 端界面，最后更新全量单元/集成/UI 测试并运行回归与 MySQL 基准测试。
