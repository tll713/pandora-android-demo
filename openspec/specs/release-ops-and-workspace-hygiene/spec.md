# release-ops-and-workspace-hygiene Specification

## Purpose

规范项目在正式验收与性能测试前的环境收尾与交付治理流程，确保本机演示账号可用、已完成 OpenSpec 变更全部规范化归档至主规范，并使 Git 工作区与交付目录保持清晰、无冗余脏产物。

## Requirements

### Requirement: Local demo database account health verification and optional cleanup
发布/演示前收尾流程 MUST 核查本机持久化演示库中的核心角色账号登录可用性；对于与文档约定默认密码不一致的演示账号（如部门经理 `沈知夏`）及非种子测试账号（如 `FreeModelclaude`），MUST 在获得用户确认后执行密码重置或账号清理，不隐式覆盖生产或用户显式保留的数据。

#### Scenario: Resetting demo department manager password upon confirmation
- **WHEN** 用户确认将本机演示库中 `沈知夏` 账号重置为演示基准密码
- **THEN** 仅更新目标演示账号密码并立即撤销其旧会话，使 `沈知夏` 可正常登录验证部门经理权限链路

### Requirement: Completed OpenSpec changes are archived cleanly into main specs
所有状态为 `Complete` 的 OpenSpec 变更 MUST 在通过全量验证后按顺序执行规范化归档，将其增量规范同步到 `openspec/specs/` 并将变更目录迁入 `openspec/changes/archive/`；尚未具备实体真机验证条件的历史变更 MUST 明确保留为待真机验收状态，不得虚假勾选未实测任务。

#### Scenario: Archiving all completed changes
- **WHEN** 对全部已完成的 OpenSpec 变更执行归档并运行严格校验
- **THEN** 已完成变更全部归档且主规范同步无冲突，剩余未归档清单中仅保留明确标注需实体真机验收的历史变更

### Requirement: Repository and deliverables workspace hygiene before release commit
在执行最终交付提交前，工作区 MUST 完成临时测试产物清理与交付目录整理：评估并清理或忽略无用的临时压缩包与冗余历史旧版本 APK（仅保留最新有效交付 APK 与构建元数据），并通过全量前后端回归测试确认仓库处于可随时提交与复现的干净状态。

#### Scenario: Pre-commit verification and workspace hygiene
- **WHEN** 完成交付目录整理与临时产物清理后运行全量自动化回归
- **THEN** 后端单元测试与前后端 UI 测试全部通过，交付目录内仅保留当前最新有效 APK 及说明文档，工作区无未跟踪临时测试垃圾文件
