# app-crm-excel-entry Specification

## Purpose

让手机 App 端使用 Excel 导入商城会员和订单的入口清晰、直达且不依赖列表加载成功或异步竞态，并兼容各 Android 机型的 `.xlsx` 文件选择与模板保存。

## Requirements

### Requirement: 手机 App 提供显性一级「导入 Excel」入口
系统 SHALL 在「客户与业务」顶部主导航栏为系统管理员和创始人（结合当前登录用户角色与 `/crm/access` 结果判断，不因异步未就绪而隐藏）提供显性的「导入 Excel」页签或独立入口按钮，与「客户档案」「业务记录」并列展示；即使客户列表接口加载失败，管理角色仍可直接进入导入页。

#### Scenario: 管理员进入客户与业务寻找 Excel 导入
- **WHEN** 系统管理员或创始人进入「客户与业务」
- **THEN** 页面顶部可直接看到「客户档案」「业务记录」「导入 Excel」三个清晰入口，点击「导入 Excel」即可看到步骤指引、模板下载与 `.xlsx` 文件选择控件；普通业务运营账号仍不显示该管理入口

### Requirement: Android 端可靠保存模板并选取 .xlsx 文件
Android 原生文件保存与文件选择器 SHALL 兼容常见手机文件管理器对 `.xlsx` 的 MIME 类型处理（如 `.xlsx` 扩展名匹配及 `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet`、`application/octet-stream`），并在用户取消或存储受限时给出明确的页面内提示。

#### Scenario: 真机下载模板并重新选回上传
- **WHEN** 管理员在手机 App 点击「下载 Excel 模板」保存后，再点击文件选择框从手机本地目录选中 `.xlsx` 文件发起导入
- **THEN** 系统能顺利唤起保存与文件选择流程，选中非空 `.xlsx` 文件后完整展示所选文件名与「开始导入」操作，导入结果与行级报错直接显示在导入页内
