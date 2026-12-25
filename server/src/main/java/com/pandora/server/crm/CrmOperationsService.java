package com.pandora.server.crm;

import com.pandora.server.model.User;
import com.pandora.server.service.NotificationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;

@Service
public class CrmOperationsService {
    private static final ZoneId COMPANY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MEMBERSHIP_REMINDER_DAYS = 30;
    private static final List<BusinessKind> SERVICE_ITEM_KINDS = List.of(
            BusinessKind.TICKETING, BusinessKind.PRIVATE_BANQUET, BusinessKind.BUSINESS_VISIT,
            BusinessKind.SALON, BusinessKind.MEMBER_SERVICE, BusinessKind.OTHER
    );

    private static final String CUSTOMER_COLUMNS = """
            SELECT c.id, c.name, c.type, c.tier, c.department, c.phone, c.company, c.notes,
                   (SELECT g.user_id FROM crm_customer_grants g WHERE g.customer_id = c.id ORDER BY g.granted_at, g.user_id LIMIT 1) AS owner_id,
                   (SELECT u2.name FROM crm_customer_grants g2 JOIN users u2 ON u2.id = g2.user_id
                    WHERE g2.customer_id = c.id ORDER BY g2.granted_at, g2.user_id LIMIT 1) AS owner_name,
                   CASE WHEN EXISTS (
                       SELECT 1 FROM crm_memberships m
                       WHERE m.customer_id = c.id AND m.active = TRUE
                         AND m.ends_on BETWEEN :today AND :expiryCutoff
                   ) THEN TRUE ELSE FALSE END AS has_expiring_membership
            FROM crm_customers c
            """;

    private static final String BUSINESS_COLUMNS = """
            SELECT b.id, b.customer_id, c.name AS customer_name, b.kind, b.title, b.business_date,
                   b.status, COALESCE(b.recorded_by, b.owner_id) AS owner_id,
                   u.name AS owner_name, b.notes, b.department,
                   COALESCE(b.recorded_by, b.owner_id) AS recorded_by,
                   u.name AS recorded_by_name,
                   CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.business_id = b.id)
                        THEN TRUE ELSE FALSE END AS imported
            FROM crm_business b
            LEFT JOIN crm_customers c ON c.id = b.customer_id
            LEFT JOIN users u ON u.id = COALESCE(b.recorded_by, b.owner_id)
            """;

    /**
     * 客户可见性（完全基于负责部门 + 动态权限范围 + 机密显式授权，彻底移除固定单一负责人）：
     * - ALL: 全公司客户
     * - DEPARTMENT: c.department = :dept（非空非待分配）或明确获授 crm_customer_grants
     * - ASSIGNED: 仅明确获授 crm_customer_grants
     * - CONFIDENTIAL 级客户额外要求 :canSeeConfidential = TRUE
     */
    static final String CUSTOMER_ACCESS_COND = """
            ((:custScope = 'ALL'
              OR (:custScope = 'DEPARTMENT' AND c.department = :dept AND :dept <> '' AND :dept <> '待分配')
              OR EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = c.id AND cg.user_id = :actor))
             AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL'))
            """;

    private static final String CUSTOMER_PII_VISIBLE_COND = """
            (:hasCustomerPerm = TRUE AND EXISTS (
                SELECT 1 FROM crm_customers c_ent
                WHERE c_ent.id = b.customer_id
                  AND (:canSeeConfidential = TRUE OR c_ent.tier <> 'CONFIDENTIAL')
                  AND (:custScope = 'ALL'
                       OR (:custScope = 'DEPARTMENT' AND c_ent.department = :dept AND :dept <> '' AND :dept <> '待分配')
                       OR EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = c_ent.id AND cg.user_id = :actor))
            ))
            """;

    private static final String CONFIDENTIAL_BUSINESS_GUARD = """
            (b.customer_id IS NULL OR :canSeeConfidential = TRUE OR NOT EXISTS (
                SELECT 1 FROM crm_customers c_conf WHERE c_conf.id = b.customer_id AND c_conf.tier = 'CONFIDENTIAL'
            ))
            """;

    private static final String SERVICE_ITEM_SCOPE = """
            (b.kind <> 'MALL_ORDER' AND :hasServicePerm = TRUE AND """ + " " + CONFIDENTIAL_BUSINESS_GUARD + " AND (" + """
                :itemScope = 'ALL'
                OR (:itemScope = 'DEPARTMENT' AND b.department = :dept AND :dept <> '' AND :dept <> '待分配')
                OR COALESCE(b.recorded_by, b.owner_id) = :actor
                OR EXISTS (SELECT 1 FROM crm_item_successors r WHERE r.business_id=b.id AND r.user_id=:actor)
                OR EXISTS (SELECT 1 FROM crm_participants p WHERE p.business_id = b.id AND p.user_id = :actor)
                OR (b.customer_id IS NOT NULL AND """ + " " + CUSTOMER_PII_VISIBLE_COND + ")" + """
            ))
            """;

    private static final String MALL_ORDER_SCOPE = """
            (b.kind = 'MALL_ORDER' AND :hasMallPerm = TRUE AND """ + " " + CONFIDENTIAL_BUSINESS_GUARD + " AND (" + """
                :orderScope = 'ALL'
                OR (b.customer_id IS NOT NULL AND EXISTS (
                    SELECT 1 FROM crm_customers c_ord
                    WHERE c_ord.id = b.customer_id
                      AND (:canSeeConfidential = TRUE OR c_ord.tier <> 'CONFIDENTIAL')
                      AND ((:orderScope = 'DEPARTMENT' AND c_ord.department = :dept AND :dept <> '' AND :dept <> '待分配')
                           OR EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = c_ord.id AND cg.user_id = :actor))
                ))
            ))
            """;

    private static final String LEGACY_BUSINESS_SCOPE = "(" + SERVICE_ITEM_SCOPE + " OR " + MALL_ORDER_SCOPE + ")";

    private final JdbcClient db;
    private final NotificationService notifications;

    public CrmOperationsService(JdbcClient db) {
        this(db, null);
    }

    @Autowired
    public CrmOperationsService(JdbcClient db, NotificationService notifications) {
        this.db = db;
        this.notifications = notifications;
    }

    private String customerScope(Actor actor) {
        if (actor.managementRead() || actor.managementWrite()) return "ALL";
        return actor.scopeOf(Permission.CUSTOMER_MANAGE).name();
    }

    private String serviceItemScope(Actor actor) {
        if (actor.managementRead() || actor.managementWrite()) return "ALL";
        return actor.scopeOf(Permission.SERVICE_ITEM_MANAGE).name();
    }

    private String mallOrderScope(Actor actor) {
        if (actor.managementRead() || actor.managementWrite()) return "ALL";
        return actor.scopeOf(Permission.MALL_ORDER_VIEW).name();
    }

    private String memberMetricsScope(Actor actor) {
        if (actor.managementRead() || actor.managementWrite()) return "ALL";
        if (actor.hasPermission(Permission.CUSTOMER_MANAGE)) return actor.scopeOf(Permission.CUSTOMER_MANAGE).name();
        return actor.scopeOf(Permission.MALL_ORDER_VIEW).name();
    }

    private static String scopeParam(DataScope scope) {
        return scope == null ? "NONE" : scope.name();
    }

    private static String customerFieldScopeSql(String custAlias, String scopeParam) {
        return "(:" + scopeParam + " = 'ALL'"
                + " OR (:" + scopeParam + " = 'DEPARTMENT' AND " + custAlias + ".department = :dept AND :dept <> '' AND :dept <> '待分配')"
                + " OR (:" + scopeParam + " IN ('DEPARTMENT', 'ASSIGNED') AND EXISTS (SELECT 1 FROM crm_customer_grants cg_f"
                + " WHERE cg_f.customer_id = " + custAlias + ".id AND cg_f.user_id = :actor)))";
    }

    private static String businessFieldScopeSql(String bizAlias, String custAlias, String scopeParam) {
        return "(:" + scopeParam + " = 'ALL'"
                + " OR (" + bizAlias + ".customer_id IS NULL AND :" + scopeParam + " = 'DEPARTMENT'"
                + " AND " + bizAlias + ".department = :dept AND :dept <> '' AND :dept <> '待分配')"
                + " OR (" + bizAlias + ".customer_id IS NOT NULL AND (:canSeeConfidential = TRUE OR " + custAlias + ".tier <> 'CONFIDENTIAL')"
                + " AND " + customerFieldScopeSql(custAlias, scopeParam) + "))";
    }

    private boolean scopeCoversCustomer(Actor actor, DataScope scope, String customerId) {
        if (scope == null || customerId == null) return false;
        if (scope == DataScope.ALL) return true;
        return db.sql("""
                SELECT COUNT(*) FROM crm_customers c
                WHERE c.id = :id AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL')
                  AND ((:scope = 'DEPARTMENT' AND c.department = :dept AND :dept <> '' AND :dept <> '待分配')
                       OR EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = c.id AND cg.user_id = :actor))
                """)
                .param("id", customerId)
                .param("scope", scope.name())
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .query(Long.class).single() > 0;
    }

    private boolean rebateVisibleForBusiness(Actor actor, Business business) {
        DataScope scope = actor.rebateScope();
        if (scope == null) return false;
        if (scope == DataScope.ALL) return true;
        if (business.customerId() != null) {
            return scopeCoversCustomer(actor, scope, business.customerId());
        }
        if (scope == DataScope.DEPARTMENT && hasValidDepartment(actor.department())
                && Objects.equals(actor.department(), business.department())) {
            return true;
        }
        return business.kind() != BusinessKind.MALL_ORDER && Objects.equals(actor.id(),
                business.recordedBy() != null ? business.recordedBy() : business.ownerId());
    }

    // ======================== Web 端脱敏摘要与概览 ========================

    public List<CustomerSummary> customerSummaries(Actor actor) {
        actor.requireRead(Permission.CUSTOMER_MANAGE);
        return db.sql("""
                SELECT c.id, c.type, c.department, c.tier,
                       CASE WHEN c.department <> '' OR EXISTS (SELECT 1 FROM crm_customer_grants g WHERE g.customer_id = c.id)
                            THEN TRUE ELSE FALSE END AS assigned
                FROM crm_customers c
                WHERE """ + " " + CUSTOMER_ACCESS_COND + " ORDER BY c.id")
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .query(this::mapCustomerSummary).list();
    }

    public PageResult<CustomerSummary> customerSummariesPage(Actor actor, int page, int size,
                                                             String keyword, CustomerType type) {
        return customerSummariesPage(actor, page, size, keyword, type, null);
    }

    public PageResult<CustomerSummary> customerSummariesPage(Actor actor, int page, int size,
                                                             String keyword, CustomerType type, String department) {
        actor.requireRead(Permission.CUSTOMER_MANAGE);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        String deptFilter = text(department);
        StringBuilder where = new StringBuilder(" WHERE ").append(CUSTOMER_ACCESS_COND);
        if (type != null) where.append(" AND c.type = :type");
        if (!deptFilter.isEmpty()) where.append(" AND c.department = :deptFilter");
        if (!kw.isEmpty()) where.append(" AND (LOWER(c.id) LIKE :kw OR LOWER(c.department) LIKE :kw)");
        String from = " FROM crm_customers c " + where;
        var countSpec = db.sql("SELECT COUNT(*) " + from)
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
        var listSpec = db.sql("""
                SELECT c.id, c.type, c.department, c.tier,
                       CASE WHEN c.department <> '' OR EXISTS (SELECT 1 FROM crm_customer_grants g WHERE g.customer_id = c.id)
                            THEN TRUE ELSE FALSE END AS assigned
                """ + from + " ORDER BY c.id LIMIT :limit OFFSET :offset")
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .param("limit", s)
                .param("offset", (p - 1) * s);
        if (type != null) { countSpec = countSpec.param("type", type.name()); listSpec = listSpec.param("type", type.name()); }
        if (!deptFilter.isEmpty()) { countSpec = countSpec.param("deptFilter", deptFilter); listSpec = listSpec.param("deptFilter", deptFilter); }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<CustomerSummary> items = listSpec.query(this::mapCustomerSummary).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    private CustomerSummary mapCustomerSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new CustomerSummary(
                rs.getString("id"),
                CustomerType.valueOf(rs.getString("type")),
                rs.getBoolean("assigned"),
                rs.getString("department") == null ? "" : rs.getString("department"),
                CustomerTier.valueOf(rs.getString("tier"))
        );
    }

