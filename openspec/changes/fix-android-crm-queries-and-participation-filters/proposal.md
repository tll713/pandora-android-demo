# Proposal

## Why

安卓演示包 0.5.37 首次打开客户档案、事项登记和商城订单时，未选的筛选条件以空字符串发送，服务端解析失败并返回 400。员工查看「我的事项参与」时还要手动提交日期，难以快速区分经办与协同记录。

## What Changes

- 修复三类列表首次加载、翻页、切换和清空筛选时的请求。兼容旧版 APK 的空值，保留对非法条件的检查。
- 对无效筛选给出中文说明和重置入口，区分网络故障、设备授权与参数错误。保持现有签名及防截屏机制。
- 「我的事项参与」沿用事项登记筛选样式，默认本年，增加快捷时间、分类、状态、参与角色与按可见信息搜索。选择后自动更新结果和统计。
- 演示库合同及样本附件已单独补录，本变更不改合同期限、账号启停策略、演示种子逻辑或浏览器准入范围。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `crm-business-overview-and-filters` 覆盖安卓端三类列表的可选筛选条件和旧版兼容行为。
- `app-crm-stability-and-auth` 区分参数错误与设备授权失败，提供可以执行的恢复操作。
- `crm-staff-review-corrections-and-exports` 统一本人事项的时间筛选、检索、统计和可见范围。

## Impact

涉及 pandora-app/src/crm.js、样式、后端 CRM 查询入参及异常处理、接口与界面回归测试。延续在途变更 align-company-ops-onboarding-rbac-and-visibility 中的三视图与个人事项口径。无需数据库结构变更或新的设备权限。
