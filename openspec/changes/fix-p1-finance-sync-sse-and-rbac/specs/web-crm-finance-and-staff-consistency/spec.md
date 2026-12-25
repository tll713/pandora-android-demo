## ADDED Requirements

### Requirement: 营收写入幂等键优先与删后清理回执
`POST /api/crm/revenue` 在客户端提供非空 `X-Pandora-Write-Key` 时，MUST 优先使用该提交键作为幂等标识（即使请求包含非空 `referenceNo`），使同表单重试严格幂等，同时允许财务人员从新表单使用同一批次流水单号登记多笔等额部分退款；仅当未提供 `X-Pandora-Write-Key` 且 `referenceNo` 非空时，系统 SHALL 保留基于请求体哈希的兼容去重。

执行 `DELETE /api/crm/revenue/{id}` 删除手工待收款时，系统 MUST 在同一事务内清理指向该记录的 `write_receipts` 回执，不得导致后续 7 天内重录相同内容时静默返回已删除记录 ID 而漏写数据库。

#### Scenario: 删除带流水号的待收款后重新录入正常落库
- **WHEN** 财务人员登记一笔带流水单号 `INV-2026-088` 的手工待收款，随后将其删除并在 7 天内重新录入相同金额、日期与流水单号的待收款
- **THEN** 重新录入请求成功创建新的营收记录，台账明细与汇总中正常展示该笔待收款，不再静默丢失

#### Scenario: 同一天使用同一退款批次号提交两笔等额部分退款均正常入账
- **WHEN** 财务人员携带不同的 `X-Pandora-Write-Key` 对同一笔手工已收款在同日使用同一退款批次号 `RF-001` 与相同原因提交两笔等额部分退款（且累计未超原实收）
- **THEN** 两笔部分退款均成功写入数据库，台账退款总额与净额准确累加

### Requirement: Web 财务可选事项列表零 PII 脱敏与财务写入严格校验数据范围
`GET /api/crm/revenue/business` MUST NOT 返回明文事项标题（`title` 置空，由短编号、类型与日期展示），且 MUST 按调用者 `FINANCE_MANAGE` 的 `DataScope`（含非全局机密客户隔离）过滤可选关联事项。

`POST /api/crm/revenue` MUST 校验 `FINANCE_MANAGE` 的 `DataScope`：`OTHER` 来源仅允许 `ALL` 范围成员登记；`SERVICE_ITEM` 与 `MEMBERSHIP_FEE` 来源须确保关联事项或客户位于调用者数据范围及机密分级权限内。`PUT /api/crm/revenue/{id}` MUST 禁止更换 `MEMBERSHIP_FEE` 记录的原关联 `customerId`。

Web 管理端权限分配表单在首次勾选全局性财务、人事、商城导入或抽奖权限且 `ALL` 在可选范围中时，SHALL 默认预选 `ALL` 范围以防误配为 `ASSIGNED`。

#### Scenario: 财务拉取可选关联事项不包含明文标题且受范围约束
- **WHEN** 财务人员（含全公司或部门范围）调用 `GET /api/crm/revenue/business`
- **THEN** 响应仅包含脱敏业务编号、类型与日期而不返回 `title` 明文；非全局范围财务仅看到权限范围内的非机密事项

#### Scenario: 非全局范围财务不可越权登记或篡改他人范围与无主经营收入
- **WHEN** 仅持 `FINANCE_MANAGE(DEPARTMENT)` 或 `FINANCE_MANAGE(ASSIGNED)` 的成员尝试登记 `OTHER` 来源收入、向跨部门/机密事项登记收入，或修改待收款 `MEMBERSHIP_FEE` 的 `customerId`
- **THEN** 服务端拒绝该写入请求并返回 403/404/400，数据库不被修改
