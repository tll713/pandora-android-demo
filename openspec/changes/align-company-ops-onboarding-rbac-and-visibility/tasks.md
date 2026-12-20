# Tasks

## 1. 数据库结构演进与存量数据平滑迁移

- [x] 1.1 更新 `server/src/main/resources/crm-schema.sql` 及 `schema.sql` 幂等升级脚本：新增 `crm_permission_grants` 表（`user_id`, `permission`, `data_scope`, `granted_by`, `grant_source`, `granted_at`）与 `crm_customer_grants` 表（`customer_id`, `user_id`, `granted_by`, `grant_source`, `granted_at`），建立对应索引与外键。
- [x] 1.2 扩展存量表字段与约束：为 `crm_customers` 增加 `department` 字段与索引；为 `crm_contracts` 增加 `contract_type`、`indefinite` 并放宽 `ends_on` 允许为空；为 `crm_business` 放宽 `customer_id` 与 `owner_id` 可空性并增加 `department`、`recorded_by` 及联合索引；为 `crm_revenue` 放宽 `business_id` 可空性并增加 `source_type`、`customer_id`、`description`。
- [x] 1.3 实现幂等启动回填与 `DataSeeder.java` 适配：将存量 `crm_customer_owners` 迁移至 `crm_customer_grants` 并回填 `crm_customers.department`；将存量 `crm_roles` 及合伙人账号迁移至 `crm_permission_grants`；回填 `crm_business.recorded_by` / `department` 及 `crm_revenue.source_type`；为演示账号补充合规合同类型、动态权限记录及会员活动/已省金额演示样本。

## 2. 动态双层权限引擎、分级授权、级联回收与一键交接

- [x] 2.1 在 `CrmData.java` 定义 `Permission`（10 项细粒度权限）、`DataScope`（`ALL` / `DEPARTMENT` / `ASSIGNED`）、`GrantSource`（`GLOBAL` / `DEPT_DELEGATED`）、`ContractType`（5 类协议）、`RevenueSourceType`（4 类收入来源）以及权限模板/移交请求与响应 DTO。
- [x] 2.2 重构 `CrmAccessService.java` 与 `User.java`：实现组织身份与工作权限完全解耦的 `Actor`（移除 `OPERATIONS_PARTNER` / `RESOURCE_PARTNER` 硬编码权限，`FOUNDER` 默认拥有含 `LOTTERY_METRICS_VIEW` 在内的全局权限，`ADMIN` 默认不含 `LOTTERY_METRICS_VIEW`，`SHAREHOLDER` 维持只读脱敏视图，其他角色实时读取 `crm_permission_grants` 与 `crm_customer_grants`）。
- [x] 2.3 实现分级授权与安全校验方法：支持 `FOUNDER` / `ADMIN` 全局授权（其中仅 `FOUNDER` 可掌控 `LOTTERY_METRICS_VIEW`）与 `DEPT_MANAGER` 在自身持有权限和本部门范围内向启用下属转授；实现上级收权、部门主管调离或停用时的事务内级联失效清理逻辑并写入 `OperationLogService` 审计流水。
- [x] 2.4 实现一键「权限移交（A → B）」服务方法与接口：在 `CrmController.java` 与 `CrmAppController.java`（含 `SecurityConfig.java` 路由放行与安全校验）暴露 `/api/crm/permissions/**` 与 `/api/app/crm/permissions/**`（meta、成员权限查询与保存、客户授权名单增删、一键移交）。

## 3. 统一入职建号（含强制合同与 PDF 原子存储）与离职交接闭环

