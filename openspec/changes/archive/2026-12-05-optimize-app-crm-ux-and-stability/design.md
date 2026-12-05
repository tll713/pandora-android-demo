# Design

## Context

当前 `improve-crm-mobile-workflow` 已完成首轮代码合并（`pandora-app/src/crm.js`、`MainActivity.java`、`CrmDeviceBridge.java`、`CrmAppController.java`、`CrmAppSessions.java`、`CrmAppRequestFilter.java`、`CrmExcelImport.java`），但真机体验暴露出四类具体问题：
1. **入口突兀与白框遮挡**：`app.js` 的 `viewSwitch` 把 `.soft-button.crm-entry` 硬拼在 3 格 `.view-switch` 右侧；`crm.js` 的 `show()` 把全部列表、详情、表单塞进居中悬浮 `<dialog id="modal">`，与 `dialog > .modal-head` 粘性白头、`MainActivity.web.setPadding(...)` 以及 `#toast`（在 Top Layer 之下）产生遮挡冲突。
2. **点击「客户档案」「业务记录」闪退**：`crm.js` L130 在 `401` 或 `APP_AUTH` 时调用 `expire() -> close()` 直接强关弹窗；`CrmAppSessions` 默认 `pandora.crm.android-signers` 为空且强依赖 Google 硬件 Attestation 根链与 Verified Boot 强校验；`CrmDeviceBridge.proof()` 拒绝含 `%` 等字符的 URL 编码路径且 `attest()` 未对证书链判空；详情/表单失败通过被遮挡的 `#toast` 提示导致用户误以为闪退或卡死。
3. **找不到 Excel 导入**：`导入 Excel` 按钮仅出现在 `list()` 拉取 `/customers` 成功之后的工具栏里，且 `management()` 只看异步 `access?.management === true`（未按 `user()?.role` 兜底），一旦前面授权/列表失败或处于加载竞态，按钮完全不可见。

## Goals / Non-Goals

- **Goals**：
  - 让「客户与业务」作为「公司」页下与「日历 / 任务列表 / 通讯录」风格统一的独立全屏子视图运行，彻底去除悬浮白框与粘性白框遮挡。
  - 修复点击「客户档案」「业务记录」及明细条目时的强制关窗闪退与桥接异常，提供清晰的页内授权/重试恢复。
  - 让「导入 Excel」对系统管理员和创始人一目了然、不依赖客户列表加载，且在真机顺利完成模板保存与 `.xlsx` 选取上传。
- **Non-Goals**：
  - 不改变既有隐私边界（Web 端仍只保留脱敏摘要，客户与业务私密详情仍在 App 专用会话下访问）。
  - 不取消 App 请求签名与会话保护，仅增强设备证明在非 Google 生态真机上的兼容模式与降级提示。

## Decisions

### 1. 「公司」页导航统一与 CRM 全屏子视图化

- **公司页入口布局（`app.js`、`mobile.css`）**：
  - 方案：将 `state.taskView` 扩展支持 `'crm'`（对无权用户仍只显示 `['calendar','日历']`、`['list','任务列表']`、`['directory','通讯录']` 三项；对有权限用户，统一在顶部切换区以等比分段样式或清晰的次级头部入口栏展示「客户与业务」，不再用异形 `.soft-button` 挤压三段胶囊）。若采用四段切换条 `.view-switch--crm`（`日历 | 任务列表 | 通讯录 | 客户与业务`）或两行紧凑头部（上方三段视图 + 有权限时下方独立快捷入口卡片/胶囊），需在 `320px`/`390px` 下无折行与溢出。优先采用统一风格的导航切换（例如四段等宽或双排清晰入口，让「客户与业务」点击后直接切换 `state.taskView = 'crm'` 在主工作区 `.company-panel` 渲染，而非打开 `#modal`）。
- **页面化容器（`crm.js`、`app.js`）**：
  - 将 `crm.js` 的主渲染从 `open(title, ...)`（`<dialog id="modal">`）改为渲染进「公司」页内的专用容器（例如 `crmPage()` 返回 `<div class="company-panel crm-page">...</div>`，由 `crm.render()` /局部刷新更新内容）。
  - 删除 `modal.dataset.crm` 依赖；`window.pandoraBack()` 根据 CRM 内部视图栈（列表 ← 详情 ← 表单）逐级返回，回到 CRM 根列表后再返回原视图（如日历）并保留原 `calendarDate` 与 `calendarMode`。
  - `#toast` 在常规页面下位于顶层，不再被 `<dialog>` Top Layer 遮挡；确认删除或简单日期选择（`date-picker`）等轻量交互才使用独立小弹窗。

### 2. 「客户档案」「业务记录」防闪退与设备授权加固

