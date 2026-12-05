# Tasks

## 1. 工作日志格式对齐、字段保留、版本排序、评论防重与周视图收敛（第 1–5 项）

- [x] 1.1 修改 [DemoActivitySeeder.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/DemoActivitySeeder.java) 生成标准三段式日报（`【今日完成】 / 【下一步计划】 / 【问题与协助】`），并在 [domain.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/domain.js) 为历史无括号旧演示格式增加兼容解析；更新 `DemoActivitySeederTest` 与 `pandora-app/tests/domain.test.mjs` 验证三段解析与回填无嵌套标题。
- [x] 1.2 修改 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) `logForm`、`LogService.java`、`LogVersion.java` 与 `schema.sql`：在日志表单支持保留与选择关联任务 `taskId` 及标签 `tagId`，后端省略字段时保留既有值，`log_versions` 新增 `tag_id` 快照列；补充后端与 UI 测试验证编辑正文不会清空原有任务与标签。
- [x] 1.3 修改 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) `logDetail()`：正文与历史版本改为 `reportContent()` 三段式渲染，去除多余 `.reverse()` 修正历史版本倒序与编号颠倒；更新 `personal.ui.mjs` / `reliability.ui.mjs` 断言验证最新历史版本居顶且编号最大。
- [x] 1.4 在 [ApiController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/ApiController.java) 为 `POST /api/logs/{id}/comments` 接入 `WriteReceiptService` 幂等防重，并在 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) 为 `log-comment` 接入 `submitOnce` + `submitWrite`，发表成功后清空输入框并原地刷新评论列表不关闭详情窗；补充 `SecurityAndConcurrencyTest` 与 `reliability.ui.mjs` 验证。
- [x] 1.5 修改 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) `calendarPage` 与周视图历史加载：周视图「事项与日志」仅过滤 `l.author === user().id`，历史周在 `logSearchApi` 下按周起止日期调用 `/logs/search` 轻量拉取而不触发全量 `/logs/history`；更新 `calendar.ui.mjs` 与 `directory.ui.mjs` 验证管理角色周视图不混入他人日志。

## 2. 系统操作审计补全、代理头限流安全与局域网跨域配置（第 6–8 项）

- [x] 2.1 在 [ApiController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/ApiController.java)（`adminUpdateUser`、`deleteTodo`）、[HighlightController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/HighlightController.java) 及 `CrmController` / `CrmAppController` 全部关键写接口补全脱敏 `OperationLogService` 审计记录，同步扩展 [web-admin/app.js](file:///d:/2026code/pandora/pandora-android-demo/web-admin/app.js) `operationGroups` 筛选分组；通过 `AdminWorkflowTest`、`CrmWorkflowTest` 与 `admin.ui.mjs` 验证流水完整且零客户明文隐私泄露。
- [x] 2.2 在 [application.properties](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/application.properties) 将 `server.forward-headers-strategy` 改为可环境变量配置且默认 `none`（仅受信反代开启），核对 `LoginProtection` 限流键与文档说明；补充 `SecurityAndConcurrencyTest` 验证直连伪造 `X-Forwarded-For` 无法绕过登录防爆破。
- [x] 2.3 在 [SecurityConfig.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/config/SecurityConfig.java) 增加 `pandora.security.allowed-origins` 配置项，并在 [server.mjs](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/server.mjs) 支持 `PANDORA_HOST` 与 `PANDORA_API_ORIGIN` 动态扩展开发期 CSP `connect-src`；通过集成测试验证配置源可跨域且非白名单源仍被拒绝。

## 3. 统一北京时区、评论列宽/主键升级与表清理治理（第 9–11 项）

- [x] 3.1 为 [TaskService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/TaskService.java)、[NotificationService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/NotificationService.java) 与 [TodoService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/TodoService.java) 统一注入全局 `Clock businessClock`，替换全部裸 `LocalDateTime.now()` 与硬编码 `ZoneId`；补充固定 `Clock` 单元测试验证 UTC 环境下跨月完成时间与通知时间准确按北京时间记录。
- [x] 3.2 在 [schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/schema.sql) 与 [LogComment.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/model/LogComment.java) 中通过幂等 DDL 将 `log_comments.id` 与 `log_comments.log_id` 扩至 `VARCHAR(60)`，并在 [ApiController.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/controller/ApiController.java) 将新评论与标签 ID 升级为完整 UUID 生成；补充集成测试验证 50 字符长度 `work_logs.id` 可正常评论。
- [x] 3.3 在 [schema.sql](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/resources/schema.sql)、[WriteReceiptService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/WriteReceiptService.java) 与 [NotificationService.java](file:///d:/2026code/pandora/pandora-android-demo/server/src/main/java/com/pandora/server/service/NotificationService.java) 中为 `write_receipts` 增加 `created_at` 与定时清理任务（回收 7 天前凭证），并增加陈旧 `workspace_notifications` 定期清理；补充单元测试验证过期记录被清理且有效期内记录保留。

## 4. Android 保活、前端防重与构建/测试脚本优化（第 12–14 项）

- [x] 4.1 修改 [AndroidManifest.xml](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/android/AndroidManifest.xml) 为 `MainActivity` 增加 `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`，并通过 `build_android.py` 打包及 `aapt dump badging` / manifest 检查确认配置生效。
- [x] 4.2 修改 [app.js](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/src/app.js) 为 `todoAction`、`pin`、`confirm-complete` 增加请求中防连点互斥锁，并将并发 401 响应对 `/auth/me` 的复核合并为单次在途 Promise；更新 `session.ui.mjs` 与 `reliability.ui.mjs` 验证并发 401 仅发一次 `/auth/me` 且快捷动作不重复提交。
- [x] 4.3 修改 [build_android.py](file:///d:/2026code/pandora/pandora-android-demo/pandora-app/scripts/build_android.py) 移除硬编码个人 JDK 路径改为自动探测系统 JDK，修改 [scripts/test-ui.mjs](file:///d:/2026code/pandora/pandora-android-demo/scripts/test-ui.mjs) 支持端口 `0` 自动分配空闲端口并透传 `PANDORA_URL`（核对全部 UI 测试脚本兼容动态端口）；在 `5173` 端口被占用状态下直接运行 `npm.cmd run test:ui` 验证全通过。

## 5. 全量回归验证

- [x] 5.1 在仓库根目录运行 `.\server\mvnw.cmd -f server/pom.xml test`，在 `pandora-app` 目录运行 `npm.cmd run check`、`npm.cmd test` 及 `npm.cmd run test:ui`，确认本变更所有测试与既有测试全部通过。

## Workflow follow-up

- 待所有开发与验收完成并经审阅后，与其余三份待实施变更统一规划归档（`openspec sync-specs` 与 `openspec archive`）。
