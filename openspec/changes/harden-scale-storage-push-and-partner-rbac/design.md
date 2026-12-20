# Design

## Context

对照《中期验收小结》中“后期改进方向”以及第 15 周终期验收对甲方二期需求的全面复核，本变更旨在统筹解决系统在**大数据量性能、文件存储架构、系统级推送通知、合伙人角色建模及敏感数据防泄露**上的结构性短板：

1. **万级任务性能瓶颈**：虽然目前已有 `GET /api/calendar/tasks?from=&to=` 与 `calendarMonthLayout(..., 3)`，但 `pandora-app/src/app.js` 在 `loadWorkspace()` 中未传 `includeTasks=false`、单月万级任务时 `/api/calendar/tasks` 仍一次性返回全部明细并每 30 秒强制重拉，且首页看板、任务列表（无防抖）、月历 `+N` 弹窗、周视图和写日志关联下拉仍做全量 DOM 渲染。
2. **文件存储耦合**：`users.avatar_data`（`LONGTEXT` Base64）内嵌于通讯录和工作区 JSON；`crm_contracts` / `crm_contract_attachments` 将最大 8 MiB 的 PDF 存入 MySQL `LONGBLOB` 且下载时一次性读入堆内存；`web-admin/assets/` 保留了 30 余个历史版本 APK。
3. **消息通知滞后与本机状态**：`WorkspaceNotification` 依赖 30 秒前台短轮询，已读记录存本机 `localStorage` 不跨端，Android 端无 `POST_NOTIFICATIONS` 与通知栏提醒，且 `MainActivity` 安全区适配使用整数除法估算 `density`。
4. **二期权限与安全收尾**：缺少 `OPERATIONS_PARTNER` / `RESOURCE_PARTNER` 角色、`MainActivity` 缺少 `FLAG_SECURE`、`GET /api/app/crm/export` 缺少分级脱敏、全部导出与合同下载缺少审计流水、`SHAREHOLDER` 在 `domain.js` 与 `/api/directory` 存在越权与手机号泄露边界漏洞。

## Goals / Non-Goals

- **Goals**：
  - 在 10,000 任务规模下，消除全量任务拉取与全量 DOM 挂载，保证 App 首屏、月视图、溢出弹窗与任务检索流畅响应。
  - 引入可插拔 `FileStorageService`，默认零依赖使用本地独立目录持久化，配置环境变量即可平滑切换阿里云 OSS / MinIO（S3 兼容），并保持历史数据库头像/合同平滑兼容可读。
  - 通过服务端 `read_at` + SSE 准实时推送 + Android 原生 `NotificationManager` 实现跨端已读同步与系统通知栏提醒，同时修复 `WindowInsets` 安全区适配。
  - 完整落齐甲方二期角色矩阵（含运营合伙人、资源合伙人）、`FLAG_SECURE` 防截屏、App 分级脱敏导出、全量导出/下载审计及 `SHAREHOLDER` 边界修复。
- **Non-Goals**：
  - 不接入需企业资质审核的第三方厂商离线推送 SDK（华为 Push Kit / 阿里云推送），但保留通知桥接抽象以便后续扩展。
  - 不删除旧库字段 `users.avatar_data` 与 `crm_contracts.file_data`，避免升级过程中历史数据丢失。
  - 不涉及绩效打分、提成比例或年终奖金额计算。

## Decisions

### 1. 万级任务端到端性能优化

- **工作台精简契约（`GET /api/workspace`）**：
  - `pandora-app/src/app.js` 的 `loadWorkspace()` 固定请求 `/api/workspace?includeTasks=false`。
  - 服务端在 `includeTasks=false` 时不再序列化全量 `tasks` 数组，改为在响应体增加轻量对象 `taskSummary`：
    - `boardItems`：当前用户未完成任务按 `dueAt` 升序的前 20 条轻量任务摘要（不含 `history`）；
    - `counts`：`{ pending, doneThisMonth, overdue, totalVisible }`。
  - 保留 `includeTasks=true` 默认行为兼容已有脚本与 E2E 测试。