- [x] 3.1 扩展 `CrmStaffService.java`：合同 CRUD、续签、到期提醒（`expiring` 与 `remindExpiringContracts`）与列表状态统计全面支持 5 类 `contractType` 及 `indefinite` 无固定期限开关（无固定期限合同跳过 30 天到期提醒），在员工概览中标注存量账号缺合同/缺 PDF 标记。
- [x] 3.2 在 `UserService.java`、`CrmStaffService.java` 与新建/扩展的 `POST /api/hr/onboarding` 端点实现原子入职建号流水线：支持 `FOUNDER`、`ADMIN` 与 `HR_ONBOARDING` 持有者以 `multipart/form-data` 一次录齐基本身份（含性别与 18 位身份证号）、组织岗位、首份合同与必传 PDF 扫描件及受边界约束的初始权限；事务异常回滚时补偿删除已写入 `FileStorageService` 的 PDF。
- [x] 3.3 改造账号停用与组织变更逻辑（`UserService.java`、`ApiController.java`）：移除停用时因客户归属引发的报错阻断，新增可选接任人一键交接与可选归档有效合同参数，停用后立即收回全量权限、客户授权与下属转授权限并使 JWT/App 设备会话失效；组织变动或降级时清理失效直属审核人并触发部门主管转授权限级联清理。

## 4. 去“业务”化领域拆分：客户档案、事项登记、商城订单与独立财务营收

- [x] 4.1 改造 `CrmOperationsService.java` 客户档案逻辑：将可见范围 `CUSTOMER_ACCESS_COND` 切换为基于 `ALL / DEPARTMENT / crm_customer_grants` 与 `CONFIDENTIAL_CUSTOMER_VIEW` 显式授权，去掉 `ownerId` 强绑定，改为维护「负责部门」与动态授权人员名单。
- [x] 4.2 拆分「事项登记」与「商城订单」服务及接口（`CrmOperationsService.java`、`CrmController.java`、`CrmAppController.java`、`SecurityConfig.java`）：
  - 「事项登记」（`/api/crm/summary/service-items`、`/api/crm/overview/service-items`、`/api/app/crm/service-items/**`）：支持 `OTHER` 共 6 类、可选 `customerId`、`department`、`recordedBy` 与协同参与人，单据编号采用 `SX-` 前缀，禁止在此创建/混入 `MALL_ORDER`；
  - 「商城订单」（`/api/crm/summary/mall-orders`、`/api/app/crm/mall-orders/**`）：专门承接线上商城导入与同步订单及物流详情；
  - 「员工事项参与」（`/api/crm/participation/me`、`/api/app/crm/participation/me`、`CrmStaffService.participationSummaries`）：排除 `MALL_ORDER` 并改为统计经办场次、协同参与场次与 6 类服务事项分布。
- [x] 4.3 改造 `CrmFinanceService.java`：支持 `sourceType`（`MALL_ORDER / SERVICE_ITEM / MEMBERSHIP_FEE / OTHER`）与可选 `businessId`、`customerId`、`description`，允许客户会员费与其他经营收入独立入账，保留跨来源退款与防隐私号检验逻辑，并更新按来源汇总报表。

## 5. 四层敏感字段后端裁剪、创始人 Web 脱敏概览与权限隔离导出

- [x] 5.1 在 `CrmData.java` 与 `CrmOperationsService.java` 中将 `Membership.savedAmount`、`activityCount`、`missedPrizeCount` 及商城订单 `orderAmount`、`paidAmount`、`paymentStatusRaw` 改为可空包装类型，严格按四层权限裁剪响应字段（非抽奖权限者置空活动/未中奖次数，非返还/资金权限者置空返还/实付/订单金额与收款汇总）。
- [x] 5.2 在 `CrmOperationsService.java` 与 `CrmController.java` 新增 `GET /api/crm/overview/member-metrics` 接口，为创始人（及显式获权管理成员）返回脱敏的「会员活动与返还概览」（全公司汇总 + 按脱敏客户编号分页明细，绝不含客户姓名、手机号等 PII）。
- [x] 5.3 更新 `CrmExportService.java`：Web 营收导出与员工事项参与导出同步新领域与 `SX-` 编号；App 端台账导出拆分为「客户档案」「服务事项」「线上商城订单」三个工作表，并按调用者四层字段权限动态构建工作表列头与单元格（无抽奖权限剔除活动/未中奖列，无返还/资金权限剔除返还/金额/支付列）。

