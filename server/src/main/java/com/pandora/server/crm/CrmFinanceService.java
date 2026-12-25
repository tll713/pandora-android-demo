package com.pandora.server.crm;

import com.pandora.server.service.WriteReceiptService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;
import static com.pandora.server.crm.CrmOperationsService.*;

@Service
public class CrmFinanceService {
    private static final Pattern SAFE_REFERENCE = Pattern.compile("^[A-Za-z0-9._/-]{1,100}$");
    private static final Pattern CN_MOBILE_EMBEDDED = Pattern.compile("(^|[^0-9])1[3-9][0-9]{9}([^0-9]|$)");
    // Reimport preserves the decision only for the same paid amount and payment status.
    static final String RESET_REVIEW = "confirmed_refund=CASE WHEN amount=? AND status=? THEN confirmed_refund ELSE NULL END, ";
    // The ledger and customer card both show gross receipts before refunds.
    static final String RECEIVED_AMOUNT = """
            CASE WHEN r.status='RECEIVED' OR (r.status='REFUNDED' AND s.revenue_id IS NOT NULL)
                       OR (r.status='REVIEW' AND r.confirmed_refund IS NOT NULL)
                 THEN r.amount ELSE 0 END""";
    private final JdbcClient db;
    private final WriteReceiptService writeReceipts;

    public CrmFinanceService(JdbcClient db) {
        this(db, null);
    }

    @Autowired
    public CrmFinanceService(JdbcClient db, @Autowired(required = false) WriteReceiptService writeReceipts) {
        this.db = db;
        this.writeReceipts = writeReceipts;
    }

    static String validateReferenceNo(String raw) {
        String value = text(raw);
        if (value.isEmpty()) return "";
        if (!SAFE_REFERENCE.matcher(value).matches() || CN_MOBILE_EMBEDDED.matcher(value).find()) {
            throw invalid("流水单号仅支持 100 位以内的字母、数字及 - _ / .，且不得包含手机号或姓名等个人信息");
        }
        return value;
    }

    static String validateDescription(String raw) {
        String value = text(raw);
        if (value.isEmpty()) return null;
        if (CN_MOBILE_EMBEDDED.matcher(value).find()) {
            throw invalid("收入摘要中不得包含手机号等个人隐私信息");
        }
        return value;
    }