- **消除 `APP_AUTH` 闪退**：
  - 修改 `crm.js` 中的 `expire()` 与 `request()`：收到 `401` 或 `code === 'APP_AUTH'` 时，重置内存设备会话态（`clearDevice()`）但**不关闭当前 CRM 页面**，而是在当前页面顶部或错误占位区显示「设备授权已失效，点击重新验证」操作按钮（表单页保留用户输入草稿），点击即可重新完成 `authorize()` 并重试当前请求。
  - 详情页（`customer()`、`business()`）与表单加载失败时，使用页内错误横幅 + 「重试」按钮，避免只弹 Toast 导致无反馈。
- **原生桥接与前端空安全**：
  - `CrmDeviceBridge.java`：`attest()` 对 `keyStore().getCertificateChain(ALIAS)` 判空；`proof()` 的路径校验扩展允许合法 URL 编码字符（`^/api/app/crm/[a-zA-Z0-9/_.%-]+$` 且拒绝 `..`），防止含特殊编码 ID 的详情请求返回 `null`；对非硬件 Keystore 环境给出明确可读状态码而非静默返回 `null`。
  - `MainActivity.java`：`onShowFileChooser` 对 `params.getAcceptTypes()` 判空并过滤 null 项，补充通过 `params.getFilenameHint()` 或扩展名辅助判断 Excel 选择模式。
  - `crm.js`：对 `customerDetail`、`businessDetail` 返回的集合字段（`memberships`、`entitlements`、`usage`、`business`、`participants`、`payments`）统一使用 `|| []` 兜底，对 `customer` / `business` 缺失先抛可读中文错误。
- **服务端设备证明兼容模式（`CrmAppSessions.java`）**：
  - 保持现有严格硬件 Attestation 验证作为默认生产标准（校验 Google 根证书链 + Verified Boot + 应用包名 + 签名指纹）。
  - 增加明确配置项（如 `pandora.crm.attestation-mode=strict|compat`，`demo` profile 或按环境显式开启 `compat` 时）：当设备端因无 Google 服务或系统限制无法产出硬件证书链时，允许降级校验“设备本地生成的 EC 公钥签名 + 客户端包签名校验（仍保留一次性 challenge、每次请求 SHA-256 摘要签名与单次 nonce 防重放）”，并继续严格拦截纯 Web 浏览器会话（无 `PandoraCrmDevice` 的请求依然被拒）。

### 3. 手机 App 端显性「导入 Excel」入口

- **权限判断同步化**：在 `crm.js` 中，将 `management()` 调整为 `access ? access.management === true : ['ADMIN','FOUNDER','管理员','创始人','系统管理员'].includes(user()?.role)`，消除 `/crm/access` 异步拉取期间管理按钮闪烁/丢失的问题。
- **一级页签直达**：在 CRM 页面顶部渲染固定三级页签栏（运营角色显示「客户档案」「业务记录」；管理员和创始人显示「客户档案」「业务记录」「导入 Excel」），切换「导入 Excel」直接进入专属导入视图，无需先等待客户列表请求成功；视图内按步骤展示「1. 下载 `.xlsx` 模板」「2. 选择手机里的 `.xlsx` 文件」「3. 导入结果与错误定位」。
- **模板保存反馈**：`CrmDeviceBridge.saveTemplate` 在保存启动/取消时通过回调或 Toast 明确提示状态。

## Risks / Trade-offs

- **设备授权 `compat` 模式的边界**：放宽对部分国产 Android 手机缺失 Google 硬件证明链的限制仅应在显式配置（如 `demo` 或确认支持机型清单）下启用，生产环境默认保持 `strict` 并在文档说明真机兼容性测试结论。
- **「公司」页从 `dialog` 转为页面渲染**：需要同步调整 `pandora-app/tests/crm.ui.mjs` 中原本定位 `#modal` 的选择器到页面容器，并重点回归 `320px`、`390px` 窄屏与 `window.pandoraBack()` 行为。

## Migration Plan

1. 先修改后端 `CrmAppSessions`（增加可配置 `attestation-mode` 与更细化的授权错误提示）并跑通后端单测。
2. 修改 Android 原生 `MainActivity.java`、`CrmDeviceBridge.java` 与前端 `app.js`、`crm.js`、`mobile.css`，将 CRM 迁为公司页内全屏视图、固定一级「导入 Excel」页签、消除 `expire()` 闪关与白框遮挡。
3. 更新 `pandora-app/tests/crm.ui.mjs` 并运行前端语法/单元/UI 回归与后端测试。
4. 重新构建签名 APK（更新 `pandora-demo-0.5.31.apk`），在实体 Android 手机完成「公司入口 → 客户档案 → 业务记录 → 下载/上传 Excel」真机实测验收。
