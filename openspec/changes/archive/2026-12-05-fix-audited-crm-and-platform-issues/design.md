# Design

## Context

本变更承接全项目只读代码审计中除 [align-app-directory-permissions](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/align-app-directory-permissions/proposal.md)（已完成）与 [optimize-app-crm-ux-and-stability](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/optimize-app-crm-ux-and-stability/proposal.md)（专注 App 页面布局、设备证明闪退与 Excel 入口）之外的存量缺陷（背景与范围见 [proposal.md](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/fix-audited-crm-and-platform-issues/proposal.md)）。

## Goals / Non-Goals

**Goals:**
- 为手机 App 端所有新建/核销类 CRM 写入补齐与客户建档同等级别的 `X-Pandora-Write-Key` + `WriteReceiptService` 幂等保障，确保重复提交不重复建单或多次扣减权益。
- 修复跨客户业务详情原始 UUID 展示问题与 App 登出时的会话撤销可靠性。
- 恢复 Web 财务营收台账受控非敏流水单号能力并统一手工与商城订单的退款净额公式；完善 Web 员工编号一致化、过期说明更新、Web 合同到期提醒与 CRM 输入即搜索。
- 堵住停用账号造成 CRM 客户“孤儿隐身”及调岗残留无效直属审核人的隐患，并完善 N+1 与已下线接口清理。

**Non-Goals:**
- 不在本变更中重复处理 App 端 `<dialog>` 迁移、设备硬件 Attestation 降级兼容及 Excel 上传显性标签页（已由 `optimize-app-crm-ux-and-stability` 覆盖）。
- 不新增超出本次审计范围的甲方二期新业务模型（如跨部门 CRM 角色矩阵、年卡自动到期提醒等留待下一阶段专门讨论与立项）。

## Decisions

1. **App CRM 写入幂等键统一通过 `CrmAppController` + `WriteReceiptService` 落地**
   - 现状仅 `createCustomer`（POST `/customers`）要求 `X-Pandora-Write-Key`。
   - 决定将 `createBusiness`（POST `/business`）、`createMembership`（POST `.../memberships`）、`entitlement`（POST `.../entitlements`）与 `usage`（POST `.../usage`）均纳入 `WriteReceiptService.execute(actor.id(), scope, key, body, ...)`；前端 [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js) 的 `form()` 工具为表单实例维护按当前 `(path, body)` 缓存的 `writeKey`（成功后再重置，失败重试复用原 `writeKey`），与 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js#L267-L278) `submitWrite` 的策略保持一致。
   - **替代方案**：仅在数据库加唯一键。由于多次核销同一权益允许存在多条记录（不同时间或同一天分两次服务），仅靠业务唯一键无法区分“故意两次核销”与“网络重发”，因此必须依赖提交会话级 `X-Pandora-Write-Key`。

2. **跨权限业务详情脱敏文案替代 UUID 回退**
   - 现状 `CrmOperationsService.businessDetail()` 在 `!canViewCustomer` 时将 `customerName` 置空，导致前端 `b.customerName || b.customerId` 显示 36 位 UUID。
   - 决定保留接口层面不返回真实客户名称与信息，前端在 `!canViewCustomer` 时显式渲染「受保护客户（无客户档案权限）」，并在 DTO 字段层为后端返回的集合提供空安全数组默认值。

3. **Web 财务受控流水单号（`referenceNo`）与退款净额统一口径**
   - **流水单号**：之前为了彻底防隐私外泄将 `reference_no` 在 SQL 中硬编码为 `''`。实际银行/支付宝/微信对账单号属于财务必备凭据而非客户隐私。决定恢复读取、录入和查询 `r.reference_no`，但在 `CrmFinanceService.save()` 做格式与内容校验：长度不超过 64 字符、仅允许安全单号字符（字母、数字及 `- _ / .`）并拒绝明显包含 11 位连续手机号/汉字姓名等自由长文本；商城导入订单继续以订单号或支付流水摘要作为受控编码展示。
   - **退款净额口径**：统一规定 `crm_revenue` 中每一条状态为 `REFUNDED` 的记录在报表语义上保持一致——方案 A：所有 `REFUNDED`（无论是否关联 `crm_store_orders`）都表示“该笔发生过实收且全额退回”，`received += amount, refunded += amount, net += 0`；或者方案 B：手动登记支持部分退款独立记录时，显式新增退款调整逻辑/说明。结合 `DataSeeder` 与 `CrmWorkflowTest` 现有手工数据（`crm-business-2` 同时存在一条 `RECEIVED` 56000 和一条 `REFUNDED` 8000 用于体现部分退款，导致手工作 `net = -amount`），决定明确将口径设计并校验清楚：若保留“手工独立补录一笔退款冲减历史已收”的能力，则在前端 UI 与汇总表头明确标注「净额 = 已收款 - 手工退款冲减（已退款订单不重复扣减）」，或在业务层限制“手工 `REFUNDED` 关联同一业务累计不得超过该业务累计 `RECEIVED`”，避免孤立单条手工退款出现负数实收或语义歧义（同时更新对应 `DataSeeder` 与单元测试断言）。

