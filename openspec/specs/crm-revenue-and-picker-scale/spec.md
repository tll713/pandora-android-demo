# crm-revenue-and-picker-scale Specification

## Purpose

消除万级订单场景下 Web 营收台账与 App 表单客户选择器的全量拉取瓶颈，并在隔离的真实 MySQL 8.0.45 实例上建立可重复的 10,000 / 20,000 行端到端性能验证基线，确保系统在下周性能测试中稳定高效运行。

## Requirements

### Requirement: Web revenue ledger supports optional server-side pagination and filtering
Web 端营收台账查询接口 MUST 在保持既有时间区间必填与汇总口径不变的前提下，支持可选服务端分页与筛选参数（`page`、`size`、`keyword`、`kind`、`status`）。当未传入 `page` 参数时，接口 MUST 保持原有全量返回行为以向后兼容；当传入 `page` 参数时，接口 MUST 仅返回当前页明细及总条数/总页数，而 `totals` 汇总 MUST 继续基于完整日期区间统计（不受当前分页切片影响），且严格维持 Web 端零客户明文隐私红线。

#### Scenario: Paginated revenue query over a high-volume month
- **WHEN** 财务或管理账号在 Web 管理端打开包含 10,000 笔营收记录的统计区间并请求第 1 页（每页 20 条）或按关键词/类型/状态筛选
- **THEN** 接口仅返回当页最多 20 条明细与准确的总记录数/总页数，同时返回完整区间按业务类型汇总的已收款/已退款/待收款/净额，且响应中不包含任何客户姓名、手机号、收货人或收货地址

#### Scenario: Legacy caller omits page parameter
- **WHEN** 既有自动化测试或导出流程在不传 `page` 参数的情况下调用营收查询接口
- **THEN** 接口保持既有响应结构返回区间内全部明细与汇总，不破坏现有调用方

### Requirement: App customer pickers in business and merge forms use remote search instead of full list loading
App 端「登记业务」与「合并重复客户」表单中的客户选择控件 MUST 通过受设备签名保护的分页检索接口按关键词远程搜索并限制单次候选数量（例如每页最多 30 条），不得在打开表单时全量拉取并渲染数千条客户 `<option>`；从某位客户详情进入「登记业务」时，表单 MUST 自动预选并展示该客户。

#### Scenario: Opening business creation form under thousands of customers
- **WHEN** 运营人员在系统中存在数千条客户档案时打开 App「登记业务」表单并输入客户姓名、手机号或公司关键词
- **THEN** 表单通过防抖远程检索展示匹配的前 30 位候选客户，选择客户后可正常提交业务记录，不发起全量客户列表请求

#### Scenario: Opening customer merge form for an existing customer
- **WHEN** 管理员在客户详情页点击「合并重复客户」并输入关键词检索待合并的重复档案
- **THEN** 表单通过远程检索列出除当前目标客户之外的匹配候选客户，选中后可完成合并

### Requirement: Repeatable isolated MySQL 8.0 performance benchmark for 10k and 20k orders
项目 MUST 提供可在隔离临时 MySQL 8.0 数据库上自动执行的万级性能基准脚本，涵盖 10,000 行与 20,000 行 20 列模板订单（`.csv` 与 `.xlsx`）的首次导入、幂等重导、客户/业务/营收分页查询及流式导出耗时采集，且测试完成后自动清理临时库，不得污染或改动业务/演示主库。

#### Scenario: Running isolated MySQL 10k and 20k benchmark
- **WHEN** 开发者运行隔离 MySQL 基准测试脚本
- **THEN** 脚本在独立临时数据库完成建表、10,000 行与 20,000 行导入/重导/分页查询/流式导出并输出清晰耗时汇总，结束后删除临时库且原演示库数据条数保持不变
