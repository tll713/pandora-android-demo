# Spec Delta

## Purpose

保持现有 20 列线上商城模板与端级隐私隔离不变，同时在后端接口、前端界面与 Excel 导出全链路实施四层字段级可见性裁剪（严格隔离创始人专属的抽奖/活动次数与负责人员的返还/已省金额），并为创始人在 Web 管理端提供脱敏「会员活动与返还概览」。

## MODIFIED Requirements

### Requirement: 严格维持 App 端隐私保护与四层字段级权限物理裁剪
系统 SHALL 继续在受设备密钥签名保护的 Android App 端为有权人员展示客户会员属性与线上商城订单明细（Web 管理端及接口 MUST 绝不返回客户姓名、手机号、收货人或收货地址明文）；同时，系统 MUST 对已有 20 列商城字段中的**抽奖/活动类指标**（`activityCount` 活动参与次数、`missedPrizeCount` 未中奖次数）与**返还与资金类指标**（`savedAmount` 返还/已省金额、订单 `orderAmount` 订单金额、`paidAmount` 实付金额、`paymentStatusRaw` 支付状态及客户收款汇总 `receivedTotal`）在服务端 DTO、前端渲染与 Excel 导出全链路实施四层物理裁剪（无权限字段在 JSON 响应中置为 `null`，在导出中物理剔除对应列，MUST NOT 以数字 `0` 伪装无权限字段）：
1. **创始人（`FOUNDER`）**：全局可见全部抽奖/活动类指标与全部返还/资金类指标；
2. **系统管理员（`ADMIN`）**：可履行系统管理、商城导入与常规财务协同职责，但默认 MUST NOT 返回、展示或导出 `activityCount` 与 `missedPrizeCount`（仅当创始人显式授予 `LOTTERY_METRICS_VIEW` 时可见）；
3. **获授 `REBATE_AMOUNT_VIEW` 或 `FINANCE_*` 权限的负责人员**：在自身数据范围内可见「返还/已省金额」及订单金额/实付/退款状态，但服务端 MUST NOT 返回 `activityCount` 与 `missedPrizeCount`；
4. **仅获基础客户/事项/订单权限的普通经办人**：仅可见客户基础资料、会员有效期、权益核销与订单单号/商品/物流信息，上述两类敏感字段（抽奖/活动指标与返还/资金指标）MUST 全部被服务端置空与剔除。

#### Scenario: 创始人、系统管理员、返还负责员工与普通经办人分别查询同一客户或导出台账
- **WHEN** 四类账号先后通过 App 接口查看同一位线上商城金卡客户详情及同一笔商城订单详情（或调用 `/api/app/crm/export`）
- **THEN** 创始人同时获得 `activityCount`、`missedPrizeCount` 与 `savedAmount`、订单/实付金额及对应完整导出列；系统管理员获得订单与返还金额但不含 `activityCount` 与 `missedPrizeCount`；获 `REBATE_AMOUNT_VIEW` 的负责员工获得「返还/已省金额」与订单/实付金额且接口返回 `activityCount=null`、`missedPrizeCount=null`；普通经办人接口响应中两类字段均为 `null` 且导出工作簿不含有金额与抽奖列

## ADDED Requirements

### Requirement: Web 管理端为创始人提供脱敏「会员活动与返还概览」
系统 SHALL 在 Web 管理端提供接口（`GET /api/crm/overview/member-metrics`）与「客户档案」页脱敏汇总看板，仅向 `FOUNDER` 或获显式授予 `LOTTERY_METRICS_VIEW` / `REBATE_AMOUNT_VIEW` 的管理成员按其字段权限展示脱敏的客户会员统计（汇总卡片与按脱敏客户编号分页的 `activityCount`、`missedPrizeCount`、`savedAmount`），响应与页面 MUST 严格不包含任何客户姓名、手机号、收货人或收货地址明文。

#### Scenario: 创始人在 Web 管理端查看脱敏的活动参与与返还汇总
- **WHEN** 创始人登录 Web 管理端进入「客户档案」页
- **THEN** 页面顶部展示全公司累计「活动参与总次数」「未中奖总次数」与「返还/已省总金额」脱敏卡片及按客户编号关联的脱敏明细，界面与接口均不泄露客户姓名或手机号；同时无 `LOTTERY_METRICS_VIEW` 的普通管理员、财务或股东看不到抽奖/活动统计指标
