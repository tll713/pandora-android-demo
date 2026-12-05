package com.pandora.server.crm;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.regex.Pattern;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;
import static com.pandora.server.crm.CrmOperationsService.*;

@Service
public class CrmFinanceService {
    private static final Pattern SAFE_REFERENCE = Pattern.compile("^[A-Za-z0-9._/-]{1,100}$");
    private static final Pattern CN_MOBILE_EMBEDDED = Pattern.compile("(^|[^0-9])1[3-9][0-9]{9}([^0-9]|$)");
    private final JdbcClient db;

    public CrmFinanceService(JdbcClient db) {
        this.db = db;
    }

    static String validateReferenceNo(String raw) {
        String value = text(raw);
        if (value.isEmpty()) return "";
        if (!SAFE_REFERENCE.matcher(value).matches() || CN_MOBILE_EMBEDDED.matcher(value).find()) {
            throw invalid("流水单号仅支持 100 位以内的字母、数字及 - _ / .，且不得包含手机号或姓名等个人信息");
        }
        return value;
    }

    public List<RevenueBusiness> businessChoices(Actor actor) {
        actor.require(Job.FINANCE);
        return db.sql("""
                SELECT b.id, b.kind, b.business_date FROM crm_business b
                WHERE NOT EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.business_id=b.id)
                ORDER BY b.business_date DESC, b.id
                """).query(RevenueBusiness.class).list();
    }

    @Transactional(readOnly = true)
    public RevenueReport report(Actor actor, LocalDate from, LocalDate to) {
        return report(actor, from, to, null, null, null, null, null);
    }