- **月视图按天聚合与单日分页**：
  - 新增 `GET /api/calendar/month-summary?month=YYYY-MM`：利用联合索引 `idx_tasks_calendar(deleted, due_at, start_at)` 与 `idx_task_owners_user_task(user_id, task_id)`，在服务端将当月可见任务按跨天区间投影到日历天，返回 `{ month, days: { "YYYY-MM-DD": { count, items: [最多 3 条摘要] } }, overflowCap }`（单日最多返回 3 条用于月历格子直接绘制，跨天连续任务按统一优先级/开始时间排序保持视觉连贯）。
  - 新增 `GET /api/calendar/day-tasks?date=YYYY-MM-DD&page=0&size=20`：点击某日 `+N` 打开弹窗时按页加载该日完整任务列表并支持翻页按钮。
  - `refreshWorkspace()` 轮询不再无条件强制绕过缓存重拉整月明细，仅在任务版本号变化或当前位于日历视图时刷新当月摘要。
- **任务列表分页检索与前端渲染截断**：
  - 新增 `GET /api/tasks/search?scope=&status=&priority=&q=&page=0&size=20`：支持任务范围、状态、优先级与关键字（标题/详情/负责人姓名）服务端过滤分页。
  - App 端任务列表输入搜索增加 250ms 防抖；首页“任务看板”最多渲染 20 条并提供跳转「任务列表」的「查看全部」入口；周视图时间线单小时列宽设安全上限或折叠同小时溢出提示；「写工作日志」关联任务选择器改为远程/本地限制最多展示最近 50 项并支持关键字过滤。

### 2. 文件存储解耦与流式访问

- **`FileStorageService` 抽象与配置**：
  - 定义接口 `FileStorageService`：
    - `StoredObject put(String category, String originalName, String contentType, InputStream in, long size)` -> 返回 `{ storageKey, sha256, size, contentType }`
    - `InputStream openStream(String storageKey)`
    - `void delete(String storageKey)`
  - 配置前缀 `pandora.storage.*`：
    - `pandora.storage.provider=local`（默认）或 `s3`
    - `pandora.storage.local-dir=./data/files`（启动时自动创建，写入时生成 `category/yyyy/MM/uuid` 键名，读取时 `Path.normalize().startsWith(root)` 严防路径穿越）
    - `pandora.storage.s3.{endpoint, bucket, region, access-key, secret-key, path-style}`（使用 JDK 21 内置 `HttpClient` + AWS SigV4 签名实现 `PUT/GET/DELETE`，零新增重型依赖）。
- **头像迁移与接口瘦身**：
  - `users` 表新增可选列：`avatar_storage_key VARCHAR(255)`、`avatar_mime VARCHAR(64)`、`avatar_sha256 VARCHAR(64)`。
  - 上传头像（`PUT /api/users/me/avatar`）经原有尺寸/真图校验后写入 `FileStorageService`（分类 `avatars`），清理旧存储键并更新元数据列，同时将 `avatar_data` 置空。
  - 新增 `GET /api/files/avatars/{userId}`：需登录鉴权，优先从 `FileStorageService` 流式输出；若为尚未迁移的老账号则回退解码 `avatar_data`；响应附带 `ETag: "<sha256>"` 与 `Cache-Control: private, max-age=3600`（支持 `If-None-Match` 返回 `304`）。
  - `/api/directory`、`/api/workspace`、`/api/auth/me`、`/api/admin/users` 返回 `hasAvatar: boolean` 与 `avatarUrl: "/api/files/avatars/" + id + "?v=" + sha256Short`（若无头像则为空），不再返回 Base64 大字符串。
- **合同与补充协议流式化**：
  - `crm_contracts` 与 `crm_contract_attachments` 新增 `storage_key VARCHAR(255)`、`file_size BIGINT`、`file_sha256 VARCHAR(64)`。
  - 上传 PDF 时流式校验 `%PDF-` 魔数及 ≤ 8 MiB 后写入 `FileStorageService`（分类 `contracts`），`file_data` 置 `NULL`；下载端点返回 `ResponseEntity<StreamingResponseBody>` 流式输出，历史 `file_data` 非空记录回退读取字节流。
