# android-native-file-and-export Specification

## Purpose

保障 Android 原生壳的文件选择器、大体积 Excel 台账导出与安装包构建与最新 20 列商城导入/万级规模能力完全一致，避免真机端选不到 `.csv`、大文件导出静默失败或交付安装包落后于最新前端源码。

## Requirements

### Requirement: Android file chooser supports both XLSX and CSV mall imports
Android 原生文件选择器在打开商城订单导入选择框时，MUST 同时允许用户选择 `.xlsx` 与 `.csv` 文件，不得仅放行 Excel 二进制 MIME 类型导致 `.csv` 文件在 Android 10–15 系统选择器中置灰不可选；非导入场景（如个人头像上传）MUST 继续仅放行受支持的图片类型。

#### Scenario: Importing a CSV file on Android
- **WHEN** 管理员在 Android App「导入 Excel」页面点击文件选择框
- **THEN** 系统文件选择器允许选择 `.xlsx` 与 `.csv`（含 `text/csv`、`application/csv`、`text/comma-separated-values` 及常见文本/通用表格 MIME）文件，且选中 `.csv` 后可正常提交导入

#### Scenario: Uploading an avatar image on Android
- **WHEN** 任意用户在 Android App「个人资料」页面点击更换头像
- **THEN** 系统文件选择器仍仅限定可选 JPEG、PNG、WebP 图片文件，不放开表格或任意文件类型

### Requirement: Android large ledger export and updated template filename
Android 原生文件保存能力 MUST 支持至少 20 MiB 原始体积（约 28,000,000 Base64 字符）的 Excel 台账导出，且在编码与传输过程中不阻塞页面交互；若导出文件仍超出原生桥接上限，系统 MUST 向用户展示明确的失败提示，不得静默丢弃；下载商城导入模板时的默认保存文件名 MUST 为「线上商城订单导入模板.xlsx」。

#### Scenario: Exporting a large multi-sheet ledger on Android
- **WHEN** 授权运营或管理员在万级订单数据量下于 Android App 点击「导出台账 Excel」且产出文件体积在 5.25 MiB 至 20 MiB 之间
- **THEN** App 通过分块编码将文件交由原生保存器弹出系统保存对话框并完整写入，不再被旧的 5.25 MiB 上限静默丢弃

#### Scenario: Export payload exceeds native safety limit
- **WHEN** 原生桥接收到超过安全上限的导出内容
- **THEN** 应用通过明显提示告知用户文件过大或建议按条件缩小范围后重试，而不是无反馈中止

#### Scenario: Downloading the standard 20-column template on Android
- **WHEN** 管理员在 Android App 点击「下载 Excel 模板」
- **THEN** 系统文件保存对话框预填的默认文件名为 `线上商城订单导入模板.xlsx`

### Requirement: Signed APK build matches latest frontend assets
交付用签名 APK 构建产物 MUST 内嵌最新通过回归测试的前端源码与 Android 原生修复，并生成校验元数据确认内嵌资源与仓库源码一致，同时附带面向真机验收的检查清单。

#### Scenario: Rebuilding the demo APK after code changes
- **WHEN** 执行 Android 构建脚本生成新的签名 APK
- **THEN** 构建成功产出带递增版本号的 APK 文件，`apk-build.json` 记录 `embeddedAssetsMatchSource: true` 与对应 SHA-256 摘要，且内嵌前端资源与仓库源码完全一致
