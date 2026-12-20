package com.pandora.server.crm;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 存量 CRM 数据幂等迁移：
 * 1. 将原 crm_customer_owners 迁入动态授权表 crm_customer_grants 并回填 crm_customers.department；
 * 2. 回填 crm_business.recorded_by / department 及 crm_revenue.source_type；
 * 3. 仅在旧版库首次升级时，将存量 crm_roles 与历史合伙人平滑迁移为显式动态授权行。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class CrmSchemaMigrationRunner implements ApplicationRunner {
    private final JdbcClient db;

    public CrmSchemaMigrationRunner(JdbcClient db) {
        this.db = db;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        migrateLegacyData();
    }

    @Transactional
    public void migrateLegacyData() {
        // Some test profiles install CRM tables after startup. Do not swallow real migration failures.
        if (db.sql("SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME)='crm_permission_grants'")
                .query(Long.class).single() == 0) return;

        boolean legacyUpgrade = db.sql("""
                SELECT pending FROM crm_migration_state WHERE migration_key='dynamic-grants-v1' FOR UPDATE
                """).query(Boolean.class).optional().orElse(false);
        if (legacyUpgrade) {
            migrateCustomerOwners();
            migrateLegacyRolesAndPartners();
            db.sql("UPDATE crm_migration_state SET pending=FALSE WHERE migration_key='dynamic-grants-v1'").update();
        }

        // 2. 回填服务事项 recorded_by 与归属部门
        db.sql("""
                UPDATE crm_business
                SET recorded_by = owner_id
                WHERE recorded_by IS NULL AND owner_id IS NOT NULL
                """).update();

        db.sql("""
                UPDATE crm_business b
                SET department = COALESCE(
                    (SELECT NULLIF(u.department, '') FROM users u WHERE u.id = COALESCE(b.recorded_by, b.owner_id)),
                    (SELECT NULLIF(c.department, '') FROM crm_customers c WHERE c.id = b.customer_id),
                    ''
                )
                WHERE b.department IS NULL OR b.department = ''
                """).update();

        // 3. 回填营收 source_type
        db.sql("""
                UPDATE crm_revenue r
                SET source_type = 'MALL_ORDER'
                WHERE (r.source_type IS NULL OR r.source_type = 'SERVICE_ITEM')
                  AND EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.revenue_id = r.id)
                """).update();

        db.sql("""
                UPDATE crm_revenue SET status='REVIEW'
                WHERE source_type='MALL_ORDER' AND status <> 'REVIEW'
                  AND EXISTS (SELECT 1 FROM crm_store_order_details d
                              WHERE d.business_id=crm_revenue.business_id AND d.payment_status_raw='部分退款')
                """).update();

    }

    private void migrateCustomerOwners() {
        db.sql("""
                UPDATE crm_customers c
                SET department = (
                    SELECT COALESCE(NULLIF(u.department, ''), '')
                    FROM crm_customer_owners o
                    JOIN users u ON u.id = o.user_id
                    WHERE o.customer_id = c.id
                )
                WHERE (c.department IS NULL OR c.department = '')
                  AND EXISTS (SELECT 1 FROM crm_customer_owners o2 WHERE o2.customer_id = c.id)
                """).update();

        db.sql("""
                INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                SELECT o.customer_id, o.user_id, 'migration', 'GLOBAL'
                FROM crm_customer_owners o JOIN users u ON u.id=o.user_id AND u.enabled=TRUE
                WHERE NOT EXISTS (
                    SELECT 1 FROM crm_customer_grants g
                    WHERE g.customer_id = o.customer_id AND g.user_id = o.user_id
                )
                """).update();
    }

    private void migrateLegacyRolesAndPartners() {
        record LegacyRole(String userId, String role, String userRole) {}
        var rows = db.sql("""
                SELECT r.user_id, r.role, u.role AS user_role
                FROM crm_roles r
                JOIN users u ON u.id = r.user_id AND u.enabled=TRUE
                """).query((rs, i) -> new LegacyRole(
                rs.getString("user_id"),
                rs.getString("role"),
                rs.getString("user_role")
        )).list();

        for (LegacyRole r : rows) {
            boolean deptScope = "DEPT_MANAGER".equals(r.userRole()) || "TEAM_LEAD".equals(r.userRole());
            switch (r.role()) {
                case "OPERATIONS" -> {
                    String scope = deptScope ? "DEPARTMENT" : "ASSIGNED";
                    grantIfAbsent(r.userId(), "CUSTOMER_MANAGE", scope);
                    grantIfAbsent(r.userId(), "SERVICE_ITEM_MANAGE", scope);
                    grantIfAbsent(r.userId(), "MALL_ORDER_VIEW", scope);
                }
                case "FINANCE" -> {
                    grantIfAbsent(r.userId(), "FINANCE_VIEW", "ALL");
                    grantIfAbsent(r.userId(), "FINANCE_MANAGE", "ALL");
                    grantIfAbsent(r.userId(), "REBATE_AMOUNT_VIEW", "ALL");
                }
                case "HR" -> grantIfAbsent(r.userId(), "HR_ONBOARDING", "ALL");
                default -> {}
            }
        }

        record PartnerUser(String id, String role) {}
        var partners = db.sql("""
                SELECT id, role FROM users
                WHERE enabled=TRUE AND role IN ('OPERATIONS_PARTNER', 'RESOURCE_PARTNER')
                """).query((rs, i) -> new PartnerUser(rs.getString("id"), rs.getString("role"))).list();
        for (PartnerUser p : partners) {
            if ("OPERATIONS_PARTNER".equals(p.role())) {
                grantIfAbsent(p.id(), "CUSTOMER_MANAGE", "ALL");
                grantIfAbsent(p.id(), "SERVICE_ITEM_MANAGE", "ALL");
                grantIfAbsent(p.id(), "MALL_ORDER_VIEW", "ALL");
            } else {
                grantIfAbsent(p.id(), "CUSTOMER_MANAGE", "ASSIGNED");
                grantIfAbsent(p.id(), "SERVICE_ITEM_MANAGE", "ASSIGNED");
                grantIfAbsent(p.id(), "MALL_ORDER_VIEW", "ASSIGNED");
                grantIfAbsent(p.id(), "REBATE_AMOUNT_VIEW", "ASSIGNED");
                grantIfAbsent(p.id(), "FINANCE_VIEW", "ASSIGNED");
            }
        }
    }

    private void grantIfAbsent(String userId, String permission, String scope) {
        db.sql("""
                INSERT INTO crm_permission_grants (user_id, permission, data_scope, granted_by, grant_source)
                SELECT ?, ?, ?, 'migration', 'GLOBAL'
                WHERE NOT EXISTS (
                    SELECT 1 FROM crm_permission_grants WHERE user_id = ? AND permission = ?
                )
                """).params(userId, permission, scope, userId, permission).update();
    }
}
