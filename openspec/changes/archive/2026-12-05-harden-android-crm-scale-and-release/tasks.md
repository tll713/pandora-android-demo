# Tasks

## 1. Android 原生文件选择器、大文件导出修复与 APK 重建

- [x] 1.1 更新 `pandora-app/android/src/com/pandora/demo/MainActivity.java` 的 `onShowFileChooser`，将 `.csv` 扩展名及 `text/csv`、`application/csv`、`text/comma-separated-values`、`text/plain` 纳入商城表格导入分支的 `EXTRA_MIME_TYPES`，同时保持头像上传分支仅允许图片 MIME；更新 `saveExcelTemplate` 默认文件名为 `线上商城订单导入模板.xlsx`，验证 Java 编译无报错
- [x] 1.2 更新 `pandora-app/android/src/com/pandora/demo/CrmDeviceBridge.java` 的 `saveExport`（Base64 字符上限提升至 `28_000_000` 约 21 MiB，超限或编码非法时通过 UI 线程弹出明确 `Toast` 提示而非静默丢弃）与 `saveTemplate` 默认文件名，并优化 `pandora-app/src/crm.js` 中 `bytesToBase64` 为 32 KiB 分块编码；在 `pandora-app/tests/crm.ui.mjs` 补充验证大数组分块 Base64 导出结果一致
- [x] 1.3 更新 `pandora-app/android/AndroidManifest.xml` 版本号（如 `0.5.32`）并使用 `pandora-app/scripts/build_android.py` 重新构建签名演示 APK，验证构建成功且 `pandora-app/deliverables/apk-build.json` 中 `embeddedAssetsMatchSource` 为 `true`

## 2. Web 营收台账服务端分页与 App 客户检索选择器

- [x] 2.1 扩展 `CrmData.RevenueReport`（新增可选 `total`、`page`、`size`、`totalPages` 字段并保留向后兼容构造器）、`CrmFinanceService.report()` 与 `CrmController.revenue()` 支持可选 `page`、`size`、`keyword`、`kind`、`status` 参数（`page == null` 保持全量返回，`totals` 始终基于完整日期区间统计，关键词仅检索脱敏单号/业务编号）；在 `CrmPhase2WorkflowTest` 补充营收服务端分页、筛选准确性与零 PII 泄露集成测试并验证通过
- [x] 2.2 更新 `web-admin/crm.js` 与 `web-admin/app.js` 将营收台账接入服务端分页、业务类型/收款状态筛选及关键词防抖搜索；更新并运行 `web-admin/tests/admin.ui.mjs` 验证营收分页、筛选及脱敏展示全部通过
- [x] 2.3 重构 `pandora-app/src/crm.js` 中 `businessForm()` 与 `mergeCustomerForm()`，替换全量 `GET /customers` 下拉框为基于 `POST /customers/query`（`size: 30`、250ms 防抖、404 兼容回退与预选客户保持）的远程检索客户选择器，并补充必要移动端样式；更新并运行 `pandora-app/tests/crm.ui.mjs` 验证客户搜索选中、从客户详情预选登记业务及合并重复客户流程通过

## 3. 隔离 MySQL 8.0.45 万级性能基准实测

- [x] 3.1 新增 `scripts/bench-mysql-crm.mjs` 隔离压测脚本：读取 `.env` MySQL 凭据创建独立临时库 `pandora_perf_bench_<ts>`，在独立测试端口拉起后端实测 10,000 行与 20,000 行 `.csv`/`.xlsx` 首次导入、幂等重导、客户/业务/营收分页查询与流式导出耗时，完成后强制停止测试进程并 `DROP DATABASE` 清理临时库；实际运行脚本并记录真实 MySQL 8.0.45 性能基线，同时核验主演示库 `pandora` 数据条数未受影响

## 4. 演示库账号核查、OpenSpec 归档与仓库卫生收尾

- [x] 4.1 按用户确认的策略处理本地演示库账号（重置 `沈知夏` 为演示基准密码并验证可登录；按确认结果保留或停用/清理测试账号 `FreeModelclaude`），通过真实接口验证部门经理登录与审批链路正常
- [x] 4.2 按时间顺序将 7 个已全部完成的 OpenSpec 变更（`align-app-directory-permissions`、`fix-core-logs-audit-and-engineering-bugs`、`fix-audited-crm-and-platform-issues`、`optimize-app-crm-ux-and-stability`、`fulfill-crm-phase2-requirements`、`fix-employee-qa-and-ui-bugs`、`upgrade-mall-order-import-and-performance`）规范化归档至 `openspec/specs/` 与 `openspec/changes/archive/`（保留 3 个待实体真机验证的历史变更不误归档），运行 `openspec validate --all` 验证全部通过
- [x] 4.3 清理冗余临时文件并按约定整理 `pandora-app/deliverables/` 历史旧 APK，运行全量后端 `mvn test` 与前后端 UI 测试（`npm.cmd run test:ui`、`admin.ui.mjs`），重启实时后端确认工作区与服务均处于可交付/可提交的干净状态

## Workflow follow-up

- 本变更全部任务实施完成并通过评审后，执行 `openspec archive harden-android-crm-scale-and-release` 归档本变更并同步主规范到 `openspec/specs/`。
- 待后续连接实体 Android 真机后，按历史 3 个变更的真机验收表补齐 ADB 真机验证记录。
