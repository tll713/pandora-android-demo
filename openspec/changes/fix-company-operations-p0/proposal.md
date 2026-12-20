# Proposal

## Why

试运行前，部分退款被算成全退、分页保存丢失客户授权、旧权限复活和主管离职后审批中断会直接影响对账和交付。这次集中修复审查中的九项 P0，并在隔离数据库验证升级。

## What Changes

- 商城 20 列导入、同步与历史数据识别部分退款，金额不明的单独待核对，财务可依据真实退款补录，不猜金额。
- **BREAKING** 手工已收及退款记录不可直接改删。退款按原收款逐笔关联，记录原因并限制累计额度，保留待收修改。
- 权限配置只提交明确变更的客户，旧授权仅从真正的旧库迁入一次，保留全局与主管转授边界。
- 人事建号、编辑和停用统一身份校验，分开停用和授权交接资格。离职和调岗后为下属恢复有效审核路径。
- 空库显式选配创始人，修正手机会员及核销选项，验证新装、升级、重启与双端操作。

## Capabilities

### New Capabilities

- `crm-grant-lifecycle`：动态授权差量维护与旧授权一次性迁移，补充在途的分级授权变更。

### Modified Capabilities

- `web-crm-finance-and-staff-consistency`：按原单退款、待核对金额、台账与导出。
- `crm-account-lifecycle-and-import-ux`：人事角色边界、停用交接与下属审批。
- `crm-membership-service-lifecycle`：手机端会员建档和待安排核销。
- `release-ops-and-workspace-hygiene`：正式部署初始化与隔离升级验收。

## Impact

影响 Spring Boot、MySQL/H2、Web 管理端、App 及测试。以前一个在途变更 align-company-ops-onboarding-rbac-and-visibility 为基础，先归档前序变更再同步本提案。保留原始 20 列、历史记录与既有待审意见。本次不扩展组织树、活动成本和完整工作交接。
