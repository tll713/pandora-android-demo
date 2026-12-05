# Tasks

## 1. 数据库 Schema、索引与数据源配置升级

- [x] 1.1 更新 `server/src/main/resources/crm-schema.sql` 与 `server/src/main/resources/schema.sql`，新增 `crm_store_order_details` 订单扩展表，为 `crm_customers` 增补 `phone_normalized` 列并幂等回填历史手机号，为 `crm_memberships` 放宽 `starts_on`/`ends_on` 可空并新增 `notes`、`saved_amount`、`activity_count`、`missed_prize_count` 列，补齐全部高频联合索引（`crm_customers`、`crm_memberships`、`crm_business`、`crm_revenue`、`crm_store_order_details`）；运行后端启动测试验证 H2 与 MySQL 迁移脚本均无报错且幂等
- [x] 1.2 更新 `server/src/main/resources/application.properties` 与 `server/src/test/resources/application-test.properties`，开启 MySQL `rewriteBatchedStatements=true`、将 multipart 上传限制调整至 `20MB` / `25MB` 并配置合理连接池参数；同步将 `CrmAppRequestFilter.MAX_BODY`（仅针对 `/api/app/crm/store/import`）调整至 `20 MiB`，编写/更新单元测试验证大文件上传限制与非导入接口 `64 KiB` 限制仍然生效

## 2. 20 列单表流式解析与模板生成（替代旧三表模板）

- [x] 2.1 重构 `CrmExcelImport.java` 模板生成方法，改为输出单工作表 20 列标准 `.xlsx` 模板（移除「导入说明」「会员」「订单」三表逻辑），在 `CrmController` 与 `CrmAppController` 保持模板下载接口兼容，并编写单元测试断言下载模板仅含 1 张工作表且表头精确匹配 20 列顺序
- [x] 2.2 在 `CrmExcelImport.java` 中实现 `.xlsx` 的 POI SAX 流式解析（保留宏/外部链接/Zip 炸弹校验与公式拦截）以及 `.csv` 的 UTF-8/GBK 自动检测流式解析，支持 20,000 行 / 20 MiB 上限、数字型单号/手机号容错、带时分秒时间戳与可空会员到期日解析、常见电商订单/支付状态字典映射，并确保上传旧三表工作簿或坏行时整批拒绝且错误信息严格脱敏；编写单元测试覆盖 `.xlsx`、UTF-8/GBK `.csv`、旧三表拒收、超限拒收与隐私脱敏报错

## 3. 批量归并、原子入库与自动同步对齐

- [x] 3.1 扩展 `CrmData.java` 与 `CrmOperationsService.java`：在客户写入/更新/合并路径同步维护 `phone_normalized`；扩展 `Membership`、`CustomerDetail`、`BusinessDetail` 与新增 `StoreOrderDetail`（App 完整版）/`StoreOrderMaskedDetail`（Web 脱敏版）；更新 `CrmFinanceService.validateReferenceNo` 兼容 100 字符交易单号并保留防手机号校验，通过单元测试验证所有模型读写与校验逻辑
- [x] 3.2 重构 `CrmStoreService.java` 实现 20 列单表批量导入核心引擎：内存中完成订单号查重、按规范化手机号优先（空则用户名）归并客户与按最新下单时间合并商城会员快照；取消粗粒度 `lockSource()` 排他锁，改用 500 键分片 `IN` 查询与 `JdbcTemplate.batchUpdate` 原子写入 `crm_customers`、`crm_memberships`、`crm_business`、`crm_store_order_details`、`crm_revenue`（按 `实付金额` 记账，流水单号优先 `交易单号` 空则回退 `订单编号`）、`crm_store_orders`；更新 `CrmWorkflowTest` 与 `CrmPhase2WorkflowTest` 验证多单同人合并、非会员行、重复手机号冲突阻断、重复导入幂等更新且保留人工分配负责人/参与员工
- [x] 3.3 对齐 `CrmStoreSyncService.java`、`CrmStoreSyncClient.java` 与 `CrmStoreService.applySynced()`，扩展同步 DTO 支持 20 列新增字段同时向后兼容既有精简 JSON 同步报文，运行并扩展 `CrmStoreSyncTest` 与 `CrmStoreSyncClientTest` 验证新旧报文均能正确同步、判重与重试

## 4. 全系统查询分页、N+1 消除与流式导出

- [x] 4.1 优化 `CrmOperationsService.java`：重构 `checkDuplicate()` 改用 `phone_normalized` 与 `company` 索引查询消除全表扫描；为 Web 端 `/api/crm/summary/customers`、`/api/crm/summary/business`（附带脱敏订单明细）与 App 端新增 `POST /api/app/crm/customers/query`、`POST /api/app/crm/business/query` 实现可选服务端分页与多维筛选（无分页参数时保持数组响应向后兼容）；编写集成测试验证分页准确性、权限隔离、Web 端零个人明文字段泄露及向后兼容性
- [x] 4.2 重构 `CrmExportService.java`：全部 Excel 导出统一升级为 `SXSSFWorkbook` 流式写入并及时 `dispose()`；重写 `exportStaffParticipation()` 使用单条分组聚合 SQL 消除逐员工循环 N+1 查询；在 App 端 `/api/app/crm/export` 增加完整 20 列「线上商城订单」工作表及会员统计列，在 Web 营收导出中仅补充脱敏订单号/订单金额字段；编写导出测试验证内容完整、Web 导出零隐私泄露且大批量导出不 OOM

## 5. Web 管理端与 Android App 前端改造

- [x] 5.1 改造 `web-admin/crm.js` 与 `web-admin/style.css`：商城导入页支持上传 `.xlsx` 与 `.csv`（上限 20 MiB）并更新 20 列模板说明与下载文件名；业务台账与详情弹窗展示脱敏商城订单信息（订单号、交易单号、快递、商品、订单/实付金额、下单时间、原始状态）且接入服务端分页筛选，确保页面与请求中不出现客户姓名/手机号/收货人/收货地址；更新并运行 `web-admin/tests/admin.ui.mjs` 验证通过
- [x] 5.2 改造 `pandora-app/src/crm.js` 与 `pandora-app/src/mobile.css`：导入页支持选择 `.xlsx`/`.csv` 并更新 20 列模板提示；客户详情页补充展示会员备注、会员权益已省金额、活动参与次数、未中奖次数；业务详情页补充完整 20 列商城订单明细卡片（含收货人、手机号、收货地址、快递、商品、双金额、下单时间、原始状态）；客户与业务列表接入 `POST /customers/query` 与 `POST /business/query` 分页加载；更新并运行 `pandora-app/tests/crm.ui.mjs` 验证通过

## 6. 万级仿真数据脚本与全链路集成/性能基准验证

- [x] 6.1 新增 `scripts/generate-mall-orders.mjs` 命令行脚本，支持一键生成 1,000 / 10,000 / 20,000 行符合 20 列模板的 `.csv` 与 `.xlsx` 仿真订单（覆盖多单同人、非会员空值、多电商状态、超长商品信息），运行脚本实测生成并校验产出文件可直接导入
- [x] 6.2 新增后端万级性能基准测试（如 `CrmPerformanceTest.java` 或 `scripts/bench-crm-import.mjs`），实测 10,000 行 `.xlsx` / `.csv` 导入耗时、重复导入幂等耗时、万级数据下分页查询耗时与 `SXSSF` 导出耗时，并运行全量 `mvn test` 及前后端 UI 测试确认全部通过且无回归

## Workflow follow-up

- 实施完成并通过评审后，执行 `openspec archive` 归档本变更并同步主规范到 `openspec/specs/`。
