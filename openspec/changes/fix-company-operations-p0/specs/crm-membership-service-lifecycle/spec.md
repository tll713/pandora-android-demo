# Spec Delta

## ADDED Requirements

### Requirement: 会员及核销选项与服务端一致
App MUST 只提供商城、票务年卡、服务会员这三种会员类型，保留客户 VIP 分级。待安排使用 SCHEDULED，撤销后显示已取消。

#### Scenario: 提交待安排
- **WHEN** 经办人核销一次并选择待安排，保存后重新查看客户
- **THEN** 核销显示待安排，可继续标记完成或撤销
