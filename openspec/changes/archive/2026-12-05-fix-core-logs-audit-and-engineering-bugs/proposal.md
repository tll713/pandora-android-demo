# Proposal

## Why

对项目核心非 CRM 模块与工程底座（工作日志、日历周视图、系统审计、登录限流、跨域配置、后端时区与表结构、Android 生命周期、前端并发交互及构建测试脚本）开展全面复查后，新发现 14 项影响数据准确性、审计完整性、运行稳定性与开发可移植性的实际缺陷：包括自动生成日志与三段式模板不兼容、编辑日志丢失关联任务与标签、日志历史版本排序及编号颠倒、评论缺幂等且提交后关闭详情、周视图混入他人日志并拉全量历史、大量管理/CRM 写操作漏记审计日志、反向代理转发头与局域网调试配置缺陷、任务与通知未统一北京时间、评论关联字段截断风险与幂等/通知表无限增长，以及 Android 旋屏重建丢草稿/会话、快捷操作缺互斥防重和构建/UI 测试脚本路径端口冲突。本提案将这 14 项问题统一纳入规范化修复。

## What Changes

- **修复工作日志与日历周视图缺陷（第 1–5 项）**：
  - 统一 `DemoActivitySeeder` 自动补齐近 30 天工作日志为标准三段式日报格式（`【今日完成】 / 【下一步计划】 / 【问题与协助】`），避免列表不识别与编辑时串行嵌套标题。
  - 在日志表单 `logForm` 中补充或保留维护原有 `taskId`（关联任务）与 `tagId`（日志标签），防止编辑保存后被静默清空，并在 `LogVersion` 历史记录中保存 `tag_id`。
  - 修复日志详情页正文与历史版本的分段渲染，并纠正历史版本顺序与编号颠倒问题（最新修改排最前且编号最大）。
  - 为日志评论提交补齐防连点（`submitOnce`）与 `Idempotency-Key` / `WriteReceiptService` 幂等防重保护，发表成功后停留在当前详情页原地刷新评论列表而不再关闭整个弹窗。
  - 将日历周视图「事项与日志」收窄为仅展示当前登录用户本人日志，并改用按日期范围轻量检索替代全量 `/logs/history` 拉取。
- **补齐系统审计盲区并加固限流与调试跨域配置（第 6–8 项）**：
  - 为成员编辑/停用启用（`adminUpdateUser`）、首页十大内容增删改启停、删除每日事项（`deleteTodo`）以及二期 CRM 全部关键写操作补全 `OperationLogService` 审计流水（严守不记录每日事项标题和客户个人明文隐私的脱敏边界）。
  - 加固登录限流与反向代理转发头信任策略，防止非可信直连伪造 `X-Forwarded-For` 绕过防爆破，同时降低同出口 NAT 下误伤正常用户的风险。
  - 为后端 CORS 与 `pandora-app/server.mjs` 提供可配置的开发/局域网源支持（同步适配动态 CSP `connect-src`），解决局域网浏览器调试 H5 被拦截问题。
- **统一后端北京时区与表结构、数据清理治理（第 9–11 项）**：
  - 在 `TaskService`、`NotificationService`、`TodoService` 中统一注入并使用全局北京时区 `businessClock`（`Asia/Shanghai`），消除跨时区容器部署导致的 8 小时统计偏差。
  - 将 `log_comments.log_id`（及 `id`）平滑扩展至 `VARCHAR(60)` 对齐 `work_logs.id`，并升级评论与标签主键生成采用完整防碰撞 UUID。
  - 为 `write_receipts` 增加创建时间戳并接入定时清理，同时为 `workspace_notifications` 增加陈旧历史记录清理任务，避免数据库表无限膨胀。
- **加固 Android 生命周期、前端并发互斥与工程脚本可移植性（第 12–14 项）**：
  - 在 `AndroidManifest.xml` 为 `MainActivity` 增加 `configChanges` 防止横竖屏旋转或折叠屏切换销毁 WebView 丢失表单草稿与 CRM 设备会话。
  - 为每日事项勾选/删除、关注重点、任务确认完成增加并发防重点击保护，并将并发 401 响应触发的 `/auth/me` 探测合并为单次去重请求。
  - 优化 `build_android.py` 去掉硬编码个人 JDK 路径改为自动探测；优化 `scripts/test-ui.mjs` 在 `5173` 被占用时自动复用或分配空闲端口运行，避免 `EADDRINUSE` 中断测试。

## Capabilities

### New Capabilities

- `worklog-and-calendar-consistency`: 定义工作日志三段式格式对齐、编辑保留任务与标签、历史版本正序编号与分段展示、评论幂等原地刷新，以及日历周视图仅限本人日志与按范围加载规则。
- `audit-trail-security-and-cors`: 定义管理后台、每日事项删除与 CRM 写操作的脱敏审计记录、可信代理登录防爆破策略及可配置开发跨域与 CSP 边界。
- `backend-clock-schema-and-retention`: 定义全后端统一北京时间时钟、`log_comments` 字段宽度对齐与防碰撞主键生成，以及幂等表/通知表定期清理策略。
- `android-lifecycle-concurrency-and-tooling`: 定义 Android 配置变更保活、前端快捷操作防连点与 401 探测合并，以及跨环境打包脚本与无端口冲突的 UI 测试启动机制。

### Modified Capabilities

无。项目当前尚未归档相关规范（`openspec/specs/` 为空）。

## Impact

- 涉及后端：`DemoActivitySeeder.java`、`LogService.java`、`TaskService.java`、`TodoService.java`、`NotificationService.java`、`WriteReceiptService.java`、`LoginProtection.java`、`HighlightController.java`、`ApiController.java`、`SecurityConfig.java`、`CrmController.java`、`CrmAppController.java`、`LogComment.java`、`LogVersion.java`、`schema.sql`、`application.properties` 及对应后端测试。
- 涉及前端与原生壳：`pandora-app/src/app.js`、`pandora-app/src/domain.js`、`pandora-app/server.mjs`、`pandora-app/android/AndroidManifest.xml`、`web-admin/app.js` 及前端单元与 Playwright UI 测试。
- 涉及构建与脚本：`pandora-app/scripts/build_android.py`、`scripts/test-ui.mjs`。
- 与现有三份待实施提案（`optimize-app-crm-ux-and-stability`、`fix-audited-crm-and-platform-issues`、`fulfill-crm-phase2-requirements`）职责清晰互补，无冲突。
