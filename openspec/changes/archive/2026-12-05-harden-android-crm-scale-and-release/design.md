# Design

## Context

参见 [proposal.md](proposal.md) 的背景与范围。目前已完成 20 列线上商城订单模板替代、万级导入优化及员工 QA 修复，H2 全量 107 项后端测试与 16 项 Playwright UI 测试已通过；但在针对 Android 原生壳、MySQL 8.0.45 真实环境、剩余全量接口及发布收尾的全面只读排查中，定位了 4 处可明确收敛的工程问题与收尾工作。

## Goals / Non-Goals

**Goals:**
- 修复 Android WebView 原生层对 `.csv` 文件选择器的兼容及大体积台账导出上限/提示问题，并重新构建同步最新源码的签名 APK。
- 消除万级订单场景下 Web 营收台账与 App 表单客户下拉框最后两处全量查询/渲染瓶颈。
- 建立可重复、零污染的隔离 MySQL 8.0.45 万级（10k / 20k）实测脚本，沉淀真实数据库性能基线。
- 完成本机演示库账号修复、已完成 OpenSpec 变更规范化归档与仓库交付目录整理。

**Non-Goals:**
- 本次不伪造或跳过实体 Android 真机 ADB 实测记录（在没有连接真机前，早期 3 个提案中的实体真机勾选仍保持诚实未勾选）。
- 不更改既有角色权限边界（普通员工不可编辑/删除任务，Web 端严格零客户明文 PII）。
- 不对营收金额口径或 20 列商城导入字段规则做破坏性调整。

## Decisions

### 1. Android 原生文件选择器与大体积台账导出（`MainActivity.java` / `CrmDeviceBridge.java`）
- **决策**：
  - 在 `MainActivity.onShowFileChooser` 中，将表格导入判定扩展到 `.csv` 与 `text/csv`、`application/csv`、`text/comma-separated-values`，并在 `EXTRA_MIME_TYPES` 中补充 `text/csv`、`text/comma-separated-values`、`application/csv`、`text/plain`（与既有 `XLSX`/`application/vnd.ms-excel`/`application/octet-stream`/`application/zip` 并列）。
  - 在 `CrmDeviceBridge.saveExport` 中，将 Base64 长度上限从 `7_000_000` 提升至 `28_000_000`（约 21 MiB 原文件），并在超出上限或解码失败时通过 `activity.runOnUiThread(() -> Toast.makeText(...))` 给出明确提示；同时将 `saveTemplate` 与 `MainActivity.saveExcelTemplate` 默认文件名更新为 `线上商城订单导入模板.xlsx`。
  - 在 `pandora-app/src/crm.js` 中，将 `bytesToBase64(bytes)` 改为 32 KiB 分块 `String.fromCharCode.apply(null, chunk)` 拼接，避免多 MB 导出时百万次单字符拼接卡死 WebView 主线程。
- **备选方案**：改为新增原生 HTTP 下载通道绕过 JS Bridge。考虑到当前 `/api/app/crm/export` 需要 WebView 侧计算 ECDSA 请求签名并复用已有 `CrmDeviceBridge`，提升上限 + 分块 Base64 + 明确 Toast 提示改动极小且风险最低（20,000 行 `.xlsx` 实测仅约 2–4 MiB，完全处于 21 MiB 安全裕度内）。

### 2. Web 营收台账可选服务端分页（`CrmFinanceService` / `CrmController` / `web-admin`）
- **决策**：
  - 扩展 `CrmData.RevenueReport` 增加可选分页元信息（`total`、`page`、`size`、`totalPages`），保留双参兼容构造器或默认值；`CrmFinanceService.report(actor, from, to, page, size, keyword, kind, status)` 在 `page == null` 时保持全量返回（兼容 `CrmExportService.exportRevenue` 及全部既有测试）；在 `page != null` 时对明细执行 `COUNT(*)` + `LIMIT/OFFSET` 分页查询，而 `totals` 汇总 SQL 仍按完整 `[from, to]` 区间聚合。
  - `keyword` 仅允许匹配脱敏字段（`b.id`、`r.reference_no`、`d.order_no`、`b.kind`），绝不关联或检索客户姓名/手机号/收货地址。
  - `web-admin/crm.js` 将 `revenue` 加入 `isServerPaged`（与 `customers`/`business` 一致，默认每页 20 条），并在工具栏提供 `kind`、`status` 下拉筛选与防抖关键词搜索。