- **资产清理**：
  - 清空 `web-admin/assets/` 下的历史旧版 `.apk`（如 `0.4.0`–`0.5.33`），仅保留最新构建的有效演示 APK。

### 3. 准实时通知（SSE）、已读同步与 Android 原生推送

- **服务端已读同步**：
  - `workspace_notifications` 新增 `read_at DATETIME(3) NULL`。
  - `NotificationService.listOwn()` 返回 `readAt` 字段；新增 `POST /api/notifications/read`（Body: `{ ids?: string[], all?: boolean }`）批量更新本人通知的 `read_at = NOW()`，多端登录实时同步。
- **SSE 准实时推送与安全鉴权**：
  - 考虑到浏览器原生 `new EventSource(url)` 无法附加 `Authorization: Bearer ...` 请求头，且将长期 JWT 放在 URL query string 中会在日志中泄露，采用 **短期一次性 SSE 票据（`POST /api/notifications/stream-ticket`，有效期 30 秒、单次消费即作废，绑定 `userId`）+ `GET /api/notifications/stream?ticket=...`**，或前端基于 `fetch` 读取 SSE `ReadableStream`；优先选用 **短期一次性 ticket + 原生 `EventSource`（Web/WebView 原生支持自动重连）**，同时在心跳事件（每 25 秒 `: ping`）与 `401` 失效时控制重连策略（收到 `401`/会话吊销立即停止，网络断开按 `2s -> 4s -> 8s -> 30s` 指数退避并在重连成功时兜底同步一次 `/api/notifications`）。
  - `NotificationService.publish()` 在事务提交后通过 `NotificationStreamRegistry` 向目标用户全部活跃 `SseEmitter` 推送 `notification` 事件（仅含 id/kind/title/summary/createdAt）。
- **Android 通知栏与安全区修复**：
  - `AndroidManifest.xml` 增加 `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />`；`MainActivity` 在 API 33+ 首次登录后友好申请通知权限（用户拒绝不阻断 App 正常使用）。
  - `CrmDeviceBridge` 新增 `@JavascriptInterface public void showSystemNotification(String id, String title, String summary)`：校验长度并过滤控制字符，通过 `NotificationManager`（通道 `pandora_work_updates`）生成基于 `id.hashCode()` 的系统通知，点击后 `PendingIntent` 拉起已存在的 `MainActivity`（设 `launchMode="singleTop"` 避免重复实例）。
  - `MainActivity` 移除 `densityDpi / 160` 整数除法估算，在 `web.setOnApplyWindowInsetsListener(...)` 中读取 `WindowInsets` 的系统栏（Android 11+ 使用 `getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime())`，低版本回退 `getSystemWindowInsetTop/Bottom`）动态设置 `web.setPadding(...)`。
- **Web 管理端关联体验**：
  - `web-admin/crm.js` 的「员工档案」顶部新增或复用日期筛选控件，点击「导出员工参与统计 Excel」时将 `from` / `to` 透传至 `/api/crm/staff/participation/export`；
  - 在「组织与账号」与「员工档案」间添加快捷跳转按钮（携带 `staffId` 定位对应员工详情）。

### 4. 合伙人角色矩阵与敏感信息防泄露

#### 角色与岗位权限矩阵

