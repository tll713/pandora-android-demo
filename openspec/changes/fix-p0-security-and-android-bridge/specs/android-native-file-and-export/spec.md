## MODIFIED Requirements

### Requirement: Android large ledger export and updated template filename
Android 原生文件保存能力 MUST 支持至少 20 MiB 原始体积（约 28,000,000 Base64 字符）的 Excel 台账导出，且在编码与传输过程中不阻塞页面交互；若导出文件仍超出原生桥接上限，系统 MUST 向用户展示明确的失败提示，不得静默丢弃；下载商城导入模板时的默认保存文件名 MUST 为「线上商城订单导入模板.xlsx」。

前端调用 Android 原生模板保存接口 `PandoraCrmDevice.saveTemplate` 时 MUST 严格传入与原生 `@JavascriptInterface public void saveTemplate(String base64)` 一致的单个 Base64 字符串参数（由原生侧统一使用默认文件名 `线上商城订单导入模板.xlsx` 调用 `saveExport`），不得传递多余参数导致 Android WebView 桥接调用失败；前端模拟桥接测试 MUST 校验实参数量。

#### Scenario: Exporting a large multi-sheet ledger on Android
- **WHEN** 授权运营或管理员在万级订单数据量下于 Android App 点击「导出台账 Excel」且产出文件体积在 5.25 MiB 至 20 MiB 之间
- **THEN** App 通过分块编码将文件交由原生保存器弹出系统保存对话框并完整写入，不再被旧的 5.25 MiB 上限静默丢弃

#### Scenario: Export payload exceeds native safety limit
- **WHEN** 原生桥接收到超过安全上限的导出内容
- **THEN** 应用通过明显提示告知用户文件过大或建议按条件缩小范围后重试，而不是无反馈中止

#### Scenario: Downloading the standard 20-column template on Android
- **WHEN** 管理员在 Android App 点击「下载 Excel 模板」
- **THEN** 系统文件保存对话框预填的默认文件名为 `线上商城订单导入模板.xlsx`

#### Scenario: Frontend invokes saveTemplate with exact single-argument native bridge signature
- **WHEN** 用户在 Android App 中点击「下载 Excel 模板」
- **THEN** `crm.js` 以单个 Base64 参数调用 `PandoraCrmDevice.saveTemplate(base64)`，原生 `CrmDeviceBridge.saveTemplate(String)` 正常接收入参并以 `线上商城订单导入模板.xlsx` 唤起系统保存对话框，不抛出桥接调用异常
