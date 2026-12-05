# Proposal

## Why

公司最新线上商城导出的订单数据采用**单张 20 列宽表模板**（合并用户信息、会员统计、订单与收货/物流/交易明细），与系统现行的「导入说明 / 会员 / 订单」三表 `.xlsx` 模板完全不兼容，且缺失物流、收货、交易单号、订单/实付双金额及会员已省与活动统计等核心字段。同时，下周将开展性能测试任务，当前 500 行 / 2 MiB 硬上限、全量内存 DOM 解析、逐行全表扫描匹配手机号、粗粒度来源锁以及无分页查询与 N+1 导出均会在万级数据量下成为严重瓶颈。需要一次性完成商城 20 列模板落地与面向万级订单量的 CRM 全链路性能优化。

## What Changes

- **全面切换至 20 列线上商城单表模板（BREAKING）**：
  - 下线原「导入说明」「会员」「订单」三张工作表的 `.xlsx` 模板与强依赖 `外部会员编号` 的导入逻辑；模板下载与导入校验全面切换为最新 20 列单表结构（`序号、用户名称、会员到期日、会员备注、会员权益已省金额、活动参与次数、未中奖次数、订单编号、收货人、手机号、收货地址、交易单号、快递公司、快递单号、商品信息、订单金额、实付金额、订单状态、下单时间、支付状态`）。
  - 导入同时支持 `.xlsx` 与 `.csv`（自动兼容 UTF-8/GBK、数字型单号、日期时间及空值），保持整批强校验与原子入库，行级错误严格脱敏仅报行号与列名。
  - 建立新的客户与会员归并规则：优先按规范化手机号匹配既有客户（无手机号时回退用户名称），新建客户姓名取用户名称（空则取收货人）；仅含会员到期日或会员备注/统计数据时创建或更新商城会员；同批多行同一客户自动合并去重，跨批次重复订单按订单编号幂等更新。
- **补齐 20 列订单/会员模型、财务实付口径与双端隐私隔离**：
  - 数据库平滑扩展：`crm_customers` 增加规范化手机号列与索引；`crm_memberships` 放宽 `starts_on`/`ends_on` 可空并新增会员备注、会员权益已省金额、活动参与次数、未中奖次数；新增 `crm_store_order_details` 存储订单号、交易单号、收货人、手机号、收货地址、快递公司/单号、商品信息、订单/实付双金额、原始订单/支付状态与精确下单时间。
  - 财务营收台账（`crm_revenue`）以 `实付金额` 记账，沿用未支付→待收款、已支付→已收款、已退款→已退款三态映射，流水单号优先存 `交易单号`（空则回退 `订单编号`）。
  - **App 端**客户详情、业务详情与台账导出完整展示全部 20 列字段；**Web 管理端**仅展示订单号、交易单号、物流、商品、金额、状态、下单时间等非敏字段与脱敏统计，严禁回显客户姓名、手机号、收货人、收货地址。
  - **商城自动同步（`CrmStoreSyncService`）**底层复用新表结构与高性能写入链路，JSON 协议扩展支持 20 列字段并向后兼容旧协议字段。
- **面向万级订单量的 CRM 全链路性能优化**：
  - 导入上限放宽至单批 20,000 行 / 20 MiB；`.xlsx` 改为 POI SAX 事件流解析、`.csv` 流式读取；Excel 导出统一升级为 `SXSSFWorkbook` 流式写入。
  - 彻底消除导入时逐行全表扫描 `crm_customers` 及粗粒度 `lockSource()` 排他锁瓶颈，改为内存预校验 + 分片 `IN` 查询 + JDBC 批量入库（开启 `rewriteBatchedStatements=true`）。
  - 补齐 `crm_customers`、`crm_memberships`、`crm_business`、`crm_revenue`、`crm_store_order_details` 联合索引；消除客户判重全表拉取与员工参与导出 N+1 查询；为客户与业务列表接口增加可选服务端分页与筛选，并在 Web/App 端接入分页。
  - 提供一键生成 1,000 / 10,000 / 20,000 行 20 列仿真订单（`.xlsx` / `.csv`）与基准耗时验证脚本，支撑下周性能测试。

## Capabilities

### New Capabilities

- `mall-order-template-import`: 定义最新 20 列线上商城单表订单（`.xlsx`/`.csv`）模板生成、流式解析、状态与格式校验、客户/会员归并建档、重复订单幂等更新与整批原子批量入库行为。
- `mall-order-domain-and-visibility`: 定义 20 列商城订单与会员扩展数据模型、财务实付金额与交易单号记账口径、商城自动同步协议兼容扩展，以及 App 端完整呈现/导出与 Web 端严格隐私脱敏隔离规则。
- `crm-scale-and-performance`: 定义面向万级订单量的导入导出流式处理、数据库索引与批量写入优化、N+1 消除、列表服务端分页筛选以及仿真压测数据与基准校验能力。

### Modified Capabilities

无。项目当前尚未归档主规范（`openspec/specs/` 为空）。本变更在既有 `improve-crm-mobile-workflow`（`crm-store-excel-import`）与 `fulfill-crm-phase2-requirements`（`crm-store-sync-ui-and-matching`）之上，正式以 20 列单表模板取代旧三表模板，并延续其 Web 端零隐私回显约束。

## Impact

- **数据库与配置**：`server/src/main/resources/crm-schema.sql`、`server/src/main/resources/schema.sql`、`server/src/main/resources/application.properties`、`server/src/test/resources/application-test.properties`。
- **后端 CRM 模块**：`CrmExcelImport`、`CrmStoreService`、`CrmStoreSyncService`、`CrmStoreSyncClient`、`CrmData`、`CrmOperationsService`、`CrmFinanceService`、`CrmExportService`、`CrmController`、`CrmAppController`、`CrmAppRequestFilter`。
- **Web 管理端与 Android App**：`web-admin/crm.js`、`web-admin/style.css`、`pandora-app/src/crm.js`、`pandora-app/src/mobile.css`。
- **测试与压测工具**：更新 `CrmWorkflowTest`、`CrmPhase2WorkflowTest`、`CrmStoreSyncTest`、`web-admin/tests/admin.ui.mjs`、`pandora-app/tests/crm.ui.mjs`；新增性能基准测试与 `scripts/generate-mall-orders.mjs`（或同类脚本）。
