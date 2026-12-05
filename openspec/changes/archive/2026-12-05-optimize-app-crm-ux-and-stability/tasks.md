# Tasks

## 1. 公司页导航整合与 CRM 页面化（消除突兀感与白框遮挡）

- [x] 1.1 修改 `pandora-app/src/app.js` 与 `pandora-app/src/mobile.css`，将「客户与业务」统一融入「公司」顶部导航栏（不再使用异形按钮挤压三段切换条），并保持底部四项主导航不变。
- [x] 1.2 将 `pandora-app/src/crm.js` 的主界面从 `<dialog id="modal">` 迁出，改为在「公司」主工作区页面内全屏渲染列表、详情、表单与导入页，移除白框遮挡和粘性弹窗头冲突，确保 `#toast` 提示正常显示。
- [x] 1.3 更新 `window.pandoraBack()` 与页面内返回按钮逻辑，实现 CRM 内部「表单/导入 → 详情 → 列表 → 原公司视图（保留所选日期）」的逐级回退。

## 2. 修复「客户档案」「业务记录」闪退与真机授权兼容

- [x] 2.1 修改 `pandora-app/src/crm.js` 的 `expire()` 与错误处理逻辑：遇到 `APP_AUTH` / `401` 或接口错误时原地展示错误卡片与「重新授权 / 重试」按钮，保留表单草稿，不再强制关闭退出；为详情集合字段补充空安全兜底。
- [x] 2.2 加固 `pandora-app/android/src/com/pandora/demo/CrmDeviceBridge.java`（证书链判空、合法 URL 编码路径正则兼容、密钥异常可读返回）与 `MainActivity.java`（文件选择器 `acceptTypes` 判空与 `.xlsx` MIME 兼容）。
- [x] 2.3 在 `server/src/main/java/com/pandora/server/crm/CrmAppSessions.java` 与 `application.properties` 增加可配置的设备证明兼容模式（`strict` / `compat`），确保无 Google 硬件 Attestation 根链的常规真机或演示包可安全完成会话签名而不报错闪退。

## 3. 手机 App 端显性化「导入 Excel」入口

- [x] 3.1 修复 `pandora-app/src/crm.js` 中 `management()` 在 `/crm/access` 异步加载期间可能返回 `false` 的竞态，并在「客户与业务」顶部主切换栏为管理员/创始人固定展示一级入口「导入 Excel」（与「客户档案」「业务记录」并列，不依赖列表加载成功）。
- [x] 3.2 优化「导入 Excel」页面步骤引导（「下载 Excel 模板 → 选择 `.xlsx` 文件 → 开始导入」）、模板保存提示与逐行错误页内展示。

## 4. 测试、打包与真机回归

- [x] 4.1 更新并运行 `pandora-app/tests/crm.ui.mjs` 及全套 `npm.cmd run check`、`npm.cmd test`、`npm.cmd run test:ui`，覆盖窄屏布局、无白框遮挡、授权失效原地重连、客户/业务点击与返回、Excel 一级入口与权限隔离。
- [x] 4.2 运行后端测试 `.\server\mvnw.cmd -f server/pom.xml test`，补充验证 `CrmAppSessions` 严格/兼容模式及过滤边界。
- [x] 4.3 重新打包签名 APK（`build_android.py`），在真机验证点击「公司 → 客户与业务 → 客户档案 / 业务记录 / 导入 Excel」无闪退、无白框遮挡且可完成模板下载与 `.xlsx` 上传。

## 验收用例

| 编号 | 怎么测 | 通过标准 |
| --- | --- | --- |
| U1 入口协调与无白框 | 管理员登录手机 App，在 320px/390px 宽度进入「公司」，查看顶部导航并点进「客户与业务」切换列表和详情，触发一次提示。 | 「客户与业务」入口与日历/列表/通讯录协调对齐无挤压；进入后为全屏页面无居中白框与遮挡，Toast 提示清晰可见，返回后恢复原视图与日期。 |
| U2 客户档案与业务记录无闪退 | 在真机点开「客户与业务」，切换「客户档案」「业务记录」并分别点开多条记录详情；另模拟一次 `APP_AUTH` 失效后再点击。 | 列表和详情正常打开无闪退；若授权失效则原地显示中文提示与重新授权按钮，重连后恢复正常且未丢草稿。 |
| U3 手机端 Excel 导入直达 | 管理员登录真机 App 进入「客户与业务」（包括断网导致列表加载失败时），查找并点击「导入 Excel」，下载模板后选中 `.xlsx` 文件上传。 | 顶部直接可见「导入 Excel」页签；可顺利保存模板、唤起系统文件选择器选中 `.xlsx` 文件并查看导入计数或行级定位提示。 |
| U4 运营权限隔离 | 用普通业务运营账号与无 CRM 权限的普通员工账号分别登录真机 App。 | 业务运营看不到「导入 Excel」且只查本人负责的客户与相关业务；普通员工看不到「客户与业务」入口。 |
