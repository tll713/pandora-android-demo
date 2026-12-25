## ADDED Requirements

### Requirement: 任何退出路径均清空 CRM 权限缓存与设备会话并同步加载新账号权限
手机 App 的 `logout()` 在任意退出路径（主动退出、JWT 401 过期、修改密码退出）MUST 始终调用 `crm.reset(true)`，彻底清空内存 `accessInfo` 并调用 `PandoraCrmDevice.clear()` 清理原生设备会话与 KeyStore 密钥。

登录或刷新加载工作区（`loadWorkspace()`）时，系统 SHALL 同步拉取并更新 `/crm/access`；若新账号首次拉取失败，MUST NOT 保留或回退至上一账号的 `accessInfo`。

#### Scenario: 高权限账号 401 过期后切换低权限账号登录不露出前任 CRM 入口
- **WHEN** 具备 CRM 管理权限的账号因令牌过期（401）或修改密码被退出，随后同一设备登录无 CRM 权限的普通员工账号（即使 `/crm/access` 请求短暂失败）
- **THEN** 退出时已清空内存权限与原生设备会话，新账号登录工作区后不显示任何前任账号的 CRM 入口或数据
