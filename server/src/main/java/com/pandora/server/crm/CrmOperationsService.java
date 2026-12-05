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

    private static final String CUSTOMER_COLUMNS = """
            SELECT c.id, c.name, c.type, c.tier, c.phone, c.company, c.notes,
                   o.user_id AS owner_id, u.name AS owner_name,
                   CASE WHEN EXISTS (
                       SELECT 1 FROM crm_memberships m
                       WHERE m.customer_id = c.id AND m.active = TRUE
                         AND m.ends_on BETWEEN :today AND :expiryCutoff
                   ) THEN TRUE ELSE FALSE END AS has_expiring_membership
            FROM crm_customers c
            LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
            LEFT JOIN users u ON u.id = o.user_id
            """;

    private static final String BUSINESS_COLUMNS = """
            SELECT b.id, b.customer_id, c.name AS customer_name, b.kind, b.title, b.business_date,
                   b.status, b.owner_id, u.name AS owner_name, b.notes,
                   CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.business_id = b.id)
                        THEN TRUE ELSE FALSE END AS imported
            FROM crm_business b JOIN crm_customers c ON c.id = b.customer_id
            LEFT JOIN users u ON u.id = b.owner_id
            """;

    /**
     * Customer visibility scope for OPERATIONS:
     * - managementRead (ADMIN/FOUNDER/SHAREHOLDER for summaries) or managementWrite (ADMIN/FOUNDER for details) sees all.
     * - Direct owner always sees their own customers (including CONFIDENTIAL).
     * - DEPT_MANAGER with OPERATIONS sees non-CONFIDENTIAL customers owned by any enabled member in their department.
     * - TEAM_LEAD with OPERATIONS sees non-CONFIDENTIAL customers owned by any enabled EMPLOYEE in their department.
     */
    private static final String CUSTOMER_ACCESS_COND = """
            (:allAccess = TRUE
             OR o.user_id = :actor
             OR (c.tier <> 'CONFIDENTIAL' AND :teamScope = 'DEPT' AND u.enabled = TRUE AND u.department = :dept)
             OR (c.tier <> 'CONFIDENTIAL' AND :teamScope = 'TEAM' AND u.enabled = TRUE AND u.department = :dept AND u.role = 'EMPLOYEE'))
            """;

    private static final String CUSTOMER_SCOPE_FOR_BUSINESS = """
            EXISTS (
                SELECT 1 FROM crm_customer_owners c_scope
                JOIN users c_owner ON c_owner.id = c_scope.user_id
                JOIN crm_customers c_ent ON c_ent.id = c_scope.customer_id
                WHERE c_scope.customer_id = b.customer_id
                  AND (c_scope.user_id = :actor
                       OR (c_ent.tier <> 'CONFIDENTIAL' AND :teamScope = 'DEPT' AND c_owner.enabled = TRUE AND c_owner.department = :dept)
                       OR (c_ent.tier <> 'CONFIDENTIAL' AND :teamScope = 'TEAM' AND c_owner.enabled = TRUE AND c_owner.department = :dept AND c_owner.role = 'EMPLOYEE'))
            )
            """;

    private static final String BUSINESS_SCOPE = "(:allAccess = TRUE OR b.owner_id = :actor OR " + CUSTOMER_SCOPE_FOR_BUSINESS + """
            OR EXISTS (SELECT 1 FROM crm_participants p WHERE p.business_id = b.id AND p.user_id = :actor))
            """;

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

    private String teamScope(Actor actor) {
        if (actor.managementWrite() || actor.managementRead()) return "NONE";
        if (actor.userRole() == User.Role.DEPT_MANAGER && !actor.department().isBlank() && !"待分配".equals(actor.department())) {
            return "DEPT";
        }
        if (actor.userRole() == User.Role.TEAM_LEAD && !actor.department().isBlank() && !"待分配".equals(actor.department())) {
            return "TEAM";
        }
        return "NONE";
    }

    public List<CustomerSummary> customerSummaries(Actor actor) {
        actor.requireRead(Job.OPERATIONS);
        return db.sql("""
                SELECT c.id, c.type, CASE WHEN o.user_id IS NOT NULL THEN TRUE ELSE FALSE END AS assigned
                FROM crm_customers c
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                WHERE """ + CUSTOMER_ACCESS_COND + " ORDER BY c.id")
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(CustomerSummary.class).list();
    }

    public PageResult<CustomerSummary> customerSummariesPage(Actor actor, int page, int size,
                                                             String keyword, CustomerType type) {
        actor.requireRead(Job.OPERATIONS);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE ").append(CUSTOMER_ACCESS_COND);
        if (type != null) where.append(" AND c.type = :type");
        if (!kw.isEmpty()) where.append(" AND LOWER(c.id) LIKE :kw");
        String from = """
                FROM crm_customers c
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                """ + where;
        var countSpec = db.sql("SELECT COUNT(*) " + from)
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department());
        var listSpec = db.sql("SELECT c.id, c.type, CASE WHEN o.user_id IS NOT NULL THEN TRUE ELSE FALSE END AS assigned "
                        + from + " ORDER BY c.id LIMIT :limit OFFSET :offset")
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .param("limit", s)
                .param("offset", (p - 1) * s);
        if (type != null) {
            countSpec = countSpec.param("type", type.name());
            listSpec = listSpec.param("type", type.name());
        }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<CustomerSummary> items = listSpec.query(CustomerSummary.class).list();
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        return new PageResult<>(items, total, p, s, totalPages);
    }

    public List<BusinessSummary> businessSummaries(Actor actor) {
        actor.requireRead(Job.OPERATIONS);
        return db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status,
                       d.order_no, d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount, d.order_status_raw, d.payment_status_raw, d.ordered_at
                FROM crm_business b
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                WHERE """ + BUSINESS_SCOPE + " ORDER BY b.business_date DESC, b.id")
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(this::mapBusinessSummary).list();
    }

    public PageResult<BusinessSummary> businessSummariesPage(Actor actor, int page, int size, String keyword,
                                                             BusinessKind kind, BusinessStatus status,
                                                             LocalDate from, LocalDate to) {
        actor.requireRead(Job.OPERATIONS);
        if (from != null && to != null) dates(from, to);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE ").append(BUSINESS_SCOPE);
        if (kind != null) where.append(" AND b.kind = :kind");
        if (status != null) where.append(" AND b.status = :status");
        if (from != null) where.append(" AND b.business_date >= :from");
        if (to != null) where.append(" AND b.business_date <= :to");
        if (!kw.isEmpty()) {
            where.append("""
                     AND (LOWER(b.id) LIKE :kw OR LOWER(b.customer_id) LIKE :kw
                          OR LOWER(COALESCE(d.order_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.trade_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.tracking_no, '')) LIKE :kw)""");
        }
        String baseFrom = """
                FROM crm_business b
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                """ + where;
        var countSpec = db.sql("SELECT COUNT(*) " + baseFrom)
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department());
        var listSpec = db.sql("""
                SELECT b.id, b.customer_id, b.kind, b.business_date, b.status,
                       d.order_no, d.trade_no, d.express_company, d.tracking_no, d.product_info,
                       d.order_amount, d.paid_amount, d.order_status_raw, d.payment_status_raw, d.ordered_at
                """ + baseFrom + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset")
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .param("limit", s)
                .param("offset", (p - 1) * s);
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
        List<BusinessSummary> items = listSpec.query(this::mapBusinessSummary).list();
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        return new PageResult<>(items, total, p, s, totalPages);
    }

    private BusinessSummary mapBusinessSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String id = rs.getString("id");
        String orderNo = rs.getString("order_no");
        StoreOrderMaskedDetail masked = orderNo == null ? null : new StoreOrderMaskedDetail(
                id, orderNo, rs.getString("trade_no"), rs.getString("express_company"),
                rs.getString("tracking_no"), rs.getString("product_info"),
                rs.getBigDecimal("order_amount"), rs.getBigDecimal("paid_amount"),
                rs.getString("order_status_raw"), rs.getString("payment_status_raw"),
                toLocalDateTime(rs.getTimestamp("ordered_at"))
        );
        return new BusinessSummary(id, rs.getString("customer_id"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getObject("business_date", LocalDate.class),
                BusinessStatus.valueOf(rs.getString("status")),
                masked);
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    public List<BusinessOverviewItem> businessOverview(Actor actor) {
        actor.requireRead(Job.OPERATIONS);
        Map<BusinessKind, BusinessOverviewItem> map = new EnumMap<>(BusinessKind.class);
        for (BusinessKind kind : BusinessKind.values()) {
            map.put(kind, new BusinessOverviewItem(kind, 0, 0, 0, 0, 0));
        }
        List<BusinessOverviewItem> rows = db.sql("""
                SELECT b.kind,
                       COUNT(*) AS total,
                       SUM(CASE WHEN b.status = 'PLANNED' THEN 1 ELSE 0 END) AS planned,
                       SUM(CASE WHEN b.status = 'IN_PROGRESS' THEN 1 ELSE 0 END) AS in_progress,
                       SUM(CASE WHEN b.status = 'COMPLETED' THEN 1 ELSE 0 END) AS completed,
                       SUM(CASE WHEN b.status = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled
                FROM crm_business b
                WHERE """ + BUSINESS_SCOPE + " GROUP BY b.kind")
                .param("allAccess", actor.managementRead())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(BusinessOverviewItem.class).list();
        for (BusinessOverviewItem item : rows) {
            map.put(item.kind(), item);
        }
        return List.copyOf(map.values());
    }

    public List<StaffParticipation> participation(Actor actor) {
        return participation(actor, null, null);
    }

    public List<StaffParticipation> participation(Actor actor, LocalDate from, LocalDate to) {
        if (from != null && to != null) dates(from, to);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id AS business_id, b.kind, b.status, b.business_date,
                       CASE WHEN b.owner_id=:actor THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:actor
                WHERE (b.owner_id=:actor OR p.user_id=:actor)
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
        boolean canOpenCrm = actor.managementWrite() || actor.access().jobs().contains(Job.OPERATIONS);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.kind, b.status, b.business_date, b.title,
                       CASE WHEN b.owner_id=:actor THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:actor
                WHERE (b.owner_id=:actor OR p.user_id=:actor)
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
                    businessNumber(bizId),
                    BusinessKind.valueOf(rs.getString("kind")),
                    BusinessStatus.valueOf(rs.getString("status")),
                    rs.getObject("business_date", LocalDate.class),
                    rs.getBoolean("responsible"),
                    rs.getString("title"),
                    canOpenCrm
            );
        }).list();
    }

    public List<Customer> customers(Actor actor) {
        actor.require(Job.OPERATIONS);
        LocalDate today = today();
        return db.sql(CUSTOMER_COLUMNS + "WHERE " + CUSTOMER_ACCESS_COND + " ORDER BY c.name, c.id")
                .param("today", today)
                .param("expiryCutoff", today.plusDays(MEMBERSHIP_REMINDER_DAYS))
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(Customer.class).list();
    }

    public PageResult<Customer> customersPage(Actor actor, CustomerQueryInput query) {
        actor.require(Job.OPERATIONS);
        int p = Math.max(1, query == null || query.page() == null ? 1 : query.page());
        int s = Math.max(1, Math.min(200, query == null || query.size() == null ? 50 : query.size()));
        String kw = query == null ? "" : text(query.keyword());
        LocalDate today = today();
        LocalDate cutoff = today.plusDays(MEMBERSHIP_REMINDER_DAYS);
        StringBuilder where = new StringBuilder(" WHERE ").append(CUSTOMER_ACCESS_COND);
        if (query != null && query.customerType() != null) where.append(" AND c.type = :ctype");
        if (query != null && query.customerTier() != null) where.append(" AND c.tier = :ctier");
        if (query != null && Boolean.TRUE.equals(query.expiringOnly())) {
            where.append("""
                     AND EXISTS (SELECT 1 FROM crm_memberships m
                                 WHERE m.customer_id = c.id AND m.active = TRUE
                                   AND m.ends_on BETWEEN :today AND :expiryCutoff)""");
        }
        if (!kw.isEmpty()) {
            where.append("""
                     AND (LOWER(c.id) LIKE :kw OR LOWER(c.name) LIKE :kw OR LOWER(COALESCE(c.phone, '')) LIKE :kw
                          OR LOWER(COALESCE(c.phone_normalized, '')) LIKE :kw OR LOWER(COALESCE(c.company, '')) LIKE :kw
                          OR LOWER(COALESCE(u.name, '')) LIKE :kw)""");
        }
        String fromClause = """
                FROM crm_customers c
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                """ + where;
        var countSpec = db.sql("SELECT COUNT(*) " + fromClause)
                .param("today", today).param("expiryCutoff", cutoff)
                .param("allAccess", actor.managementWrite()).param("actor", actor.id())
                .param("teamScope", teamScope(actor)).param("dept", actor.department());
        var listSpec = db.sql(CUSTOMER_COLUMNS + where + " ORDER BY c.name, c.id LIMIT :limit OFFSET :offset")
                .param("today", today).param("expiryCutoff", cutoff)
                .param("allAccess", actor.managementWrite()).param("actor", actor.id())
                .param("teamScope", teamScope(actor)).param("dept", actor.department())
                .param("limit", s).param("offset", (p - 1) * s);
        if (query != null && query.customerType() != null) {
            countSpec = countSpec.param("ctype", query.customerType().name());
            listSpec = listSpec.param("ctype", query.customerType().name());
        }
        if (query != null && query.customerTier() != null) {
            countSpec = countSpec.param("ctier", query.customerTier().name());
            listSpec = listSpec.param("ctier", query.customerTier().name());
        }
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<Customer> items = listSpec.query(Customer.class).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    public Customer customer(Actor actor, String id) {
        actor.require(Job.OPERATIONS);
        LocalDate today = today();
        return db.sql(CUSTOMER_COLUMNS + "WHERE c.id = :id AND " + CUSTOMER_ACCESS_COND)
                .param("id", id)
                .param("today", today)
                .param("expiryCutoff", today.plusDays(MEMBERSHIP_REMINDER_DAYS))
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(Customer.class).optional().orElseThrow(() -> missing("客户"));
    }

    public DuplicateCheckResult checkDuplicate(Actor actor, DuplicateCheckInput input) {
        actor.require(Job.OPERATIONS);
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
                       CASE WHEN """ + CUSTOMER_ACCESS_COND + " THEN TRUE ELSE FALSE END AS accessible " + """
                FROM crm_customers c
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                WHERE (""" + cond + ")" + (excludeId.isEmpty() ? "" : " AND c.id <> :excludeId") + " ORDER BY c.name, c.id";
        var spec = db.sql(sql)
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department());
        if (!normPhone.isEmpty()) spec = spec.param("normPhone", normPhone);
        if (!company.isEmpty()) spec = spec.param("companyLower", company.toLowerCase(Locale.ROOT));
        if (!excludeId.isEmpty()) spec = spec.param("excludeId", excludeId);

        record Hit(String id, String name, String phone, String company, boolean accessible) {}
        List<Hit> hits = spec.query(Hit.class).list();
        List<DuplicateMatch> visible = new ArrayList<>();
        int hidden = 0;
        for (Hit h : hits) {
            if (h.accessible()) {
                visible.add(new DuplicateMatch(h.id(), h.name(), h.phone(), h.company()));
            } else {
                hidden++;
            }
        }
        return new DuplicateCheckResult(!visible.isEmpty() || hidden > 0, visible, hidden);
    }

    @Transactional
    public Customer mergeCustomer(Actor actor, String targetId, String sourceId) {
        actor.requireManagement();
        if (targetId.equals(sourceId)) throw invalid("不能将客户与自身合并");
        // Lock in deterministic order to avoid deadlocks.
        String first = targetId.compareTo(sourceId) < 0 ? targetId : sourceId;
        String second = targetId.compareTo(sourceId) < 0 ? sourceId : targetId;
        lockCustomer(first);
        lockCustomer(second);
        db.sql("UPDATE crm_memberships SET customer_id = ? WHERE customer_id = ?").params(targetId, sourceId).update();
        db.sql("UPDATE crm_business SET customer_id = ? WHERE customer_id = ?").params(targetId, sourceId).update();
        String targetOwner = db.sql("SELECT user_id FROM crm_customer_owners WHERE customer_id = ?")
                .param(targetId).query(String.class).optional().orElse(null);
        String sourceOwner = db.sql("SELECT user_id FROM crm_customer_owners WHERE customer_id = ?")
                .param(sourceId).query(String.class).optional().orElse(null);
        db.sql("DELETE FROM crm_customer_owners WHERE customer_id = ?").param(sourceId).update();
        if (targetOwner == null && sourceOwner != null) {
            db.sql("INSERT INTO crm_customer_owners (customer_id, user_id) VALUES (?, ?)").params(targetId, sourceOwner).update();
        }
        db.sql("DELETE FROM crm_customers WHERE id = ?").param(sourceId).update();
        return customer(actor, targetId);
    }

    public List<Employee> employees(Actor actor) {
        actor.require(Job.OPERATIONS);
        return db.sql("""
                SELECT id, name, department FROM users WHERE enabled = TRUE AND role NOT IN ('ADMIN', 'SHAREHOLDER')
                ORDER BY department, name, id
                """).query(Employee.class).list();
    }

    @Transactional
    public Customer saveCustomer(Actor actor, String id, CustomerInput input) {
        actor.require(Job.OPERATIONS);
        String owner = emptyToNull(input.ownerId());
        Customer existing = id == null ? null : customer(actor, id);
        if (!actor.managementWrite()) {
            if (id == null) {
                if (owner != null && !owner.equals(actor.id())) throw forbidden();
                owner = actor.id();
            } else {
                // Non-management team leads / dept managers editing a subordinate's customer keep the existing owner.
                if (owner != null && !owner.equals(existing.ownerId())) throw forbidden();
                owner = existing.ownerId();
            }
        }
        CustomerTier tier = input.tier() == null ? (existing != null && existing.tier() != null ? existing.tier() : CustomerTier.NORMAL) : input.tier();
        if (tier == CustomerTier.CONFIDENTIAL && !actor.managementWrite() && !Objects.equals(owner, actor.id())) {
            throw forbidden();
        }
        if (id != null) lockAccessibleCustomer(actor, id);
        boolean ownerUnchanged = existing != null && Objects.equals(owner, existing.ownerId());
        if (owner != null && !ownerUnchanged && db.sql("""
                SELECT COUNT(*) FROM users u JOIN crm_roles r ON r.user_id = u.id
                WHERE u.id = ? AND u.enabled = TRUE AND r.role = 'OPERATIONS'
                """).param(owner).query(Long.class).single() == 0) {
            throw invalid("客户负责人必须是已启用的业务运营人员");
        }
        if (id == null) {
            id = insertCustomer(new CustomerInput(input.name(), input.type(), input.phone(), input.company(), input.notes(), owner, tier));
        } else {
            String normPhone = normalizePhone(input.phone());
            db.sql("UPDATE crm_customers SET name=?, type=?, tier=?, phone=?, phone_normalized=?, company=?, notes=? WHERE id=?")
                    .params(input.name().strip(), input.type().name(), tier.name(), text(input.phone()),
                            normPhone.isEmpty() ? null : normPhone, text(input.company()),
                            text(input.notes()), id).update();
        }
        db.sql("DELETE FROM crm_customer_owners WHERE customer_id=?").param(id).update();
        if (owner != null) {
            db.sql("INSERT INTO crm_customer_owners (customer_id, user_id) VALUES (?, ?)").params(id, owner).update();
        }
        return customer(actor, id);
    }

    public List<Employee> customerOwners(Actor actor) {
        actor.requireManagement();
        return db.sql("""
                SELECT u.id, u.name, u.department FROM users u JOIN crm_roles r ON r.user_id=u.id
                WHERE u.enabled=TRUE AND r.role='OPERATIONS' ORDER BY u.department, u.name, u.id
                """).query(Employee.class).list();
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
        List<Membership> memberships = db.sql("""
                SELECT id, customer_id, kind, tier, starts_on, ends_on, active,
                       notes, COALESCE(saved_amount, 0.00) AS saved_amount,
                       COALESCE(activity_count, 0) AS activity_count,
                       COALESCE(missed_prize_count, 0) AS missed_prize_count
                FROM crm_memberships WHERE customer_id=? ORDER BY ends_on DESC, id
                """).param(id).query(Membership.class).list();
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
        List<Business> business = db.sql(BUSINESS_COLUMNS + "WHERE b.customer_id=? ORDER BY b.business_date DESC, b.id")
                .param(id).query(Business.class).list();
        long completedCount = business.stream().filter(b -> b.status() == BusinessStatus.COMPLETED).count();
        long totalEnt = entitlements.stream().mapToLong(Entitlement::quantity).sum();
        long usedEnt = entitlements.stream().mapToLong(Entitlement::used).sum();
        BigDecimal received = actor.managementWrite() ? db.sql("""
                SELECT COALESCE(SUM(r.amount), 0) FROM crm_revenue r
                JOIN crm_business b ON b.id = r.business_id
                WHERE b.customer_id = ? AND r.status = 'RECEIVED'
                """).param(id).query(BigDecimal.class).single() : null;
        CustomerStats stats = new CustomerStats(business.size(), completedCount, received, totalEnt, usedEnt);
        return new CustomerDetail(profile, memberships, entitlements, usage, business, stats);
    }

    @Transactional
    public String saveMembership(Actor actor, String customerId, String membershipId, MembershipInput input) {
        lockAccessibleCustomer(actor, customerId);
        if (membershipId == null) {
            String id = insertMembership(customerId, input);
            if (input.initialEntitlements() != null) {
                for (EntitlementInput ent : input.initialEntitlements()) {
                    String entId = newId();
                    db.sql("INSERT INTO crm_entitlements (id, membership_id, name, quantity) VALUES (?, ?, ?, ?)")
                            .params(entId, id, ent.name().strip(), ent.quantity()).update();
                }
            }
            return id;
        }
        Membership existing = membership(membershipId, customerId);
        if (existing.kind() != input.kind()) throw invalid("已建档会员资格的类型不可更改");
        dates(input.startsOn(), input.endsOn());
        updateMembership(membershipId, input);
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
            boolean matchesCustomer = db.sql("SELECT COUNT(*) FROM crm_business WHERE id=? AND customer_id=?")
                    .params(businessId, customerId).query(Long.class).single() > 0;
            if (!matchesCustomer) throw invalid("关联的业务记录不属于当前客户");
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

    public List<Business> business(Actor actor) {
        actor.require(Job.OPERATIONS);
        String columns = BUSINESS_COLUMNS.replace("c.name AS customer_name",
                "CASE WHEN :allAccess=TRUE OR " + CUSTOMER_SCOPE_FOR_BUSINESS + " THEN c.name ELSE NULL END AS customer_name");
        return db.sql(columns + "WHERE " + BUSINESS_SCOPE + " ORDER BY b.business_date DESC, b.id")
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(Business.class).list();
    }

    public PageResult<Business> businessPage(Actor actor, BusinessQueryInput query) {
        actor.require(Job.OPERATIONS);
        if (query != null && query.dateFrom() != null && query.dateTo() != null) {
            dates(query.dateFrom(), query.dateTo());
        }
        int p = Math.max(1, query == null || query.page() == null ? 1 : query.page());
        int s = Math.max(1, Math.min(200, query == null || query.size() == null ? 50 : query.size()));
        String kw = query == null ? "" : text(query.keyword());
        StringBuilder where = new StringBuilder(" WHERE ").append(BUSINESS_SCOPE);
        if (query != null && query.businessKind() != null) where.append(" AND b.kind = :bkind");
        if (query != null && query.businessStatus() != null) where.append(" AND b.status = :bstatus");
        if (query != null && query.dateFrom() != null) where.append(" AND b.business_date >= :dateFrom");
        if (query != null && query.dateTo() != null) where.append(" AND b.business_date <= :dateTo");
        if (!kw.isEmpty()) {
            where.append(" AND (LOWER(b.id) LIKE :kw OR LOWER(b.title) LIKE :kw OR LOWER(COALESCE(u.name, '')) LIKE :kw")
                    .append(" OR LOWER(COALESCE(d.order_no, '')) LIKE :kw OR LOWER(COALESCE(d.trade_no, '')) LIKE :kw")
                    .append(" OR ((:allAccess = TRUE OR ").append(CUSTOMER_SCOPE_FOR_BUSINESS).append(") AND LOWER(c.name) LIKE :kw))");
        }
        String baseJoin = """
                FROM crm_business b JOIN crm_customers c ON c.id = b.customer_id
                LEFT JOIN users u ON u.id = b.owner_id
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                """ + where;
        String selectCols = "SELECT b.id, b.customer_id, CASE WHEN :allAccess=TRUE OR "
                + CUSTOMER_SCOPE_FOR_BUSINESS + """
                 THEN c.name ELSE NULL END AS customer_name,
                       b.kind, b.title, b.business_date, b.status, b.owner_id, u.name AS owner_name, b.notes,
                       CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.business_id = b.id)
                            THEN TRUE ELSE FALSE END AS imported
                """;
        var countSpec = db.sql("SELECT COUNT(*) " + baseJoin)
                .param("allAccess", actor.managementWrite()).param("actor", actor.id())
                .param("teamScope", teamScope(actor)).param("dept", actor.department());
        var listSpec = db.sql(selectCols + baseJoin + " ORDER BY b.business_date DESC, b.id LIMIT :limit OFFSET :offset")
                .param("allAccess", actor.managementWrite()).param("actor", actor.id())
                .param("teamScope", teamScope(actor)).param("dept", actor.department())
                .param("limit", s).param("offset", (p - 1) * s);
        if (query != null && query.businessKind() != null) {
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
        if (!kw.isEmpty()) {
            String like = "%" + kw.toLowerCase(Locale.ROOT) + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }
        long total = countSpec.query(Long.class).single();
        List<Business> items = listSpec.query(Business.class).list();
        return new PageResult<>(items, total, p, s, (int) Math.max(1, (total + s - 1) / s));
    }

    @Transactional(readOnly = true)
    public BusinessDetail businessDetail(Actor actor, String id) {
        actor.require(Job.OPERATIONS);
        Business business = db.sql(BUSINESS_COLUMNS + "WHERE b.id=:id AND " + BUSINESS_SCOPE)
                .param("id", id)
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(Business.class).optional().orElseThrow(() -> missing("业务记录"));
        boolean canViewCustomer = actor.managementWrite() || db.sql("""
                SELECT COUNT(*) FROM crm_customers c
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                WHERE c.id = :customerId AND """ + CUSTOMER_ACCESS_COND)
                .param("customerId", business.customerId())
                .param("allAccess", false)
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query(Long.class).single() > 0;
        if (!canViewCustomer) {
            business = new Business(business.id(), business.customerId(), null, business.kind(), business.title(),
                    business.businessDate(), business.status(), business.ownerId(), business.ownerName(),
                    business.notes(), business.imported());
        }
        List<BusinessPayment> payments = actor.managementWrite() ? db.sql("""
                SELECT status, SUM(amount) AS amount FROM crm_revenue WHERE business_id=? GROUP BY status
                """).param(id).query(BusinessPayment.class).list() : List.of();
        Employee responsible = business.ownerId() == null ? null : db.sql("""
                SELECT id, name, department FROM users WHERE id=?
                """).param(business.ownerId()).query(Employee.class).optional().orElse(null);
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
                rs.getBigDecimal("order_amount"), rs.getBigDecimal("paid_amount"),
                rs.getString("order_status_raw"), rs.getString("payment_status_raw"),
                toLocalDateTime(rs.getTimestamp("ordered_at"))
        )).optional().orElse(null);
        boolean canEdit = canViewCustomer || actor.id().equals(business.ownerId());
        return new BusinessDetail(business, participants(id), canEdit, canViewCustomer, payments, responsible, storeOrder);
    }

    public record AppMallOrderExportRow(String userName, LocalDate membershipEndsOn, String memberNotes,
                                        BigDecimal memberSavedAmount, int activityCount, int missedPrizeCount,
                                        String orderNo, String consignee, String phone, String shippingAddress,
                                        String tradeNo, String expressCompany, String trackingNo, String productInfo,
                                        BigDecimal orderAmount, BigDecimal paidAmount,
                                        String orderStatusRaw, LocalDateTime orderedAt, String paymentStatusRaw) {}

    public List<AppMallOrderExportRow> appMallOrdersForExport(Actor actor) {
        actor.require(Job.OPERATIONS);
        return db.sql("""
                SELECT CASE WHEN """ + CUSTOMER_ACCESS_COND + " THEN TRUE ELSE FALSE END AS can_view_customer," + """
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
                JOIN crm_customers c ON c.id = b.customer_id
                LEFT JOIN crm_customer_owners o ON o.customer_id = c.id
                LEFT JOIN users u ON u.id = o.user_id
                LEFT JOIN crm_memberships m ON m.id = (
                    SELECT m2.id FROM crm_memberships m2
                    WHERE m2.customer_id = c.id AND m2.kind = 'MALL'
                    ORDER BY m2.ends_on DESC, m2.id LIMIT 1
                )
                WHERE """ + BUSINESS_SCOPE + " ORDER BY d.ordered_at DESC, d.order_no")
                .param("allAccess", actor.managementWrite())
                .param("actor", actor.id())
                .param("teamScope", teamScope(actor))
                .param("dept", actor.department())
                .query((rs, rowNum) -> {
                    boolean canView = rs.getBoolean("can_view_customer");
                    return new AppMallOrderExportRow(
                            canView ? rs.getString("user_name") : "受保护客户",
                            rs.getObject("membership_ends_on", LocalDate.class),
                            rs.getString("member_notes"),
                            rs.getBigDecimal("member_saved_amount"),
                            rs.getInt("activity_count"),
                            rs.getInt("missed_prize_count"),
                            rs.getString("order_no"),
                            canView ? rs.getString("consignee") : "",
                            canView ? rs.getString("phone") : "",
                            canView ? rs.getString("shipping_address") : "",
                            rs.getString("trade_no"),
                            rs.getString("express_company"),
                            rs.getString("tracking_no"),
                            rs.getString("product_info"),
                            rs.getBigDecimal("order_amount"),
                            rs.getBigDecimal("paid_amount"),
                            rs.getString("order_status_raw"),
                            toLocalDateTime(rs.getTimestamp("ordered_at")),
                            rs.getString("payment_status_raw")
                    );
                }).list();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String saveBusiness(Actor actor, String id, BusinessInput input) {
        BusinessDetail existing = id == null ? null : lockBusinessForEdit(actor, id);
        if (existing == null) lockAccessibleCustomer(actor, input.customerId());
        if (existing != null) {
            if (!existing.business().customerId().equals(input.customerId())) throw invalid("业务所属客户不可更换");
            if (existing.business().imported()) throw invalid("商城订单请通过导入更新");
        }
        validatePeople(actor, existing, input.ownerId(), input.participants());
        if (id == null) {
            id = newId();
            db.sql("""
                    INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, owner_id, notes)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(id, input.customerId(), input.kind().name(), input.title().strip(),
                    input.businessDate(), input.status().name(), input.ownerId(), text(input.notes())).update();
        } else {
            db.sql("UPDATE crm_business SET kind=?, title=?, business_date=?, status=?, owner_id=?, notes=? WHERE id=?")
                    .params(input.kind().name(), input.title().strip(), input.businessDate(), input.status().name(),
                            input.ownerId(), text(input.notes()), id).update();
        }
        saveParticipants(id, input.participants());
        return id;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteBusiness(Actor actor, String id) {
        BusinessDetail existing = lockBusinessForEdit(actor, id);
        if (existing.business().imported()) throw invalid("商城导入订单不可直接删除");
        long revenueCount = db.sql("SELECT COUNT(*) FROM crm_revenue WHERE business_id = ?").param(id).query(Long.class).single();
        if (revenueCount > 0) throw invalid("该业务已关联营收记录，请先处理营收后再作废或删除");
        long usageCount = db.sql("SELECT COUNT(*) FROM crm_usage WHERE business_id = ? AND voided = FALSE").param(id).query(Long.class).single();
        if (usageCount > 0) throw invalid("该业务已关联有效会员核销记录，请先撤销核销后再删除");
        db.sql("UPDATE crm_usage SET business_id = NULL WHERE business_id = ?").param(id).update();
        db.sql("DELETE FROM crm_participants WHERE business_id = ?").param(id).update();
        db.sql("DELETE FROM crm_business WHERE id = ?").param(id).update();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String assignBusinessStaff(Actor actor, String id, BusinessStaffInput input) {
        BusinessDetail existing = lockBusinessForEdit(actor, id);
        if (!existing.business().imported()) throw invalid("请在业务编辑中调整人员");
        validatePeople(actor, existing, input.ownerId(), input.participants());
        db.sql("UPDATE crm_business SET owner_id=? WHERE id=?").params(input.ownerId(), id).update();
        saveParticipants(id, input.participants());
        return id;
    }

    public record ExpiringMembership(String id, String customerId, LocalDate endsOn, String ownerId) {}

    @Scheduled(cron = "${pandora.crm.reminders-cron:0 0 9 * * *}", zone = "Asia/Shanghai")
    @Transactional
    public void remindExpiringMemberships() {
        if (notifications == null) return;
        List<String> managers = db.sql("SELECT id FROM users WHERE enabled = TRUE AND role IN ('ADMIN', 'FOUNDER')")
                .query(String.class).list();
        LocalDate today = today();
        List<ExpiringMembership> expiring = db.sql("""
                SELECT m.id, m.customer_id, m.ends_on, o.user_id AS owner_id
                FROM crm_memberships m
                LEFT JOIN crm_customer_owners o ON o.customer_id = m.customer_id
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
            if (m.ownerId() != null) {
                boolean activeOwner = db.sql("SELECT COUNT(*) FROM users WHERE id = ? AND enabled = TRUE")
                        .param(m.ownerId()).query(Long.class).single() > 0;
                if (activeOwner) recipients.add(m.ownerId());
            }
            if (!recipients.isEmpty()) {
                notifications.publish(new ArrayList<>(recipients), "membership-expiry", m.customerId(),
                        "会员/年卡到期提醒",
                        "有客户会员资格将在 30 天内到期（到期日 " + m.endsOn() + "），请在 App「客户与业务」中筛选即将到期客户跟进续费。");
            }
        }
    }

    private BusinessDetail lockBusinessForEdit(Actor actor, String id) {
        BusinessDetail existing = businessDetail(actor, id);
        if (!existing.canEdit()) throw forbidden();
        lockCustomer(existing.business().customerId());
        db.sql("SELECT id FROM crm_business WHERE id=? FOR UPDATE").param(id).query(String.class).single();
        existing = businessDetail(actor, id);
        if (!existing.canEdit()) throw forbidden();
        return existing;
    }

    private void validatePeople(Actor actor, BusinessDetail existing, String ownerId, Set<String> participants) {
        if (participants.size() > 100) throw invalid("参与员工最多可选 100 人");
        Set<String> allowed = employees(actor).stream().map(Employee::id).collect(Collectors.toSet());
        Set<String> allowedParticipants = new HashSet<>(allowed);
        if (existing != null) {
            existing.participants().stream().map(Employee::id).forEach(allowedParticipants::add);
            if (ownerId.equals(existing.business().ownerId())) allowed.add(ownerId);
        }
        if (!allowed.contains(ownerId) || !allowedParticipants.containsAll(participants)) {
            throw invalid("负责人及参与员工必须在你的可选范围内");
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
                WHERE p.business_id=? ORDER BY u.department, u.name, u.id
                """).param(businessId).query(Employee.class).list();
    }

    String insertCustomer(CustomerInput input) {
        String id = newId();
        CustomerTier tier = input.tier() == null ? CustomerTier.NORMAL : input.tier();
        String normPhone = normalizePhone(input.phone());
        db.sql("INSERT INTO crm_customers (id, name, type, tier, phone, phone_normalized, company, notes) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, input.name().strip(), input.type().name(), tier.name(), text(input.phone()),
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
                """).params(membershipId, customerId).query(Membership.class).optional()
                .orElseThrow(() -> missing("会员资格"));
    }

    void lockCustomer(String id) {
        db.sql("SELECT id FROM crm_customers WHERE id=? FOR UPDATE").param(id).query(String.class).optional()
                .orElseThrow(() -> missing("客户"));
    }

    private void lockAccessibleCustomer(Actor actor, String id) {
        actor.require(Job.OPERATIONS);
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
