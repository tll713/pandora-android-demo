# Spec Delta

## Purpose

收紧 App 端客户与订单明文 Excel 导出通道以防范敏感客情批量外泄，并补齐所有导出与合同文件下载操作在系统操作流水中的脱敏审计覆盖。

## ADDED Requirements

### Requirement: App 端客户与业务台账 Excel 导出按角色实施分级脱敏
`GET /api/app/crm/export` MUST 根据调用者角色对导出工作簿中的敏感个人隐私列实施分级控制：仅 `ADMIN` 与 `FOUNDER` 可导出本人可见范围内的明文客户手机号、收货人姓名与收货地址；其余具备导出权限的运营员工或合伙人导出的台账中，手机号（如保留前三位与后四位掩码 `138****8000`）、收货人姓名及详细收货地址 MUST 自动进行脱敏掩码处理，防范终端一键批量导出明文客情外泄。

#### Scenario: 普通运营员工与创始人分别在 App 端导出台账 Excel
- **WHEN** 普通运营员工（`EMPLOYEE` + `OPERATIONS`）与创始人（`FOUNDER`）先后调用 `/api/app/crm/export` 导出包含商城订单的台账
- **THEN** 普通运营员工导出的 `.xlsx` 文件中客户手机号、收货人与收货地址列均为脱敏掩码格式；创始人导出的文件完整保留合法业务所需明细

### Requirement: 全部数据导出与合同附件下载操作写入脱敏系统审计日志
以下导出与文件下载动作在校验权限并成功受理时 MUST 通过 `OperationLogService` 写入系统操作日志（`operation_logs`）且在 Web 管理端「系统日志」按类型可查：
- App 端客户与业务台账导出（`GET /api/app/crm/export`）
- Web 端营收台账导出（`GET /api/crm/revenue/export`）
- Web 端员工参与统计导出（`GET /api/crm/staff/participation/export`）
- Web 端员工主劳动合同 PDF 下载（`GET /api/crm/contracts/{id}/file`）
- Web 端补充协议 PDF 附件下载（`GET /api/crm/contracts/attachments/{attachmentId}`）
所有审计流水 MUST 仅记录操作人、操作类型与脱敏范围摘要（如记录条数、日期区间、合同 ID 或脱敏等级），MUST NOT 记录客户姓名、手机号、地址或员工身份证号等明文隐私。

#### Scenario: 管理员导出台账及人事下载员工合同 PDF 后查阅系统日志
- **WHEN** 管理员在 App 导出 CRM 台账、财务在 Web 导出营收台账、人事在 Web 下载某员工合同 PDF 后进入「系统日志」
- **THEN** 「系统日志」完整记录上述三笔导出/下载流水（含操作人与脱敏摘要），且流水文本中不出现任何个人敏感明文
