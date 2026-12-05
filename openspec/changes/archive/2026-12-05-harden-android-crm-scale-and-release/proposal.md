# Proposal

## Why

在完成最新员工端 QA 修复与 20 列线上商城模板/万级性能优化后，对 Android 原生壳、真实 MySQL 8.0.45 环境、万级数据下剩余非分页接口及交付收尾项做全面排查，发现仍有 4 类直接影响真机交付与下周性能测试的缺口：Android 系统文件选择器不支持 `.csv` 且台账导出超过约 5.25 MiB 会静默丢弃、Web 营收台账与 App 登记业务/合并客户下拉框在万级数据下仍全量加载、缺少真实 MySQL 8.0.45 隔离库 10k/20k 实测基准与最新 APK 产物、以及演示库账号状态/历史 OpenSpec 归档与 Git 工作区尚未收尾。

## What Changes

- **Android 原生文件选择、大文件导出与最新 APK 构建**：
  - 扩展 `MainActivity.onShowFileChooser` 放行 `.csv` 常见 MIME 类型（`text/csv`、`application/csv`、`text/comma-separated-values`、`text/plain`），修复 Android 10–15 真机导入页无法选取 `.csv` 的问题。
  - 将 `CrmDeviceBridge.saveExport` 载荷上限由 7,000,000 Base64 字符（约 5.25 MiB）提升至 28,000,000（约 21 MiB），超限时弹出明确 Toast 错误提示而非静默丢弃；优化 `pandora-app/src/crm.js` 中 `bytesToBase64` 为分块编码避免大文件卡死 WebView；将模板默认保存名统一更新为 `线上商城订单导入模板.xlsx`。
  - 使用最新源码通过 `pandora-app/scripts/build_android.py` 重新构建签名测试 APK，确保 `apk-build.json` 的 `embeddedAssetsMatchSource` 与源码一致，并输出真机验收检查清单。
- **万级数据下剩余全量查询治理与真实 MySQL 基准验证**：
  - 为 Web 营收台账接口 `GET /api/crm/revenue` 增加可选服务端分页与关键词/类型/状态筛选参数（无分页参数时保持原数组全量返回向后兼容，区间汇总 `totals` 始终基于完整时间区间统计），并在 `web-admin/crm.js` 与 `web-admin/app.js` 接入服务端分页。
  - 将 App 端 `businessForm()`（登记业务）与 `mergeCustomerForm()`（合并重复客户）中全量拉取 `GET /api/app/crm/customers` 的 `<select>` 改为基于 `POST /api/app/crm/customers/query` 的关键词防抖远程检索选择器（保留 404 回退兼容与预选客户展示），避免数千客户导致 WebView 渲染卡顿。
  - 新增面向隔离临时 MySQL 8.0.45 数据库（测试完自动清理，不污染现有演示库 `pandora`）的 10,000 / 20,000 行实测压测脚本，采集真实 MySQL 下的 `.csv`/`.xlsx` 导入、幂等重导、客户/业务/营收分页查询及流式导出耗时报告。
- **演示库账号整理、OpenSpec 归档与仓库交付收尾**：
  - 按需修复本机持久化演示库状态（确认并重置 `沈知夏` 演示密码、核查非种子测试账号 `FreeModelclaude` 的保留/清理策略）。
  - 对 7 个已全部完成的 OpenSpec 变更执行 `openspec archive` 同步主规范，整理 `pandora-app/deliverables/` 历史 APK 与 `.trae-html-share-packages/` 临时产物，并完成干净的最终全量回归与 Git 提交准备。

## Capabilities

### New Capabilities

- `android-native-file-and-export`: 规范 Android 原生 WebView 文件选择器对 `.xlsx`/`.csv` 的完整支持、大体积台账导出的载荷上限/失败提示与分块编码、以及同步最新前端资源的 APK 构建验收要求。
- `crm-revenue-and-picker-scale`: 规范 Web 营收台账的可选服务端分页与筛选、App 业务/合并客户表单的远程检索客户选择器、以及基于隔离 MySQL 8.0.45 的万级端到端性能实测基线。
- `release-ops-and-workspace-hygiene`: 规范交付前的演示库账号健康核查、已完成 OpenSpec 变更的规范化归档以及工作区临时产物/历史 APK 清理与提交前检查标准。

### Modified Capabilities

## Impact

- **Android 原生层**：`pandora-app/android/src/com/pandora/demo/MainActivity.java`、`pandora-app/android/src/com/pandora/demo/CrmDeviceBridge.java`、`pandora-app/deliverables/`。
- **后端服务与测试**：`server/src/main/java/com/pandora/server/crm/CrmData.java`、`CrmFinanceService.java`、`CrmController.java` 及 `CrmWorkflowTest.java` / `CrmPhase2WorkflowTest.java`。
- **双端前端与 UI 测试**：`web-admin/crm.js`、`web-admin/app.js`、`web-admin/tests/admin.ui.mjs`、`pandora-app/src/crm.js`、`pandora-app/src/mobile.css`、`pandora-app/tests/crm.ui.mjs`。
- **性能与交付运维**：新增隔离 MySQL 压测脚本（如 `scripts/bench-mysql-crm.mjs`）、OpenSpec 归档（`openspec/specs/` 与 `openspec/changes/archive/`）及本地演示库维护。
