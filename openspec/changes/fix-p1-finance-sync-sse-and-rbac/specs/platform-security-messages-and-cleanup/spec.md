## ADDED Requirements

### Requirement: 会话退出、凭据变更与账号停用时即时断开 SSE 实时推送并限制连接数
`NotificationStreamRegistry` MUST 将短期票据与活跃 `SseEmitter` 绑定到具体 `sessionId`，并限制单用户最大并发 SSE 连接数（超出时自动淘汰最旧连接）。

退出登录时，系统 MUST 即时断开该 `sessionId` 对应的活跃 SSE 连接并清理关联未消费票据；修改密码、管理员重置密码、停用/离职及组织变更后，系统 MUST 在事务提交后即时断开该用户全部活跃 SSE 连接并清理其全部未消费票据。

`GET /api/notifications/stream` 在消费票据建立 SSE 连接时，MUST 二次核验目标账号仍为启用的组织成员且对应 `sessionId` 未在 `revoked_sessions` 中，否则拒绝建立连接。

#### Scenario: 退出登录或重置密码后原 SSE 连接立即停止接收新推送
- **WHEN** 某成员已建立 SSE 通知连接后执行退出登录（或由管理员重置密码），随后系统向该成员发布新通知
- **THEN** 原会话对应的 SSE 连接被服务端立即关闭，不再收到任何后续通知推送

#### Scenario: 已停用账号或已撤销会话的残留票据无法建立新 SSE 连接
- **WHEN** 某成员刚获取 30 秒 SSE 票据后立刻退出登录或被停用，随后客户端持该残留票据请求 `GET /api/notifications/stream`
- **THEN** 服务端校验账号状态或撤销表后拒绝建立推送连接
