package com.pandora.server.crm;

import com.pandora.server.model.User;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static com.pandora.server.crm.CrmData.*;

@Service
public class CrmAccessService {
    private static final Set<Permission> MANAGER_FORBIDDEN_DELEGATIONS = Set.of(
            Permission.LOTTERY_METRICS_VIEW,
            Permission.HR_ONBOARDING,
            Permission.MALL_IMPORT,
            Permission.FINANCE_MANAGE
    );

    private static final Set<Permission> HR_ALLOWED_INITIAL_PERMISSIONS = Set.of(
            Permission.CUSTOMER_MANAGE,
            Permission.SERVICE_ITEM_MANAGE,
            Permission.MALL_ORDER_VIEW
    );

    private final JdbcClient db;

    public CrmAccessService(JdbcClient db) {
        this.db = db;
    }

    public record Actor(String id, Access access, User.Role userRole, String department) {
        public Actor(String id, Access access) {
            this(id, access, access.management() ? User.Role.ADMIN : User.Role.EMPLOYEE,
                    access.department() == null ? "" : access.department());
        }

        public boolean management() {
            return access.management();
        }

        public boolean managementRead() {
            return access.managementRead();
        }

        public boolean managementWrite() {
            return access.managementWrite();
        }

        public boolean isFounder() {
            return userRole == User.Role.FOUNDER;
        }

        public boolean isAdmin() {
            return userRole == User.Role.ADMIN;
        }

        public boolean isShareholder() {
            return userRole == User.Role.SHAREHOLDER;
        }

        public boolean isDeptManager() {
            return userRole == User.Role.DEPT_MANAGER;
        }

        public boolean isOperationsPartner() {
            return userRole == User.Role.OPERATIONS_PARTNER;
        }

        public boolean isResourcePartner() {
            return userRole == User.Role.RESOURCE_PARTNER;
        }

        public boolean hasPermission(Permission p) {
            if (isFounder()) return true;
            if (isAdmin() && p != Permission.LOTTERY_METRICS_VIEW) return true;
            return access.permissions() != null && access.permissions().contains(p);
        }

        public DataScope scopeOf(Permission p) {
            if (managementWrite() || managementRead()) return DataScope.ALL;
            if (access.scopes() == null) return DataScope.ASSIGNED;
            return access.scopes().getOrDefault(p, DataScope.ASSIGNED);
        }

        public DataScope highestScope(Permission... permissions) {
            if (managementWrite() || managementRead()) return DataScope.ALL;
            DataScope best = null;
            for (Permission p : permissions) {
                if (!hasPermission(p)) continue;
                DataScope s = scopeOf(p);
                if (best == null || scopeRank(s) > scopeRank(best)) best = s;
            }
            return best == null ? DataScope.ASSIGNED : best;
        }

        public boolean canSeeConfidential() {
            return managementWrite() || hasPermission(Permission.CONFIDENTIAL_CUSTOMER_VIEW);
        }

        public boolean canSeeLotteryMetrics() {
            return access.canSeeLotteryMetrics();
        }

        public boolean canSeeRebateAmount() {
            return access.canSeeRebateAmount();
        }

        public DataScope rebateScope() {
            if (!canSeeRebateAmount()) return null;
            if (managementWrite() || managementRead()) return DataScope.ALL;
            return highestScope(Permission.REBATE_AMOUNT_VIEW, Permission.FINANCE_VIEW, Permission.FINANCE_MANAGE);
        }

        public DataScope lotteryScope() {
            if (!canSeeLotteryMetrics()) return null;
            if (isFounder()) return DataScope.ALL;
            return scopeOf(Permission.LOTTERY_METRICS_VIEW);
        }

        public boolean canManagePermissions() {
            return access.canManagePermissions();
        }

        public boolean canDelegateDepartment() {
            return access.canDelegateDepartment();
        }

        public boolean canOnboard() {
            return access.canOnboard();
        }

        public void require(Permission p) {
            if (!hasPermission(p)) throw forbidden();
        }

        public void requireAny(Permission... ps) {
            for (Permission p : ps) {
                if (hasPermission(p)) return;
            }
            throw forbidden();
        }

        public void requireReadAny(Permission... ps) {
            if (managementRead()) return;
            requireAny(ps);
        }

        public void requireRead(Permission p) {
            if (managementRead()) return;
            if (p == Permission.FINANCE_VIEW && (hasPermission(Permission.FINANCE_VIEW) || hasPermission(Permission.FINANCE_MANAGE))) {
                return;
            }
            if (!hasPermission(p)) throw forbidden();
        }

        public void require(Job job) {
            switch (job) {
                case OPERATIONS -> requireReadAny(Permission.CUSTOMER_MANAGE, Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW);
                case FINANCE -> require(Permission.FINANCE_MANAGE);
                case HR -> require(Permission.HR_ONBOARDING);
            }
        }

        public void requireRead(Job job) {
            if (managementRead()) return;
            switch (job) {
                case OPERATIONS -> requireReadAny(Permission.CUSTOMER_MANAGE, Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW);
                case FINANCE -> requireRead(Permission.FINANCE_VIEW);
                case HR -> require(Permission.HR_ONBOARDING);
            }
        }

        public void requireManagement() {
            if (!managementWrite()) throw forbidden();
        }

        public void requireManagementRead() {
            if (!managementRead()) throw forbidden();
        }

        public void requireAssignments() {
            if (!access.assignJobs() && !canManagePermissions()) throw forbidden();
        }
    }

    private record UserIdentity(String id, String name, User.Role role, String department, boolean enabled) {}

