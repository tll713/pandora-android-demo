# Design

## Context

本变更围绕公司线上商城最新 20 列订单导出模板及下周性能测试任务，对 Pandora CRM 商城导入、订单与会员存储模型、财务记账、自动同步、双端前端展示/导出以及万级数据量性能链路做系统性改造（动机与变更范围见 `proposal.md`，外部行为契约见 `specs/` 下三份规范）。

现有代码基线的核心约束如下：
- **数据库初始化方式**：通过 `spring.sql.init.schema-locations=classpath:schema.sql,classpath:crm-schema.sql` 幂等建表与 `information_schema` 动态 `PREPARE/EXECUTE` 平滑迁移，且后端测试同时运行在 H2（MySQL 兼容模式）与本地 MySQL 8。因此 DDL 迁移脚本必须兼容 H2 与 MySQL（或在 `crm-schema.sql` + `schema.sql` 中使用既有兼容写法）。
- **双端安全与隐私隔离**：Android App 端调用 `/api/app/crm/*` 必须经过 `CrmAppRequestFilter` 的设备密钥签名与请求体 SHA-256 摘要校验（当前 `MAX_BODY = 2 MiB`，且强制 `request.getQueryString() == null`）；Web 管理端调用 `/api/crm/*` 严格不回显客户姓名、手机号、收货人、收货地址等个人明文。
- **依赖约束**：`server/pom.xml` 已引入 `org.apache.poi:poi-ooxml:5.4.1`，已自带 `OPCPackage`/`XSSFReader`/`XSSFSheetXMLHandler`（SAX 流式读）与 `SXSSFWorkbook`（流式写），无需引入重量级第三方 Excel 框架即可实现流式读写。

## Goals / Non-Goals

**Goals:**
- 以单表 20 列标准结构彻底替代旧三表导入模板，支持 `.xlsx`（SAX 流式）与 `.csv`（UTF-8/GBK 流式），单批支持 20,000 行 / 20 MiB。
- 以零 N+1、零全表扫描的方式实现大批量客户归并、会员快照合并与 JDBC 批量原子落库（10,000 行导入目标秒级完成）。
- 完整落库 20 列扩展字段并严格落实双端隐私隔离（App 全量可见可导出，Web 严禁明文个人隐私）。
- 为高数据量列表（客户档案、业务记录）提供向后兼容的服务端分页过滤，并消除员工参与导出、客户判重等全系统已知性能瓶颈。
- 提供可复用的万级仿真 20 列模板数据生成与基准校验脚本。

**Non-Goals:**
- 不引入异步消息队列（如 RabbitMQ/Kafka）或独立文件对象存储服务；20,000 行同步批量入库在单机 Spring Boot + MySQL 架构下通过流式解析 + JDBC 批处理即可满足性能要求。
- 不改变现有非 CRM 模块（任务、日志、日历、通知）的业务规则与数据模型。
- 不在 Web 端放开任何个人隐私明文展示或下载。

## Decisions

### 1. 数据模型：拆分 `crm_store_order_details` 扩展表而非过度膨胀 `crm_business`
- **选择**：保持 `crm_business` 聚焦六大业务线公共字段（`id, customer_id, kind, title, business_date, status, owner_id, notes`），新增 1:1 关联表 `crm_store_order_details(business_id PK)` 存放商城订单专属的 14 个扩展字段（`order_no, trade_no, consignee, phone, shipping_address, express_company, tracking_no, product_info TEXT, order_amount, paid_amount, order_status_raw, payment_status_raw, ordered_at DATETIME`）。
- **同时扩展**：
  - `crm_customers` 增加 `phone_normalized VARCHAR(40)` 及索引 `idx_crm_customers_phone_norm(phone_normalized)`、`idx_crm_customers_name(name)`；在所有客户写入/更新及启动迁移时维护 `phone_normalized`（与 `CrmOperationsService.normalizePhone` 规则一致，去除空白/连字符/括号与 `+86` 前缀）。
  - `crm_memberships` 放宽 `starts_on`、`ends_on` 为可空，新增 `notes VARCHAR(500)`、`saved_amount DECIMAL(14,2) NOT NULL DEFAULT 0.00`、`activity_count INT NOT NULL DEFAULT 0`、`missed_prize_count INT NOT NULL DEFAULT 0`，并新增 `idx_crm_memberships_cust_active_end(customer_id, active, ends_on)`。
