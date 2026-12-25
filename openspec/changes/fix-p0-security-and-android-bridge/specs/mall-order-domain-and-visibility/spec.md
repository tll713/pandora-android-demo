## ADDED Requirements

### Requirement: 商城订单、服务事项与客户档案严格按各自权限域隔离
系统 MUST 分别依据 `CUSTOMER_MANAGE`、`SERVICE_ITEM_MANAGE`、`MALL_ORDER_VIEW` 各自独立权限与数据范围评估访问边界，不得以 `MALL_ORDER_VIEW` 或 `SERVICE_ITEM_MANAGE` 的宽范围替代或抬升 `CUSTOMER_MANAGE` 范围。

兼容业务汇总/列表接口（`/api/app/crm/business`、`/api/app/crm/business/query`、`/api/crm/summary/business`、`/api/crm/business`）MUST 对非商城服务事项分支强制要求 `SERVICE_ITEM_MANAGE`（或只读管理视角），对商城订单分支强制要求 `MALL_ORDER_VIEW`（或只读管理视角）。

在服务事项、商城订单与兼容业务列表/搜索及 App 导出中，仅当调用者具备 `CUSTOMER_MANAGE` 且满足对应客户范围与机密等级条件（或具备全局写权限）时，系统 SHALL 返回或允许检索客户明文姓名及导出收货/会员备注；无权查看对应客户时，列表 `customerName` MUST 为空，导出 `memberNotes` MUST 置空。

`GET /api/crm/overview/member-metrics` MUST NOT 受 `SERVICE_ITEM_MANAGE` 范围抬升；当调用者持有 `CUSTOMER_MANAGE` 时以 `CUSTOMER_MANAGE` 范围为准，否则以 `MALL_ORDER_VIEW` 范围为准。

#### Scenario: 仅持全公司商城查看权限的成员不可见客户姓名与服务事项
- **WHEN** 某成员仅持有 `MALL_ORDER_VIEW(ALL)`（无 `CUSTOMER_MANAGE` 与 `SERVICE_ITEM_MANAGE`）并调用 `POST /api/app/crm/mall-orders/query`、`GET /api/app/crm/business`、`GET /api/crm/summary/business` 或 `GET /api/app/crm/export`
- **THEN** 商城订单列表不返回 `customerName` 且按客户姓名搜索不命中；兼容业务接口不返回非商城服务事项；导出工作簿中无权客户的 `memberNotes` 置空

#### Scenario: 指定客户范围运营叠加全公司商城查看权限不抬升服务事项与客户可见范围
- **WHEN** 某成员同时持有 `CUSTOMER_MANAGE(ASSIGNED)`、`SERVICE_ITEM_MANAGE(ASSIGNED)` 与 `MALL_ORDER_VIEW(ALL)`
- **THEN** 服务事项列表与导出不泄露未授权客户的服务事项或客户姓名，`GET /api/crm/overview/member-metrics` 不越过 `CUSTOMER_MANAGE` 的 `ASSIGNED` 范围

### Requirement: 商城订单视图与导出严格隔离机密客户
即使调用者持有 `MALL_ORDER_VIEW(ALL)`，若不具备 `CONFIDENTIAL_CUSTOMER_VIEW` 且非全局写管理身份，系统 MUST 在商城订单列表、详情、兼容业务查询与 App 导出中屏蔽归属 `CONFIDENTIAL` 级客户的全部商城订单。

#### Scenario: 无查看机密权限的全公司商城专员不可见机密客户订单
- **WHEN** 仅持 `MALL_ORDER_VIEW(ALL)` 且无 `CONFIDENTIAL_CUSTOMER_VIEW` 的成员查询商城订单列表、订单详情、兼容业务接口或触发 App 导出
- **THEN** 响应与导出文件中不包含任何归属 `CONFIDENTIAL` 级客户的商城订单记录
