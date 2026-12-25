## ADDED Requirements

### Requirement: 返还金额与抽奖指标按各自数据范围生效且禁止无权写入篡改
`REBATE_AMOUNT_VIEW`（含财务权限蕴含）与 `LOTTERY_METRICS_VIEW` MUST 按各自 `DataScope`（`ALL` / `DEPARTMENT` / `ASSIGNED`）在客户详情、业务详情、商城订单摘要、兼容业务汇总、会员活动概览、商城支付状态筛选及 App 导出中逐行评估可见性；超出对应字段权限范围的记录 MUST 将返还/金额/支付状态或活动/未中奖次数字段置空（导出列仍按权限开关裁剪）。

`saveMembership` 在新建或更新会员档案时 MUST 校验调用者对目标客户是否具备返还金额与抽奖统计写入权限：无权且传入非零值（新建）或与原值不一致的值（更新）时 MUST 以 403 拒绝，未传或未变更时保留原库值；更新会员时若 `startsOn` 或 `endsOn` 为空，系统 MUST 安全跳过日期先后校验而不抛出 `NullPointerException`（HTTP 500）。

#### Scenario: 仅获指定范围返还权限的成员不可见未授权客户与订单的金额字段
- **WHEN** 某成员持有 `MALL_ORDER_VIEW(ALL)` 与 `REBATE_AMOUNT_VIEW(ASSIGNED)`，查询未授权客户的商城订单详情、汇总列表或执行 App 导出
- **THEN** 仅本人获授客户对应的订单与会员展示返还/实付金额字段，未授权客户对应行的金额与支付状态字段均被置空

#### Scenario: 普通运营编辑缺省有效期的商城会员不报错且无法篡改返还或抽奖统计
- **WHEN** 无返还与抽奖权限的运营人员编辑一条 `startsOn` 或 `endsOn` 为空的商城会员备注，或尝试修改其 `savedAmount` / `activityCount` / `missedPrizeCount`
- **THEN** 仅修改备注且保持统计字段不变/为空时保存成功不发生 500；试图篡改统计字段时被服务端以 403 拒绝
