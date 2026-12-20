## ADDED Requirements

### Requirement: 私人备注
系统 MUST 仅允许本人读写自己的备注，不修改公司内容。

#### Scenario: 员工查看事件纪
- **WHEN** 员工查看事件纪
- **THEN** 系统 MUST 仅允许本人读写自己的备注，不修改公司内容。

#### Scenario: 跨账号隔离
- **WHEN** 两人查看相同公司事件
- **THEN** 只返回当前登录人自己的备注，清空保存后仅删除自己的记录