- **备选方案**：强制所有调用方分页。否决原因：`exportRevenue` 与历史测试依赖全量区间明细，保持 `page == null` 兼容最稳妥。

### 3. App 业务/合并客户表单远程检索选择器（`pandora-app/src/crm.js`）
- **决策**：
  - 封装统一轻量组件/辅助函数 `customerPicker(...)`：提供搜索输入框（250ms 防抖调用 `POST /api/app/crm/customers/query`，`size: 30`；若遇旧 Mock 返回 404 则回退 `GET /customers` 本地过滤）+ `<select>` 下拉列表（显示「姓名 · 手机号 · 公司」），并确保从某位客户详情跳转「登记业务」时通过 `GET /customers/{id}`（或列表已选对象）预填充当前客户选项，保证表单必填校验与既有 `crm.ui.mjs` 操作路径平滑兼容。
  - `mergeCustomerForm(targetId)` 复用同一远程检索机制，自动排除 `c.id === targetId`。
- **备选方案**：仅在客户端限制渲染前 100 条。否决原因：接口仍传输数千条客户 JSON 且超出前 100 名的客户无法被选中。

### 4. 隔离 MySQL 8.0.45 万级压测脚本（`scripts/bench-mysql-crm.mjs`）
- **决策**：
  - 编写独立 Node.js 脚本读取 `.env` 中的 MySQL 连接参数，通过 `mysql` 客户端创建隔离临时数据库（如 `pandora_perf_bench_<ts>`），在独立随机端口（如 `18088`）启动测试实例（禁用 demo 种子与定时任务）或复用 Spring Boot 指向该临时库，使用 `generate-mall-orders.mjs` 生成的 10,000 行与 20,000 行 `.csv`/`.xlsx` 实测导入、重导、客户/业务/营收分页查询及流式导出耗时，输出 Markdown/JSON 报告并在 `finally` 中 `DROP DATABASE IF EXISTS` 清理临时库，确保现有 `pandora` 演示库零写入、零污染。

### 5. 演示库账号修复、OpenSpec 归档与仓库清理
- **决策**：
  - 演示库调整（重置 `沈知夏` 密码、是否删除 `FreeModelclaude`）与历史 APK 清理均在实施前/执行中按清晰范围执行：归档 7 个已完成 OpenSpec 变更（先保留 3 个待真机验证的历史变更不误归档），保留最新构建的 APK 与 `apk-build.json`，清理临时压缩产物并运行最终全量回归测试。

## Risks / Trade-offs

- **[Risk] 隔离 MySQL 压测脚本启动独立 Spring Boot 进程耗时约 6–10 秒且需占用本地端口** → 使用固定非冲突端口（如 `18088`）并在 `finally` 中强制终止子进程与删除临时库，避免残留僵尸进程或孤立库。
- **[Risk] `RevenueReport` 新增字段可能影响前端或测试反序列化** → 新增字段均放在末尾并提供兼容构造器，原有 `entries` 与 `totals` 字段名称与语义完全不变。
- **[Risk] Android APK 重建依赖本机 JDK 与缓存 Android Build Tools** → 先检查 `~/.cache/pandora-android-tools` 与本机 `javac` 可用性，沿用项目既有无 Gradle 的 `build_android.py` 流水线即可零额外依赖构建。
- **[Risk] 批量归档 7 个 OpenSpec 变更时可能出现跨提案同名能力 Delta 合并冲突** → 按时间先后顺序逐个执行 `openspec archive`，每次归档后立即运行 `openspec validate --all` 核验主规范完整性。
