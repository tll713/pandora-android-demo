# Design

## Context

本变更承接深度源码复查中发现的 14 项核心非 CRM 与工程底座缺陷（动机与逐项范围见 [proposal.md](file:///d:/2026code/pandora/pandora-android-demo/openspec/changes/fix-core-logs-audit-and-engineering-bugs/proposal.md)）。这批问题分布在日志/日历业务层、操作审计与安全配置、后端时区与数据表结构、Android 原生壳生命周期，以及前端并发与构建脚本中，均与现有三份待实施提案（`optimize-app-crm-ux-and-stability`、`fix-audited-crm-and-platform-issues`、`fulfill-crm-phase2-requirements`）保持边界正交。

## Goals / Non-Goals

**Goals:**
- 彻底修复工作日志（演示格式对齐、编辑保留任务和标签、历史版本正序编号与三段式渲染、评论幂等原地刷新）与日历周视图混入他人日志的问题。
- 消除系统操作审计盲区（成员编辑/停用、十大内容、事项删除、CRM 写操作），并加固登录限流代理头信任与开发跨域配置。
- 全后端服务统一采用 `Asia/Shanghai` `businessClock`，修复 `log_comments.log_id` 列宽与短 ID 问题，并给 `write_receipts` 与 `workspace_notifications` 加上定期清理。
- 避免 Android 旋屏销毁 WebView，补齐前端防重与 401 去重探测，并消除个人路径与测试端口冲突。

**Non-Goals:**
- 不重新设计日志三段式字段结构（沿用既有 `【今日完成】 / 【下一步计划】 / 【问题与协助】` 模板格式并兼容旧自由文本）。
- 不在本变更中改动 CRM 业务权限模型或 App CRM 页面化架构（由既定专项提案分别实施）。

## Decisions

1. **工作日志演示格式、保留关联字段与历史版本修正**
   - [DemoActivitySeeder.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/DemoActivitySeeder.java#L183) 改为直接生成 `【今日完成】\n...\n\n【下一步计划】\n...\n\n【问题与协助】\n...` 标准格式；同时考虑为旧库中已由 `DemoActivitySeeder` 写入且未编辑过的历史记录提供兼容解析或一次性平滑格式对齐（前端 `logSections()` 也可对 legacy 无括号三段文本做只读兼容，避免老演示库立刻错乱）。
   - [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js#L1127-L1137) `logForm` 在表单中补充可选的「关联任务」（列出当前用户可见任务，默认选中 `l?.taskId`）与「日志标签」（使用现有 `tagChoices` 或轻量下拉，默认选中 `l?.tagId`），并在 [LogService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/LogService.java#L126-L153) 中支持当调用方省略 `taskId`/`tagId` 键时保留已有值（传空串 `""` 才显式清除），同时在 `log_versions` 平滑增加 `tag_id VARCHAR(40)` 列。
   - 修正 `logDetail()`（[app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js#L1198)）：去掉多余的 `.reverse()`（或统一按 `v.at` 降序排序），确保最新历史版本排最顶部且编号为 `N`，最早版本排底部且编号为 `1`；正文与历史版本均通过 `reportContent()` 分段渲染。
   - 日志评论提交（`POST /api/logs/{id}/comments`）接入 `WriteReceiptService` + `Idempotency-Key`（与 `/logs`、`/todos` 一致），前端 `log-comment` 使用 `submitOnce` + `submitWrite`，成功后清掉输入框内容、调用 `loadLogComments(id)` 原地更新评论区而不调用 `close()`。

2. **日历周视图仅看本人日志且按周范围加载**
   - `calendarPage()`（[app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js#L779)）传给 `calendarAgenda` 的 `logs` 明确过滤 `l.author === user().id`。
   - 当周视图切换到 7 天之前的历史周且 `state.db.logSearchApi === true` 时，不再调用全量 `/logs/history`，改为调用 `/logs/search?author=<me>&from=<weekStart>&to=<weekEnd>` 按周范围拉取并合并至本地缓存。

3. **审计日志全覆盖与脱敏红线**
   - 统一在 `ApiController`（`adminUpdateUser`、`deleteTodo`）、`HighlightController`/`HighlightService`（新增/编辑/启停/删除）及 CRM 写接口（`CrmController` 与 `CrmAppController` 的角色授权、客户/会员/核销/业务、营收、员工档案与合同、商城导入/同步）通过 `OperationLogService.record()` 补记流水，并在 [web-admin/app.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/app.js#L222-L228) `operationGroups` 补充「十大内容」「客户与业务」「财务与人事」筛选分组。
   - **脱敏红线**：`deleteTodo` 固定记录 `target = "每日事项"`、`summary = "删除了一条每日事项"`（不写标题）；所有 CRM 审计记录仅写入操作类型、短编号（如 `YW-...` 或内部脱敏 ID）与统计计数（如“新增会员 1 条”），严禁将客户姓名、电话、公司名或业务自由备注写入 `operation_logs`。

4. **反向代理转发头安全与开发 CORS/CSP 配置化**
   - 将 [application.properties](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/application.properties#L30) 的 `server.forward-headers-strategy` 改为通过环境变量控制（默认 `none`，仅当部署在 Nginx/反代之后且显式设置 `PANDORA_FORWARD_HEADERS_STRATEGY=framework` 与可信代理配置时启用），杜绝直连伪造 `X-Forwarded-For` 绕过 `LoginProtection`。
   - [SecurityConfig.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/SecurityConfig.java#L84-L97) 新增配置项 `pandora.security.allowed-origins`（默认维持本地 `localhost/127.0.0.1` 与 `https://appassets.androidplatform.net`，支持逗号分隔追加开发/部署域名）；`pandora-app/server.mjs` 支持通过 `PANDORA_HOST`（默认 `127.0.0.1`）与 `PANDORA_API_ORIGIN` 动态扩展开发期 CSP `connect-src`。

5. **统一业务时钟、表结构平滑升级与清理调度**
   - `TaskService`、`NotificationService`、`TodoService` 均通过构造器注入 `Clock businessClock`（与 `LogService`、`OperationLogService` 保持一致），将所有 `LocalDateTime.now()` / `LocalDate.now(ZoneId...)` 统一替换为 `LocalDateTime.now(businessClock)` / `LocalDate.now(businessClock)`。
   - [schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/schema.sql) 使用幂等 `information_schema` 动态 SQL：
     - 将 `log_comments.id` 与 `log_comments.log_id` 扩至 `VARCHAR(60)`，同步更新 `LogComment.java`；
     - 为 `log_versions` 增加 `tag_id VARCHAR(40)`；
     - 为 `write_receipts` 增加 `created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP` 及索引 `idx_write_receipts_created_at (created_at)`。
   - 评论与标签主键生成改为完整 UUID（`"lcomment-" + UUID.randomUUID()` 共 45 字符适应 `VARCHAR(60)`；`"tag-" + UUID.randomUUID().toString().replace("-", "")` 共 36 字符适应 `VARCHAR(40)`）。
   - 在 `WriteReceiptService` 与 `NotificationService` 中（或复用每日定时维护任务）分别清理超过 7 天的 `write_receipts` 记录，以及保留每用户最新 200 条/90 天内通知、删除超龄冗余通知。

6. **Android 保活、前端防重/401 合并与脚本可移植性**
   - [AndroidManifest.xml](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/android/AndroidManifest.xml#L6) 的 `<activity android:name=".MainActivity">` 添加 `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`。
   - [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) 维护模块级 `let sessionCheck = null` Promise 合并并发 401 对 `/auth/me` 的单次复核；为 `todoAction`、`pin`、`confirm-complete` 维护操作进行中防重锁（按 action/id 互斥并在 UI 禁用按钮）。
   - [build_android.py](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/scripts/build_android.py#L18) 自动按 `--java-home` → `JAVA_HOME` → `shutil.which('javac')` → 常见 Windows/macOS/Linux JDK 目录依次探测，去除硬编码 `'C:/kaifa/Java'`。
   - [scripts/test-ui.mjs](file:///d:/2026code/pandora/pandora-android-demo/scripts/test-ui.mjs#L7-L15) 当未传 `PANDORA_URL` 时绑定端口 `0`（由操作系统分配空闲端口）或探测可用端口，并将实际 `http://127.0.0.1:<port>` 通过环境变量 `PANDORA_URL` 透传给各 Playwright 测试脚本，彻底消除与正在运行的 `5173` 端口冲突。

## Risks / Trade-offs

- **修改 `server.forward-headers-strategy` 默认值为 `none`**：若生产环境位于反向代理后且运维忘记开启 `PANDORA_FORWARD_HEADERS_STRATEGY=framework`，日志与限流将看到反代内网 IP。→ **Mitigation**：在 `application.properties` 注释与部署说明文档明确注明反代场景需开启该环境变量，并保留对应 `HttpsEnforcementTest` 与反代测试覆盖。
- **扩展 `scripts/test-ui.mjs` 使用动态端口**：需确认所有 16 个 UI 测试脚本均支持从 `process.env.PANDORA_URL` 读取目标地址（而非写死 `5173`）。→ **Mitigation**：实施时核对全部 16 个脚本（含 `admin.ui.mjs`）对 `PANDORA_URL` 的读取，保证动态端口全通过。
- **修改 `logDetail()` 历史版本排序**：原有 UI 测试或单元测试若曾断言历史版本顺序需同步核对。→ **Mitigation**：实施中检查并更新 `personal.ui.mjs`、`reliability.ui.mjs` 与 `AdminWorkflowTest` 断言，确保验证“最新历史版本在前且编号最大”。

## Migration Plan

1. 所有表结构修改（`log_comments` 扩列、`log_versions.tag_id`、`write_receipts.created_at`）均采用幂等 `information_schema` 检查 DDL，服务重启自动升级且对旧数据 100% 兼容。
2. 评论与标签主键改用完整 UUID 后完全兼容历史短 ID 记录查询与外键引用。
