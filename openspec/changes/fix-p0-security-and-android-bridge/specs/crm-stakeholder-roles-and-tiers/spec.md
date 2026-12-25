## ADDED Requirements

### Requirement: 机密客户隔离贯穿服务事项、到期提醒、入职初始授权与非全局财务范围
关联 `CONFIDENTIAL` 级客户的服务事项 MUST 仅对具备 `CONFIDENTIAL_CUSTOMER_VIEW` 或全局写管理权限的成员可见、可编辑与可删除；仅有 `SERVICE_ITEM_MANAGE(DEPARTMENT/ALL)` 的成员 MUST NOT 浏览、修改或删除机密客户关联事项。

会员 30 天到期定时提醒（`remindExpiringMemberships`）在目标客户为 `CONFIDENTIAL` 级时，MUST 仅向管理员、创始人及同时持有 `CONFIDENTIAL_CUSTOMER_VIEW` 的已授权/同部门客户管理人员发送，不得向无机密权限的成员泄露客户编号与到期日。

入职建号接口（`POST /api/hr/onboarding`）携带初始 `customerIds` 时，非全局写管理身份调用者 MUST 具备 `CUSTOMER_MANAGE` 且对目标客户具备有效访问权限，且目标客户位于新员工所属部门；若目标客户为 `CONFIDENTIAL` 级且调用者无 `CONFIDENTIAL_CUSTOMER_VIEW`，系统 MUST 以 403 拒绝。

`FINANCE_VIEW` / `FINANCE_MANAGE` 为 `DEPARTMENT` 或 `ASSIGNED` 范围且调用者无机密客户权限时，营收台账查询与写锁 MUST 屏蔽关联 `CONFIDENTIAL` 级客户的记录；全公司财务（`ALL` 范围）保持全量汇总准确且维持 Web 端零 PII 脱敏。

#### Scenario: 同部门普通事项运营不可读取修改或删除机密客户的服务事项
- **WHEN** 创始人为某部门的 `CONFIDENTIAL` 级客户登记服务事项后，该部门仅有 `SERVICE_ITEM_MANAGE(DEPARTMENT)` 且无 `CONFIDENTIAL_CUSTOMER_VIEW` 的成员尝试查看、编辑或删除该事项
- **THEN** 列表不包含该事项，详情、编辑与删除请求均被服务端拒绝

#### Scenario: 机密客户会员到期提醒不推送给无机密权限的部门成员
- **WHEN** 定时任务 `remindExpiringMemberships` 处理一名 `CONFIDENTIAL` 级客户的即将到期会员
- **THEN** 通知仅发送给管理员、创始人以及同时拥有 `CONFIDENTIAL_CUSTOMER_VIEW` 的已授权或同部门客户管理人员，无机密权限的同部门成员不收到提醒

#### Scenario: 非管理员 HR 入职建号不可将机密或无权客户授予新员工
- **WHEN** 不具备全局写管理权限的 `HR_ONBOARDING` 操作者在 `POST /api/hr/onboarding` 的 `customerIds` 中传入 `CONFIDENTIAL` 级客户或自身无权访问的客户
- **THEN** 服务端以 403 拒绝整个入职请求，不创建账号、合同或任何授权记录，并清理已上传的临时 PDF

#### Scenario: 非全局财务范围不泄露机密客户营收记录，全公司财务总账保持完整
- **WHEN** 持 `FINANCE_VIEW(DEPARTMENT)` 或 `FINANCE_VIEW(ASSIGNED)` 且无 `CONFIDENTIAL_CUSTOMER_VIEW` 的成员查询营收台账，同时全公司财务（`FINANCE_VIEW(ALL)`）查询同一时段
- **THEN** 非全局范围成员看不到关联 `CONFIDENTIAL` 级客户的营收记录且写锁拒绝操作；全公司财务仍看到完整汇总且响应保持 Web 端零 PII 脱敏
