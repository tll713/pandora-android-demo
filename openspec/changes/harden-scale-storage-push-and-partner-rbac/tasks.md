# Tasks

## 1. 万级任务端到端性能优化（后端 + App 前端 + 压测）

- [x] 1.1 扩展 `ApiController` 与 `TaskService`：当 `GET /api/workspace?includeTasks=false` 时不返回全量 `tasks`，改为返回轻量 `taskSummary`（首页看板 Top-20 未完成任务与任务统计计数），保留 `includeTasks=true` 向后兼容。
- [x] 1.2 新增 `GET /api/calendar/month-summary?month=YYYY-MM` 与 `GET /api/calendar/day-tasks?date=YYYY-MM-DD&page=&size=`，在服务端利用既有索引完成按天聚合（每天最多 3 条摘要 + 当日总数）与单日分页查询。
- [x] 1.3 新增 `GET /api/tasks/search?scope=&status=&priority=&q=&page=&size=` 服务端分页检索接口，复用可见性过滤条件支持关键字与状态筛选。
- [x] 1.4 改造 `pandora-app/src/app.js`：`loadWorkspace()` 改传 `includeTasks=false`；月视图切换与刷新改调 `/api/calendar/month-summary`，移除 30 秒无条件全量重拉日历；`+N` 溢出弹窗接入 `/api/calendar/day-tasks` 分页。
- [x] 1.5 优化 `pandora-app/src/app.js` 其余重页面：首页看板截断 Top-20 并加“查看全部”；任务列表接入服务端分页与 250ms 搜索防抖；周视图单小时列宽设上限；写日志关联任务选择器限制条数并支持关键字过滤。
- [x] 1.6 补充后端单元测试 `CalendarScalePerformanceTest` 及 MySQL + Playwright 10,000 任务端到端基准测试脚本 `scripts/bench-mysql-tasks.mjs` 并运行验证。

## 2. 静态文件与附件解耦存储及资产清理

- [x] 2.1 定义 `FileStorageService` 接口与配置属性 `CrmStorageProperties`（`pandora.storage.provider=local|s3`），实现零依赖的 `LocalFileStorageService`（防路径穿越）与基于 JDK `HttpClient` + AWS SigV4 的 `S3FileStorageService`（兼容阿里云 OSS / MinIO）。
- [x] 2.2 更新 `schema.sql`、`crm-schema.sql` 及兼容列迁移：`users` 增加 `avatar_storage_key` / `avatar_mime` / `avatar_sha256`；`crm_contracts` 与 `crm_contract_attachments` 增加 `storage_key` / `file_size` / `file_sha256`。
- [x] 2.3 新增 `FileController`（`GET /api/files/avatars/{userId}` 带鉴权与 `ETag / Cache-Control` 流式输出，兼容旧 `avatar_data`）；修改 `UserService`、`/api/directory`、`/api/workspace`、`/api/auth/me`、`/api/admin/users` 与前端头像渲染，去掉 JSON 内嵌 Base64 大字符串。
- [x] 2.4 改造 `CrmStaffService` 与 `CrmController` 的主合同及补充协议 PDF 上传/下载，新上传写入 `FileStorageService`，下载改用 `StreamingResponseBody` 流式输出并兼容旧 `LONGBLOB` 数据。
- [x] 2.5 清理 `web-admin/assets/` 下的历史旧版本 APK 文件，仅保留最新有效演示包。

## 3. 准实时通知（SSE）、服务端已读同步与 Android 系统通知栏

- [x] 3.1 为 `workspace_notifications` 增加 `read_at` 列并新增 `POST /api/notifications/read`（支持按 ID 列表或全部已读），更新 `NotificationService` 与 App 前端 `app.js` 实现多端已读状态同步（移除仅依赖 `localStorage` 的孤立状态）。
- [x] 3.2 新增 `NotificationStreamRegistry`、`POST /api/notifications/stream-ticket`（30 秒单次票据）与 `GET /api/notifications/stream`（`SseEmitter` + 25 秒心跳保活），在任务/审批/合同到期/会员到期写通知后即时推送。
- [x] 3.3 在 `pandora-app/src/app.js` 实现 SSE 客户端订阅、断线指数退避重连、401 停止重连及低频轮询兜底，并在收到新通知时调用原生通知桥接。
- [x] 3.4 更新 Android 壳：`AndroidManifest.xml` 增加 `POST_NOTIFICATIONS` 权限与 `MainActivity` `singleTop` 模式；在 `MainActivity` 适配 Android 13+ 运行时通知授权并在 `CrmDeviceBridge` 实现 `showSystemNotification` 弹出系统通知栏提醒。
- [x] 3.5 将 `MainActivity` 的状态栏/导航栏内边距估算替换为标准 `WindowInsets` 监听适配安全区。

## 4. 甲方二期合伙人角色、防截屏与导出审计补齐