    public List<RevenueBusiness> businessChoices(Actor actor) {
        actor.require(Permission.FINANCE_MANAGE);
        DataScope scope = actor.managementWrite() ? DataScope.ALL : actor.scopeOf(Permission.FINANCE_MANAGE);
        StringBuilder sql = new StringBuilder("""
                SELECT b.id, b.kind, b.business_date FROM crm_business b
                WHERE b.kind <> 'MALL_ORDER'
                  AND NOT EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.business_id=b.id)
                """);
        if (scope == DataScope.DEPARTMENT) {
            sql.append("""
                     AND (b.department = :dept OR (b.customer_id IS NOT NULL AND EXISTS (
                         SELECT 1 FROM crm_customers c_fin WHERE c_fin.id = b.customer_id AND c_fin.department = :dept)))
                    """).append(CONFIDENTIAL_BUSINESS_FINANCE_GUARD);
        } else if (scope == DataScope.ASSIGNED) {
            sql.append("""
                     AND (COALESCE(b.recorded_by, b.owner_id) = :actor
                          OR EXISTS (SELECT 1 FROM crm_participants p WHERE p.business_id = b.id AND p.user_id = :actor)
                          OR (b.customer_id IS NOT NULL AND EXISTS (
                              SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = b.customer_id AND cg.user_id = :actor)))
                    """).append(CONFIDENTIAL_BUSINESS_FINANCE_GUARD);
        }
        sql.append(" ORDER BY b.business_date DESC, b.id");
        return bindFinanceScope(db.sql(sql.toString()), actor, scope).query((rs, row) -> new RevenueBusiness(
                rs.getString("id"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getObject("business_date", LocalDate.class),
                null
        )).list();
    }

    @Transactional(readOnly = true)
    public RevenueReport report(Actor actor, LocalDate from, LocalDate to) {
        return report(actor, from, to, null, null, null, null, null, null);
    }

    @Transactional(readOnly = true)
    public RevenueReport report(Actor actor, LocalDate from, LocalDate to, Integer page, Integer size,
                                String keyword, BusinessKind kind, RevenueStatus status) {
        return report(actor, from, to, page, size, keyword, kind, status, null);
    }

    @Transactional(readOnly = true)
    public RevenueReport report(Actor actor, LocalDate from, LocalDate to, Integer page, Integer size,
                                String keyword, BusinessKind kind, RevenueStatus status, RevenueSourceType sourceType) {
        actor.requireRead(Permission.FINANCE_VIEW);
        dates(from, to);

        DataScope finScope = actor.managementRead() ? DataScope.ALL : actor.scopeOf(Permission.FINANCE_VIEW);
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE r.entry_date BETWEEN :from AND :to");
        where.append(scopeCondition(finScope));

        if (kind != null) where.append(" AND b.kind = :kind");
        if (sourceType != null) where.append(" AND COALESCE(r.source_type, 'SERVICE_ITEM') = :sourceType");
        if (status != null) where.append(" AND CASE WHEN r.status='REVIEW' AND r.confirmed_refund IS NOT NULL THEN 'PARTIAL' ELSE r.status END = :status");
        if (!kw.isEmpty()) {
            where.append(" " + """
                     AND (LOWER(COALESCE(b.id, '')) LIKE :kw
                          OR LOWER(COALESCE(r.reference_no, '')) LIKE :kw
                          OR LOWER(COALESCE(d.order_no, '')) LIKE :kw
                          OR LOWER(COALESCE(r.description, '')) LIKE :kw
                          OR LOWER(COALESCE(r.customer_id, '')) LIKE :kw
                          OR LOWER(COALESCE(b.kind, '')) LIKE :kw)""");
        }

        String baseJoin = """
                FROM crm_revenue r
                LEFT JOIN crm_business b ON b.id = r.business_id
                LEFT JOIN crm_store_order_details d ON d.business_id = b.id
                """ + where;
        String selectCols = """
                SELECT r.id, r.business_id, b.kind, r.entry_date, r.amount, r.status,
                       COALESCE(r.reference_no, '') AS reference_no,
                       CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.revenue_id=r.id)
                            THEN TRUE ELSE FALSE END AS imported,
                       d.order_no, d.order_amount,
                       COALESCE(r.source_type, CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s2 WHERE s2.revenue_id=r.id)
                            THEN 'MALL_ORDER' ELSE 'SERVICE_ITEM' END) AS source_type,
                       COALESCE(r.customer_id, b.customer_id) AS customer_id,
                       r.description, r.original_revenue_id, r.confirmed_refund,
                       CASE WHEN r.source_type='MALL_ORDER' AND r.confirmed_refund IS NULL THEN NULL ELSE r.refund_reason END AS refund_reason
                """;

        // totals 保持完整查询时段与权限范围聚合（不随当前关键字/分页切片收缩，仅按时段与权限汇总）
        StringBuilder totalsWhere = new StringBuilder(" WHERE r.entry_date BETWEEN :from AND :to");
        totalsWhere.append(scopeCondition(finScope));

        String totalsSql = """
                SELECT COALESCE(r.source_type, CASE WHEN s.revenue_id IS NOT NULL THEN 'MALL_ORDER' ELSE 'SERVICE_ITEM' END) AS src_type,
                       b.kind AS biz_kind,
                       SUM(%s) AS received,
                       SUM(CASE WHEN r.status='REFUNDED' THEN r.amount
                                 WHEN r.status='REVIEW' THEN COALESCE(r.confirmed_refund,0) ELSE 0 END) AS refunded,
                       SUM(CASE WHEN r.status='REVIEW' AND r.confirmed_refund IS NULL THEN 1 ELSE 0 END) AS review_count,
                       SUM(CASE WHEN r.status='PENDING' THEN r.amount ELSE 0 END) AS pending,
                       SUM(CASE WHEN r.status='RECEIVED' THEN r.amount
                                WHEN r.status='REVIEW' AND r.confirmed_refund IS NOT NULL THEN r.amount-r.confirmed_refund
                                 WHEN r.status='REFUNDED' AND s.revenue_id IS NULL THEN -r.amount ELSE 0 END) AS net
                FROM crm_revenue r
                LEFT JOIN crm_business b ON b.id=r.business_id
                LEFT JOIN crm_store_orders s ON s.revenue_id=r.id
                """.formatted(RECEIVED_AMOUNT) + totalsWhere + " GROUP BY src_type, b.kind ORDER BY src_type, b.kind";

        var totalsSpec = bindFinanceScope(db.sql(totalsSql).param("from", from).param("to", to), actor, finScope);
        List<RevenueTotal> totals = totalsSpec.query((rs, row) -> {
            RevenueSourceType st = parseSourceType(rs.getString("src_type"));
            String kindStr = rs.getString("biz_kind");
            BusinessKind bk = kindStr == null ? null : BusinessKind.valueOf(kindStr);
            return new RevenueTotal(
                    bk,
                    st,
                    totalLabel(st, bk),
                    rs.getBigDecimal("received"),
                    rs.getBigDecimal("refunded"),
                    rs.getBigDecimal("pending"),
                    rs.getBigDecimal("net"), rs.getLong("review_count")
            );
        }).list();

        String like = kw.isEmpty() ? null : "%" + kw.toLowerCase(Locale.ROOT) + "%";
        if (page == null) {
            var listSpec = bindFinanceScope(db.sql(selectCols + baseJoin + " ORDER BY r.entry_date DESC, r.id")
                    .param("from", from).param("to", to), actor, finScope);
            if (kind != null) listSpec = listSpec.param("kind", kind.name());
            if (sourceType != null) listSpec = listSpec.param("sourceType", sourceType.name());
            if (status != null) listSpec = listSpec.param("status", status.name());
            if (like != null) listSpec = listSpec.param("kw", like);
            List<Revenue> entries = listSpec.query(this::mapRevenue).list();
            return new RevenueReport(entries, totals);
        }

        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size == null ? 20 : size));
        var countSpec = bindFinanceScope(db.sql("SELECT COUNT(*) " + baseJoin).param("from", from).param("to", to), actor, finScope);
        var listSpec = bindFinanceScope(db.sql(selectCols + baseJoin + " ORDER BY r.entry_date DESC, r.id LIMIT :limit OFFSET :offset")
                .param("from", from).param("to", to).param("limit", s).param("offset", (p - 1) * s), actor, finScope);
        if (kind != null) { countSpec = countSpec.param("kind", kind.name()); listSpec = listSpec.param("kind", kind.name()); }
        if (sourceType != null) { countSpec = countSpec.param("sourceType", sourceType.name()); listSpec = listSpec.param("sourceType", sourceType.name()); }
        if (status != null) { countSpec = countSpec.param("status", status.name()); listSpec = listSpec.param("status", status.name()); }
        if (like != null) { countSpec = countSpec.param("kw", like); listSpec = listSpec.param("kw", like); }
        long total = countSpec.query(Long.class).single();
        List<Revenue> entries = listSpec.query(this::mapRevenue).list();
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        return new RevenueReport(entries, totals, total, p, s, totalPages);
    }

    private static final String CONFIDENTIAL_BUSINESS_FINANCE_GUARD = """
             AND (:canSeeConfidential = TRUE OR b.customer_id IS NULL OR NOT EXISTS (
                  SELECT 1 FROM crm_customers c_fc1 WHERE c_fc1.id = b.customer_id AND c_fc1.tier = 'CONFIDENTIAL'))""";

    private static final String CONFIDENTIAL_FINANCE_GUARD = """
             AND (:canSeeConfidential = TRUE OR (
                  (b.customer_id IS NULL OR NOT EXISTS (SELECT 1 FROM crm_customers c_fc1 WHERE c_fc1.id = b.customer_id AND c_fc1.tier = 'CONFIDENTIAL'))
                  AND (r.customer_id IS NULL OR NOT EXISTS (SELECT 1 FROM crm_customers c_fc2 WHERE c_fc2.id = r.customer_id AND c_fc2.tier = 'CONFIDENTIAL'))
             ))""";

    private static String scopeCondition(DataScope finScope) {
        if (finScope == DataScope.DEPARTMENT) {
            return " " + """
                     AND ((b.id IS NOT NULL AND b.department = :dept)
                          OR (b.customer_id IS NOT NULL AND EXISTS (
                              SELECT 1 FROM crm_customers c_fin WHERE c_fin.id = b.customer_id AND c_fin.department = :dept))
                          OR (r.customer_id IS NOT NULL AND EXISTS (
                              SELECT 1 FROM crm_customers c_rev WHERE c_rev.id = r.customer_id AND c_rev.department = :dept)))"""
                    + CONFIDENTIAL_FINANCE_GUARD;
        } else if (finScope == DataScope.ASSIGNED) {
            return " " + """
                     AND ((b.id IS NOT NULL AND (
                             COALESCE(b.recorded_by, b.owner_id) = :actor
                             OR EXISTS (SELECT 1 FROM crm_participants p WHERE p.business_id = b.id AND p.user_id = :actor)
                             OR EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = b.customer_id AND cg.user_id = :actor)))
                          OR (r.customer_id IS NOT NULL AND EXISTS (
                             SELECT 1 FROM crm_customer_grants cg2 WHERE cg2.customer_id = r.customer_id AND cg2.user_id = :actor)))"""
                    + CONFIDENTIAL_FINANCE_GUARD;
        }
        return "";
    }

    private JdbcClient.StatementSpec bindFinanceScope(JdbcClient.StatementSpec spec, Actor actor, DataScope finScope) {
        if (finScope == DataScope.DEPARTMENT && hasValidDepartment(actor.department())) {
            spec = spec.param("dept", actor.department()).param("canSeeConfidential", actor.canSeeConfidential());
        } else if (finScope == DataScope.DEPARTMENT) {
            spec = spec.param("canSeeConfidential", actor.canSeeConfidential());
        } else if (finScope == DataScope.ASSIGNED) {
            spec = spec.param("actor", actor.id()).param("canSeeConfidential", actor.canSeeConfidential());
        }
        return spec;
    }

    private Revenue mapRevenue(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        String kindStr = rs.getString("kind");
        return new Revenue(
                rs.getString("id"),
                rs.getString("business_id"),
                kindStr == null ? null : BusinessKind.valueOf(kindStr),
                rs.getObject("entry_date", LocalDate.class),
                rs.getBigDecimal("amount"),
                rs.getBigDecimal("confirmed_refund") != null ? RevenueStatus.PARTIAL : RevenueStatus.valueOf(rs.getString("status")),
                rs.getString("reference_no"),
                rs.getBoolean("imported"),
                rs.getString("order_no"),
                rs.getBigDecimal("order_amount"),
                parseSourceType(rs.getString("source_type")),
                rs.getString("customer_id"),
                rs.getString("description"), rs.getString("original_revenue_id"),
                rs.getBigDecimal("confirmed_refund"), rs.getString("refund_reason")
        );
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public String save(Actor actor, String id, RevenueInput input) {
        actor.require(Permission.FINANCE_MANAGE);
        if (input.amount().signum() <= 0) throw invalid("金额必须大于零");
        if (input.status() == RevenueStatus.REFUNDED) {
            if (id != null) throw invalid("请在原收款上登记独立退款");
            return refund(actor, input);
        }
        if ((input.status() != RevenueStatus.PENDING && input.status() != RevenueStatus.RECEIVED)
                || emptyToNull(input.originalRevenueId()) != null || emptyToNull(input.refundReason()) != null) {
            throw invalid("手工登记只支持待收款和已收款");
        }
        RevenueSourceType sourceType = input.sourceType();
        String businessId = emptyToNull(input.businessId());
        String customerId = emptyToNull(input.customerId());
        if (sourceType == null) {
            sourceType = businessId != null ? RevenueSourceType.SERVICE_ITEM
                    : (customerId != null ? RevenueSourceType.MEMBERSHIP_FEE : RevenueSourceType.OTHER);
        }
        if (sourceType == RevenueSourceType.MALL_ORDER) {
            throw invalid("商城营收请通过导入更新");
        }
        if (sourceType == RevenueSourceType.SERVICE_ITEM && businessId == null) {
            throw invalid("来源为「服务事项」时请选择关联服务事项");
        }
        if (sourceType == RevenueSourceType.OTHER && (input.description() == null || input.description().isBlank())) {
            throw invalid("来源为「其他经营收入」时请填写非敏收入摘要");
        }
        if (sourceType != RevenueSourceType.SERVICE_ITEM && businessId != null) throw invalid("来源与服务事项不符");
        if (sourceType != RevenueSourceType.MEMBERSHIP_FEE) customerId = null;
        String ref = validateReferenceNo(input.referenceNo());
        String desc = validateDescription(input.description());

        DataScope finScope = actor.managementWrite() ? DataScope.ALL : actor.scopeOf(Permission.FINANCE_MANAGE);
        if (id == null && sourceType == RevenueSourceType.OTHER && finScope != DataScope.ALL) {
            throw forbidden();
        }
        if (businessId != null) {
            StringBuilder bizSql = new StringBuilder("SELECT b.kind FROM crm_business b WHERE b.id = :businessId");
            if (finScope == DataScope.DEPARTMENT) {
                bizSql.append("""
                         AND (b.department = :dept OR (b.customer_id IS NOT NULL AND EXISTS (
                             SELECT 1 FROM crm_customers c_fin WHERE c_fin.id = b.customer_id AND c_fin.department = :dept)))
                        """).append(CONFIDENTIAL_BUSINESS_FINANCE_GUARD);
            } else if (finScope == DataScope.ASSIGNED) {
                bizSql.append("""
                         AND (COALESCE(b.recorded_by, b.owner_id) = :actor
                              OR EXISTS (SELECT 1 FROM crm_participants p WHERE p.business_id = b.id AND p.user_id = :actor)
                              OR (b.customer_id IS NOT NULL AND EXISTS (
                                  SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = b.customer_id AND cg.user_id = :actor)))
                        """).append(CONFIDENTIAL_BUSINESS_FINANCE_GUARD);
            }
            bizSql.append(" FOR UPDATE");
            String bizKind = bindFinanceScope(db.sql(bizSql.toString()).param("businessId", businessId), actor, finScope)
                    .query(String.class).optional().orElseThrow(() -> missing("服务事项"));
            if ("MALL_ORDER".equals(bizKind) || db.sql("SELECT COUNT(*) FROM crm_store_orders WHERE business_id=?").param(businessId).query(Long.class).single() > 0) {
                throw invalid("商城营收请通过导入更新");
            }
        }
        if (customerId != null) {
            StringBuilder custSql = new StringBuilder("SELECT c.id FROM crm_customers c WHERE c.id = :customerId");
            if (finScope == DataScope.DEPARTMENT) {
                custSql.append(" AND c.department = :dept AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL')");
            } else if (finScope == DataScope.ASSIGNED) {
                custSql.append("""
                         AND EXISTS (SELECT 1 FROM crm_customer_grants cg WHERE cg.customer_id = c.id AND cg.user_id = :actor)
                         AND (:canSeeConfidential = TRUE OR c.tier <> 'CONFIDENTIAL')
                        """);
            }
            custSql.append(" FOR UPDATE");
            bindFinanceScope(db.sql(custSql.toString()).param("customerId", customerId), actor, finScope)
                    .query(String.class).optional().orElseThrow(() -> missing("客户"));
        }

        RevenueInput normalized = new RevenueInput(businessId, input.entryDate(), input.amount(),
                input.status(), ref, sourceType, customerId, desc);

        if (id == null) return insert(normalized);
        LockedRevenue prev = lockForWrite(actor, id);
        requirePending(prev);
        if (prev.source() != sourceType || !java.util.Objects.equals(prev.businessId(), businessId)
                || !java.util.Objects.equals(prev.customerId(), customerId)) {
            throw invalid("不可更换原收入来源或关联事项/客户");
        }
        update(id, normalized);
        return id;
    }

    private record LockedRevenue(String businessId, RevenueSourceType source, String customerId,
                                 LocalDate date, BigDecimal amount, RevenueStatus status, boolean imported) {}

    private LockedRevenue lockForWrite(Actor actor, String id) {
        actor.require(Permission.FINANCE_MANAGE);
        DataScope scope = actor.scopeOf(Permission.FINANCE_MANAGE);
        var query = db.sql("""
                SELECT r.business_id, r.source_type, r.customer_id, r.entry_date, r.amount, r.status,
                       EXISTS(SELECT 1 FROM crm_store_orders s WHERE s.revenue_id=r.id) AS imported
                FROM crm_revenue r LEFT JOIN crm_business b ON b.id=r.business_id
                WHERE r.id=:id
                """ + scopeCondition(scope) + " FOR UPDATE").param("id", id);
        return bindFinanceScope(query, actor, scope).query((rs, i) -> new LockedRevenue(
                rs.getString("business_id"), parseSourceType(rs.getString("source_type")), rs.getString("customer_id"),
                rs.getObject("entry_date", LocalDate.class), rs.getBigDecimal("amount"),
                RevenueStatus.valueOf(rs.getString("status")), rs.getBoolean("imported")))
                .optional().orElseThrow(() -> missing("营收记录"));
    }

    private void requirePending(LockedRevenue row) {
        if (row.imported() || row.source() == RevenueSourceType.MALL_ORDER || row.status() != RevenueStatus.PENDING) {
            throw invalid("只能修改或删除手工待收款，已收款请按原单退款");
        }
    }

    private String refund(Actor actor, RevenueInput input) {
        String original = emptyToNull(input.originalRevenueId());
        String reason = validateDescription(input.refundReason());
        if (original == null || reason == null) throw invalid("退款必须选择原收款并填写原因");
        LockedRevenue paid = lockForWrite(actor, original);
        if (paid.imported() || paid.source() == RevenueSourceType.MALL_ORDER || paid.status() != RevenueStatus.RECEIVED) {
            throw invalid("只能对手工已收款退款");
        }
        if (input.entryDate().isBefore(paid.date())) throw invalid("退款不能早于收款");
        if ((input.sourceType() != null && input.sourceType() != paid.source())
                || (emptyToNull(input.businessId()) != null && !input.businessId().equals(paid.businessId()))
                || (emptyToNull(input.customerId()) != null && !input.customerId().equals(paid.customerId()))) {
            throw invalid("退款与原单来源不一致");
        }
        // Historical unlinked refunds cannot safely be attributed to individual receipts.
        long legacy = db.sql("""
                SELECT COUNT(*) FROM crm_revenue WHERE status='REFUNDED' AND original_revenue_id IS NULL
                AND source_type=? AND COALESCE(business_id,'')=? AND COALESCE(customer_id,'')=? AND entry_date>=?
                """).params(paid.source().name(), text(paid.businessId()), text(paid.customerId()), paid.date()).query(Long.class).single();
        if (legacy > 0) throw invalid("同来源存在历史未关联退款，请先核对原单");
        BigDecimal refunded = db.sql("SELECT COALESCE(SUM(amount),0) FROM crm_revenue WHERE original_revenue_id=?")
                .param(original).query(BigDecimal.class).single();
        if (refunded.add(input.amount()).compareTo(paid.amount()) > 0) throw invalid("累计退款不能超过原收款");
        return insert(new RevenueInput(paid.businessId(), input.entryDate(), input.amount(), RevenueStatus.REFUNDED,
                validateReferenceNo(input.referenceNo()), paid.source(), paid.customerId(), null, original, reason));
    }

    @Transactional
    public void confirmRefund(Actor actor, String id, RefundConfirmation input) {
        LockedRevenue row = lockForWrite(actor, id);
        if (!row.imported() || row.status() != RevenueStatus.REVIEW || input.amount().signum() <= 0
                || input.amount().compareTo(row.amount()) >= 0) {
            throw invalid("仅商城部分退款可核对，退款额须大于零且小于实付金额");
        }
        db.sql("UPDATE crm_revenue SET confirmed_refund=?, refund_reason=? WHERE id=?")
                .params(input.amount(), validateDescription(input.reason()), id).update();
    }

    @Transactional
    public void deleteRevenue(Actor actor, String id) {
        requirePending(lockForWrite(actor, id));
        db.sql("DELETE FROM crm_revenue WHERE id=?").param(id).update();
        if (writeReceipts != null) {
            writeReceipts.clearByResourceId(id);
        }
    }

    String insert(RevenueInput input) {
        String id = newId();
        RevenueSourceType st = input.sourceType() != null ? input.sourceType()
                : (input.businessId() != null ? RevenueSourceType.SERVICE_ITEM : RevenueSourceType.OTHER);
        db.sql("""
                INSERT INTO crm_revenue (id, business_id, source_type, customer_id, description, entry_date, amount, status, reference_no, original_revenue_id, refund_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(id, emptyToNull(input.businessId()), st.name(), emptyToNull(input.customerId()),
                emptyToNull(input.description()), input.entryDate(), input.amount(), input.status().name(),
                text(input.referenceNo()), input.originalRevenueId(), input.refundReason()).update();
        return id;
    }

    void update(String id, RevenueInput input) {
        RevenueSourceType st = input.sourceType() != null ? input.sourceType()
                : (input.businessId() != null ? RevenueSourceType.SERVICE_ITEM : RevenueSourceType.OTHER);
        if (input.referenceNo() == null) {
            db.sql("UPDATE crm_revenue SET source_type=?, customer_id=?, description=?, entry_date=?, amount=?, status=? WHERE id=?")
                    .params(st.name(), emptyToNull(input.customerId()), emptyToNull(input.description()),
                            input.entryDate(), input.amount(), input.status().name(), id).update();
            return;
        }
        db.sql("UPDATE crm_revenue SET " + RESET_REVIEW
                + "source_type=?, customer_id=?, description=?, entry_date=?, amount=?, status=?, reference_no=? WHERE id=?")
                .params(input.amount(), input.status().name(), st.name(), emptyToNull(input.customerId()), emptyToNull(input.description()),
                        input.entryDate(), input.amount(), input.status().name(), text(input.referenceNo()), id).update();
    }

    private static RevenueSourceType parseSourceType(String raw) {
        if (raw == null || raw.isBlank()) return RevenueSourceType.SERVICE_ITEM;
        try {
            return RevenueSourceType.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return RevenueSourceType.SERVICE_ITEM;
        }
    }

    private static String totalLabel(RevenueSourceType st, BusinessKind bk) {
        if (st == RevenueSourceType.MALL_ORDER || bk == BusinessKind.MALL_ORDER) return "线上商城";
        if (st == RevenueSourceType.MEMBERSHIP_FEE) return "客户会员费";
        if (st == RevenueSourceType.OTHER) return "其他经营收入";
        if (bk == null) return "服务事项";
        return switch (bk) {
            case TICKETING -> "线下赛演票务";
            case PRIVATE_BANQUET -> "高端私宴";
            case BUSINESS_VISIT -> "企业参访";
            case SALON -> "线下沙龙";
            case MEMBER_SERVICE -> "会员服务";
            case OTHER -> "其他事项";
            case MALL_ORDER -> "线上商城";
        };
    }

    private static String emptyToNull(String value) {
        String s = text(value);
        return s.isEmpty() ? null : s;
    }
}