| 角色 / 岗位 | 客户档案可见与维护 | 业务记录与参与 | 财务营收台账 | 员工档案与合同 PDF | App 导出与通讯录脱敏 |
|---|---|---|---|---|---|
| `ADMIN` / `FOUNDER` | 全公司（含 `CONFIDENTIAL`），可读写/合并 | 全公司，可读写 | 全局营收台账（读写/导出） | 全员档案（含合同上传/下载） | App 导出明文；通讯录可见手机号 |
| `OPERATIONS_PARTNER`（新增） | 全公司非机密客户 + 本人归属客户，跨部门可读写；**不可看未授权机密客户** | 全公司非机密客户关联业务 + 本人负责/参与业务，可读写 | **禁止访问**（403，不可看全局财务） | **禁止访问**员工人事合同（仅可按员工选人协作） | App 导出脱敏；通讯录仅可见正常脱敏/工作联系字段 |
| `RESOURCE_PARTNER`（新增） | 仅本人归属客户，可新建与维护本人客户 | 仅本人归属客户及本人负责/参与的业务 | **仅只读查看本人引入/负责业务关联的营收状态**，禁止全局财务 | **禁止访问** | App 导出脱敏 |
| `DEPT_MANAGER` / `TEAM_LEAD` | 部门/下属层级非机密客户（需 `OPERATIONS` 岗位） | 部门协管或本人负责/参与 | 仅当兼有 `FINANCE` 时可看全局 | 仅当兼有 `HR` 时可看 | App 导出脱敏 |
| `EMPLOYEE` | 仅本人归属客户（需 `OPERATIONS` 岗位） | 本人负责/参与/客户归属 | 仅当兼有 `FINANCE` 时可看全局 | 仅当兼有 `HR` 时可看 | App 导出脱敏 |
| `SHAREHOLDER`（修复） | Web 端全公司只读脱敏摘要；App 端禁止 `/api/app/crm/**` | Web 端只读脱敏摘要 | Web 端全局营收只读汇总/明细 | Web 端员工档案/参与统计只读（**隐去手机号，禁下载合同 PDF**） | **App 端 `isManager=false`；`/api/directory` 隐藏员工手机号** |

- **Android 防截屏与分层开关**：
  - `MainActivity.onCreate()` 默认调用 `getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE)`；仅当构建期测试配置显式允许调试截图时（非 `release` 且显式标志）才可放开，确保生产与默认演示包均开启防截屏。
- **App Excel 导出分级脱敏与全量审计**：
  - `CrmExportService.exportAppCustomersAndBusiness(Actor, ...)` 对 `!actor.isAdminOrFounder()` 的导出用户，自动掩码处理手机号（如 `138****8000`）、收货人姓名（首字保留 + `*`）与收货地址（仅保留省市区前缀或统一脱敏标记）。
  - 在 `CrmAppController.exportLedger()`、`CrmController.exportRevenue()`、`CrmController.exportStaffParticipation()`、`CrmController.download()`、`CrmController.downloadAttachment()` 均调用 `OperationLogService` 写入系统审计流水（仅记录条数、时间区间、脱敏等级与合同 ID，严禁写入明文 PII）。

## Risks / Trade-offs

- **旧库与 H2 兼容**：新增字段采用可空列与服务端兼容查询，防止老库缺少新字段报错；启动脚本及 `schema.sql` / `crm-schema.sql` 同步更新并在测试库验证幂等建表/升级。
- **SSE 在 Tomcat 连接数与代理超时下的稳定性**：后端 `SseEmitter` 设置合理超时（如 30 分钟）与 25 秒心跳注释行，防止 Nginx/局域网代理断开空闲连接；客户端维持低频 120 秒兜底刷新确保极端断网恢复后数据最终一致。
- **`FLAG_SECURE` 对自动化或真机演示投屏的影响**：开启 `FLAG_SECURE` 后手机无线投屏/录屏会显示黑屏，属于预期安全特性；若课堂演示需要投影手机画面，可在演示文档注明或提供构建参数 `--allow-screen-capture`（仅 demo 构建允许，release 构建强制启用 `FLAG_SECURE`）。

## Migration Plan

1. 先行更新数据库 Schema（`schema.sql`、`crm-schema.sql`）与安全增量列补丁，保证既有库和空库都能直接启动。
2. 按模块推进后端（万级分页聚合 -> `FileStorageService` -> SSE 与已读 -> 合伙人 RBAC 与审计）、App 前端、Web 管理端与 Android 原生改动。
3. 跑通后端全部 JUnit/MockMvc 测试、App 单元测试与 Playwright UI 测试、Web 管理端 CRM 回归测试及 MySQL 10k 压测脚本。
4. 清理 `web-admin/assets/` 冗余旧 APK，增量构建最新演示 APK 并完成验证。