- [x] 4.1 在 `User.Role` 与数据库枚举/校验中新增 `OPERATIONS_PARTNER`（运营合伙人）与 `RESOURCE_PARTNER`（资源合伙人），更新 `UserService`、Web 管理端角色下拉与校验测试。
- [x] 4.2 在 `TaskService`、`CrmAccessService`、`CrmOperationsService` 与 `CrmFinanceService` 落地合伙人权限矩阵：`OPERATIONS_PARTNER` 可跨部门统筹非机密客户与业务但禁看全局财务；`RESOURCE_PARTNER` 仅看本人客户与业务且仅可只读本人引入业务关联的营收结算明细。
- [x] 4.3 修复 `SHAREHOLDER` 权限边界：`pandora-app/src/domain.js` 的 `isManager` 排除 `SHAREHOLDER` 与 `RESOURCE_PARTNER`，并在 `ApiController.directory()` 对 `SHAREHOLDER` 隐藏全体员工明文手机号。
- [x] 4.4 在 `MainActivity` 默认启用 `WindowManager.LayoutParams.FLAG_SECURE` 禁止截屏与录屏（支持构建脚本在非 release 验证模式下可选开关，默认生产与标准演示开启）。
- [x] 4.5 改造 `CrmExportService.exportAppCustomersAndBusiness()` 实施分级脱敏：仅 `ADMIN` 与 `FOUNDER` 导出明文，其余运营与合伙人自动掩码手机号、收货人与收货地址。
- [x] 4.6 为 `GET /api/app/crm/export`、`GET /api/crm/revenue/export`、`GET /api/crm/staff/participation/export`、`GET /api/crm/contracts/{id}/file` 与 `GET /api/crm/contracts/attachments/{attachmentId}` 补齐 `OperationLogService` 脱敏审计流水，并更新 `web-admin/app.js` 系统日志筛选类型。

## 5. Web 管理端关联体验与 CRM 回归测试补齐

- [x] 5.1 修复 `web-admin/crm.js` 员工档案页「导出员工参与统计 Excel」透传 `from` / `to` 日期筛选参数，支持按年度一键导出全员绩效参考统计。
- [x] 5.2 在 `web-admin/app.js`「组织与账号」与 `web-admin/crm.js`「员工档案」间增加快捷互跳入口，并更新 `web-admin/index.html` 标题与页脚说明文案。
- [x] 5.3 扩充 `web-admin/tests/admin.ui.mjs`，完整覆盖二期 CRM 5 个核心页（业务概览、脱敏营收、员工档案合同上传与按年导出、商城导入同步、合伙人/股东权限边界）。

## 6. 全量验证与新版 APK 交付

- [x] 6.1 运行后端全量测试 `.\server\mvnw.cmd -f server/pom.xml test`，确保所有新增与既有测试全部通过。
- [x] 6.2 运行 App 单元测试、Playwright UI 回归测试、Web 管理端测试以及 MySQL 万级任务压测脚本，记录实测性能与验证结果。
- [x] 6.3 递增 `AndroidManifest.xml` 版本号，运行 `build_android.py` 重新打包并同步至 `web-admin/assets/`，校验签名指纹、内嵌资源一致性与局域网下载可用性。

---

## 验收用例

| 编号 | 怎么测 | 通过标准 |
| --- | --- | --- |
| V1 万级任务性能 | 运行 `scripts/bench-mysql-tasks.mjs` 注入 10,000 条单月任务并在无头浏览器访问首页、月历、溢出弹窗与任务搜索。 | `/api/workspace?includeTasks=false` 不返回全量任务；月历聚合与列表分页检索均流畅响应，无 8s 超时与 DOM 冻结。 |
| V2 文件存储解耦 | 分别在默认 `local` 模式与模拟/测试 `s3` 配置下上传头像与合同 PDF，访问旧库 `avatar_data`/`LONGBLOB` 记录。 | 通讯录 JSON 不含 Base64 字符串；头像返回 `ETag` 且二次请求命中 304；新旧头像和合同均能流式下载。 |
| V3 实时推送与已读 | 浏览器 A 给员工 B 派发任务或产生提醒，观察员工 B 的 SSE 流与 Android 端通知栏；B 标记已读后在另一浏览器登录。 | 员工 B 立即收到事件并在 Android 弹出系统通知栏提醒；换端登录后已读状态保持同步。 |
| V4 合伙人权限隔离 | 分别用 `OPERATIONS_PARTNER` 和 `RESOURCE_PARTNER` 登录 App 与 Web，测试跨部门客户、本人引入业务营收及全局财务接口。 | 运营合伙人跨部门可见非机密客户但全局财务返回 403；资源合伙人仅见本人引入业务结算状态，他人客情与全局财务均被拒绝。 |
| V5 股东边界修复 | 用 `SHAREHOLDER` 账号登录 App 调 `/api/directory` 与渲染页面。 | `isManager` 返回 `false`，页面无越权管理入口，通讯录成员数据不含明文 `phone`。 |
| V6 防截屏与分级导出 | 在 Android 真机开启页面尝试截屏；分别用 `EMPLOYEE+OPERATIONS` 与 `FOUNDER` 在 App 导出 Excel 并查系统日志。 | Android 页面启用 `FLAG_SECURE` 阻止截屏；普通运营导出文件手机号/收货人/地址已掩码脱敏；「系统日志」完整记录导出与合同下载流水且无 PII 明文。 |
| V7 管理端与交付 | 在 Web 管理端按年度筛选并导出全员参与统计、从成员行跳转员工档案；检查 `web-admin/assets/` 并打包最新 APK。 | 导出按选定年份过滤；互跳正常；`web-admin/assets/` 仅留当前最新 APK 且全量前后端自动化测试通过。 |