    @Transactional(readOnly = true)
    public RevenueReport report(Actor actor, LocalDate from, LocalDate to, Integer page, Integer size,
                                String keyword, BusinessKind kind, RevenueStatus status) {
        actor.requireRead(Job.FINANCE);
        dates(from, to);
        String kw = text(keyword);
        StringBuilder where = new StringBuilder(" WHERE r.entry_date BETWEEN :from AND :to");
        if (kind != null) where.append(" AND b.kind = :kind");
        if (status != null) where.append(" AND r.status = :status");
        if (!kw.isEmpty()) {
            where.append(" AND (LOWER(b.id) LIKE :kw OR LOWER(COALESCE(r.reference_no, '')) LIKE :kw")
                    .append(" OR LOWER(COALESCE(d.order_no, '')) LIKE :kw OR LOWER(b.kind) LIKE :kw)");
        }
        String baseJoin = """
                FROM crm_revenue r JOIN crm_business b ON b.id=r.business_id
                LEFT JOIN crm_store_order_details d ON d.business_id=b.id
                """ + where;
        String selectCols = """
                SELECT r.id, r.business_id, b.kind, r.entry_date, r.amount, r.status, COALESCE(r.reference_no, '') AS reference_no,
                       CASE WHEN EXISTS (SELECT 1 FROM crm_store_orders s WHERE s.revenue_id=r.id)
                            THEN TRUE ELSE FALSE END AS imported,
                       d.order_no, d.order_amount
                """;

        List<RevenueTotal> totals = db.sql("""
                SELECT b.kind,
                       SUM(CASE WHEN r.status='RECEIVED' OR (r.status='REFUNDED' AND s.revenue_id IS NOT NULL)
                                THEN r.amount ELSE 0 END) AS received,
                       SUM(CASE WHEN r.status='REFUNDED' THEN r.amount ELSE 0 END) AS refunded,
                       SUM(CASE WHEN r.status='PENDING' THEN r.amount ELSE 0 END) AS pending,
                       SUM(CASE WHEN r.status='RECEIVED' THEN r.amount
                                WHEN r.status='REFUNDED' AND s.revenue_id IS NULL THEN -r.amount ELSE 0 END) AS net
                FROM crm_revenue r JOIN crm_business b ON b.id=r.business_id
                LEFT JOIN crm_store_orders s ON s.revenue_id=r.id
                WHERE r.entry_date BETWEEN ? AND ? GROUP BY b.kind ORDER BY b.kind
                """).params(from, to).query(RevenueTotal.class).list();

        String like = kw.isEmpty() ? null : "%" + kw.toLowerCase(java.util.Locale.ROOT) + "%";
        if (page == null) {
            var listSpec = db.sql(selectCols + baseJoin + " ORDER BY r.entry_date DESC, r.id")
                    .param("from", from).param("to", to);
            if (kind != null) listSpec = listSpec.param("kind", kind.name());
            if (status != null) listSpec = listSpec.param("status", status.name());
            if (like != null) listSpec = listSpec.param("kw", like);
            List<Revenue> entries = listSpec.query(this::mapRevenue).list();
            return new RevenueReport(entries, totals);
        }

        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size == null ? 20 : size));
        var countSpec = db.sql("SELECT COUNT(*) " + baseJoin).param("from", from).param("to", to);
        var listSpec = db.sql(selectCols + baseJoin + " ORDER BY r.entry_date DESC, r.id LIMIT :limit OFFSET :offset")
                .param("from", from).param("to", to).param("limit", s).param("offset", (p - 1) * s);
        if (kind != null) { countSpec = countSpec.param("kind", kind.name()); listSpec = listSpec.param("kind", kind.name()); }
        if (status != null) { countSpec = countSpec.param("status", status.name()); listSpec = listSpec.param("status", status.name()); }
        if (like != null) { countSpec = countSpec.param("kw", like); listSpec = listSpec.param("kw", like); }
        long total = countSpec.query(Long.class).single();
        List<Revenue> entries = listSpec.query(this::mapRevenue).list();
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        return new RevenueReport(entries, totals, total, p, s, totalPages);
    }

    private Revenue mapRevenue(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Revenue(
                rs.getString("id"),
                rs.getString("business_id"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getObject("entry_date", LocalDate.class),
                rs.getBigDecimal("amount"),
                RevenueStatus.valueOf(rs.getString("status")),
                rs.getString("reference_no"),
                rs.getBoolean("imported"),
                rs.getString("order_no"),
                rs.getBigDecimal("order_amount")
        );
    }

    @Transactional
    public String save(Actor actor, String id, RevenueInput input) {
        actor.require(Job.FINANCE);
        String ref = validateReferenceNo(input.referenceNo());
        RevenueInput normalized = new RevenueInput(input.businessId(), input.entryDate(), input.amount(), input.status(), ref);
        if (id == null) {
            db.sql("SELECT id FROM crm_business WHERE id=? FOR UPDATE").param(input.businessId())
                    .query(String.class).optional().orElseThrow(() -> missing("业务记录"));
            if (db.sql("SELECT COUNT(*) FROM crm_store_orders WHERE business_id=?").param(input.businessId())
                    .query(Long.class).single() > 0) {
                throw invalid("商城营收请通过导入更新");
            }
            if (input.status() == RevenueStatus.REFUNDED) {
                verifyRefundWithinReceived(input.businessId(), null, input.amount());
            }
            return insert(normalized);
        }
        String actualBusiness = db.sql("SELECT business_id FROM crm_revenue WHERE id=? FOR UPDATE")
                .param(id).query(String.class).optional().orElseThrow(() -> missing("营收记录"));
        if (!input.businessId().equals(actualBusiness)) throw invalid("营收记录所属业务不可更换");
        if (db.sql("SELECT COUNT(*) FROM crm_store_orders WHERE revenue_id=?").param(id).query(Long.class).single() > 0) {
            throw invalid("商城营收请通过导入更新");
        }
        if (input.status() == RevenueStatus.REFUNDED) {
            verifyRefundWithinReceived(actualBusiness, id, input.amount());
        }
        update(id, normalized);
        return id;
    }

    private void verifyRefundWithinReceived(String businessId, String excludeRevenueId, BigDecimal refundAmount) {
        BigDecimal received = db.sql("""
                SELECT COALESCE(SUM(amount), 0) FROM crm_revenue
                WHERE business_id=? AND status='RECEIVED' AND (? IS NULL OR id <> ?)
                """).params(businessId, excludeRevenueId, excludeRevenueId).query(BigDecimal.class).single();
        BigDecimal alreadyRefunded = db.sql("""
                SELECT COALESCE(SUM(amount), 0) FROM crm_revenue
                WHERE business_id=? AND status='REFUNDED' AND (? IS NULL OR id <> ?)
                """).params(businessId, excludeRevenueId, excludeRevenueId).query(BigDecimal.class).single();
        if (alreadyRefunded.add(refundAmount).compareTo(received) > 0) {
            throw invalid("该业务累计退款金额不能超过累计已收款金额");
        }
    }

    @Transactional
    public void deleteRevenue(Actor actor, String id) {
        actor.require(Job.FINANCE);
        record RowMeta(String businessId, String status) {}
        RowMeta meta = db.sql("SELECT business_id, status FROM crm_revenue WHERE id=? FOR UPDATE")
                .param(id).query(RowMeta.class).optional().orElseThrow(() -> missing("营收记录"));
        if (db.sql("SELECT COUNT(*) FROM crm_store_orders WHERE revenue_id=?").param(id).query(Long.class).single() > 0) {
            throw invalid("商城导入营收不可手动删除");
        }
        if ("RECEIVED".equals(meta.status())) {
            BigDecimal remainingReceived = db.sql("""
                    SELECT COALESCE(SUM(amount), 0) FROM crm_revenue
                    WHERE business_id=? AND status='RECEIVED' AND id <> ?
                    """).params(meta.businessId(), id).query(BigDecimal.class).single();
            BigDecimal refunded = db.sql("""
                    SELECT COALESCE(SUM(amount), 0) FROM crm_revenue
                    WHERE business_id=? AND status='REFUNDED'
                    """).param(meta.businessId()).query(BigDecimal.class).single();
            if (refunded.compareTo(remainingReceived) > 0) {
                throw invalid("该业务存在依赖此已收款的退款记录，无法删除");
            }
        }
        db.sql("DELETE FROM crm_revenue WHERE id=?").param(id).update();
    }

    String insert(RevenueInput input) {
        String id = newId();
        db.sql("""
                INSERT INTO crm_revenue (id, business_id, entry_date, amount, status, reference_no)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(id, input.businessId(), input.entryDate(), input.amount(), input.status().name(),
                text(input.referenceNo())).update();
        return id;
    }

    void update(String id, RevenueInput input) {
        if (input.referenceNo() == null) {
            db.sql("UPDATE crm_revenue SET entry_date=?, amount=?, status=? WHERE id=?")
                    .params(input.entryDate(), input.amount(), input.status().name(), id).update();
            return;
        }
        db.sql("UPDATE crm_revenue SET entry_date=?, amount=?, status=?, reference_no=? WHERE id=?")
                .params(input.entryDate(), input.amount(), input.status().name(), text(input.referenceNo()), id).update();
    }
}
