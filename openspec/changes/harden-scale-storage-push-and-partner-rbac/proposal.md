# Proposal

## Why

对照《中期验收小结》中给出的“后期改进方向”以及本轮针对甲方二期需求的逐项代码审计，当前系统虽然已打通核心业务与 CRM 二期主流程，但在第 15 周终期验收与真实生产交付标准下，仍存在四类高优先级短板：

1. **万级任务场景下存在全量拉取与 DOM 渲染瓶颈（直接对应性能测试要求）**：
   - `pandora-app/src/app.js` 调用 `GET /api/workspace` 时未传 `includeTasks=false`，每次任务变动都会一次性返回全部可见任务（若单月存在 10,000 个任务极易触发 8 秒请求超时或 WebView 内存峰值）；
   - `GET /api/calendar/tasks` 在单月万级任务时仍一次性返回数 MB 全量 JSON，且前端每 30 秒轮询都会强制绕过缓存重拉；
   - 首页“任务看板”、任务列表（且输入搜索无防抖、直接全量重绘）、月视图 `+N` 溢出弹窗、周视图时间线以及写日志的关联任务 `<select>` 均未截断或分页，万级数据下会直接阻塞浏览器主线程。
2. **静态文件与附件耦合存储于 MySQL，且交付目录堆积冗余旧包**：
   - 用户头像以 Base64 Data URL 存储在 `users.avatar_data`（`LONGTEXT`）中并直接随 `/api/directory`、`/api/workspace`、`/api/admin/users` JSON 内嵌下发，成员增多后接口体积成倍膨胀且无法利用 HTTP 缓存；
   - 员工劳动合同与补充协议 PDF 以 `LONGBLOB` 存入 `crm_contracts` / `crm_contract_attachments`，下载时在 `CrmStaffService` 中整包读入 JVM 堆内存，缺少独立磁盘与对象存储解耦抽象；
   - `web-admin/assets/` 目录堆积 30 余个历史旧版本 APK，增加了仓库体积与误下旧包风险。
3. **消息通知依赖 30 秒前台短轮询，缺少准实时推送与系统级通知栏提醒**：
   - 客户端仅通过 `setInterval(refreshWorkspace, 30000)` 轮询获取新消息，App 切后台或锁屏后无法弹出 Android 系统级通知栏提醒；
   - 消息已读状态仅保存于前端 `localStorage`，换设备、重装 App 或清除缓存后即丢失；`AndroidManifest.xml` 尚未声明 Android 13+ 所需的 `POST_NOTIFICATIONS` 权限。
4. **甲方二期“多角色权限隔离与敏感信息保护”仅部分满足，叠加少量原生与管理端体验缺口**：
   - **角色缺失**：利益相关者要求区分“运营合伙人”与“资源合伙人”，而当前仅有 `ADMIN / FOUNDER / SHAREHOLDER / DEPT_MANAGER / TEAM_LEAD / EMPLOYEE` 与 `OPERATIONS / FINANCE / HR` 岗位，无法精确表达“跨部门统筹运营但无财务权”与“仅查看本人引入业务关联营收”；
   - **移动端防截屏缺失**：`MainActivity` 未启用 `WindowManager.LayoutParams.FLAG_SECURE`，在手机端查看核心客户明文手机号与收货地址时仍可自由截屏或录屏；
   - **明文导出与审计缺口**：`GET /api/app/crm/export` 允许普通运营员工直接导出权限范围内客户的明文手机号与收货地址，且 App 台账导出、Web 营收导出、全员参与统计导出以及合同 PDF 下载均未写入 `operation_logs` 审计流水；
   - **股东边界漏洞**：`pandora-app/src/domain.js` 将 `SHAREHOLDER` 误判为 `isManager`，且 `GET /api/directory` 未像 `CrmStaffService` 那样对股东隐藏员工明文手机号；
   - **其他顺手补齐**：`MainActivity` 状态栏/导航栏安全区适配采用整数除法估算 `density`，在高分屏和手势导航栏下存在留白/遮挡偏差；Web 管理端全员参与导出按钮未透传 `from`/`to` 日期筛选参数，「组织与账号」与「员工档案」间缺少快捷互跳。