- **备选方案**：把 14 个商城订单列直接加到 `crm_business` 表。放弃原因：线下票务、私宴、参访、沙龙业务这些列全为 `NULL`，会导致 `crm_business` 行宽过大（尤其含 `TEXT` 商品信息与长地址），拖慢非商城业务列表扫描，也不利于 Web 端按表隔离高敏收货字段。

### 2. 文件解析架构：`.xlsx` 采用 POI SAX 事件流 + `.csv` 流式解析，统一产出 `FlatMallOrderRow`
- **选择**：
  - Web 端 `POST /api/crm/store/import-excel` 接受 `MultipartFile`（扩展支持 `.xlsx` 与 `.csv`，不再一次性 `file.getBytes()` 整包转大数组后长期滞留，而是流式校验 Zip 安全与解析）；App 端 `POST /api/app/crm/store/import` 同步支持 `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` 与 `text/csv`，并经由 `CrmAppRequestFilter` 将该路径请求体上限调至 `20 MiB`（`MAX_IMPORT_BODY = 20 * 1024 * 1024`，其余 App 接口维持 `64 KiB`）。
  - `.xlsx` 解析：保留 Zip 炸弹/宏/外部链接检查（按 20 MiB 压缩上限将解压安全阈值调整为 `200 MiB`、条目上限 `200`），使用 `OPCPackage` + `XSSFReader` + `ReadOnlySharedStringsTable` + `XSSFSheetXMLHandler` 逐行流式解析首张工作表；通过检测表头必须匹配 20 列规范直接拒绝旧三表结构；遇到公式单元格立即中止并返回脱敏行号+列名错误。
  - `.csv` 解析：检测 UTF-8 BOM / 合法 UTF-8，非法 UTF-8 自动回退 `GB18030`（兼容 Excel 中文 GBK 导出）；实现 RFC-4180 状态机逐行解析（支持引号内逗号与换行），同样校验 20 列标准表头与 20,000 行上限。
  - 字段容错：
    - 单号与手机号列（`订单编号`、`交易单号`、`快递单号`、`手机号`）：SAX/DataFormatter 禁止科学计数法，纯整数小数尾缀 `.0` 自动剥离；
    - `下单时间`：支持 Excel 带小数序列号、`yyyy-MM-dd HH:mm:ss`、`yyyy/M/d H:mm:ss`、`yyyy-MM-dd` 等常见格式，保留完整 `LocalDateTime` 到 `ordered_at`，取 `toLocalDate()` 填入 `crm_business.business_date` 与 `crm_revenue.entry_date`；
    - `会员到期日`：允许为空（或 `-` / `无`），非空时校验合法日期；
    - 状态映射：内置电商订单状态与支付状态同义词字典（覆盖 `待付款/未付款/待开展`→`PLANNED`、`待发货/已发货/待收货/配送中/进行中`→`IN_PROGRESS`、`已完成/已签收/交易成功`→`COMPLETED`、`已取消/已关闭/交易关闭/售后完成`→`CANCELLED`；`未支付/待支付/待付款/待收款`→`PENDING`、`已支付/支付成功/已付款/已收款`→`RECEIVED`、`已退款/全额退款/部分退款`→`REFUNDED`），未知状态拒收并报脱敏行号+列名。
- **备选方案**：继续使用 `XSSFWorkbook` DOM 解析或引入 EasyExcel。放弃原因：`XSSFWorkbook` 解析 20,000×20 单元格约占用数百 MB 堆内存，并发压测极易 OOM；引入 EasyExcel 增加新依赖与传递冲突风险，而项目已有 POI 5.4.1 原生 SAX API，零新依赖且最可控。