    public Actor actor(String id) {
        UserIdentity user = db.sql("SELECT id, name, role, department, enabled FROM users WHERE id = ? AND enabled = TRUE")
                .param(id).query((rs, row) -> new UserIdentity(
                        rs.getString("id"),
                        rs.getString("name"),
                        User.Role.valueOf(rs.getString("role")),
                        rs.getString("department") == null ? "" : rs.getString("department"),
                        rs.getBoolean("enabled")
                )).optional().orElseThrow(CrmAccessService::forbidden);

        User.Role role = user.role();
        String dept = user.department();
        boolean managementWrite = role == User.Role.ADMIN || role == User.Role.FOUNDER;
        boolean managementRead = managementWrite || role == User.Role.SHAREHOLDER;

        EnumSet<Permission> perms = EnumSet.noneOf(Permission.class);
        Map<Permission, DataScope> scopes = new EnumMap<>(Permission.class);

        List<PermissionGrant> explicitGrants = loadUserGrants(id);
        if (role == User.Role.FOUNDER) {
            for (Permission p : Permission.values()) {
                perms.add(p);
                scopes.put(p, DataScope.ALL);
            }
        } else if (role == User.Role.ADMIN) {
            for (Permission p : Permission.values()) {
                if (p != Permission.LOTTERY_METRICS_VIEW) {
                    perms.add(p);
                    scopes.put(p, DataScope.ALL);
                }
            }
            // 系统管理员默认不具备抽奖/活动次数权限，仅创始人显式授予后方可查看
            for (PermissionGrant g : explicitGrants) {
                if (g.permission() == Permission.LOTTERY_METRICS_VIEW) {
                    perms.add(Permission.LOTTERY_METRICS_VIEW);
                    scopes.put(Permission.LOTTERY_METRICS_VIEW, DataScope.ALL);
                }
            }
        } else if (role == User.Role.SHAREHOLDER) {
            for (PermissionGrant g : explicitGrants) {
                if (g.permission() == Permission.LOTTERY_METRICS_VIEW) {
                    perms.add(Permission.LOTTERY_METRICS_VIEW);
                    scopes.put(Permission.LOTTERY_METRICS_VIEW, DataScope.ALL);
                }
            }
        } else {
            // 组织身份与工作权限彻底解耦：合伙人、部门主管、团队长与普通员工一律从动态授权表读取
            for (PermissionGrant g : explicitGrants) {
                perms.add(g.permission());
                scopes.put(g.permission(), sanitizeScope(dept, g.dataScope()));
            }
            // 权限蕴含：财务管理蕴含财务查看与返还查看；财务查看蕴含返还查看
            if (perms.contains(Permission.FINANCE_MANAGE)) {
                DataScope fmScope = scopes.getOrDefault(Permission.FINANCE_MANAGE, DataScope.ALL);
                widenScope(perms, scopes, Permission.FINANCE_VIEW, fmScope);
                widenScope(perms, scopes, Permission.REBATE_AMOUNT_VIEW, fmScope);
            }
            if (perms.contains(Permission.FINANCE_VIEW)) {
                DataScope fvScope = scopes.getOrDefault(Permission.FINANCE_VIEW, DataScope.ALL);
                widenScope(perms, scopes, Permission.REBATE_AMOUNT_VIEW, fvScope);
            }
        }

        Set<Job> compatJobs = deriveCompatJobs(perms);
        boolean canDelegateDept = role == User.Role.DEPT_MANAGER && hasValidDepartment(dept);
        boolean canManagePerms = managementWrite || canDelegateDept;
        boolean canHandover = false; // Only available inside offboarding
        boolean canSeeLottery = role == User.Role.FOUNDER || perms.contains(Permission.LOTTERY_METRICS_VIEW);
        boolean canSeeRebate = managementRead
                || perms.contains(Permission.REBATE_AMOUNT_VIEW)
                || perms.contains(Permission.FINANCE_VIEW)
                || perms.contains(Permission.FINANCE_MANAGE);
        boolean canOnboard = managementWrite || perms.contains(Permission.HR_ONBOARDING);

        Access access = new Access(
                managementWrite,
                role == User.Role.ADMIN || role == User.Role.FOUNDER,
                Set.copyOf(compatJobs),
                managementRead,
                managementWrite,
                Set.copyOf(perms),
                Map.copyOf(scopes),
                canManagePerms,
                canDelegateDept,
                canHandover,
                canSeeLottery,
                canSeeRebate,
                canOnboard,
                role.name(),
                dept
        );
        return new Actor(id, access, role, dept);
    }

    private static void widenScope(EnumSet<Permission> perms, Map<Permission, DataScope> scopes,
                                   Permission p, DataScope scope) {
        perms.add(p);
        DataScope existing = scopes.get(p);
        if (existing == null || scopeRank(scope) > scopeRank(existing)) {
            scopes.put(p, scope);
        }
    }

    static Set<Job> deriveCompatJobs(Set<Permission> perms) {
        EnumSet<Job> jobs = EnumSet.noneOf(Job.class);
        if (perms.contains(Permission.CUSTOMER_MANAGE)
                || perms.contains(Permission.SERVICE_ITEM_MANAGE)
                || perms.contains(Permission.MALL_ORDER_VIEW)) {
            jobs.add(Job.OPERATIONS);
        }
        if (perms.contains(Permission.FINANCE_VIEW) || perms.contains(Permission.FINANCE_MANAGE)) {
            jobs.add(Job.FINANCE);
        }
        if (perms.contains(Permission.HR_ONBOARDING)) {
            jobs.add(Job.HR);
        }
        return jobs;
    }

    private static DataScope sanitizeScope(String dept, DataScope requested) {
        if (requested == DataScope.DEPARTMENT && !hasValidDepartment(dept)) {
            return DataScope.ASSIGNED;
        }
        return requested == null ? DataScope.ASSIGNED : requested;
    }