## What Changes

- **万级任务端到端性能优化**：
  - 后端新增 `GET /api/calendar/month-summary`（按天返回任务总数及每日最多 3 条摘要）、`GET /api/calendar/day-tasks`（单日 `+N` 弹窗服务端分页）与 `GET /api/tasks/search`（任务列表分页/筛选/关键字检索）；`/api/workspace?includeTasks=false` 额外返回轻量首页看板 Top-20 与未完成/逾期计数。
  - App 前端 `loadWorkspace()` 默认携带 `includeTasks=false`，月视图切换与刷新改用按月摘要接口，移除每 30 秒无条件重拉全量日历；首页看板限制渲染 Top-20，任务列表接入服务端分页与 250ms 搜索防抖，溢出弹窗分页加载，周视图与写日志关联任务下拉框限制单屏上限。
  - 新增 MySQL + Playwright 10,000 任务端到端性能验证脚本，验证首屏加载、月视图渲染与检索响应耗时。
- **静态文件与附件存储解耦及资产清理**：
  - 新增可插拔 `FileStorageService` 接口及两种内置实现：`LocalFileStorageService`（默认零依赖，独立存储目录 + 随机 UUID 键名 + 防路径穿越）与 `S3FileStorageService`（基于标准 HTTP + AWS SigV4 签名，配置环境变量即可无缝对接阿里云 OSS / MinIO，无需引入重型云 SDK）。
  - 头像上传写入 `FileStorageService`，`users` 表新增元数据列，通过 `GET /api/files/avatars/{userId}` 提供带鉴权和 `ETag / Cache-Control` 的流式输出，接口不再内嵌 Base64 大字符串（兼容历史 `avatar_data` 平滑读取）。
  - 合同与补充协议 PDF 上传写入 `FileStorageService`，数据库记录 `storage_key / file_size / file_sha256`，下载改用 `StreamingResponseBody` 流式输出（兼容历史 `LONGBLOB` 读取）。
  - 清理 `web-admin/assets/` 下历史旧版本 APK，仅保留当前最新有效演示安装包。
- **准实时通知与 Android 原生通知栏推送**：
  - `workspace_notifications` 增加 `read_at` 字段并新增 `POST /api/notifications/read` 持久化多端已读状态。
  - 新增 `GET /api/notifications/stream`（基于 Spring `SseEmitter` 的 SSE 准实时事件流，使用前端 `fetch` 流式读取或短期一次性 ticket 鉴权避免 URL 暴露 JWT，内置心跳保活与客户端指数退避降级重连）。
  - Android 端声明并按需请求 `POST_NOTIFICATIONS` 权限，通过 `CrmDeviceBridge` 暴露受限通知方法调用 `NotificationManager` + `NotificationChannel` 弹出系统通知栏提醒；同时改用 `WindowInsets` 监听修正状态栏与导航栏安全区适配。
- **甲方二期角色权限与敏感信息防泄露补齐**：
  - 在 `User.Role` 与数据库枚举中新增 `OPERATIONS_PARTNER`（运营合伙人）与 `RESOURCE_PARTNER`（资源合伙人），并落地到组织、任务与 CRM 前后端权限校验与角色矩阵中。
  - 在 `MainActivity` 启用 `WindowManager.LayoutParams.FLAG_SECURE` 禁止截屏与录屏；对 `GET /api/app/crm/export` 实施分级脱敏（仅 `ADMIN`/`FOUNDER` 可导出明文联系方式与地址，其他授权人员自动掩码脱敏）。
  - 为 App 台账导出、Web 营收导出、Web 员工参与统计导出及合同/补充协议 PDF 下载补齐 `operation_logs` 脱敏审计记录。
  - 修复 `pandora-app/src/domain.js` 对 `SHAREHOLDER` 的 `isManager` 误判，并在 `GET /api/directory` 对 `SHAREHOLDER` 隐藏员工手机号；同时在 Web 管理端补充全员参与导出日期区间参数透传、「组织与账号」与「员工档案」互跳及 CRM 5 页 UI 回归测试。