### 3. 批量归并、并发锁策略与 JDBC 批量原子入库
- **选择**：将单批导入分为两个清晰阶段（均在同一 `@Transactional` 事务中保证原子性，避免部分脏数据）：
  1. **内存预校验与归并（零写库）**：
     - 校验批内 `订单编号` 唯一；
     - 为每行计算客户归并键：`phone_normalized` 非空时用 `P:<phone_normalized>`，否则用 `N:<userName>`（若 `用户名称` 与 `手机号` 与 `收货人` 全空则行级报错）；
     - 将批内同一客户归并键的多行合并为 1 份客户档案意图与 1 份最新商城会员快照（按 `ordered_at` 最新优先，其次 `ends_on` 最晚优先，有有效会员信息才标记需建/更新会员）。
  2. **分片批量预查 + JDBC 批量写入**：
     - 取消粗粒度的 `lockSource(source)` 全局排他行锁，改由 `crm_store_orders(source_name, external_id)` 唯一主键与分片查询保证一致性；
     - 按 500 个键分片执行 `IN (...)` 查询：批量查出既有 `crm_store_orders`（按订单哈希键）、批量按 `phone_normalized IN (...)` 查出既有客户（若任一手机号命中 ≥2 个客户则立即抛出该行脱敏冲突错误并回滚）、批量按无手机号的 `name IN (...)` 查出唯一匹配客户、批量查出已有客户对应的 `MALL` 会员记录；
     - 区分「需新增」与「需更新」集合，使用 `JdbcTemplate.batchUpdate(..., 500, ...)` 分批写入 `crm_customers`、`crm_memberships`、`crm_business`、`crm_store_order_details`、`crm_revenue`、`crm_store_orders`；
     - 业务标题生成规则：取 `商品信息` 首行/前 120 字符（超长加省略号，空则用 `商城订单 <订单编号>`），保证 `crm_business.title VARCHAR(150)` 不溢出同时 `crm_store_order_details.product_info TEXT` 完整留存原文。
- **备选方案**：每 500 行拆独立事务分段提交。放弃原因：违反用户已确认的“整批强校验原子入库（无半截脏数据）”策略；配合 MySQL `rewriteBatchedStatements=true` 与分片批量查询，20,000 行单事务执行耗时在数秒内，既保证严格原子性又具备高吞吐。

### 4. 财务记账口径与自动同步兼容设计
- **财务口径**：
  - `crm_revenue.amount = paidAmount`（实付金额），`crm_revenue.entry_date = orderedAt.toLocalDate()`，`crm_revenue.status = mappedPaymentStatus`；
  - `crm_revenue.reference_no = !tradeNo.isEmpty() ? tradeNo : orderNo`；`CrmFinanceService.validateReferenceNo` 与 `crm_revenue.reference_no` 宽度保持 100 字符一致，同时继续拦截疑似手机号泄露。
  - Web 端 `Revenue` 视图与导出保持原有按 `实付金额` 汇总净额公式不变，可选附带脱敏 `orderNo` / `orderAmount` 便于财务核对优惠差额。
- **自动同步兼容（`CrmStoreSyncService`）**：
  - 扩展 `CrmData.StoreMember` 与 `CrmData.StoreOrder`（使用可选/可空字段与 `@JsonIgnoreProperties(ignoreUnknown = true)`）以接收新 20 列属性（会员备注、已省金额、活动/未中奖次数、交易单号、物流、收货、双金额、下单时间、原始状态），旧字段缺失时平滑回退默认逻辑；
  - `CrmStoreService.applySynced()` 底层复用统一的批量/单条写入服务，确保 Excel 导入与自动同步写入完全一致的表结构与 `phone_normalized` 索引。

### 5. 双端列表分页与隐私隔离接口契约
- **Web 管理端（`/api/crm/*`）**：
  - `/api/crm/summary/customers` 与 `/api/crm/summary/business`：当未传 `page` 参数时，维持原有 `List<...>` 数组返回（保证旧测试与调用方兼容）；当传入 `page`（从 0 或 1 起，约定从 1 起）与 `size`（默认 50，上限 200）及可选筛选参数（`keyword, type, kind, status, from, to`）时，走数据库索引 `WHERE ... ORDER BY ... LIMIT ? OFFSET ?` 与 `COUNT(*)`，返回 `PageResult<T>(items, total, page, size, totalPages)`。
  - 新增脱敏商城订单详情查询或直接附带在 Web 业务摘要/详情接口（`StoreOrderMaskedDetail`：仅含 `orderNo, tradeNo, expressCompany, trackingNo, productInfo, orderAmount, paidAmount, orderStatusRaw, paymentStatusRaw, orderedAt`，物理上不包含 `consignee, phone, shippingAddress, customerName` 字段）。
- **Android App 端（`/api/app/crm/*`）**：
  - 注意 `CrmAppRequestFilter` 禁止 QueryString（`request.getQueryString() != null` 返回 403），因此 App 端分页筛选沿用 `POST /api/app/crm/participation/me` 的既定安全模式：新增 `POST /api/app/crm/customers/query` 与 `POST /api/app/crm/business/query`（JSON Body 携带 `page, size, keyword, customerType, customerTier, expiringOnly, businessKind, businessStatus, dateFrom, dateTo`），签名保护请求体且不破坏既有 `GET /customers`、`GET /business` 兼容接口。
  - `CustomerDetail` 展示扩展后的 `Membership`（`notes, savedAmount, activityCount, missedPrizeCount`）；`BusinessDetail` 附带完整 `StoreOrderDetail`（含 `consignee, phone, shippingAddress` 等全部字段）。

