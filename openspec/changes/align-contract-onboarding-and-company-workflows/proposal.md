## Why
员工建号重复录入，演示合同内容单薄，事项可代填经办人，日常授权与离职交接混用。以最新确认的范围为准。
## What Changes
先导入已签 PDF 再核对建号，更新潘多拉样本与续签流程。锁定登记人，移交仅在离职时操作，提供事件纪私人备注。首页布局、工作日志、任务审批保持原状。
## Capabilities
### New Capabilities
- `contract-first-onboarding` 合同识别、演示和续签
- `service-item-attribution` 经办协同
- `offboarding-handover` 离职收权与工作交接
- `private-event-notes` 本人备注
### Modified Capabilities
无。新规则优先于未归档的 align-company-ops-onboarding-rbac-and-visibility 中独立交接入口约定。
## Impact
App、Web、Java、MySQL 和本机演示文件。OCR 在本地执行。
