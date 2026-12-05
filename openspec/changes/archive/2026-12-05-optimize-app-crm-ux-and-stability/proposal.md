# Proposal

## Why

在合入 `improve-crm-mobile-workflow` 并在真机环境体验后，手机 App 端的「客户与业务」功能暴露出四个影响日常使用的核心问题：

1. **「公司」页入口突兀**：[app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js#L715) 把分段切换栏 `.view-switch`（日历 / 任务列表 / 通讯录）与独立样式的 `.soft-button.crm-entry`（「客户与业务」）硬挤在同一行，视觉风格割裂，窄屏下还会互相挤压；点进去弹出悬浮模态框而非页面视图，与同级模块体验不一致。
2. **点击「客户档案」「业务记录」出现闪退或无响应**：
   - [crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js#L130) 在遇到 `401` 或 `code === 'APP_AUTH'` 时直接调用 `expire() -> close()` 强制关闭弹窗，视觉上表现为一点就闪退回公司页；
   - [CrmAppSessions.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/crm/CrmAppSessions.java#L47-L150) 强制要求 `PANDORA_CRM_ANDROID_SIGNERS` 及 Google 硬件 Keystore Attestation（TEE/StrongBox + Verified Boot 上锁 + Google 根证书链），在未配置指纹或不支持完整硬件证明链的真机/测试机上会直接 503/403 失败；
   - [CrmDeviceBridge.java](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/android/src/com/pandora/demo/CrmDeviceBridge.java#L63) 的 `proof()` 对路径正则限制过死（不含 `%` 等字符）且 `attest()` 证书链未判空；同时详情请求失败时报错通过底层 `#toast` 弹出，被原生 `<dialog>` Top Layer 遮挡导致看不到原因。
3. **手机 App 端找不到 Excel 导入会员和订单入口**：[crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js#L176) 把「导入 Excel」放在列表请求成功后的二级工具栏内，一旦列表加载/设备授权失败整个工具栏就不渲染；同时 `management()` 仅依赖异步的 `access?.management === true`（存在竞态或静默失败风险），导致管理员/创始人进入页面时也可能看不到按钮，且入口隐藏太深不直观。
4. **进入「客户与业务」后白框遮挡界面**：整个 CRM 列表、详情与表单都被渲染在居中的 `<dialog id="modal">` 悬浮白框内（[crm.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/crm.js#L145-L149)），在手机小屏、粘性白底标题栏（`mobile.css` L633）、软键盘弹出及加载/切换过程中会遮挡公司界面和底部提示条 `#toast`。

## What Changes

- **重构「公司」页与「客户与业务」全屏页面布局（消除突兀感与白框遮挡）**：
  - 统一「公司」页顶部导航设计，让「客户与业务」与「日历 / 任务列表 / 通讯录」以协调统一的导航形态呈现（如统一四段式切换或清晰的顶栏切换卡），不再把 `.soft-button` 硬挤在三段切换条旁边。
  - 将「客户与业务」从悬浮白框 `<dialog id="modal">` 迁出，改为直接在主工作区 `.company-panel` 内渲染的全屏页面视图（含客户档案、业务记录、导入 Excel 子页签及详情页、表单页），保留顶部安全区、正常滚动、Toast 提示可见性与 Android 物理返回键逐级回退能力。
- **修复「客户档案」「业务记录」闪退与真机授权兼容问题**：
  - 取消 `APP_AUTH` / 请求失败时直接强制关闭页面的 `expire()` 粗暴退回，改为在当前页面展示可理解的错误状态、原表单输入保留与「重试 / 重新授权」操作。
  - 排查并加固前后端异常路径：`CrmDeviceBridge.java` 修复证书链判空与 URL 编码路径校验，`MainActivity.java` 加固文件选择器空值防护，前端 `crm.js` 对详情返回数组/对象做空安全兜底。
  - 在服务端 `CrmAppSessions` 增加可配置的设备证明兼容策略（如：生产严格硬件证明模式 vs 演示/本地签名的密钥签名绑定降级模式，避免真机因厂商未预置 Google 硬件证明链而无法使用 CRM）。
- **显性化手机 App 端的 Excel 导入入口**：
  - 在「客户与业务」内为授权人员提供固定的一级子页签或独立顶部功能区「导入 Excel」（不再等待客户列表接口成功才渲染，且修复 `management()` 异步未就绪时的权限判断竞态），直接呈现「1. 下载 `.xlsx` 模板 → 2. 选择本地 `.xlsx` 文件 → 3. 查看导入计数与逐行错误定位」完整流程，并加固 Android 各品牌机型的 `.xlsx` 文件选择器兼容性。

## Capabilities

### New Capabilities

- `app-crm-navigation-layout` 定义「公司」页与「客户与业务」的统一导航融合、全屏页面渲染与防遮挡交互规范。
- `app-crm-stability-and-auth` 定义「客户档案」「业务记录」的无闪退加载/错误恢复、空安全渲染以及真机设备授权兼容机制。
- `app-crm-excel-entry` 定义手机 App 端显性可达的「导入 Excel」入口、权限就绪判断与 Android `.xlsx` 选文件兼容要求。

### Modified Capabilities

无。项目当前尚未归档相关规范（若后续归档 `improve-crm-mobile-workflow`，本提案将作为其后的交互与真机稳定性增量修订）。

## Impact

- 涉及前端 `pandora-app/src/app.js`、`pandora-app/src/crm.js`、`pandora-app/src/mobile.css`、`pandora-app/src/style.css`。
- 涉及 Android 原生壳 `pandora-app/android/src/com/pandora/demo/MainActivity.java`、`CrmDeviceBridge.java` 与服务端 `CrmAppSessions.java`、`CrmAppRequestFilter.java`、`application.properties`。
- 涉及更新并补充 `pandora-app/tests/crm.ui.mjs`、`pandora-app/tests/android-assets.mjs` 及后端 `CrmAppWorkflowTest`（或 `CrmWorkflowTest`）真机/浏览器回归测试，并需重新构建验证 APK。