## 6. Web 管理端改造：合并「人事与账号」、去“业务”化视图、分级权限配置与创始人概览

- [x] 6.1 重构 `web-admin/app.js`、`web-admin/crm.js` 与 `web-admin/styles.css` 导航：合并「组织与账号」与「员工档案」为「人事与账号」；规范组织身份标签（「合伙人」「部门主管」）；拆分「客户档案」「事项登记」「商城订单」「营收台账」「商城同步与导入」「十大内容」「系统日志」。
- [x] 6.2 实现 Web「人事与账号」核心交互：开发一站式「办理入职建号」模态框（强制身份/岗位/5 类合同/无固定期限开关/必传 PDF/初始权限与模板）、存量缺合同/缺扫描件高亮标记、停用成员一键交接与合同归档弹窗、成员权限配置弹窗（按全局/部门主管边界过滤可勾选项）、一键「权限移交（A → B）」弹窗，以及合同续签/编辑无固定期限适配。
- [x] 6.3 更新 Web 端「客户档案」「事项登记」「商城订单」「营收台账」与「系统日志」页面：在「客户档案」页集成创始人脱敏「会员活动与返还概览」看板与客户部门/授权名单管理；在「事项登记」展示 6 类开展概览与 `SX-` 明细；在「商城订单」展示脱敏订单与物流；在「营收台账」支持 4 类入账来源；在「系统日志」增加入职建号、权限变更、级联回收与移交筛选组。

## 7. 手机 App 端改造：「客户管理」三视图重构、敏感字段按权展示与快捷「权限交接」

- [x] 7.1 更新 `pandora-app/src/domain.js` 与 `pandora-app/src/app.js`：将 `DEPT_MANAGER` 称呼规范为「部门主管」；公司页子标签由「客户与业务」更名为「客户管理」（按动态权限与交接资格显示）；「我的」页「我的业务参与」更名为「我的事项参与」并对接 6 类服务事项统计与 `SX-` 跳转。
- [x] 7.2 重构 `pandora-app/src/crm.js` 与 `pandora-app/src/mobile.css`：将顶部标签与全屏工作区改造为「客户档案」「事项登记」「商城订单」及仅面向 `FOUNDER` / `ADMIN` / `DEPT_MANAGER` 的「权限交接」快捷入口。
- [x] 7.3 更新 App 详情与表单交互：客户档案详情支持调整「负责部门」与动态授权跟进人，且严格依据返回非空字段分别渲染「抽奖与活动数据」及「返还与已省金额」区块；事项登记表单支持 6 类分类、可选客户选择器与经办/协同人；商城订单列表支持整卡点击与物流/金额按权展示；「权限交接」页面实现移动端快速调权与一键移交（A → B）。

## 8. 全链路自动化测试与验收验证

- [x] 8.1 补充并更新后端测试（`server/src/test/java/com/pandora/server/`）：覆盖原子入职建号与缺 PDF 拒绝及回滚删文件、HR 建号越权拦截、停用交接不阻断、部门主管分级授权与级联失效、一键权限移交、四层字段级 JSON 与 Excel 导出列裁剪、创始人 Web 脱敏概览、独立客户会员费/其他收入记账与去“业务”化接口契约，并运行 `mvn test`。
- [x] 8.2 更新并补充前端及端到端 UI 测试（`pandora-app/tests/crm.ui.mjs`、`directory.ui.mjs`、`reviewers.ui.mjs`、`ui.layout.smoke.mjs` 等）与 Web 管理端交互验证：覆盖合并后「人事与账号」、App「客户管理」三视图切换、「我的事项参与」、移动端权限交接及四类角色视图隔离。
- [ ] 8.3 执行既有 MySQL 万级性能基准验证脚本（按新索引与查询语句校验无性能回退）并检查全量测试结果，确认通过后按 OpenSpec 流程归档变更并同步 delta specs 至 `openspec/specs/`。
