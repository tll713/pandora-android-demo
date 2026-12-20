## ADDED Requirements

### Requirement: 本人经办
系统 MUST 以登录人登记新事项，编辑保留原经办并排除重复协同。

#### Scenario: 员工新增或编辑事项
- **WHEN** 员工新增或编辑事项
- **THEN** 系统 MUST 以登录人登记新事项，编辑保留原经办并排除重复协同。

#### Scenario: 旧客户端传入他人编号
- **WHEN** 旧端传入 ownerId、recordedBy 和包含经办人的协同名单
- **THEN** 忽略经办人输入，协同中去除经办人，保留其他合法选择