    static boolean hasValidDepartment(String dept) {
        return dept != null && !dept.isBlank() && !"待分配".equals(dept.strip());
    }

    static int scopeRank(DataScope s) {
        if (s == null) return 1;
        return switch (s) {
            case ALL -> 3;
            case DEPARTMENT -> 2;
            case ASSIGNED -> 1;
        };
    }

    // ======================== 权限元信息、预设模板与查询 ========================

    public PermissionMeta permissionMeta(Actor actor) {
        if (!actor.canManagePermissions()) throw forbidden();
        List<PermissionTemplate> templates = List.of(
                new PermissionTemplate("OPS_BASIC", "一线客户与事项经办包",
                        "维护指定/本部门客户档案、登记服务事项与查看物流订单（不含返还金额与抽奖次数）",
                        List.of(
                                new PermissionItemInput(Permission.CUSTOMER_MANAGE, DataScope.ASSIGNED),
                                new PermissionItemInput(Permission.SERVICE_ITEM_MANAGE, DataScope.ASSIGNED),
                                new PermissionItemInput(Permission.MALL_ORDER_VIEW, DataScope.ASSIGNED)
                        )),
                new PermissionTemplate("REBATE_OWNER", "返还核对负责包",
                        "具备客户/事项/订单权限并可查看返还与已省金额及订单实付金额（不含抽奖次数）",
                        List.of(
                                new PermissionItemInput(Permission.CUSTOMER_MANAGE, DataScope.DEPARTMENT),
                                new PermissionItemInput(Permission.SERVICE_ITEM_MANAGE, DataScope.DEPARTMENT),
                                new PermissionItemInput(Permission.MALL_ORDER_VIEW, DataScope.DEPARTMENT),
                                new PermissionItemInput(Permission.REBATE_AMOUNT_VIEW, DataScope.DEPARTMENT)
                        )),
                new PermissionTemplate("FINANCE_SPECIALIST", "财务营收专员包",
                        "全公司营收台账查看、手工记账、Excel 导出及返还金额查看",
                        List.of(
                                new PermissionItemInput(Permission.FINANCE_VIEW, DataScope.ALL),
                                new PermissionItemInput(Permission.FINANCE_MANAGE, DataScope.ALL),
                                new PermissionItemInput(Permission.REBATE_AMOUNT_VIEW, DataScope.ALL)
                        )),
                new PermissionTemplate("HR_SPECIALIST", "人事与入职专员包",
                        "办理入职建号（含合同 PDF）、维护员工档案与合同续签提醒",
                        List.of(
                                new PermissionItemInput(Permission.HR_ONBOARDING, DataScope.ALL)
                        ))
        );

        List<Permission> assignablePerms;
        List<DataScope> assignableScopes;
        if (actor.isFounder()) {
            assignablePerms = List.of(Permission.values());
            assignableScopes = List.of(DataScope.ALL, DataScope.DEPARTMENT, DataScope.ASSIGNED);
        } else if (actor.isAdmin()) {
            assignablePerms = Arrays.stream(Permission.values())
                    .filter(p -> p != Permission.LOTTERY_METRICS_VIEW).toList();
            assignableScopes = List.of(DataScope.ALL, DataScope.DEPARTMENT, DataScope.ASSIGNED);
        } else {
            assignablePerms = actor.access().permissions().stream()
                    .filter(p -> !MANAGER_FORBIDDEN_DELEGATIONS.contains(p))
                    .sorted(Comparator.comparingInt(Enum::ordinal))
                    .toList();
            boolean hasDeptScope = actor.access().permissions().stream()
                    .anyMatch(p -> !MANAGER_FORBIDDEN_DELEGATIONS.contains(p) && scopeRank(actor.scopeOf(p)) >= 2);
            assignableScopes = hasDeptScope
                    ? List.of(DataScope.DEPARTMENT, DataScope.ASSIGNED)
                    : List.of(DataScope.ASSIGNED);
        }

        List<Employee> manageableUsers = manageableEmployees(actor);
        return new PermissionMeta(templates, assignablePerms, assignableScopes,
                actor.managementWrite(), actor.canDelegateDepartment(), manageableUsers);
    }

    public List<Employee> manageableEmployees(Actor actor) {
        if (!actor.canManagePermissions()) return List.of();
        if (actor.isFounder()) {
            return db.sql("""
                    SELECT id, name, department FROM users
                    WHERE enabled = TRUE AND id <> ? AND role <> 'FOUNDER'
                    ORDER BY department, name, id
                    """).param(actor.id()).query(Employee.class).list();
        }
        if (actor.isAdmin()) {
            return db.sql("""
                    SELECT id, name, department FROM users
                    WHERE enabled = TRUE AND role NOT IN ('ADMIN', 'FOUNDER')
                    ORDER BY department, name, id
                    """).query(Employee.class).list();
        }
        return db.sql("""
                SELECT id, name, department FROM users
                WHERE enabled = TRUE AND department = ? AND role IN ('TEAM_LEAD', 'EMPLOYEE')
                ORDER BY name, id
                """).param(actor.department()).query(Employee.class).list();
    }

    public UserPermissionDetail userPermissions(Actor actor, String targetUserId) {
        if (!actor.canManagePermissions()) throw forbidden();
        UserIdentity target = loadUserForManagement(actor, targetUserId, false);
        List<PermissionGrant> grants = loadUserGrants(targetUserId);
        List<String> customerIds = db.sql("""
                SELECT customer_id FROM crm_customer_grants WHERE user_id = ? ORDER BY customer_id
                """).param(targetUserId).query(String.class).list();
        List<String> readOnlyCustomerIds = actor.managementWrite() ? List.of() : db.sql("""
                SELECT customer_id FROM crm_customer_grants WHERE user_id=?
                  AND (grant_source <> 'DEPT_DELEGATED' OR granted_by IS NULL OR granted_by <> ?)
                """).params(targetUserId, actor.id()).query(String.class).list();
        return new UserPermissionDetail(target.id(), target.name(), target.department(),
                target.role().name(), target.enabled(), grants, customerIds, readOnlyCustomerIds);
    }

