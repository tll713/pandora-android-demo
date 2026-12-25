## ADDED Requirements

### Requirement: 非全局人事维护接口禁止自我修改、自我提权与擅自启停账号
`PUT /api/hr/users/{id}` MUST 拒绝任何调用者修改自身账号（`actor.id().equals(targetUserId)` 返回 403），避免仅持 `HR_ONBOARDING` 的成员通过该接口自我升职或自我停用。

当调用者不具备全局写管理权限（非 `ADMIN` / `FOUNDER`）时，`PUT /api/hr/users/{id}` MUST 禁止变更目标账号的 `enabled` 状态（包括将已停用/离职账号重新启用，或绕过离职接口直接停用），违者以 403 拒绝；账号重新启用仅由全局写管理身份执行，账号停用须经离职/停用流程校验。

Web 管理端「人事与账号」列表 MUST 对非全局写管理身份隐藏其本人行的编辑、临时停用与办理离职操作，并在成员编辑弹窗中仅向全局写管理身份渲染「重新启用此账号」选项。

#### Scenario: 普通人事专员尝试通过编辑接口给自己升职或修改本人账号被 403 拒绝
- **WHEN** 仅持 `HR_ONBOARDING` 的普通员工向 `PUT /api/hr/users/{本人ID}` 提交角色变更（如 `TEAM_LEAD` 或 `PARTNER`）或其它修改
- **THEN** 服务端返回 403，本人账号角色与信息保持不变；Web 端人事列表本人行不显示编辑、临时停用与办理离职操作

#### Scenario: 普通人事专员尝试通过编辑接口重新启用已离职账号或直接停用在用账号被 403 拒绝
- **WHEN** 仅持 `HR_ONBOARDING` 的成员向 `PUT /api/hr/users/{他人ID}` 提交与当前库中不一致的 `enabled` 值（`false -> true` 或 `true -> false`）
- **THEN** 服务端返回 403，目标账号启用状态不被变更；Web 端编辑弹窗不向非全局写管理身份展示「重新启用此账号」复选框

#### Scenario: 管理员或创始人仍可通过编辑接口重新启用停用账号
- **WHEN** `ADMIN` 或 `FOUNDER` 通过 `PUT /api/hr/users/{他人ID}` 将已停用非受保护成员账号的 `enabled` 设为 `true`
- **THEN** 服务端校验通过并重新启用该账号