4. **Web 端合同到期提醒与员工停用保护**
   - Web 端无需新建复杂消息表：在 [web-admin/crm.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/crm.js) 与 [web-admin/app.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/app.js) 中，针对拥有 `HR` 岗位或 `ADMIN`/`FOUNDER` 身份登录后台时，异步拉取 `/api/crm/contracts/expiring`（若权限允许），有结果则在顶部或导航处显示温和提醒条并支持直达 `#staff`。
   - `UserService.updateUser()` 在将 `enabled` 设为 `false` 时，检查 `crm_customer_owners` 中是否仍有该员工名下客户；若有则抛出清晰的业务校验提示（或提供只读列表提示先行在 App 改派客户归属），并在更新 `department` 或 `role` 时校验现有 `directReviewerId` 是否仍满足 `eligibleDirectReviewer(target, reviewer)`，不满足则自动清空（除非调用方显式给出新的有效审核人）。

5. **Excel 纯数字文本格式校验优化**
   - 保持对“外部会员编号、外部订单编号、系统客户编号”严格要求文本格（防止 Excel/WPS 把 `000123` 吃掉前导零变成 `123` 造成错号），并在报错中直接给出当前是哪一列及处理方法；对「联系电话」列可选考虑兼容无小数点的纯整数单元格转字符串（因为中国 11 位手机号码均以 `1` 开头且无前导零），或在模板说明与错误文案中更醒目地引导使用英文单引号/文本列。

6. **安全错误提示、废弃公告清理与 N+1 优化**
   - `SecurityConfig` 对匹配 `/api/crm/customers/**` 等 `denyAll()` 封禁路径的请求，区分返回 `"该接口已禁用，请使用摘要接口或手机 App 访问"`，不再统一返回 `"仅管理员和创始人可访问管理后台"`。
   - 保留 `announcements` 数据库表以兼容历史迁移脚本，但在 `ApiController.workspace()` 中去掉不必要的全表查询与下发，或将 `/api/admin/announcements/**` 标记弃用；将 `requestToMap` / `logToMap` / `logComments` 改为先收集本批 `userId` 集合后批量 `userRepository.findAllById(...)` 构造映射。

## Risks / Trade-offs

- **幂等键修改客户端请求校验签名**：[crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js#L117) 与 [CrmDeviceBridge.java](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/android/src/com/pandora/demo/CrmDeviceBridge.java) 原本已支持把第 4 个参数 `key` 拼入签名原文（只是目前除了 `new-customer` 外都传空串 `''`），因此后端校验 `X-Pandora-Write-Key` 需保证与前端传递 `key` 完全同步，不得在半升级状态出现单边强校验。→ **Mitigation**：前后端同步扩展、单元测试与 UI 测试一起更新；`CrmWorkflowTest` 补充 `X-Pandora-Write-Key` 用例。
- **恢复 `referenceNo` 可能被用户输入非规范文本**：若放开任意输入可能违背“Web 不泄露客户个人隐私”原则。→ **Mitigation**：后端正则白名单校验流水单号格式（如 `[A-Za-z0-9._/-]{1,64}`），禁止输入空格、中文或长串个人备注。
- **停用员工拦截可能影响管理员紧急封号**：若在管理员急需禁用离职人员账号登录时直接硬阻塞停用，可能带来安全应急障碍。→ **Mitigation**：仅做“二次提示或停用后在页面高亮显示待交接客户警示，或提供显式确认参数允许强制停用并把客户标记待管理员重新分配”，兼顾安全及时性与防客户隐身。