### Non-Goals

- 不强制绑定外部收费云服务（如未配置 S3/OSS 环境变量，系统默认以本地磁盘文件存储稳定运行）或需企业资质审核的厂商推送通道（如华为 Push Kit / 阿里云推送 SDK，保留后续扩展位）。
- 不新增绩效打分与年终奖自动核算功能，严格遵守甲方“现阶段仅留存业务负责人与参与记录作为参考”的边界。
- 不做破坏性数据库删表/删列迁移，保留 `avatar_data` 与 `file_data` 历史数据的向后兼容读取。

## Capabilities

### New Capabilities

- `task-scale-and-calendar-performance`：规范万级任务下工作台精简初始化、月视图按天聚合摘要、单日分页弹窗、任务分页搜索防抖及 10k 端到端性能验证基线。
- `object-storage-and-asset-hygiene`：规范可插拔 `FileStorageService`（本地磁盘 + S3/OSS 兼容）、头像与合同 PDF 解耦流式读写、HTTP 缓存控制及交付目录旧 APK 清理。
- `realtime-notifications-and-android-push`：规范通知服务端已读同步、SSE 准实时推送通道、Android `NotificationManager` 系统通知栏提醒、安全区 `WindowInsets` 适配及 Web 管理端人事联动体验改进。

### Modified Capabilities

- `crm-stakeholder-roles-and-tiers`：补充运营合伙人（`OPERATIONS_PARTNER`）与资源合伙人（`RESOURCE_PARTNER`）权限边界、Android 防截屏保护，并修正股东（`SHAREHOLDER`）在 App 端管理判定与通讯录手机号泄露漏洞。
- `audit-trail-security-and-cors`：补充 App 端客户/订单 Excel 分级脱敏导出规则，以及全部敏感数据导出和合同文件下载操作写入脱敏系统审计日志的要求。

## Impact

- **后端（`server/`）**：
  - `schema.sql`、`crm-schema.sql`：扩展 `users` 头像存储元数据列、`workspace_notifications.read_at` 列、`crm_contracts` / `crm_contract_attachments` 存储键与摘要列，以及 `users.role` 兼容 `OPERATIONS_PARTNER` / `RESOURCE_PARTNER`。
  - `config/`、`model/`、`repository/`、`service/`、`controller/`、`crm/`：新增 `FileStorageService`（及 Local / S3 实现）、`FileController`、SSE 推送流管理器、日历/任务聚合分页端点、合伙人 RBAC 校验与导出审计。
- **App 前端与 Android 原生壳（`pandora-app/`）**：
  - `src/app.js`、`src/domain.js`、`src/crm.js`、`src/mobile.css`：工作台精简加载、月历摘要与分页、防抖搜索、SSE 客户端、已读同步、股东角色判定修复。
  - `android/AndroidManifest.xml`、`MainActivity.java`、`CrmDeviceBridge.java`：新增 `POST_NOTIFICATIONS`、`FLAG_SECURE`、`WindowInsets` 安全区监听与系统通知栏桥接。
- **Web 管理端与脚本（`web-admin/`、`scripts/`）**：
  - `web-admin/app.js`、`web-admin/crm.js`、`web-admin/assets/`：全员导出日期参数透传、人员与档案互跳、头像 URL 展示、清理冗余旧 APK、补齐 CRM 回归测试。
  - `scripts/`：新增万级任务端到端性能压测脚本，复用现有构建脚本打包并交付新版 APK。