### 6. 导出流式化与全系统 N+1 消除
- **`CrmExportService`**：全部导出方法（Web 营收导出、Web 员工参与统计导出、App 客户/业务/商城订单台账导出）由 `XSSFWorkbook` 替换为 `new SXSSFWorkbook(200)`（内存中仅保留 200 行滑动窗口，完成后 `dispose()` 清理临时文件）。
- **`exportStaffParticipation` 消除 N+1**：将原本 `for (StaffOverview s : allStaff) staff.detail(...)` 的 N+1 查询，改为单条 `GROUP BY user_id, kind` 聚合 SQL 一次性计算全部员工的负责/协办/已完成/各业务线计数。
- **`checkDuplicate` 消除全表扫描**：改为基于 `phone_normalized = ? OR LOWER(company) = LOWER(?)` 的索引条件 SQL，再按当前操作人权限拆分 `accessibleMatches` 与 `hiddenCount`。
- **仿真压测工具**：新增 `scripts/generate-mall-orders.mjs`（纯 Node.js 脚本，按需生成符合 20 列模板的 `.csv` 与 `.xlsx`，支持 `--rows 1000|10000|20000`、`--format csv|xlsx|both`、`--out <dir>`）及 `scripts/bench-crm-import.mjs`（针对本地运行中的后端执行导入、分页查询与流式导出耗时及内存基准采集）。

## Risks / Trade-offs

- **[Risk] H2 测试库与 MySQL 8 的 DDL 语法差异（如 `MODIFY COLUMN` / `information_schema` 动态 SQL）** → Mitigation：在 `crm-schema.sql` 中对新增表直接定义完整列；对既有表增量加列与加索引在 `schema.sql` 中沿用项目已验证兼容 H2/MySQL 的 `SET @ddl = IF(...)` + `PREPARE/EXECUTE` 模式，并在 `mvn test`（H2）与本地 MySQL 均执行实测验证。
- **[Risk] 历史客户表 `phone_normalized` 回填** → Mitigation：在应用启动初始化或首次迁移 SQL 中用幂等 `UPDATE` 清洗已有 `crm_customers.phone` 到 `phone_normalized`，同时在客户新建/编辑/合并路径强制同步写入 `phone_normalized`。
- **[Risk] 取消 `lockSource()` 后极高并发同时导入含相同新订单编号的两个文件可能触发主键冲突** → Mitigation：`crm_store_orders(source_name, external_id)` 主键与既有全局 `DuplicateKeyException` → HTTP 409 处理器兜底，保证无重复脏数据并向前端返回清晰冲突提示。
- **[Risk] 20 MiB 文件经 Android App WebView `arrayBuffer()` + SHA-256 签名上传可能对低内存手机有压力** → Mitigation：Web 端优先承载万级大文件导入（无签名缓冲开销），App 端同步放宽至 20 MiB 并在 UI 提示超大文件建议在 Web 端脱敏直传导入。
- **[Risk] 下线旧三表模板会影响既有单元测试与 UI 测试** → Mitigation：在 `tasks.md` 中明确列出全部受影响测试文件（`CrmWorkflowTest`、`CrmPhase2WorkflowTest`、`CrmStoreSyncTest`、`admin.ui.mjs`、`crm.ui.mjs`），随改造同步迁移至 20 列模板并补充旧三表拒绝回归用例。

## Migration Plan

1. **数据库平滑升级**：部署新版后端启动时自动执行 `schema.sql` 与 `crm-schema.sql`，自动创建 `crm_store_order_details`、为既有表增补新列与联合索引、并幂等回填 `crm_customers.phone_normalized`（不影响既有客户、会员、业务与营收记录）。
2. **数据与契约兼容**：既有历史商城订单无 `crm_store_order_details` 记录时，查询返回 `storeOrder = null`，前后端均做空安全渲染；重新导入最新 20 列商城导出表后，系统按订单编号自动补齐历史订单的扩展明细。
3. **回滚策略**：新增表与新增可空/带默认值列均为前向兼容结构；若需回退旧版程序，数据库无需删除新列即可回退运行（仅需注意旧版不识别新 20 列模板文件）。
