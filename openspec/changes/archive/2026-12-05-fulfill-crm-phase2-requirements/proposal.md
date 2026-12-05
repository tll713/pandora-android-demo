# Proposal

## Why

对照甲方二期需求原文审查当前 CRM 实现，虽然已搭好客户、会员权益、业务记录、营收台账、员工合同与商城对接的基础骨架，但距离“看清业务开展、区分多层角色、追踪会员服务是否完成、免重复整理商城数据、支撑年终业务回顾”仍有 5 项核心功能缺口。为完整满足甲方二期业务落地诉求，需要在保持数据安全与前后端脱敏边界的基础上补齐这 5 项业务能力。

## What Changes

- **业务开展进度看板与手机端多维筛选（第 1 项）**：
  - 在 Web 管理端与手机 App 增加按六大业务类型（线上商城、线下赛演票务、高端私宴、企业参访、线下沙龙、会员服务）与交付状态汇总的开展概览看板，让管理层和运营一眼看清各线进展、活跃客户与近期日程。
  - 在手机 App 客户档案与业务记录增加条件筛选（业务类型、交付状态、日期区间、客户类型/会员到期状态等）并支持按业务类型中文名与负责人检索。
- **完善利益相关者岗位视野与客户分级查重（第 2 项）**：
  - 新增只读经营视角角色（**BREAKING** 扩展组织角色/CRM 只读高管与股权投资股东视角 `SHAREHOLDER`），支持只读查看经营大盘、脱敏业务汇总与营收报表而不开放增删改、导出明细或导入写权；厘清管理层写入与只读边界。
  - 为部门负责人（`DEPT_MANAGER`）和团队长（`TEAM_LEAD`）在获授业务运营职责时开放本部门下属成员名下客户与业务的团队可见/协管视野。
  - 为客户档案增加重要度/保密分级标记（普通客户、重点大客户）与建档同手机号/企业名查重提示。
- **打通会员权益服务完成度与年卡到期预警（第 3 项）**：
  - 会员核销记录支持关联具体业务/活动并跟踪服务完成状态（已预约/服务中/已完成）与执行人，实现“某会员参与了哪些活动、核销了哪些权益、服务是否完成”闭环。
  - 预设常见会员等级与年卡权益包模板（支持新建会员一键套用并继续微调）；增加会员/票务年卡 30 天内到期预警筛选与通知，并在客户档案详情补充客户维度回款与服务完成汇总。
- **补全商城同步管理界面、客户匹配合并与桌面导入能力（第 4 项）**：
  - 在 Web 管理端上线 `/crm/store/sync` 同步面板，支持查看自动同步开关与游标状态、手工立即同步、查看批次报错并重试失败批次。
  - 商城会员导入与同步支持在未提供 36 位 `系统客户编号` 时按标准手机号精准匹配已有客户，并在 App 端提供管理员受控合并重复客户档案能力。
  - 在保持 Web 端不展示/不回传客户姓名电话等个人隐私的前提下，评估补充 Web 端脱敏直传 `.xlsx` 解析入口（仅回传计数与脱敏报错），与 App 端「导入 Excel」互为补充。
- **升级年终考核参考统计、纠错撤销、导出与人事档案（第 5 项）**：
  - Web 员工详情与 App「我的业务参与」支持按年度/季度/时间范围筛选参与记录并统计负责场次、参与场次、已完成场次及业务类型分布（仅供考核回顾，不自动算奖金）；App 端展示有权限业务名称并支持浏览器与真机共同查看及跳转详情。
  - 为核销记录误扣、未结算/误录营收、空置业务/合同等提供受控撤销或作废机制并全程记入系统操作日志；提供按各自权限与脱敏边界控制字段的 `.xlsx` 报表导出。
  - 扩展 HR 员工档案展示入职日期与授权范围内联系电话、支持多合同/补充附件或续签归档旧合同，并允许配置合同到期提前提醒天数。

## Capabilities

### New Capabilities

- `crm-business-overview-and-filters`: 定义六大业务线开展统计概览看板及 App 客户/业务多维筛选与搜索能力。
- `crm-stakeholder-roles-and-tiers`: 定义股权投资股东只读视角、运营主管团队级 CRM 可见范围，以及客户重要度分级与建档查重规则。
- `crm-membership-service-lifecycle`: 定义会员权益模板、核销关联业务与交付完成状态闭环、年卡到期预警以及客户消费服务概览。
- `crm-store-sync-ui-and-matching`: 定义 Web 商城自动同步控制面板、按手机号智能关联/客户合并与 Web 脱敏直传导入能力。
- `crm-staff-review-corrections-and-exports`: 定义年度/区间员工业务参与统计、受控撤销/作废、权限隔离导出及 HR 合同扩展管理。

### Modified Capabilities

无。项目当前尚未归档相关规范（`openspec/specs/` 为空；本变更延续既有 [improve-crm-mobile-workflow](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/improve-crm-mobile-workflow/proposal.md) 设定并在不破坏 Web 隐私脱敏基线的前提下扩展）。

## Impact

- 涉及数据库升级脚本 `schema.sql` 与 `crm-schema.sql`（扩展用户角色枚举支持股东视角、为客户增加分级字段、核销记录增加关联业务与交付状态字段、扩展员工入职时间等平滑迁移列）。
- 涉及后端 `SecurityConfig`、`UserService`、`CrmAccessService`、`CrmOperationsService`、`CrmFinanceService`、`CrmStaffService`、`CrmStoreService`、`CrmController`、`CrmAppController`、`CrmData`。
- 涉及 Web 管理端 `web-admin/crm.js`、`web-admin/app.js`、`web-admin/style.css` 与手机 App 端 `pandora-app/src/crm.js`、`pandora-app/src/app.js`、`pandora-app/src/mobile.css`。
- 配套同步更新后端集成测试（`CrmWorkflowTest`、`CrmStoreSyncTest`、`AdminWorkflowTest`）与前后端 UI 测试。