    /** Web 脱敏服务事项分页（严格排除 MALL_ORDER，绝不含客户姓名/手机号）。 */
    public PageResult<BusinessSummary> serviceItemSummariesPage(Actor actor, int page, int size, String keyword,
                                                                BusinessKind kind, BusinessStatus status,
                                                                LocalDate from, LocalDate to, String department) {
        actor.requireRead(Permission.SERVICE_ITEM_MANAGE);
        if (from != null && to != null) dates(from, to);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        String deptFilter = text(department);
        StringBuilder where = new StringBuilder(" WHERE ").append(SERVICE_ITEM_SCOPE);
        if (kind != null) where.append(" AND b.kind = :kind");
        if (status != null) where.append(" AND b.status = :status");
        if (from != null) where.append(" AND b.business_date >= :from");
        if (to != null) where.append(" AND b.business_date <= :to");
        if (!deptFilter.isEmpty()) where.append(" AND b.department = :deptFilter");
        if (!kw.isEmpty()) {
            where.append(" AND (LOWER(b.id) LIKE :kw OR LOWER(COALESCE(b.customer_id, '')) LIKE :kw OR LOWER(b.department) LIKE :kw)");
        }
        String baseFrom = " FROM crm_business b " + where;
        var countSpec = bindServiceScope(db.sql("SELECT COUNT(*) " + baseFrom), actor);
        var listSpec = bindServiceScope(db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status, b.department,
                       NULL AS order_no, NULL AS trade_no, NULL AS express_company, NULL AS tracking_no, NULL AS product_info,
                       NULL AS order_amount, NULL AS paid_amount, NULL AS order_status_raw, NULL AS payment_status_raw, NULL AS ordered_at
                """ + baseFrom + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset"), actor)
                .param("limit", s).param("offset", (p - 1) * s);
        if (kind != null) { countSpec = countSpec.param("kind", kind.name()); listSpec = listSpec.param("kind", kind.name()); }
        if (status != null) { countSpec = countSpec.param("status", status.name()); listSpec = listSpec.param("status", status.name()); }
        if (from != null) { countSpec = countSpec.param("from", from); listSpec = listSpec.param("from", from); }
        if (to != null) { countSpec = countSpec.param("to", to); listSpec = listSpec.param("to", to); }
        if (!deptFilter.isEmpty()) { countSpec = countSpec.param("deptFilter", deptFilter); listSpec = listSpec.param("deptFilter", deptFilter); }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        boolean seeRebate = actor.canSeeRebateAmount();
        List<BusinessSummary> items = listSpec.query((rs, row) -> mapBusinessSummary(rs, seeRebate)).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    /** Web 脱敏商城订单分页（仅含 MALL_ORDER，金额字段按 REBATE_AMOUNT_VIEW / FINANCE_* 裁剪）。 */
    public PageResult<BusinessSummary> mallOrderSummariesPage(Actor actor, int page, int size, String keyword,
                                                              BusinessStatus status, LocalDate from, LocalDate to) {
        actor.requireRead(Permission.MALL_ORDER_VIEW);
        if (from != null && to != null) dates(from, to);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE ").append(MALL_ORDER_SCOPE);
        if (status != null) where.append(" AND b.status = :status");
        if (from != null) where.append(" AND b.business_date >= :from");
        if (to != null) where.append(" AND b.business_date <= :to");
        if (!kw.isEmpty()) {
            where.append(" " + """
                     AND (LOWER(b.id) LIKE :kw OR LOWER(COALESCE(b.customer_id, '')) LIKE :kw
                          OR LOWER(COALESCE(d.order_no, '')) LIKE :kw OR LOWER(COALESCE(d.trade_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.tracking_no, '')) LIKE :kw OR LOWER(COALESCE(d.product_info, '')) LIKE :kw)""");
        }
        String baseFrom = " FROM crm_business b LEFT JOIN crm_store_order_details d ON d.business_id = b.id LEFT JOIN crm_customers c_field ON c_field.id = b.customer_id " + where;
        var countSpec = bindMallScope(db.sql("SELECT COUNT(*) " + baseFrom), actor);
        var listSpec = bindMallScope(db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status, b.department,
                       d.order_no, d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount, d.order_status_raw, d.payment_status_raw, d.ordered_at,
                       CASE WHEN """ + " " + businessFieldScopeSql("b", "c_field", "rebateScope") + " THEN TRUE ELSE FALSE END AS can_see_rebate\n"
                + baseFrom + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset"), actor)
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .param("limit", s).param("offset", (p - 1) * s);
        if (status != null) { countSpec = countSpec.param("status", status.name()); listSpec = listSpec.param("status", status.name()); }
        if (from != null) { countSpec = countSpec.param("from", from); listSpec = listSpec.param("from", from); }
        if (to != null) { countSpec = countSpec.param("to", to); listSpec = listSpec.param("to", to); }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<BusinessSummary> items = listSpec.query((rs, row) -> mapBusinessSummary(rs, rs.getBoolean("can_see_rebate"))).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    /** 兼容旧版 /crm/summary/business 接口。 */
    public List<BusinessSummary> businessSummaries(Actor actor) {
        actor.requireReadAny(Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW, Permission.CUSTOMER_MANAGE);
        return bindAllBizScope(db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status, b.department,
                       d.order_no, d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount, d.order_status_raw, d.payment_status_raw, d.ordered_at,
                       CASE WHEN """ + " " + businessFieldScopeSql("b", "c_field", "rebateScope") + """
                        THEN TRUE ELSE FALSE END AS can_see_rebate
                FROM crm_business b
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                LEFT JOIN crm_customers c_field ON c_field.id = b.customer_id
                WHERE """ + " " + LEGACY_BUSINESS_SCOPE + " ORDER BY b.business_date DESC, b.id"), actor)
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .query((rs, row) -> mapBusinessSummary(rs, rs.getBoolean("can_see_rebate"))).list();
    }

    public PageResult<BusinessSummary> businessSummariesPage(Actor actor, int page, int size, String keyword,
                                                             BusinessKind kind, BusinessStatus status,
                                                             LocalDate from, LocalDate to) {
        actor.requireReadAny(Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW, Permission.CUSTOMER_MANAGE);
        if (kind == BusinessKind.MALL_ORDER) {
            return mallOrderSummariesPage(actor, page, size, keyword, status, from, to);
        }
        if (from != null && to != null) dates(from, to);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE ").append(LEGACY_BUSINESS_SCOPE);
        if (kind != null) where.append(" AND b.kind = :kind");
        if (status != null) where.append(" AND b.status = :status");
        if (from != null) where.append(" AND b.business_date >= :from");
        if (to != null) where.append(" AND b.business_date <= :to");
        if (!kw.isEmpty()) {
            where.append(" " + """
                     AND (LOWER(b.id) LIKE :kw OR LOWER(COALESCE(b.customer_id, '')) LIKE :kw
                          OR LOWER(COALESCE(d.order_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.trade_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.tracking_no, '')) LIKE :kw)""");
        }
        String baseFrom = " FROM crm_business b LEFT JOIN crm_store_order_details d ON d.business_id = b.id LEFT JOIN crm_customers c_field ON c_field.id = b.customer_id " + where;
        var countSpec = bindAllBizScope(db.sql("SELECT COUNT(*) " + baseFrom), actor);
        var listSpec = bindAllBizScope(db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status, b.department,
                       d.order_no, d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount, d.order_status_raw, d.payment_status_raw, d.ordered_at,
                       CASE WHEN """ + " " + businessFieldScopeSql("b", "c_field", "rebateScope") + " THEN TRUE ELSE FALSE END AS can_see_rebate\n"
                + baseFrom + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset"), actor)
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .param("limit", s).param("offset", (p - 1) * s);
        if (kind != null) { countSpec = countSpec.param("kind", kind.name()); listSpec = listSpec.param("kind", kind.name()); }
        if (status != null) { countSpec = countSpec.param("status", status.name()); listSpec = listSpec.param("status", status.name()); }
        if (from != null) { countSpec = countSpec.param("from", from); listSpec = listSpec.param("from", from); }
        if (to != null) { countSpec = countSpec.param("to", to); listSpec = listSpec.param("to", to); }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<BusinessSummary> items = listSpec.query((rs, row) -> mapBusinessSummary(rs, rs.getBoolean("can_see_rebate"))).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    private BusinessSummary mapBusinessSummary(java.sql.ResultSet rs, boolean seeRebate) throws java.sql.SQLException {
        String id = rs.getString("id");
        String orderNo = rs.getString("order_no");
        StoreOrderMaskedDetail masked = orderNo == null ? null : new StoreOrderMaskedDetail(
                id, orderNo, rs.getString("trade_no"), rs.getString("express_company"),
                rs.getString("tracking_no"), rs.getString("product_info"),
                seeRebate ? rs.getBigDecimal("order_amount") : null,
                seeRebate ? rs.getBigDecimal("paid_amount") : null,
                rs.getString("order_status_raw"),
                seeRebate ? rs.getString("payment_status_raw") : null,
                toLocalDateTime(rs.getTimestamp("ordered_at"))
        );
        return new BusinessSummary(id, rs.getString("customer_id"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getObject("business_date", LocalDate.class),
                BusinessStatus.valueOf(rs.getString("status")),
                masked,
                rs.getString("department") == null ? "" : rs.getString("department"));
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    /** 6 类服务事项开展概览（排除 MALL_ORDER）。 */
    public List<BusinessOverviewItem> serviceItemOverview(Actor actor) {
        actor.requireRead(Permission.SERVICE_ITEM_MANAGE);
        Map<BusinessKind, BusinessOverviewItem> map = new LinkedHashMap<>();
        for (BusinessKind kind : SERVICE_ITEM_KINDS) {
            map.put(kind, new BusinessOverviewItem(kind, 0, 0, 0, 0, 0));
        }
        List<BusinessOverviewItem> rows = bindServiceScope(db.sql("""
                SELECT b.kind,
                       COUNT(*) AS total,
                       SUM(CASE WHEN b.status = 'PLANNED' THEN 1 ELSE 0 END) AS planned,
                       SUM(CASE WHEN b.status = 'IN_PROGRESS' THEN 1 ELSE 0 END) AS in_progress,
                       SUM(CASE WHEN b.status = 'COMPLETED' THEN 1 ELSE 0 END) AS completed,
                       SUM(CASE WHEN b.status = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled
                FROM crm_business b
                WHERE """ + " " + SERVICE_ITEM_SCOPE + " GROUP BY b.kind"), actor)
                .query(BusinessOverviewItem.class).list();
        for (BusinessOverviewItem item : rows) {
            if (map.containsKey(item.kind())) {
                map.put(item.kind(), item);
            }
        }
        return List.copyOf(map.values());
    }

    /** 兼容旧版 /overview/business 接口。 */
    public List<BusinessOverviewItem> businessOverview(Actor actor) {
        return serviceItemOverview(actor);
    }

    /**
     * Web 端创始人（及显式获权者）脱敏「会员活动与返还概览」：
     * 严格遵循四层字段裁剪且零 PII（不返回姓名、手机号、收货人或地址）。
     */
    public MemberMetricsOverview memberMetricsOverview(Actor actor, int page, int size, String keyword, String department) {
        boolean seeLottery = actor.canSeeLotteryMetrics();
        boolean seeRebate = actor.canSeeRebateAmount();
        if (!seeLottery && !seeRebate) throw forbidden();
        if (!actor.managementRead() && !actor.hasPermission(Permission.CUSTOMER_MANAGE)
                && !actor.hasPermission(Permission.MALL_ORDER_VIEW)) {
            throw forbidden();
        }
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        String deptFilter = text(department);

        StringBuilder where = new StringBuilder(" WHERE m.kind = 'MALL' AND ").append(CUSTOMER_ACCESS_COND);
        if (!deptFilter.isEmpty()) where.append(" AND c.department = :deptFilter");
        if (!kw.isEmpty()) where.append(" AND (LOWER(c.id) LIKE :kw OR LOWER(m.tier) LIKE :kw OR LOWER(c.department) LIKE :kw)");

        String lotteryCond = "((:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL') AND " + customerFieldScopeSql("c", "lotteryScope") + ")";
        String rebateCond = "((:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL') AND " + customerFieldScopeSql("c", "rebateScope") + ")";
        String baseJoin = " FROM crm_memberships m JOIN crm_customers c ON c.id = m.customer_id " + where;
        var aggSpec = db.sql("""
                SELECT COUNT(*) AS cnt,
                       COALESCE(SUM(CASE WHEN %s THEN m.activity_count ELSE 0 END), 0) AS total_act,
                       COALESCE(SUM(CASE WHEN %s THEN m.missed_prize_count ELSE 0 END), 0) AS total_missed,
                       COALESCE(SUM(CASE WHEN %s THEN m.saved_amount ELSE 0.00 END), 0.00) AS total_saved
                """.formatted(lotteryCond, lotteryCond, rebateCond) + baseJoin)
                .param("custScope", memberMetricsScope(actor))
                .param("lotteryScope", scopeParam(actor.lotteryScope()))
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
        var listSpec = db.sql("""
                SELECT c.id AS customer_id, c.type AS customer_type, c.department, c.tier AS customer_tier,
                       m.tier AS membership_tier, m.ends_on, m.active,
                       m.activity_count, m.missed_prize_count, m.saved_amount,
                       CASE WHEN %s THEN TRUE ELSE FALSE END AS can_see_lottery,
                       CASE WHEN %s THEN TRUE ELSE FALSE END AS can_see_rebate
                """.formatted(lotteryCond, rebateCond) + baseJoin
                + " ORDER BY CASE WHEN " + lotteryCond + " THEN m.activity_count ELSE -1 END DESC,"
                + " CASE WHEN " + rebateCond + " THEN m.saved_amount ELSE -1 END DESC, c.id LIMIT :limit OFFSET :offset")
                .param("custScope", memberMetricsScope(actor))
                .param("lotteryScope", scopeParam(actor.lotteryScope()))
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .param("limit", s).param("offset", (p - 1) * s);
        if (!deptFilter.isEmpty()) { aggSpec = aggSpec.param("deptFilter", deptFilter); listSpec = listSpec.param("deptFilter", deptFilter); }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            aggSpec = aggSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }

        record Agg(long count, long act, long missed, BigDecimal saved) {}
        Agg agg = aggSpec.query((rs, row) -> new Agg(
                rs.getLong("cnt"), rs.getLong("total_act"), rs.getLong("total_missed"), rs.getBigDecimal("total_saved")
        )).single();

        List<MemberMetricItem> items = listSpec.query((rs, row) -> {
            boolean rowLottery = rs.getBoolean("can_see_lottery");
            boolean rowRebate = rs.getBoolean("can_see_rebate");
            return new MemberMetricItem(
                    rs.getString("customer_id"),
                    CustomerType.valueOf(rs.getString("customer_type")),
                    rs.getString("department") == null ? "" : rs.getString("department"),
                    CustomerTier.valueOf(rs.getString("customer_tier")),
                    rs.getString("membership_tier"),
                    rs.getObject("ends_on", LocalDate.class),
                    rs.getBoolean("active"),
                    rowLottery ? rs.getInt("activity_count") : null,
                    rowLottery ? rs.getInt("missed_prize_count") : null,
                    rowRebate ? rs.getBigDecimal("saved_amount") : null
            );
        }).list();

        PageResult<MemberMetricItem> pageRes = new PageResult<>(items, agg.count(), p, s, (int) Math.max(1, (agg.count() + s - 1) / s));
        return new MemberMetricsOverview(
                agg.count(),
                seeLottery ? agg.act() : null,
                seeLottery ? agg.missed() : null,
                seeRebate ? agg.saved() : null,
                pageRes
        );
    }

    // ======================== 员工事项参与 ========================

    public List<StaffParticipation> participation(Actor actor) {
        return participation(actor, null, null);
    }

    public List<StaffParticipation> participation(Actor actor, LocalDate from, LocalDate to) {
        if (from != null && to != null) dates(from, to);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id AS business_id, b.kind, b.status, b.business_date,
                       CASE WHEN COALESCE(b.recorded_by, b.owner_id)=:actor THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:actor
                WHERE b.kind <> 'MALL_ORDER' AND (COALESCE(b.recorded_by, b.owner_id)=:actor OR p.user_id=:actor)
                """);
        if (from != null) sql.append(" AND b.business_date >= :from");
        if (to != null) sql.append(" AND b.business_date <= :to");
        sql.append(" ORDER BY b.business_date DESC, b.id");
        var spec = db.sql(sql.toString()).param("actor", actor.id());
        if (from != null) spec = spec.param("from", from);
        if (to != null) spec = spec.param("to", to);
        return spec.query(StaffParticipation.class).list();
    }

    public List<AppParticipation> appParticipation(Actor actor, LocalDate from, LocalDate to) {
        if (from != null && to != null) dates(from, to);
        boolean canOpenCrm = actor.managementWrite() || actor.hasPermission(Permission.SERVICE_ITEM_MANAGE);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.kind, b.status, b.business_date, b.title,
                       CASE WHEN COALESCE(b.recorded_by, b.owner_id)=:actor THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:actor
                WHERE b.kind <> 'MALL_ORDER' AND (COALESCE(b.recorded_by, b.owner_id)=:actor OR p.user_id=:actor)
                """);
        if (from != null) sql.append(" AND b.business_date >= :from");
        if (to != null) sql.append(" AND b.business_date <= :to");
        sql.append(" ORDER BY b.business_date DESC, b.id");
        var spec = db.sql(sql.toString()).param("actor", actor.id());
        if (from != null) spec = spec.param("from", from);
        if (to != null) spec = spec.param("to", to);
        return spec.query((rs, row) -> {
            String bizId = rs.getString("id");
            return new AppParticipation(
                    bizId,
                    itemNumber(bizId),
                    BusinessKind.valueOf(rs.getString("kind")),
                    BusinessStatus.valueOf(rs.getString("status")),
                    rs.getObject("business_date", LocalDate.class),
                    rs.getBoolean("responsible"),
                    rs.getString("title"),
                    canOpenCrm
            );
        }).list();
    }

    // ======================== 客户档案 CRUD & 会员核销 ========================

    public List<Customer> customers(Actor actor) {
        actor.require(Permission.CUSTOMER_MANAGE);
        LocalDate today = today();
        List<Customer> list = db.sql(CUSTOMER_COLUMNS + "WHERE " + CUSTOMER_ACCESS_COND + " ORDER BY c.name, c.id")
                .param("today", today)
                .param("expiryCutoff", today.plusDays(MEMBERSHIP_REMINDER_DAYS))
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .query(this::mapCustomerRow).list();
        return attachGrantedUsers(list);
    }

    public PageResult<Customer> customersPage(Actor actor, CustomerQueryInput query) {
        actor.require(Permission.CUSTOMER_MANAGE);
        if (query != null && query.customerTier() == CustomerTier.CONFIDENTIAL && !actor.canSeeConfidential()) throw forbidden();
        int p = Math.max(1, query == null || query.page() == null ? 1 : query.page());
        int s = Math.max(1, Math.min(200, query == null || query.size() == null ? 50 : query.size()));
        String kw = query == null ? "" : text(query.keyword());
        String deptFilter = query == null ? "" : text(query.department());
        LocalDate today = today();
        LocalDate cutoff = today.plusDays(MEMBERSHIP_REMINDER_DAYS);
        StringBuilder where = new StringBuilder(" WHERE ").append(CUSTOMER_ACCESS_COND);
        if (query != null && query.customerType() != null) where.append(" AND c.type = :ctype");
        if (query != null && query.customerTier() != null) where.append(" AND c.tier = :ctier");
        if (!deptFilter.isEmpty()) where.append(" AND c.department = :deptFilter");
        if (query != null && Boolean.TRUE.equals(query.expiringOnly())) {
            where.append(" " + """
                     AND EXISTS (SELECT 1 FROM crm_memberships m
                                 WHERE m.customer_id = c.id AND m.active = TRUE
                                   AND m.ends_on BETWEEN :today AND :expiryCutoff)""");
        }
        if (!kw.isEmpty()) {
            where.append(" " + """
                     AND (LOWER(c.id) LIKE :kw OR LOWER(c.name) LIKE :kw OR LOWER(COALESCE(c.phone, '')) LIKE :kw
                          OR LOWER(COALESCE(c.phone_normalized, '')) LIKE :kw OR LOWER(COALESCE(c.company, '')) LIKE :kw
                          OR LOWER(COALESCE(c.department, '')) LIKE :kw
                          OR EXISTS (SELECT 1 FROM crm_customer_grants g JOIN users ug ON ug.id = g.user_id
                                     WHERE g.customer_id = c.id AND LOWER(ug.name) LIKE :kw))""");
        }
        String fromClause = " FROM crm_customers c " + where;
        var countSpec = db.sql("SELECT COUNT(*) " + fromClause)
                .param("today", today).param("expiryCutoff", cutoff)
                .param("custScope", customerScope(actor)).param("actor", actor.id())
                .param("dept", actor.department()).param("canSeeConfidential", actor.canSeeConfidential());
        var listSpec = db.sql(CUSTOMER_COLUMNS + where + " ORDER BY c.name, c.id LIMIT :limit OFFSET :offset")
                .param("today", today).param("expiryCutoff", cutoff)
                .param("custScope", customerScope(actor)).param("actor", actor.id())
                .param("dept", actor.department()).param("canSeeConfidential", actor.canSeeConfidential())
                .param("limit", s).param("offset", (p - 1) * s);
        if (query != null && query.customerType() != null) {
            countSpec = countSpec.param("ctype", query.customerType().name());
            listSpec = listSpec.param("ctype", query.customerType().name());
        }
        if (query != null && query.customerTier() != null) {
            countSpec = countSpec.param("ctier", query.customerTier().name());
            listSpec = listSpec.param("ctier", query.customerTier().name());
        }
        if (!deptFilter.isEmpty()) {
            countSpec = countSpec.param("deptFilter", deptFilter);
            listSpec = listSpec.param("deptFilter", deptFilter);
        }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<Customer> items = attachGrantedUsers(listSpec.query(this::mapCustomerRow).list());
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    public Customer customer(Actor actor, String id) {
        actor.require(Permission.CUSTOMER_MANAGE);
        LocalDate today = today();
        Customer cust = db.sql(CUSTOMER_COLUMNS + "WHERE c.id = :id AND " + CUSTOMER_ACCESS_COND)
                .param("id", id)
                .param("today", today)
                .param("expiryCutoff", today.plusDays(MEMBERSHIP_REMINDER_DAYS))
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential())
                .query(this::mapCustomerRow).optional().orElseThrow(() -> missing("客户"));
        return attachGrantedUsers(List.of(cust)).getFirst();
    }

    private Customer mapCustomerRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Customer(
                rs.getString("id"),
                rs.getString("name"),
                CustomerType.valueOf(rs.getString("type")),
                CustomerTier.valueOf(rs.getString("tier")),
                rs.getString("department") == null ? "" : rs.getString("department"),
                rs.getString("phone"),
                rs.getString("company"),
                rs.getString("notes"),
                rs.getString("owner_id"),
                rs.getString("owner_name"),
                rs.getBoolean("has_expiring_membership"),
                List.of()
        );
    }

    private List<Customer> attachGrantedUsers(List<Customer> list) {
        if (list.isEmpty()) return list;
        List<String> ids = list.stream().map(Customer::id).toList();
        Map<String, List<Employee>> map = new HashMap<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<String> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            db.sql("""
                    SELECT g.customer_id, u.id, u.name, u.department
                    FROM crm_customer_grants g
                    JOIN users u ON u.id = g.user_id
                    WHERE g.customer_id IN (""" + placeholders + ") ORDER BY u.department, u.name, u.id")
                    .params(chunk.toArray())
                    .query((rs, row) -> {
                        map.computeIfAbsent(rs.getString("customer_id"), k -> new ArrayList<>())
                                .add(new Employee(rs.getString("id"), rs.getString("name"), rs.getString("department")));
                        return row;
                    }).list();
        }
        return list.stream().map(c -> {
            List<Employee> granted = map.getOrDefault(c.id(), List.of());
            String firstId = granted.isEmpty() ? c.ownerId() : granted.getFirst().id();
            String firstName = granted.isEmpty() ? c.ownerName() : granted.getFirst().name();
            return new Customer(c.id(), c.name(), c.type(), c.tier(), c.department(), c.phone(), c.company(),
                    c.notes(), firstId, firstName, c.hasExpiringMembership(), List.copyOf(granted));
        }).toList();
    }

    public DuplicateCheckResult checkDuplicate(Actor actor, DuplicateCheckInput input) {
        actor.require(Permission.CUSTOMER_MANAGE);
        String normPhone = normalizePhone(input == null ? null : input.phone());
        String company = text(input == null ? null : input.company());
        String excludeId = text(input == null ? null : input.excludeId());
        if (normPhone.isEmpty() && company.isEmpty()) {
            return new DuplicateCheckResult(false, List.of(), 0);
        }
        StringBuilder cond = new StringBuilder();
        if (!normPhone.isEmpty()) cond.append("c.phone_normalized = :normPhone");
        if (!company.isEmpty()) {
            if (!cond.isEmpty()) cond.append(" OR ");
            cond.append("LOWER(c.company) = :companyLower");
        }
        String sql = """
                SELECT c.id, c.name, c.phone, c.company,
                       CASE WHEN """ + " " + CUSTOMER_ACCESS_COND + " THEN TRUE ELSE FALSE END AS accessible " + """
                FROM crm_customers c
                WHERE (""" + cond + ")" + (excludeId.isEmpty() ? "" : " AND c.id <> :excludeId") + " ORDER BY c.name, c.id";
        var spec = db.sql(sql)
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
        if (!normPhone.isEmpty()) spec = spec.param("normPhone", normPhone);
        if (!company.isEmpty()) spec = spec.param("companyLower", company.toLowerCase(Locale.ROOT));
        if (!excludeId.isEmpty()) spec = spec.param("excludeId", excludeId);

        record Hit(String id, String name, String phone, String company, boolean accessible) {}
        List<Hit> hits = spec.query(Hit.class).list();
        List<DuplicateMatch> visible = new ArrayList<>();
        int hidden = 0;
        for (Hit h : hits) {
            if (h.accessible()) visible.add(new DuplicateMatch(h.id(), h.name(), h.phone(), h.company()));
            else hidden++;
        }
        return new DuplicateCheckResult(!visible.isEmpty() || hidden > 0, visible, hidden);
    }

    @Transactional
    public Customer mergeCustomer(Actor actor, String targetId, String sourceId) {
        actor.requireManagement();
        if (targetId.equals(sourceId)) throw invalid("不能将客户与自身合并");
        String first = targetId.compareTo(sourceId) < 0 ? targetId : sourceId;
        String second = targetId.compareTo(sourceId) < 0 ? sourceId : targetId;
        lockCustomer(first);
        lockCustomer(second);
        db.sql("UPDATE crm_memberships SET customer_id = ? WHERE customer_id = ?").params(targetId, sourceId).update();
        db.sql("UPDATE crm_business SET customer_id = ? WHERE customer_id = ?").params(targetId, sourceId).update();
        db.sql("UPDATE crm_revenue SET customer_id = ? WHERE customer_id = ?").params(targetId, sourceId).update();
        db.sql("""
                INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                SELECT ?, g.user_id, g.granted_by, g.grant_source
                FROM crm_customer_grants g
                WHERE g.customer_id = ?
                  AND NOT EXISTS (
                      SELECT 1 FROM crm_customer_grants g2 WHERE g2.customer_id = ? AND g2.user_id = g.user_id
                  )
                """).params(targetId, sourceId, targetId).update();
        db.sql("DELETE FROM crm_customer_grants WHERE customer_id = ?").param(sourceId).update();
        db.sql("DELETE FROM crm_customer_owners WHERE customer_id = ?").param(sourceId).update();
        db.sql("DELETE FROM crm_customers WHERE id = ?").param(sourceId).update();
        return customer(actor, targetId);
    }

    public List<Employee> employees(Actor actor) {
        actor.requireAny(Permission.CUSTOMER_MANAGE, Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW);
        return db.sql("""
                SELECT id, name, department FROM users WHERE enabled = TRUE AND role NOT IN ('ADMIN', 'SHAREHOLDER')
                ORDER BY department, name, id
                """).query(Employee.class).list();
    }

    @Transactional
    public Customer saveCustomer(Actor actor, String id, CustomerInput input) {
        actor.require(Permission.CUSTOMER_MANAGE);
        Customer existing = id == null ? null : customer(actor, id);
        CustomerTier tier = input.tier() == null
                ? (existing != null && existing.tier() != null ? existing.tier() : CustomerTier.NORMAL)
                : input.tier();
        if (tier == CustomerTier.CONFIDENTIAL && !actor.canSeeConfidential()) {
            throw forbidden();
        }
        if (!actor.canManagePermissions()) {
            String legacyOwner = emptyToNull(input.ownerId());
            if (legacyOwner != null && !legacyOwner.equals(actor.id())) {
                throw forbidden();
            }
            if (input.grantedUserIds() != null && input.grantedUserIds().stream()
                    .filter(Objects::nonNull).map(String::strip).filter(s -> !s.isEmpty())
                    .anyMatch(uid -> !uid.equals(actor.id()))) {
                throw forbidden();
            }
        }
        String dept;
        if (id == null) {
            if (actor.managementWrite() && input.department() != null) {
                dept = text(input.department());
            } else {
                dept = hasValidDepartment(actor.department()) ? actor.department() : "";
            }
        } else {
            lockAccessibleCustomer(actor, id);
            dept = (actor.managementWrite() && input.department() != null) ? text(input.department()) : existing.department();
        }

        if (id == null) {
            id = insertCustomer(new CustomerInput(input.name(), input.type(), input.phone(), input.company(),
                    input.notes(), input.ownerId(), tier, dept, input.grantedUserIds()));
            // 新建客户：若是指定授权范围成员建档，自动授给自己；若有显式传入授权人则按权校验写入
            if (actor.scopeOf(Permission.CUSTOMER_MANAGE) == DataScope.ASSIGNED) {
                db.sql("""
                        INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                        VALUES (?, ?, ?, 'GLOBAL')
                        """).params(id, actor.id(), actor.id()).update();
            }
        } else {
            String normPhone = normalizePhone(input.phone());
            db.sql("UPDATE crm_customers SET name=?, type=?, tier=?, department=?, phone=?, phone_normalized=?, company=?, notes=? WHERE id=?")
                    .params(input.name().strip(), input.type().name(), tier.name(), dept, text(input.phone()),
                            normPhone.isEmpty() ? null : normPhone, text(input.company()),
                            text(input.notes()), id).update();
        }

        Set<String> requestedGrants = resolveRequestedGrants(actor, existing, input);
        if (requestedGrants != null) {
            if (actor.managementWrite()) {
                db.sql("DELETE FROM crm_customer_grants WHERE customer_id = ?").param(id).update();
            } else if (actor.canDelegateDepartment()) {
                db.sql("""
                        DELETE FROM crm_customer_grants
                        WHERE customer_id = ?
                          AND grant_source='DEPT_DELEGATED' AND granted_by=?
                        """).params(id, actor.id()).update();
            }
            GrantSource source = actor.managementWrite() ? GrantSource.GLOBAL : GrantSource.DEPT_DELEGATED;
            for (String uid : requestedGrants) {
                validateGrantRecipient(actor, uid, dept);
                db.sql("""
                        INSERT INTO crm_customer_grants (customer_id, user_id, granted_by, grant_source)
                        SELECT ?, ?, ?, ?
                        WHERE NOT EXISTS (SELECT 1 FROM crm_customer_grants WHERE customer_id = ? AND user_id = ?)
                        """).params(id, uid, actor.id(), source.name(), id, uid).update();
            }
        }
        return customer(actor, id);
    }

    private Set<String> resolveRequestedGrants(Actor actor, Customer existing, CustomerInput input) {
        if (input.grantedUserIds() != null) {
            if (!actor.canManagePermissions()) {
                // 非授权人新建或编辑时仅保留自己的自建访问，不允许替他人任意修改授权名单
                return null;
            }
            return input.grantedUserIds().stream().map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
        }
        String legacyOwner = emptyToNull(input.ownerId());
        if (legacyOwner != null && actor.managementWrite()) {
            return Set.of(legacyOwner);
        }
        if (existing == null && legacyOwner != null && legacyOwner.equals(actor.id())) {
            return Set.of(actor.id());
        }
        return null;
    }

    private void validateGrantRecipient(Actor actor, String uid, String customerDept) {
        record TargetUser(String role, String department, boolean enabled) {}
        TargetUser u = db.sql("SELECT role, department, enabled FROM users WHERE id = ?")
                .param(uid).query((rs, r) -> new TargetUser(rs.getString("role"), rs.getString("department"), rs.getBoolean("enabled")))
                .optional().orElseThrow(() -> invalid("指定的授权人员不存在"));
        if (!u.enabled() || "SHAREHOLDER".equals(u.role())) {
            throw invalid("授权人员必须是已启用的在职成员");
        }
        if (uid.equals(actor.id())) return;
        if (!actor.managementWrite()) {
            if (!actor.canDelegateDepartment() || !Objects.equals(u.department(), actor.department())
                    || (!"TEAM_LEAD".equals(u.role()) && !"EMPLOYEE".equals(u.role()))) {
                throw forbidden();
            }
        }
    }

    public List<Employee> customerOwners(Actor actor) {
        if (!actor.canManagePermissions()) throw forbidden();
        if (actor.managementWrite()) {
            return db.sql("""
                    SELECT DISTINCT u.id, u.name, u.department FROM users u
                    WHERE u.enabled=TRUE AND u.role NOT IN ('ADMIN', 'SHAREHOLDER')
                    ORDER BY u.department, u.name, u.id
                    """).query(Employee.class).list();
        }
        return db.sql("""
                SELECT DISTINCT u.id, u.name, u.department FROM users u
                WHERE u.enabled=TRUE AND u.department = ? AND u.role IN ('TEAM_LEAD', 'EMPLOYEE')
                ORDER BY u.name, u.id
                """).param(actor.department()).query(Employee.class).list();
    }

    public List<MembershipTemplate> membershipTemplates() {
        return List.of(
                new MembershipTemplate("TICKET_ANNUAL_STD", MembershipKind.TICKET_ANNUAL, "线下演艺票务年卡（标准）", "演出年卡", 12,
                        List.of(new EntitlementInput("演艺票务兑换", 6), new EntitlementInput("VIP 优先选座", 2))),
                new MembershipTemplate("MALL_GOLD", MembershipKind.MALL, "线上商城金卡年费会员", "年度金卡", 12,
                        List.of(new EntitlementInput("商城专属礼盒", 2), new EntitlementInput("免邮券包", 12))),
                new MembershipTemplate("SERVICE_BANQUET", MembershipKind.SERVICE, "高端私宴与企业参访年卡", "私宴尊享", 12,
                        List.of(new EntitlementInput("高端私宴席位", 4), new EntitlementInput("企业参访名额", 4), new EntitlementInput("线下沙龙席位", 6)))
        );
    }

    @Transactional(readOnly = true)
    public CustomerDetail customerDetail(Actor actor, String id) {
        Customer profile = customer(actor, id);
        boolean seeLottery = scopeCoversCustomer(actor, actor.lotteryScope(), id);
        boolean seeRebate = scopeCoversCustomer(actor, actor.rebateScope(), id);

        List<Membership> memberships = db.sql("""
                SELECT id, customer_id, kind, tier, starts_on, ends_on, active,
                       notes, COALESCE(saved_amount, 0.00) AS saved_amount,
                       COALESCE(activity_count, 0) AS activity_count,
                       COALESCE(missed_prize_count, 0) AS missed_prize_count
                FROM crm_memberships WHERE customer_id=? ORDER BY ends_on DESC, id
                """).param(id).query((rs, row) -> new Membership(
                rs.getString("id"),
                rs.getString("customer_id"),
                MembershipKind.valueOf(rs.getString("kind")),
                rs.getString("tier"),
                rs.getObject("starts_on", LocalDate.class),
                rs.getObject("ends_on", LocalDate.class),
                rs.getBoolean("active"),
                rs.getString("notes"),
                seeRebate ? rs.getBigDecimal("saved_amount") : null,
                seeLottery ? rs.getInt("activity_count") : null,
                seeLottery ? rs.getInt("missed_prize_count") : null
        )).list();

        List<Entitlement> entitlements = db.sql("""
                SELECT e.id, e.membership_id, e.name, e.quantity,
                       COALESCE((SELECT SUM(u.quantity) FROM crm_usage u WHERE u.entitlement_id=e.id AND u.voided=FALSE), 0) AS used
                FROM crm_entitlements e JOIN crm_memberships m ON m.id=e.membership_id
                WHERE m.customer_id=? ORDER BY e.name, e.id
                """).param(id).query(Entitlement.class).list();

        List<Usage> usage = db.sql("""
                SELECT u.id, u.entitlement_id, u.used_on, u.quantity, u.notes,
                       u.business_id, b.title AS business_title, u.service_status,
                       u.actor_id, au.name AS actor_name, u.voided, u.void_reason
                FROM crm_usage u
                JOIN crm_entitlements e ON u.entitlement_id=e.id
                JOIN crm_memberships m ON m.id=e.membership_id
                LEFT JOIN crm_business b ON b.id=u.business_id
                LEFT JOIN users au ON au.id=u.actor_id
                WHERE m.customer_id=?
                ORDER BY u.used_on DESC, u.id
                """).param(id).query(Usage.class).list();

        List<Business> allBiz = db.sql(BUSINESS_COLUMNS + "WHERE b.customer_id=? ORDER BY b.business_date DESC, b.id")
                .param(id).query(this::mapBusinessRow).list();
        List<Business> serviceItems = allBiz.stream().filter(b -> b.kind() != BusinessKind.MALL_ORDER).toList();
        List<Business> mallOrders = allBiz.stream().filter(b -> b.kind() == BusinessKind.MALL_ORDER).toList();

        long completedCount = serviceItems.stream().filter(b -> b.status() == BusinessStatus.COMPLETED).count();
        long totalEnt = entitlements.stream().mapToLong(Entitlement::quantity).sum();
        long usedEnt = entitlements.stream().mapToLong(Entitlement::used).sum();
        BigDecimal received = seeRebate ? db.sql("""
                SELECT COALESCE(SUM(%s), 0) FROM crm_revenue r
                LEFT JOIN crm_business b ON b.id = r.business_id
                LEFT JOIN crm_store_orders s ON s.revenue_id = r.id
                WHERE b.customer_id = :cid OR r.customer_id = :cid
                """.formatted(CrmFinanceService.RECEIVED_AMOUNT)).param("cid", id).query(BigDecimal.class).single() : null;
        CustomerStats stats = new CustomerStats(serviceItems.size(), completedCount, received, totalEnt, usedEnt);
        return new CustomerDetail(profile, memberships, entitlements, usage, allBiz, stats, serviceItems, mallOrders);
    }

    @Transactional
    public String saveMembership(Actor actor, String customerId, String membershipId, MembershipInput input) {
        lockAccessibleCustomer(actor, customerId);
        boolean canWriteRebate = scopeCoversCustomer(actor, actor.rebateScope(), customerId);
        boolean canWriteLottery = scopeCoversCustomer(actor, actor.lotteryScope(), customerId);
        if (input.startsOn() != null && input.endsOn() != null) dates(input.startsOn(), input.endsOn());
        if (membershipId == null) {
            if (!canWriteRebate && input.savedAmount() != null && input.savedAmount().compareTo(BigDecimal.ZERO) != 0) {
                throw forbidden();
            }
            if (!canWriteLottery && ((input.activityCount() != null && input.activityCount() != 0)
                    || (input.missedPrizeCount() != null && input.missedPrizeCount() != 0))) {
                throw forbidden();
            }
            MembershipInput sanitized = new MembershipInput(input.kind(), input.tier(), input.startsOn(), input.endsOn(),
                    input.active(), input.initialEntitlements(), input.notes(),
                    canWriteRebate ? input.savedAmount() : BigDecimal.ZERO,
                    canWriteLottery ? input.activityCount() : Integer.valueOf(0),
                    canWriteLottery ? input.missedPrizeCount() : Integer.valueOf(0));
            String id = insertMembership(customerId, sanitized);
            if (sanitized.initialEntitlements() != null) {
                for (EntitlementInput ent : sanitized.initialEntitlements()) {
                    String entId = newId();
                    db.sql("INSERT INTO crm_entitlements (id, membership_id, name, quantity) VALUES (?, ?, ?, ?)")
                            .params(entId, id, ent.name().strip(), ent.quantity()).update();
                }
            }
            return id;
        }
        Membership existing = membership(membershipId, customerId);
        if (existing.kind() != input.kind()) throw invalid("已建档会员资格的类型不可更改");
        BigDecimal saved = input.savedAmount();
        Integer act = input.activityCount();
        Integer missed = input.missedPrizeCount();
        if (!canWriteRebate) {
            if (saved != null && existing.savedAmount().compareTo(saved) != 0) throw forbidden();
            saved = existing.savedAmount();
        }
        if (!canWriteLottery) {
            if (act != null && !Objects.equals(existing.activityCount(), act)) throw forbidden();
            if (missed != null && !Objects.equals(existing.missedPrizeCount(), missed)) throw forbidden();
            act = existing.activityCount();
            missed = existing.missedPrizeCount();
        }
        MembershipInput sanitized = new MembershipInput(input.kind(), input.tier(), input.startsOn(), input.endsOn(),
                input.active(), input.initialEntitlements(), input.notes(), saved, act, missed);
        updateMembership(membershipId, sanitized);
        return membershipId;
    }

    @Transactional
    public String addEntitlement(Actor actor, String customerId, String membershipId, EntitlementInput input) {
        lockAccessibleCustomer(actor, customerId);
        membership(membershipId, customerId);
        String id = newId();
        db.sql("INSERT INTO crm_entitlements (id, membership_id, name, quantity) VALUES (?, ?, ?, ?)")
                .params(id, membershipId, input.name().strip(), input.quantity()).update();
        return id;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String addUsage(Actor actor, String customerId, String entitlementId, UsageInput input) {
        lockAccessibleCustomer(actor, customerId);
        var entitlement = db.sql("""
                SELECT e.id, e.membership_id, e.name, e.quantity,
                       COALESCE((SELECT SUM(u.quantity) FROM crm_usage u WHERE u.entitlement_id=e.id AND u.voided=FALSE), 0) AS used
                FROM crm_entitlements e JOIN crm_memberships m ON m.id=e.membership_id
                WHERE e.id=? AND m.customer_id=?
                """).params(entitlementId, customerId).query(Entitlement.class).optional()
                .orElseThrow(() -> missing("会员权益"));
        Membership membership = membership(entitlement.membershipId(), customerId);
        if (!membership.active()
                || (membership.startsOn() != null && input.usedOn().isBefore(membership.startsOn()))
                || (membership.endsOn() != null && input.usedOn().isAfter(membership.endsOn()))
                || input.usedOn().isAfter(today())) {
            throw invalid("核销日期须在已启用会员的有效期内，且不能晚于今天");
        }
        if (entitlement.used() + input.quantity() > entitlement.quantity()) throw invalid("剩余权益次数不足");
        String businessId = emptyToNull(input.businessId());
        if (businessId != null) {
            boolean matchesCustomer = db.sql("SELECT COUNT(*) FROM crm_business WHERE id=? AND customer_id=? AND kind <> 'MALL_ORDER'")
                    .params(businessId, customerId).query(Long.class).single() > 0;
            if (!matchesCustomer) throw invalid("关联的服务事项不属于当前客户");
        }
        UsageServiceStatus status = input.serviceStatus() == null ? UsageServiceStatus.COMPLETED : input.serviceStatus();
        String id = newId();
        db.sql("""
                INSERT INTO crm_usage (id, entitlement_id, used_on, quantity, notes, business_id, service_status, actor_id, voided)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE)
                """).params(id, entitlementId, input.usedOn(), input.quantity(), text(input.notes()),
                businessId, status.name(), actor.id()).update();
        return id;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void updateUsage(Actor actor, String customerId, String usageId, UsageUpdateInput input) {
        lockAccessibleCustomer(actor, customerId);
        Boolean currentlyVoided = db.sql("""
                SELECT u.voided FROM crm_usage u
                JOIN crm_entitlements e ON e.id = u.entitlement_id
                JOIN crm_memberships m ON m.id = e.membership_id
                WHERE u.id = ? AND m.customer_id = ? FOR UPDATE
                """).params(usageId, customerId).query(Boolean.class).optional().orElseThrow(() -> missing("核销记录"));
        if (Boolean.TRUE.equals(currentlyVoided)) {
            throw invalid("已撤销的核销记录不可再修改");
        }
        if (Boolean.TRUE.equals(input.voided())) {
            String reason = text(input.voidReason());
            if (reason.isEmpty()) reason = "管理员/运营冲正撤销";
            db.sql("UPDATE crm_usage SET voided = TRUE, void_reason = ?, service_status = 'CANCELLED' WHERE id = ?")
                    .params(reason, usageId).update();
            return;
        }
        if (input.serviceStatus() != null) {
            db.sql("UPDATE crm_usage SET service_status = ? WHERE id = ?")
                    .params(input.serviceStatus().name(), usageId).update();
        }
    }

    // ======================== 事项登记 & 商城订单 (App 完整视图) ========================

    public List<Business> serviceItems(Actor actor) {
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        String columns = BUSINESS_COLUMNS.replace("c.name AS customer_name",
                "CASE WHEN b.customer_id IS NULL THEN NULL WHEN :allAccess=TRUE OR " + CUSTOMER_PII_VISIBLE_COND + " THEN c.name ELSE NULL END AS customer_name");
        return bindServiceScope(db.sql(columns + "WHERE " + SERVICE_ITEM_SCOPE + " ORDER BY b.business_date DESC, b.id"), actor)
                .param("allAccess", actor.managementWrite())
                .query(this::mapBusinessRow).list();
    }

    public PageResult<Business> serviceItemsPage(Actor actor, BusinessQueryInput query) {
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        if (query != null && query.businessKind() == BusinessKind.MALL_ORDER) throw invalid("请在商城订单中查询");
        return queryBusinessTable(actor, query, Boolean.FALSE);
    }

    public PageResult<Business> mallOrdersPage(Actor actor, MallOrderQueryInput query) {
        actor.require(Permission.MALL_ORDER_VIEW);
        BusinessQueryInput adapted = query == null ? null : new BusinessQueryInput(
                query.page(), query.size(), query.keyword(), BusinessKind.MALL_ORDER,
                query.orderStatus(), query.dateFrom(), query.dateTo(), null);
        RevenueStatus payment = query == null ? null : query.paymentStatus();
        if (payment != null && !actor.canSeeRebateAmount()) throw forbidden();
        return queryBusinessTable(actor, adapted, Boolean.TRUE, payment);
    }

    /** 兼容旧版 /api/app/crm/business。 */
    public List<Business> business(Actor actor) {
        actor.requireAny(Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW, Permission.CUSTOMER_MANAGE);
        String columns = BUSINESS_COLUMNS.replace("c.name AS customer_name",
                "CASE WHEN b.customer_id IS NULL THEN NULL WHEN :allAccess=TRUE OR " + CUSTOMER_PII_VISIBLE_COND + " THEN c.name ELSE NULL END AS customer_name");
        return bindAllBizScope(db.sql(columns + "WHERE " + LEGACY_BUSINESS_SCOPE + " ORDER BY b.business_date DESC, b.id"), actor)
                .param("allAccess", actor.managementWrite())
                .query(this::mapBusinessRow).list();
    }

    public PageResult<Business> businessPage(Actor actor, BusinessQueryInput query) {
        actor.requireAny(Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW, Permission.CUSTOMER_MANAGE);
        if (query != null && query.businessKind() == BusinessKind.MALL_ORDER) {
            actor.require(Permission.MALL_ORDER_VIEW);
            return queryBusinessTable(actor, query, Boolean.TRUE);
        }
        return queryBusinessTable(actor, query, null);
    }

    private PageResult<Business> queryBusinessTable(Actor actor, BusinessQueryInput query, Boolean mallOnly) {
        return queryBusinessTable(actor, query, mallOnly, null);
    }

    private PageResult<Business> queryBusinessTable(Actor actor, BusinessQueryInput query, Boolean mallOnly, RevenueStatus payment) {
        if (query != null && query.dateFrom() != null && query.dateTo() != null) {
            dates(query.dateFrom(), query.dateTo());
        }
        int p = Math.max(1, query == null || query.page() == null ? 1 : query.page());
        int s = Math.max(1, Math.min(200, query == null || query.size() == null ? 50 : query.size()));
        String kw = query == null ? "" : text(query.keyword());
        String deptFilter = query == null ? "" : text(query.department());

        String scopeSql = mallOnly == Boolean.TRUE ? MALL_ORDER_SCOPE
                : (mallOnly == Boolean.FALSE ? SERVICE_ITEM_SCOPE : LEGACY_BUSINESS_SCOPE);
        StringBuilder where = new StringBuilder(" WHERE ").append(scopeSql);
        if (payment != null) where.append(" AND ").append(businessFieldScopeSql("b", "c", "rebateScope")).append("""
                 AND EXISTS (SELECT 1 FROM crm_revenue r WHERE r.business_id=b.id
                      AND CASE WHEN r.status='REVIEW' AND r.confirmed_refund IS NOT NULL
                               THEN 'PARTIAL' ELSE r.status END = :payment)
                """);
        if (mallOnly != Boolean.TRUE && query != null && query.businessKind() != null) where.append(" AND b.kind = :bkind");
        if (query != null && query.businessStatus() != null) where.append(" AND b.status = :bstatus");
        if (query != null && query.dateFrom() != null) where.append(" AND b.business_date >= :dateFrom");
        if (query != null && query.dateTo() != null) where.append(" AND b.business_date <= :dateTo");
        if (!deptFilter.isEmpty()) where.append(" AND b.department = :deptFilter");
        if (!kw.isEmpty()) {
            where.append(" AND (LOWER(b.id) LIKE :kw OR LOWER(b.title) LIKE :kw OR LOWER(COALESCE(u.name, '')) LIKE :kw OR LOWER(b.department) LIKE :kw")
                    .append(" OR LOWER(COALESCE(d.order_no, '')) LIKE :kw OR LOWER(COALESCE(d.trade_no, '')) LIKE :kw")
                    .append(" OR LOWER(COALESCE(d.tracking_no, '')) LIKE :kw OR LOWER(COALESCE(d.product_info, '')) LIKE :kw")
                    .append(" OR (b.customer_id IS NOT NULL AND (:allAccess = TRUE OR ").append(CUSTOMER_PII_VISIBLE_COND).append(") AND LOWER(c.name) LIKE :kw))");
        }
        String baseJoin = """
                FROM crm_business b
                LEFT JOIN crm_customers c ON c.id = b.customer_id
                LEFT JOIN users u ON u.id = COALESCE(b.recorded_by, b.owner_id)
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                """ + where;
        String selectCols = "SELECT b.id, b.customer_id, CASE WHEN b.customer_id IS NULL THEN NULL WHEN :allAccess=TRUE OR "
                + CUSTOMER_PII_VISIBLE_COND + " THEN c.name ELSE NULL END AS customer_name,\n" + """
                       b.kind, b.title, b.business_date, b.status,
                       COALESCE(b.recorded_by, b.owner_id) AS owner_id, u.name AS owner_name,
                       b.notes, b.department,
                       COALESCE(b.recorded_by, b.owner_id) AS recorded_by, u.name AS recorded_by_name,
                       CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders so WHERE so.business_id = b.id)
                            THEN TRUE ELSE FALSE END AS imported
                """;
        var countSql = db.sql("SELECT COUNT(*) " + baseJoin);
        var listSql = db.sql(selectCols + baseJoin + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset");
        var countSpec = (mallOnly == Boolean.TRUE ? bindMallScope(countSql, actor)
                : (mallOnly == Boolean.FALSE ? bindServiceScope(countSql, actor) : bindAllBizScope(countSql, actor)))
                .param("allAccess", actor.managementWrite());
        var listSpec = (mallOnly == Boolean.TRUE ? bindMallScope(listSql, actor)
                : (mallOnly == Boolean.FALSE ? bindServiceScope(listSql, actor) : bindAllBizScope(listSql, actor)))
                .param("allAccess", actor.managementWrite())
                .param("limit", s).param("offset", (p - 1) * s);

        if (payment != null) {
            String rebateScope = scopeParam(actor.rebateScope());
            countSpec = countSpec.param("payment", payment.name()).param("rebateScope", rebateScope);
            listSpec = listSpec.param("payment", payment.name()).param("rebateScope", rebateScope);
        }
        if (mallOnly != Boolean.TRUE && query != null && query.businessKind() != null) {
            countSpec = countSpec.param("bkind", query.businessKind().name());
            listSpec = listSpec.param("bkind", query.businessKind().name());
        }
        if (query != null && query.businessStatus() != null) {
            countSpec = countSpec.param("bstatus", query.businessStatus().name());
            listSpec = listSpec.param("bstatus", query.businessStatus().name());
        }
        if (query != null && query.dateFrom() != null) {
            countSpec = countSpec.param("dateFrom", query.dateFrom());
            listSpec = listSpec.param("dateFrom", query.dateFrom());
        }
        if (query != null && query.dateTo() != null) {
            countSpec = countSpec.param("dateTo", query.dateTo());
            listSpec = listSpec.param("dateTo", query.dateTo());
        }
        if (!deptFilter.isEmpty()) {
            countSpec = countSpec.param("deptFilter", deptFilter);
            listSpec = listSpec.param("deptFilter", deptFilter);
        }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<Business> items = listSpec.query(this::mapBusinessRow).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    private Business mapBusinessRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Business(
                rs.getString("id"),
                rs.getString("customer_id"),
                rs.getString("customer_name"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getString("title"),
                rs.getObject("business_date", LocalDate.class),
                BusinessStatus.valueOf(rs.getString("status")),
                rs.getString("owner_id"),
                rs.getString("owner_name"),
                rs.getString("notes"),
                rs.getBoolean("imported"),
                rs.getString("department") == null ? "" : rs.getString("department"),
                rs.getString("recorded_by"),
                rs.getString("recorded_by_name")
        );
    }

    @Transactional(readOnly = true)
    public BusinessDetail businessDetail(Actor actor, String id) {
        actor.requireAny(Permission.SERVICE_ITEM_MANAGE, Permission.MALL_ORDER_VIEW, Permission.CUSTOMER_MANAGE);
        Business business = bindAllBizScope(db.sql(BUSINESS_COLUMNS + "WHERE b.id=:id AND " + LEGACY_BUSINESS_SCOPE), actor)
                .param("id", id)
                .query(this::mapBusinessRow).optional().orElseThrow(() -> missing("记录"));

        if (business.kind() == BusinessKind.MALL_ORDER) {
            actor.require(Permission.MALL_ORDER_VIEW);
        } else {
            actor.require(Permission.SERVICE_ITEM_MANAGE);
        }

        boolean canViewCustomer = business.customerId() != null && actor.hasPermission(Permission.CUSTOMER_MANAGE) && (
                actor.managementWrite() || db.sql("""
                        SELECT COUNT(*) FROM crm_customers c
                        WHERE c.id = :customerId AND """ + " " + CUSTOMER_ACCESS_COND)
                        .param("customerId", business.customerId())
                        .param("custScope", customerScope(actor))
                        .param("actor", actor.id())
                        .param("dept", actor.department())
                        .param("canSeeConfidential", actor.canSeeConfidential())
                        .query(Long.class).single() > 0);
        if (!canViewCustomer) {
            business = new Business(business.id(), business.customerId(), null, business.kind(), business.title(),
                    business.businessDate(), business.status(), business.ownerId(), business.ownerName(),
                    business.notes(), business.imported(), business.department(), business.recordedBy(), business.recordedByName());
        }

        boolean seeRebate = rebateVisibleForBusiness(actor, business);
        List<BusinessPayment> payments = seeRebate ? db.sql("""
                SELECT status, SUM(amount) AS amount FROM (
                    SELECT status, amount FROM crm_revenue
                    WHERE business_id=:id AND confirmed_refund IS NULL
                    UNION ALL
                    SELECT 'RECEIVED', r.amount FROM crm_revenue r
                    JOIN crm_store_orders s ON s.revenue_id=r.id
                    WHERE r.business_id=:id AND (r.status='REFUNDED' OR r.confirmed_refund IS NOT NULL)
                    UNION ALL
                    SELECT 'REFUNDED', confirmed_refund FROM crm_revenue
                    WHERE business_id=:id AND confirmed_refund IS NOT NULL
                ) payments GROUP BY status ORDER BY status
                """).param("id", id).query(BusinessPayment.class).list() : List.of();
        String recorderId = business.recordedBy() != null ? business.recordedBy() : business.ownerId();
        Employee responsible = recorderId == null ? null : db.sql("""
                SELECT id, name, department FROM users WHERE id=?
                """).param(recorderId).query(Employee.class).optional().orElse(null);

        StoreOrderDetail storeOrder = db.sql("""
                SELECT business_id, order_no, trade_no, consignee, phone, shipping_address,
                       express_company, tracking_no, product_info, order_amount, paid_amount,
                       order_status_raw, payment_status_raw, ordered_at
                FROM crm_store_order_details WHERE business_id=?
                """).param(id).query((rs, rowNum) -> new StoreOrderDetail(
                rs.getString("business_id"), rs.getString("order_no"), rs.getString("trade_no"),
                canViewCustomer ? rs.getString("consignee") : null,
                canViewCustomer ? rs.getString("phone") : null,
                canViewCustomer ? rs.getString("shipping_address") : null,
                rs.getString("express_company"), rs.getString("tracking_no"), rs.getString("product_info"),
                seeRebate ? rs.getBigDecimal("order_amount") : null,
                seeRebate ? rs.getBigDecimal("paid_amount") : null,
                rs.getString("order_status_raw"),
                seeRebate ? rs.getString("payment_status_raw") : null,
                toLocalDateTime(rs.getTimestamp("ordered_at"))
        )).optional().orElse(null);

        Employee successor = db.sql("""
                SELECT u.id,u.name,u.department FROM crm_item_successors r JOIN users u ON r.user_id=u.id
                WHERE r.business_id=?
                """).param(id).query(Employee.class).optional().orElse(null);
        boolean confidentialBlocked = business.customerId() != null && !actor.canSeeConfidential()
                && db.sql("SELECT COUNT(*) FROM crm_customers WHERE id = ? AND tier = 'CONFIDENTIAL'")
                        .param(business.customerId()).query(Long.class).single() > 0;
        boolean canEdit = !confidentialBlocked && (business.kind() == BusinessKind.MALL_ORDER
                ? (actor.hasPermission(Permission.MALL_ORDER_VIEW) && (canViewCustomer || actor.managementWrite()))
                : (actor.hasPermission(Permission.SERVICE_ITEM_MANAGE) && (actor.managementWrite()
                    || canViewCustomer
                    || actor.id().equals(recorderId) || (successor != null && actor.id().equals(successor.id()))
                    || (serviceItemScope(actor).equals("DEPARTMENT") && Objects.equals(actor.department(), business.department())))));

        return new BusinessDetail(business, participants(id), canEdit, canViewCustomer, payments, responsible, storeOrder, successor);
    }

    public BusinessDetail serviceItemDetail(Actor actor, String id) {
        BusinessDetail detail = businessDetail(actor, id);
        if (detail.business().kind() == BusinessKind.MALL_ORDER) throw missing("服务事项");
        return detail;
    }

    public BusinessDetail mallOrderDetail(Actor actor, String id) {
        BusinessDetail detail = businessDetail(actor, id);
        if (detail.business().kind() != BusinessKind.MALL_ORDER) throw missing("商城订单");
        return detail;
    }

    public record AppMallOrderExportRow(String userName, LocalDate membershipEndsOn, String memberNotes,
                                        BigDecimal memberSavedAmount, Integer activityCount, Integer missedPrizeCount,
                                        String orderNo, String consignee, String phone, String shippingAddress,
                                        String tradeNo, String expressCompany, String trackingNo, String productInfo,
                                        BigDecimal orderAmount, BigDecimal paidAmount,
                                        String orderStatusRaw, LocalDateTime orderedAt, String paymentStatusRaw) {}

    public List<AppMallOrderExportRow> appMallOrdersForExport(Actor actor) {
        actor.require(Permission.MALL_ORDER_VIEW);
        String rebateCond = "(:rebateScope = 'ALL' OR (b.customer_id IS NOT NULL AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL') AND "
                + customerFieldScopeSql("c", "rebateScope") + "))";
        String lotteryCond = "(:lotteryScope = 'ALL' OR (b.customer_id IS NOT NULL AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL') AND "
                + customerFieldScopeSql("c", "lotteryScope") + "))";
        return bindMallScope(db.sql("""
                SELECT CASE WHEN """ + " " + CUSTOMER_ACCESS_COND + " THEN TRUE ELSE FALSE END AS can_view_customer,\n"
                + "       CASE WHEN " + rebateCond + " THEN TRUE ELSE FALSE END AS can_see_rebate,\n"
                + "       CASE WHEN " + lotteryCond + " THEN TRUE ELSE FALSE END AS can_see_lottery,\n" + """
                       c.name AS user_name,
                       m.ends_on AS membership_ends_on, m.notes AS member_notes,
                       COALESCE(m.saved_amount, 0.00) AS member_saved_amount,
                       COALESCE(m.activity_count, 0) AS activity_count,
                       COALESCE(m.missed_prize_count, 0) AS missed_prize_count,
                       d.order_no, d.consignee, d.phone, d.shipping_address,
                       d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount,
                       COALESCE(d.order_status_raw, b.status) AS order_status_raw,
                       d.ordered_at,
                       COALESCE(d.payment_status_raw, '') AS payment_status_raw
                FROM crm_store_order_details d
                JOIN crm_business b ON b.id = d.business_id
                LEFT JOIN crm_customers c ON c.id = b.customer_id
                LEFT JOIN crm_memberships m ON m.id = (
                    SELECT m2.id FROM crm_memberships m2
                    WHERE m2.customer_id = c.id AND m2.kind = 'MALL'
                    ORDER BY m2.ends_on DESC, m2.id LIMIT 1
                )
                WHERE """ + " " + MALL_ORDER_SCOPE + " ORDER BY d.ordered_at DESC, d.order_no"), actor)
                .param("rebateScope", scopeParam(actor.rebateScope()))
                .param("lotteryScope", scopeParam(actor.lotteryScope()))
                .query((rs, rowNum) -> {
                    boolean canView = actor.hasPermission(Permission.CUSTOMER_MANAGE) && rs.getBoolean("can_view_customer");
                    boolean rowRebate = rs.getBoolean("can_see_rebate");
                    boolean rowLottery = rs.getBoolean("can_see_lottery");
                    return new AppMallOrderExportRow(
                            canView ? rs.getString("user_name") : "受保护客户",
                            rs.getObject("membership_ends_on", LocalDate.class),
                            canView ? rs.getString("member_notes") : "",
                            rowRebate ? rs.getBigDecimal("member_saved_amount") : null,
                            rowLottery ? rs.getInt("activity_count") : null,
                            rowLottery ? rs.getInt("missed_prize_count") : null,
                            rs.getString("order_no"),
                            canView ? rs.getString("consignee") : "",
                            canView ? rs.getString("phone") : "",
                            canView ? rs.getString("shipping_address") : "",
                            rs.getString("trade_no"),
                            rs.getString("express_company"),
                            rs.getString("tracking_no"),
                            rs.getString("product_info"),
                            rowRebate ? rs.getBigDecimal("order_amount") : null,
                            rowRebate ? rs.getBigDecimal("paid_amount") : null,
                            rs.getString("order_status_raw"),
                            toLocalDateTime(rs.getTimestamp("ordered_at")),
                            rowRebate ? rs.getString("payment_status_raw") : null
                    );
                }).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String saveServiceItem(Actor actor, String id, BusinessInput input) {
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        if (input.kind() == BusinessKind.MALL_ORDER) {
            throw invalid("线上商城订单不可通过事项登记手工录入，请使用商城同步或 20 列导入");
        }
        return saveBusinessInternal(actor, id, input);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String saveBusiness(Actor actor, String id, BusinessInput input) {
        actor.require(Permission.SERVICE_ITEM_MANAGE);
        if (input.kind() == BusinessKind.MALL_ORDER) {
            throw invalid("线上商城订单请通过商城同步或表格导入维护");
        }
        return saveBusinessInternal(actor, id, input);
    }

    private String saveBusinessInternal(Actor actor, String id, BusinessInput input) {
        BusinessDetail existing = id == null ? null : lockBusinessForEdit(actor, id);
        if (existing != null && existing.business().imported()) {
            throw invalid("商城订单请通过导入更新");
        }
        String customerId = emptyToNull(input.customerId());
        if (existing != null && !Objects.equals(existing.business().customerId(), customerId)) {
            if (existing.business().customerId() != null) throw invalid("已有事项的关联客户不可更换");
        }
        if (customerId != null && (existing == null || !Objects.equals(existing.business().customerId(), customerId))) {
            lockAccessibleCustomer(actor, customerId);
        }

        // Disregard legacy owner fields. An editor never takes credit for a previous entry.
        String recorder = existing == null ? actor.id() : existing.business().recordedBy();
        if (recorder == null && existing != null) recorder = existing.business().ownerId();
        Set<String> collaborators = new LinkedHashSet<>(input.participants());
        if (recorder != null) collaborators.remove(recorder);
        validateParticipantsOnly(actor, existing, collaborators);

        String dept = resolveItemDepartment(actor, existing, customerId, input.department());

        if (id == null) {
            id = newId();
            db.sql("""
                    INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, owner_id, department, recorded_by, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(id, customerId, input.kind().name(), input.title().strip(),
                    input.businessDate(), input.status().name(), recorder, dept, recorder, text(input.notes())).update();
        } else {
            db.sql("UPDATE crm_business SET customer_id=?, kind=?, title=?, business_date=?, status=?, owner_id=?, department=?, recorded_by=?, notes=? WHERE id=?")
                    .params(customerId, input.kind().name(), input.title().strip(), input.businessDate(), input.status().name(),
                            recorder, dept, recorder, text(input.notes()), id).update();
        }
        saveParticipants(id, collaborators);
        return id;
    }

    private String resolveItemDepartment(Actor actor, BusinessDetail existing, String customerId, String requestedDept) {
        if (actor.managementWrite() && requestedDept != null && !requestedDept.isBlank()) {
            return requestedDept.strip();
        }
        if (customerId != null) {
            String custDept = db.sql("SELECT department FROM crm_customers WHERE id = ?")
                    .param(customerId).query(String.class).optional().orElse("");
            if (!custDept.isBlank()) return custDept;
        }
        if (existing != null && existing.business().department() != null && !existing.business().department().isBlank()) {
            return existing.business().department();
        }
        return hasValidDepartment(actor.department()) ? actor.department() : "";
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteBusiness(Actor actor, String id) {
        BusinessDetail existing = lockBusinessForEdit(actor, id);
        if (existing.business().imported() || existing.business().kind() == BusinessKind.MALL_ORDER) {
            throw invalid("商城导入订单不可直接删除");
        }
        long revenueCount = db.sql("SELECT COUNT(*) FROM crm_revenue WHERE business_id = ?").param(id).query(Long.class).single();
        if (revenueCount > 0) throw invalid("该事项已关联营收记录，请先处理营收后再作废或删除");
        long usageCount = db.sql("SELECT COUNT(*) FROM crm_usage WHERE business_id = ? AND voided = FALSE").param(id).query(Long.class).single();
        if (usageCount > 0) throw invalid("该事项已关联有效会员核销记录，请先撤销核销后再删除");
        db.sql("UPDATE crm_usage SET business_id = NULL WHERE business_id = ?").param(id).update();
        db.sql("DELETE FROM crm_participants WHERE business_id = ?").param(id).update();
        db.sql("DELETE FROM crm_business WHERE id = ?").param(id).update();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String assignBusinessStaff(Actor actor, String id, BusinessStaffInput input) {
        BusinessDetail existing = lockBusinessForEdit(actor, id);
        if (!existing.business().imported()) throw invalid("请在事项编辑中调整参与人员");
        String recorder = emptyToNull(input.ownerId());
        if (recorder == null) recorder = existing.business().recordedBy();
        if (recorder != null) {
            validatePeople(actor, existing, recorder, input.participants());
            db.sql("UPDATE crm_business SET owner_id=?, recorded_by=? WHERE id=?").params(recorder, recorder, id).update();
        } else {
            validateParticipantsOnly(actor, existing, input.participants());
        }
        saveParticipants(id, input.participants());
        return id;
    }

    public record ExpiringMembership(String id, String customerId, LocalDate endsOn, String department, String tier) {}

    @Scheduled(cron = "${pandora.crm.reminders-cron:0 0 9 * * *}", zone = "Asia/Shanghai")
    @Transactional
    public void remindExpiringMemberships() {
        if (notifications == null) return;
        List<String> managers = db.sql("SELECT id FROM users WHERE enabled = TRUE AND role IN ('ADMIN', 'FOUNDER')")
                .query(String.class).list();
        LocalDate today = today();
        List<ExpiringMembership> expiring = db.sql("""
                SELECT m.id, m.customer_id, m.ends_on, c.department, c.tier
                FROM crm_memberships m
                JOIN crm_customers c ON c.id = m.customer_id
                WHERE m.active = TRUE AND m.ends_on BETWEEN ? AND ?
                ORDER BY m.ends_on, m.id FOR UPDATE
                """).params(today, today.plusDays(MEMBERSHIP_REMINDER_DAYS)).query(ExpiringMembership.class).list();
        for (ExpiringMembership m : expiring) {
            boolean sent = db.sql("SELECT membership_id FROM crm_membership_reminders WHERE membership_id=? AND ends_on=? FOR UPDATE")
                    .params(m.id(), m.endsOn()).query(String.class).optional().isPresent();
            if (sent) continue;
            db.sql("INSERT INTO crm_membership_reminders (membership_id, ends_on) VALUES (?, ?)")
                    .params(m.id(), m.endsOn()).update();
            Set<String> recipients = new LinkedHashSet<>(managers);
            boolean confidential = "CONFIDENTIAL".equals(m.tier());
            db.sql("""
                    SELECT DISTINCT g.user_id FROM crm_customer_grants g
                    JOIN users u ON u.id = g.user_id
                    WHERE g.customer_id = ? AND u.enabled = TRUE
                      AND (? = FALSE OR EXISTS (
                          SELECT 1 FROM crm_permission_grants cp
                          WHERE cp.user_id = u.id AND cp.permission = 'CONFIDENTIAL_CUSTOMER_VIEW'
                      ))
                    """).params(m.customerId(), confidential).query(String.class).list().forEach(recipients::add);
            if (m.department() != null && !m.department().isBlank()) {
                db.sql("""
                        SELECT DISTINCT u.id FROM users u
                        JOIN crm_permission_grants p ON p.user_id = u.id
                        WHERE u.enabled = TRUE AND u.department = ?
                          AND p.permission = 'CUSTOMER_MANAGE' AND p.data_scope IN ('DEPARTMENT', 'ALL')
                          AND (? = FALSE OR EXISTS (
                              SELECT 1 FROM crm_permission_grants cp
                              WHERE cp.user_id = u.id AND cp.permission = 'CONFIDENTIAL_CUSTOMER_VIEW'
                          ))
                        """).params(m.department(), confidential).query(String.class).list().forEach(recipients::add);
            }
            if (!recipients.isEmpty()) {
                notifications.publish(new ArrayList<>(recipients), "membership-expiry", m.customerId(),
                        "会员/年卡到期提醒",
                        "有客户会员资格将在 30 天内到期（到期日 " + m.endsOn() + "），请在 App「客户管理」中筛选即将到期客户跟进续费。");
            }
        }
    }

    private JdbcClient.StatementSpec bindServiceScope(JdbcClient.StatementSpec spec, Actor actor) {
        return spec.param("hasServicePerm", actor.managementRead() || actor.hasPermission(Permission.SERVICE_ITEM_MANAGE))
                .param("itemScope", serviceItemScope(actor))
                .param("hasCustomerPerm", actor.managementRead() || actor.hasPermission(Permission.CUSTOMER_MANAGE))
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
    }

    private JdbcClient.StatementSpec bindMallScope(JdbcClient.StatementSpec spec, Actor actor) {
        return spec.param("hasMallPerm", actor.managementRead() || actor.hasPermission(Permission.MALL_ORDER_VIEW))
                .param("orderScope", mallOrderScope(actor))
                .param("hasCustomerPerm", actor.managementRead() || actor.hasPermission(Permission.CUSTOMER_MANAGE))
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
    }

    private JdbcClient.StatementSpec bindAllBizScope(JdbcClient.StatementSpec spec, Actor actor) {
        return spec.param("hasServicePerm", actor.managementRead() || actor.hasPermission(Permission.SERVICE_ITEM_MANAGE))
                .param("itemScope", serviceItemScope(actor))
                .param("hasMallPerm", actor.managementRead() || actor.hasPermission(Permission.MALL_ORDER_VIEW))
                .param("orderScope", mallOrderScope(actor))
                .param("hasCustomerPerm", actor.managementRead() || actor.hasPermission(Permission.CUSTOMER_MANAGE))
                .param("custScope", customerScope(actor))
                .param("actor", actor.id())
                .param("dept", actor.department())
                .param("canSeeConfidential", actor.canSeeConfidential());
    }

    private BusinessDetail lockBusinessForEdit(Actor actor, String id) {
        BusinessDetail existing = businessDetail(actor, id);
        if (!existing.canEdit()) throw forbidden();
        if (existing.business().customerId() != null) {
            lockCustomer(existing.business().customerId());
        }
        db.sql("SELECT id FROM crm_business WHERE id=? FOR UPDATE").param(id).query(String.class).single();
        existing = businessDetail(actor, id);
        if (!existing.canEdit()) throw forbidden();
        return existing;
    }

    private void validatePeople(Actor actor, BusinessDetail existing, String recorderId, Set<String> participants) {
        if (participants.size() > 100) throw invalid("参与员工最多可选 100 人");
        Set<String> allowed = employees(actor).stream().map(Employee::id).collect(Collectors.toSet());
        Set<String> allowedParticipants = new HashSet<>(allowed);
        if (existing != null) {
            existing.participants().stream().map(Employee::id).forEach(allowedParticipants::add);
            if (recorderId.equals(existing.business().recordedBy()) || recorderId.equals(existing.business().ownerId())) {
                allowed.add(recorderId);
            }
        }
        if (!allowed.contains(recorderId) || !allowedParticipants.containsAll(participants)) {
            throw invalid("经办人及参与员工必须在你的可选范围内");
        }
    }

    private void validateParticipantsOnly(Actor actor, BusinessDetail existing, Set<String> participants) {
        if (participants.size() > 100) throw invalid("参与员工最多可选 100 人");
        Set<String> allowedParticipants = employees(actor).stream().map(Employee::id).collect(Collectors.toSet());
        if (existing != null) {
            existing.participants().stream().map(Employee::id).forEach(allowedParticipants::add);
        }
        if (!allowedParticipants.containsAll(participants)) {
            throw invalid("参与员工必须在你的可选范围内");
        }
    }

    private void saveParticipants(String id, Set<String> participants) {
        db.sql("DELETE FROM crm_participants WHERE business_id=?").param(id).update();
        for (String person : participants) {
            db.sql("INSERT INTO crm_participants (business_id, user_id) VALUES (?, ?)").params(id, person).update();
        }
    }

    private List<Employee> participants(String businessId) {
        return db.sql("""
                SELECT u.id, u.name, u.department FROM crm_participants p JOIN users u ON u.id=p.user_id
                JOIN crm_business b ON b.id=p.business_id
                WHERE p.business_id=? AND (b.kind='MALL_ORDER' OR COALESCE(b.recorded_by,b.owner_id,'')<>p.user_id) ORDER BY u.department, u.name, u.id
                """).param(businessId).query(Employee.class).list();
    }

    String insertCustomer(CustomerInput input) {
        String id = newId();
        CustomerTier tier = input.tier() == null ? CustomerTier.NORMAL : input.tier();
        String normPhone = normalizePhone(input.phone());
        String dept = text(input.department());
        db.sql("INSERT INTO crm_customers (id, name, type, tier, department, phone, phone_normalized, company, notes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, input.name().strip(), input.type().name(), tier.name(), dept, text(input.phone()),
                        normPhone.isEmpty() ? null : normPhone, text(input.company()), text(input.notes()))
                .update();
        return id;
    }

    String insertMembership(String customerId, MembershipInput input) {
        if (input.startsOn() != null && input.endsOn() != null) dates(input.startsOn(), input.endsOn());
        String id = newId();
        BigDecimal saved = input.savedAmount() == null ? BigDecimal.ZERO : input.savedAmount();
        int act = input.activityCount() == null ? 0 : input.activityCount();
        int missed = input.missedPrizeCount() == null ? 0 : input.missedPrizeCount();
        db.sql("""
                INSERT INTO crm_memberships (id, customer_id, kind, tier, starts_on, ends_on, active, notes, saved_amount, activity_count, missed_prize_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(id, customerId, input.kind().name(), input.tier().strip(),
                input.startsOn(), input.endsOn(), input.active(),
                emptyToNull(input.notes()), saved, act, missed).update();
        return id;
    }

    void updateMembership(String membershipId, MembershipInput input) {
        if (input.startsOn() != null && input.endsOn() != null) dates(input.startsOn(), input.endsOn());
        BigDecimal saved = input.savedAmount();
        Integer act = input.activityCount();
        Integer missed = input.missedPrizeCount();
        String notes = emptyToNull(input.notes());
        db.sql("""
                UPDATE crm_memberships
                SET tier=?, starts_on=?, ends_on=?, active=?,
                    notes=COALESCE(?, notes),
                    saved_amount=COALESCE(?, saved_amount),
                    activity_count=COALESCE(?, activity_count),
                    missed_prize_count=COALESCE(?, missed_prize_count)
                WHERE id=?
                """)
                .params(input.tier().strip(), input.startsOn(), input.endsOn(), input.active(),
                        notes, saved, act, missed, membershipId).update();
    }

    private Membership membership(String membershipId, String customerId) {
        return db.sql("""
                SELECT id, customer_id, kind, tier, starts_on, ends_on, active,
                       notes, COALESCE(saved_amount, 0.00) AS saved_amount,
                       COALESCE(activity_count, 0) AS activity_count,
                       COALESCE(missed_prize_count, 0) AS missed_prize_count
                FROM crm_memberships
                WHERE id=? AND customer_id=?
                """).params(membershipId, customerId).query((rs, row) -> new Membership(
                rs.getString("id"), rs.getString("customer_id"),
                MembershipKind.valueOf(rs.getString("kind")), rs.getString("tier"),
                rs.getObject("starts_on", LocalDate.class), rs.getObject("ends_on", LocalDate.class),
                rs.getBoolean("active"), rs.getString("notes"),
                rs.getBigDecimal("saved_amount"), rs.getInt("activity_count"), rs.getInt("missed_prize_count")
        )).optional().orElseThrow(() -> missing("会员资格"));
    }

    void lockCustomer(String id) {
        db.sql("SELECT id FROM crm_customers WHERE id=? FOR UPDATE").param(id).query(String.class).optional()
                .orElseThrow(() -> missing("客户"));
    }

    private void lockAccessibleCustomer(Actor actor, String id) {
        actor.require(Permission.CUSTOMER_MANAGE);
        lockCustomer(id);
        customer(actor, id);
    }

    static String normalizePhone(String raw) {
        if (raw == null) return "";
        String cleaned = raw.strip().replaceAll("[\\s\\-()]", "");
        if (cleaned.startsWith("+86")) cleaned = cleaned.substring(3);
        return cleaned;
    }

    static LocalDate today() {
        return LocalDate.now(COMPANY_ZONE);
    }

    static void dates(LocalDate starts, LocalDate ends) {
        if (ends.isBefore(starts)) throw invalid("结束日期不能早于开始日期");
    }

    static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static String emptyToNull(String value) {
        String text = text(value);
        return text.isEmpty() ? null : text;
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }
}