    public List<PermissionGrant> loadUserGrants(String userId) {
        return db.sql("""
                SELECT permission, data_scope, granted_by, grant_source
                FROM crm_permission_grants
                WHERE user_id = ?
                ORDER BY permission
                """).param(userId).query((rs, row) -> new PermissionGrant(
                Permission.valueOf(rs.getString("permission")),
                DataScope.valueOf(rs.getString("data_scope")),
                rs.getString("granted_by"),
                GrantSource.valueOf(rs.getString("grant_source"))
        )).list();
    }

    // ======================== 动态权限分配与级联回收 ========================

    @Transactional
    public UserPermissionDetail savePermissions(Actor actor, String targetUserId, PermissionAssignmentInput input) {
        if (!actor.canManagePermissions()) throw forbidden();
        UserIdentity target = loadUserForManagement(actor, targetUserId, true);
        if (!target.enabled()) throw invalid("不能给已停用的成员授权");

        List<PermissionItemInput> requested = input.grants() == null ? List.of() : input.grants();
        Map<Permission, DataScope> dedup = new LinkedHashMap<>();
        for (PermissionItemInput item : requested) {
            if (item == null || item.permission() == null) continue;
            DataScope scope = item.dataScope() == null ? DataScope.ASSIGNED : item.dataScope();
            validatePermissionGrantAuthority(actor, target, item.permission(), scope);
            dedup.put(item.permission(), sanitizeScope(target.department(), scope));
        }

        // Only replace delegations made by this manager. Never relabel a global grant.
        for (PermissionGrant old : loadUserGrants(targetUserId)) {
            if ((actor.isDeptManager() && (old.grantSource() != GrantSource.DEPT_DELEGATED || !actor.id().equals(old.grantedBy())))
                    || (actor.isAdmin() && old.permission() == Permission.LOTTERY_METRICS_VIEW)) {
                dedup.remove(old.permission());
            } else {
                db.sql("DELETE FROM crm_permission_grants WHERE user_id=? AND permission=?")
                        .params(targetUserId, old.permission().name()).update();
            }
        }
        GrantSource source = actor.managementWrite() ? GrantSource.GLOBAL : GrantSource.DEPT_DELEGATED;
        for (var entry : dedup.entrySet()) {
            db.sql("""
                    INSERT INTO crm_permission_grants (user_id, permission, data_scope, granted_by, grant_source)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(targetUserId, entry.getKey().name(), entry.getValue().name(), actor.id(), source.name()).update();
        }
        updateTargetCustomerGrants(actor, target, input);

        cascadeRevokeSubordinateGrants(targetUserId);
        return userPermissions(actor, targetUserId);
    }

    /** 在同一事务内校验并保存指定用户的初始权限（用于入职建号）。 */
    public void applyInitialOnboardingPermissions(Actor actor, String targetUserId, String targetDept,
                                                  List<PermissionItemInput> initialPermissions,
                                                  Set<String> customerIds) {
        List<PermissionItemInput> list = initialPermissions == null ? List.of() : initialPermissions;
        Map<Permission, DataScope> dedup = new LinkedHashMap<>();
        for (PermissionItemInput item : list) {
            if (item == null || item.permission() == null) continue;
            DataScope scope = item.dataScope() == null ? DataScope.ASSIGNED : item.dataScope();
            if (!actor.managementWrite()) {
                // 仅持有 HR_ONBOARDING 的非管理员/非创始人建号时，只可授予基础运营权限且不得授 ALL 范围
                if (!HR_ALLOWED_INITIAL_PERMISSIONS.contains(item.permission()) || scope == DataScope.ALL) {
                    throw forbidden();
                }
            } else if (actor.isAdmin() && item.permission() == Permission.LOTTERY_METRICS_VIEW) {
                throw forbidden();
            }
            dedup.put(item.permission(), sanitizeScope(targetDept, scope));
        }

        for (var entry : dedup.entrySet()) {
            db.sql("""
                    INSERT INTO crm_permission_grants (user_id, permission, data_scope, granted_by, grant_source)
                    VALUES (?, ?, ?, ?, 'GLOBAL')
                    """).params(targetUserId, entry.getKey().name(), entry.getValue().name(), actor.id()).update();
        }
        if (customerIds != null && !customerIds.isEmpty()) {
            if (!actor.managementWrite()) {
                if (!actor.hasPermission(Permission.CUSTOMER_MANAGE)) {
                    throw forbidden();
                }
                for (String cid : customerIds) {
                    record CustMeta(String department, String tier) {}
                    CustMeta meta = db.sql("SELECT department, tier FROM crm_customers WHERE id = ?")
                            .param(cid).query((rs, r) -> new CustMeta(
                                    rs.getString("department") == null ? "" : rs.getString("department"),
                                    rs.getString("tier")
                            )).optional().orElseThrow(() -> missing("客户"));
                    if (!Objects.equals(meta.department(), targetDept)
                            || ("CONFIDENTIAL".equals(meta.tier()) && !actor.canSeeConfidential())
                            || !canAccessCustomerByScope(actor, cid, meta.department())) {
                        throw forbidden();
                    }
                }
            }
            for (String cid : customerIds) {
                db.sql("""
                        INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                        VALUES (?, ?, ?, 'GLOBAL')
                        """).params(cid, targetUserId, actor.id()).update();
            }
        }
    }

    /**
     * 级联回收：当上级收回部门主管某项权限、调离原部门、降级或停用时，
     * 自动清理或收缩该主管曾以 DEPT_DELEGATED 转授给下属的对应权限与客户授权。
     */
    private boolean hasCrmPermissionTables() {
        Integer count = db.sql("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME) = 'crm_permission_grants'")
                .query(Integer.class).single();
        return count != null && count > 0;
    }

    @Transactional
    public int cascadeRevokeSubordinateGrants(String managerId) {
        if (!hasCrmPermissionTables()) return 0;
        int removed = 0;
        UserIdentity manager = db.sql("SELECT id, name, role, department, enabled FROM users WHERE id = ?")
                .param(managerId).query((rs, row) -> new UserIdentity(
                        rs.getString("id"), rs.getString("name"),
                        User.Role.valueOf(rs.getString("role")),
                        rs.getString("department") == null ? "" : rs.getString("department"),
                        rs.getBoolean("enabled")
                )).optional().orElse(null);

        boolean stillActiveDeptManager = manager != null && manager.enabled()
                && manager.role() == User.Role.DEPT_MANAGER && hasValidDepartment(manager.department());

        if (!stillActiveDeptManager) {
            removed += db.sql("DELETE FROM crm_permission_grants WHERE granted_by = ? AND grant_source = 'DEPT_DELEGATED'")
                    .param(managerId).update();
            removed += db.sql("DELETE FROM crm_customer_grants WHERE granted_by = ? AND grant_source = 'DEPT_DELEGATED'")
                    .param(managerId).update();
            return removed;
        }

        Actor managerActor = actor(managerId);
        record DelegatedPerm(String userId, Permission permission, DataScope scope) {}
        List<DelegatedPerm> delegatedPerms = db.sql("""
                SELECT g.user_id, g.permission, g.data_scope, u.department AS sub_dept, u.role AS sub_role, u.enabled AS sub_enabled
                FROM crm_permission_grants g
                JOIN users u ON u.id = g.user_id
                WHERE g.granted_by = ? AND g.grant_source = 'DEPT_DELEGATED'
                """).param(managerId).query((rs, row) -> {
            String subDept = rs.getString("sub_dept");
            String subRole = rs.getString("sub_role");
            boolean subEnabled = rs.getBoolean("sub_enabled");
            Permission perm = Permission.valueOf(rs.getString("permission"));
            DataScope scope = DataScope.valueOf(rs.getString("data_scope"));
            boolean validSub = subEnabled && Objects.equals(subDept, manager.department())
                    && ("TEAM_LEAD".equals(subRole) || "EMPLOYEE".equals(subRole));
            if (!validSub || MANAGER_FORBIDDEN_DELEGATIONS.contains(perm) || !managerActor.hasPermission(perm)) {
                return new DelegatedPerm(rs.getString("user_id"), perm, null);
            }
            DataScope maxScope = managerActor.scopeOf(perm);
            if (scopeRank(scope) > scopeRank(maxScope)) {
                return new DelegatedPerm(rs.getString("user_id"), perm, maxScope);
            }
            return null;
        }).list();

        for (DelegatedPerm dp : delegatedPerms) {
            if (dp == null) continue;
            if (dp.scope() == null) {
                removed += db.sql("DELETE FROM crm_permission_grants WHERE user_id = ? AND permission = ?")
                        .params(dp.userId(), dp.permission().name()).update();
            } else {
                removed += db.sql("UPDATE crm_permission_grants SET data_scope = ? WHERE user_id = ? AND permission = ?")
                        .params(dp.scope().name(), dp.userId(), dp.permission().name()).update();
            }
        }

        record DelegatedCust(String customerId, String userId, String custDept, String custTier, String subDept, boolean subEnabled) {}
        List<DelegatedCust> delegatedCustomers = db.sql("""
                SELECT g.customer_id, g.user_id, c.department AS cust_dept, c.tier AS cust_tier,
                       u.department AS sub_dept, u.enabled AS sub_enabled, u.role AS recipient_role
                FROM crm_customer_grants g
                JOIN crm_customers c ON c.id = g.customer_id
                JOIN users u ON u.id = g.user_id
                WHERE g.granted_by = ? AND g.grant_source = 'DEPT_DELEGATED'
                """).param(managerId).query((rs, row) -> new DelegatedCust(
                rs.getString("customer_id"), rs.getString("user_id"),
                rs.getString("cust_dept") == null ? "" : rs.getString("cust_dept"),
                rs.getString("cust_tier"),
                rs.getString("sub_dept") == null ? "" : rs.getString("sub_dept"),
                rs.getBoolean("sub_enabled") && Set.of("TEAM_LEAD", "EMPLOYEE").contains(rs.getString("recipient_role"))
        )).list();

        for (DelegatedCust dc : delegatedCustomers) {
            boolean managerCanAccess = managerActor.hasPermission(Permission.CUSTOMER_MANAGE)
                    && (!"CONFIDENTIAL".equals(dc.custTier()) || managerActor.canSeeConfidential())
                    && canAccessCustomerByScope(managerActor, dc.customerId(), dc.custDept());
            if (!dc.subEnabled() || !Objects.equals(dc.subDept(), manager.department()) || !managerCanAccess) {
                removed += db.sql("DELETE FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?")
                        .params(dc.customerId(), dc.userId()).update();
            }
        }
        return removed;
    }

    @Transactional
    public void refreshDepartmentGrants(String userId) {
        if (!hasCrmPermissionTables()) return;
        List<String> managers = db.sql("""
                SELECT granted_by FROM crm_permission_grants WHERE user_id=? AND grant_source='DEPT_DELEGATED'
                UNION SELECT granted_by FROM crm_customer_grants WHERE user_id=? AND grant_source='DEPT_DELEGATED'
                """).params(userId, userId).query(String.class).list();
        for (String id : managers) cascadeRevokeSubordinateGrants(id);
        cascadeRevokeSubordinateGrants(userId);
    }

    /** 停用或离职时彻底清除成员个人权限及所有转授权限。 */
    @Transactional
    public int revokeAllForOffboard(String userId) {
        if (!hasCrmPermissionTables()) return 0;
        db.sql("DELETE FROM crm_permission_grants WHERE user_id = ?").param(userId).update();
        db.sql("DELETE FROM crm_customer_grants WHERE user_id = ?").param(userId).update();
        db.sql("DELETE FROM crm_customer_owners WHERE user_id = ?").param(userId).update();
        db.sql("DELETE FROM crm_roles WHERE user_id = ?").param(userId).update();
        return cascadeRevokeSubordinateGrants(userId);
    }

    // ======================== 客户授权名单管理 ========================

    public List<Employee> customerGrants(Actor actor, String customerId) {
        if (!actor.canManagePermissions() && !actor.hasPermission(Permission.CUSTOMER_MANAGE)) {
            throw forbidden();
        }
        ensureCustomerManageable(actor, customerId);
        return db.sql("""
                SELECT u.id, u.name, u.department
                FROM crm_customer_grants g
                JOIN users u ON u.id = g.user_id
                WHERE g.customer_id = ?
                ORDER BY u.department, u.name, u.id
                """).param(customerId).query(Employee.class).list();
    }

    @Transactional
    public List<Employee> saveCustomerGrants(Actor actor, String customerId, Set<String> userIds) {
        if (!actor.canManagePermissions()) throw forbidden();
        ensureCustomerManageable(actor, customerId);
        Set<String> targetUsers = userIds == null ? Set.of() : userIds;
        for (String uid : targetUsers) {
            UserIdentity u = loadUserForManagement(actor, uid, true);
            if (!u.enabled()) throw invalid("不能向已停用成员授权客户");
        }
        if (actor.managementWrite()) {
            db.sql("DELETE FROM crm_customer_grants WHERE customer_id = ?").param(customerId).update();
        } else {
            db.sql("""
                    DELETE FROM crm_customer_grants
                    WHERE customer_id = ?
                      AND grant_source='DEPT_DELEGATED' AND granted_by=?
                    """).params(customerId, actor.id()).update();
        }
        GrantSource source = actor.managementWrite() ? GrantSource.GLOBAL : GrantSource.DEPT_DELEGATED;
        for (String uid : targetUsers) {
            db.sql("""
                    INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                    SELECT ?, ?, ?, ?
                    WHERE NOT EXISTS (SELECT 1 FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?)
                    """).params(customerId, uid, actor.id(), source.name(), customerId, uid).update();
        }
        return customerGrants(actor, customerId);
    }

    // ======================== 一键权限移交 (A -> B) ========================

    @Transactional
    public HandoverResult handover(Actor actor, HandoverInput input) {
        if (!actor.canManagePermissions()) throw forbidden();
        String fromId = input.fromUserId().strip();
        String toId = input.toUserId().strip();
        if (fromId.equals(toId)) throw invalid("原经办人与接任人不能为同一账号");

        String firstLock = fromId.compareTo(toId) < 0 ? fromId : toId;
        String secondLock = fromId.compareTo(toId) < 0 ? toId : fromId;
        UserIdentity fromUser = loadUserForManagement(actor, firstLock, true);
        UserIdentity toUser = loadUserForManagement(actor, secondLock, true);
        if (firstLock.equals(toId)) {
            UserIdentity tmp = fromUser;
            fromUser = toUser;
            toUser = tmp;
        }
        if (!toUser.enabled()) throw invalid("接任人账号已停用，请选择在用账号");

        if (toUser.role() == User.Role.SHAREHOLDER || toUser.role() == User.Role.FOUNDER
                || toUser.role() == User.Role.ADMIN) throw invalid("接任人应为在岗业务成员");
        List<PermissionGrant> fromGrants = loadUserGrants(fromId).stream()
                .filter(g -> actor.managementWrite() || (g.grantSource() == GrantSource.DEPT_DELEGATED
                        && actor.id().equals(g.grantedBy()))).toList();
        Set<Permission> permsToMove = new LinkedHashSet<>();
        if (input.transferAll()) {
            for (PermissionGrant g : fromGrants) {
                if (canActorTransferPermission(actor, g.permission(), g.dataScope())) {
                    permsToMove.add(g.permission());
                }
            }
        } else if (input.permissions() != null) {
            for (Permission p : input.permissions()) {
                if (p == null) continue;
                validatePermissionGrantAuthority(actor, toUser, p, DataScope.ASSIGNED);
                if (fromGrants.stream().anyMatch(g -> g.permission() == p)) {
                    permsToMove.add(p);
                }
            }
        }

        int transferredPerms = 0;
        GrantSource source = actor.managementWrite() ? GrantSource.GLOBAL : GrantSource.DEPT_DELEGATED;
        Map<Permission, PermissionGrant> toExisting = new EnumMap<>(Permission.class);
        for (PermissionGrant g : loadUserGrants(toId)) {
            toExisting.put(g.permission(), g);
        }

        for (PermissionGrant g : fromGrants) {
            if (!permsToMove.contains(g.permission())) continue;
            DataScope scope = g.dataScope();
            if (!actor.managementWrite()) {
                DataScope actorMax = actor.scopeOf(g.permission());
                if (scopeRank(scope) > scopeRank(actorMax)) scope = actorMax;
            }
            scope = sanitizeScope(toUser.department(), scope);
            PermissionGrant existing = toExisting.get(g.permission());
            DataScope targetPrev = existing == null ? null : existing.dataScope();
            if (!actor.managementWrite() && existing != null && (existing.grantSource() != GrantSource.DEPT_DELEGATED
                    || !actor.id().equals(existing.grantedBy())) && scopeRank(targetPrev) < scopeRank(scope)) {
                continue;
            }
            DataScope mergedScope = (targetPrev != null && scopeRank(targetPrev) > scopeRank(scope)) ? targetPrev : scope;

            if (targetPrev == null) {
                db.sql("""
                        INSERT INTO crm_permission_grants (user_id, permission, data_scope, granted_by, grant_source)
                        VALUES (?, ?, ?, ?, ?)
                        """).params(toId, g.permission().name(), mergedScope.name(), actor.id(), source.name()).update();
            } else if (actor.managementWrite() || scopeRank(targetPrev) < scopeRank(scope)) {
                db.sql("""
                        UPDATE crm_permission_grants SET data_scope = ?, granted_by = ?, grant_source = ?
                        WHERE user_id = ? AND permission = ?
                        """).params(mergedScope.name(), actor.id(), source.name(), toId, g.permission().name()).update();
            }
            db.sql("DELETE FROM crm_permission_grants WHERE user_id = ? AND permission = ?")
                    .params(fromId, g.permission().name()).update();
            transferredPerms++;
        }

        List<String> fromCustomerIds = db.sql("""
                SELECT customer_id FROM crm_customer_grants WHERE user_id = ?
                AND (? OR (grant_source='DEPT_DELEGATED' AND granted_by=?)) ORDER BY customer_id
                """).params(fromId, actor.managementWrite(), actor.id()).query(String.class).list();
        Set<String> custsToMove = new LinkedHashSet<>();
        if (input.transferAll()) {
            for (String cid : fromCustomerIds) {
                if (isCustomerAccessibleForManagement(actor, cid)) custsToMove.add(cid);
            }
        } else if (input.customerIds() != null) {
            for (String cid : input.customerIds()) {
                if (cid != null && fromCustomerIds.contains(cid)) {
                    ensureCustomerManageable(actor, cid);
                    custsToMove.add(cid);
                }
            }
        }

        int transferredCustomers = 0;
        for (String cid : custsToMove) {
            db.sql("""
                    INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                    SELECT ?, ?, ?, ?
                    WHERE NOT EXISTS (SELECT 1 FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?)
                    """).params(cid, toId, actor.id(), source.name(), cid, toId).update();
            transferredCustomers += db.sql("DELETE FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?")
                    .params(cid, fromId).update();
        }

        int cascaded = cascadeRevokeSubordinateGrants(fromId);
        return new HandoverResult(transferredPerms, transferredCustomers, cascaded);
    }

    // ======================== 兼容旧版 /admin/crm/roles 接口 ========================

    public Set<Job> assignments(Actor actor, String userId) {
        actor.requireAssignments();
        Set<Permission> perms = loadUserGrants(userId).stream()
                .map(PermissionGrant::permission)
                .collect(java.util.stream.Collectors.toCollection(() -> EnumSet.noneOf(Permission.class)));
        return deriveCompatJobs(perms);
    }

    @Transactional
    public Set<Job> assign(Actor actor, String userId, Set<Job> jobs) {
        actor.requireAssignments();
        UserIdentity target = loadUserForManagement(actor, userId, true);
        if (target.role() == User.Role.ADMIN || target.role() == User.Role.FOUNDER || target.role() == User.Role.SHAREHOLDER) {
            throw invalid("管理员、创始人与股东无需通过岗位快捷分配权限");
        }
        // 解除合伙人硬编码限制：合伙人现在与员工一样走动态授权
        List<PermissionItemInput> mapped = new ArrayList<>();
        DataScope opsScope = (target.role() == User.Role.DEPT_MANAGER || target.role() == User.Role.TEAM_LEAD)
                ? sanitizeScope(target.department(), DataScope.DEPARTMENT) : DataScope.ASSIGNED;
        for (Job job : jobs) {
            switch (job) {
                case OPERATIONS -> {
                    mapped.add(new PermissionItemInput(Permission.CUSTOMER_MANAGE, opsScope));
                    mapped.add(new PermissionItemInput(Permission.SERVICE_ITEM_MANAGE, opsScope));
                    mapped.add(new PermissionItemInput(Permission.MALL_ORDER_VIEW, opsScope));
                }
                case FINANCE -> {
                    mapped.add(new PermissionItemInput(Permission.FINANCE_VIEW, DataScope.ALL));
                    mapped.add(new PermissionItemInput(Permission.FINANCE_MANAGE, DataScope.ALL));
                    mapped.add(new PermissionItemInput(Permission.REBATE_AMOUNT_VIEW, DataScope.ALL));
                }
                case HR -> mapped.add(new PermissionItemInput(Permission.HR_ONBOARDING, DataScope.ALL));
            }
        }
        savePermissions(actor, userId, new PermissionAssignmentInput(mapped, null));
        return jobs;
    }

    // ======================== 校验辅助 ========================

    private UserIdentity loadUserForManagement(Actor actor, String userId, boolean lock) {
        String sql = "SELECT id, name, role, department, enabled FROM users WHERE id = ?" + (lock ? " FOR UPDATE" : "");
        UserIdentity target = db.sql(sql).param(userId).query((rs, row) -> new UserIdentity(
                rs.getString("id"), rs.getString("name"),
                User.Role.valueOf(rs.getString("role")),
                rs.getString("department") == null ? "" : rs.getString("department"),
                rs.getBoolean("enabled")
        )).optional().orElseThrow(() -> missing("员工"));

        if (actor.isFounder()) {
            if (target.role() == User.Role.FOUNDER && !target.id().equals(actor.id())) {
                throw forbidden();
            }
            return target;
        }
        if (actor.isAdmin()) {
            if (target.role() == User.Role.ADMIN || target.role() == User.Role.FOUNDER) {
                throw invalid("管理员与创始人账号受保护，不能在此修改权限");
            }
            return target;
        }
        if (actor.isDeptManager()) {
            if (!Objects.equals(target.department(), actor.department())
                    || (target.role() != User.Role.TEAM_LEAD && target.role() != User.Role.EMPLOYEE)) {
                throw forbidden();
            }
            return target;
        }
        throw forbidden();
    }

    private void validatePermissionGrantAuthority(Actor actor, UserIdentity target, Permission p, DataScope scope) {
        if (actor.isFounder()) {
            if (target.role() == User.Role.FOUNDER) throw invalid("创始人默认拥有全部权限");
            return;
        }
        if (actor.isAdmin()) {
            if (p == Permission.LOTTERY_METRICS_VIEW) throw forbidden();
            return;
        }
        if (actor.isDeptManager()) {
            if (MANAGER_FORBIDDEN_DELEGATIONS.contains(p)) throw forbidden();
            if (!actor.hasPermission(p)) throw forbidden();
            if (scope == DataScope.ALL || scopeRank(scope) > scopeRank(actor.scopeOf(p))) {
                throw forbidden();
            }
            return;
        }
        throw forbidden();
    }

    private boolean canActorTransferPermission(Actor actor, Permission p, DataScope scope) {
        if (actor.isFounder()) return true;
        if (actor.isAdmin()) return p != Permission.LOTTERY_METRICS_VIEW;
        if (actor.isDeptManager()) {
            return !MANAGER_FORBIDDEN_DELEGATIONS.contains(p) && actor.hasPermission(p);
        }
        return false;
    }

    private void updateTargetCustomerGrants(Actor actor, UserIdentity target, PermissionAssignmentInput input) {
        Set<String> added = input.addCustomerIds() == null ? Set.of() : input.addCustomerIds();
        Set<String> removed = input.removeCustomerIds() == null ? Set.of() : input.removeCustomerIds();
        if (input.customerIds() != null) {
            // Legacy clients cannot distinguish an incomplete page from a full replacement.
            if (!added.isEmpty() || !removed.isEmpty()) throw invalid("不能混用全量与增量授权");
            added = new LinkedHashSet<>(input.customerIds());
            if (!added.containsAll(db.sql("SELECT customer_id FROM crm_customer_grants WHERE user_id=?")
                    .param(target.id()).query(String.class).list())) {
                throw invalid("客户名单不完整，请刷新页面后按客户增减授权");
            }
        }
        if (added.isEmpty() && removed.isEmpty()) return;
        if (!Collections.disjoint(added, removed)) throw invalid("同一客户不能同时增减授权");
        if (!actor.hasPermission(Permission.CUSTOMER_MANAGE)) throw forbidden();
        for (String cid : removed) {
            ensureCustomerManageable(actor, cid);
            if (actor.managementWrite()) {
                db.sql("DELETE FROM crm_customer_grants WHERE customer_id=? AND user_id=?")
                        .params(cid, target.id()).update();
            } else {
                int count = db.sql("""
                        DELETE FROM crm_customer_grants WHERE customer_id=? AND user_id=?
                        AND grant_source='DEPT_DELEGATED' AND granted_by=?
                        """).params(cid, target.id(), actor.id()).update();
                if (count == 0) throw invalid("仅能撤销自己转授的客户");
            }
        }
        GrantSource source = actor.managementWrite() ? GrantSource.GLOBAL : GrantSource.DEPT_DELEGATED;
        for (String cid : added) {
            ensureCustomerManageable(actor, cid);
            db.sql("""
                    INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                    SELECT ?, ?, ?, ? WHERE NOT EXISTS (
                    SELECT 1 FROM crm_customer_grants WHERE customer_id=? AND user_id=?)
                    """).params(cid, target.id(), actor.id(), source.name(), cid, target.id()).update();
        }
    }

    private void ensureCustomerManageable(Actor actor, String customerId) {
        if (!isCustomerAccessibleForManagement(actor, customerId)) {
            throw missing("客户");
        }
    }

    private boolean isCustomerAccessibleForManagement(Actor actor, String customerId) {
        record CustMeta(String department, String tier) {}
        CustMeta meta = db.sql("SELECT department, tier FROM crm_customers WHERE id = ?")
                .param(customerId).query((rs, r) -> new CustMeta(
                        rs.getString("department") == null ? "" : rs.getString("department"),
                        rs.getString("tier")
                )).optional().orElse(null);
        if (meta == null) return false;
        if (actor.managementWrite()) return true;
        if ("CONFIDENTIAL".equals(meta.tier()) && !actor.canSeeConfidential()) return false;
        return canAccessCustomerByScope(actor, customerId, meta.department());
    }

    private boolean canAccessCustomerByScope(Actor actor, String customerId, String custDept) {
        DataScope scope = actor.scopeOf(Permission.CUSTOMER_MANAGE);
        if (scope == DataScope.ALL) return true;
        if (scope == DataScope.DEPARTMENT && hasValidDepartment(actor.department())
                && Objects.equals(actor.department(), custDept)) {
            return true;
        }
        return db.sql("SELECT COUNT(*) FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?")
                .params(customerId, actor.id()).query(Long.class).single() > 0;
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    static ResponseStatusException missing(String resource) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, resource + "不存在或不在你的权限范围内");
    }

    static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "没有此操作的权限");
    }
}
