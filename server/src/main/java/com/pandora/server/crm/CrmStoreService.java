package com.pandora.server.crm;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;
import static com.pandora.server.crm.CrmOperationsService.*;

@Service
public class CrmStoreService {
    private static final int BATCH_CHUNK = 500;
    private static final String DEFAULT_MALL_TIER = "商城会员";

    private final JdbcClient db;
    private final JdbcTemplate jdbc;
    private final CrmOperationsService operations;
    private final CrmFinanceService finance;
    private final ObjectMapper json;
    private final Validator validator;

    public CrmStoreService(JdbcClient db, JdbcTemplate jdbc, CrmOperationsService operations,
                           CrmFinanceService finance, ObjectMapper json, Validator validator) {
        this.db = db;
        this.jdbc = jdbc;
        this.operations = operations;
        this.finance = finance;
        this.json = json;
        this.validator = validator;
    }

    public record Row<T>(int number, T value) {}
    public record LinkedMember(String membershipId, String customerId) {}
    public record LinkedOrder(String businessId, String customerId, String revenueId) {}
    private record ExistingOrderRow(String businessId, String customerId, String revenueId, boolean hasDetail,
                                    RevenueStatus paymentStatus) {}

    private static final class CustomerIntent {
        final String phone;
        final String normPhone;
        final String displayName;
        final int firstRow;
        boolean hasMembership;
        LocalDate earliestOrderDate;
        LocalDate membershipEndsOn;
        String memberNotes = "";
        BigDecimal memberSavedAmount;
        Integer activityCount;
        Integer missedPrizeCount;
        String resolvedCustomerId;
        String existingMembershipId;

        CustomerIntent(String phone, String normPhone, String displayName, int firstRow) {
            this.phone = phone;
            this.normPhone = normPhone;
            this.displayName = displayName;
            this.firstRow = firstRow;
        }

        void mergeOrder(FlatMallOrder o) {
            LocalDate orderDate = o.orderedAt().toLocalDate();
            if (earliestOrderDate == null || orderDate.isBefore(earliestOrderDate)) {
                earliestOrderDate = orderDate;
            }
            hasMembership |= o.membershipEndsOn() != null
                    || !o.memberNotes().isEmpty()
                    || (o.memberSavedAmount() != null && o.memberSavedAmount().signum() > 0)
                    || (o.activityCount() != null && o.activityCount() > 0)
                    || (o.missedPrizeCount() != null && o.missedPrizeCount() > 0);
            if (o.membershipEndsOn() != null) membershipEndsOn = o.membershipEndsOn();
            if (!o.memberNotes().isEmpty()) memberNotes = o.memberNotes();
            if (o.memberSavedAmount() != null) memberSavedAmount = o.memberSavedAmount();
            if (o.activityCount() != null) activityCount = o.activityCount();
            if (o.missedPrizeCount() != null) missedPrizeCount = o.missedPrizeCount();
        }
    }

    /**
     * 20 列线上商城单表批量原子导入：
     * 1. 内存完成客户归并（手机号优先，无手机号回退用户名称）与同人多单会员快照合并；
     * 2. 分片 IN 查询已有订单、客户（走 phone_normalized 索引）与商城会员，无全表扫描、无全局来源锁；
     * 3. 批量 JDBC 原子落库。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ImportResult importFlatOrders(Actor actor, String source, List<FlatMallOrder> orders) {
        actor.require(Permission.MALL_IMPORT);
        source = sourceName(source);
        if (orders == null || orders.isEmpty()) {
            throw invalid("订单表格至少填写一条有效数据");
        }
        LocalDate today = today();

        Map<String, FlatMallOrder> orderByHash = new LinkedHashMap<>(orders.size() * 2);
        for (FlatMallOrder o : orders) {
            if (orderByHash.putIfAbsent(key(o.orderNo()), o) != null) {
                throw CrmExcelImport.cellError(o.rowNumber(), "订单编号", "订单编号重复");
            }
        }
        Map<String, ExistingOrderRow> existingOrders = loadExistingOrders(source, orderByHash.keySet().stream().sorted().toList());

        Map<String, CustomerIntent> intentsByKey = new LinkedHashMap<>();
        Map<String, CustomerIntent> customerByOrder = new HashMap<>();
        for (var entry : orderByHash.entrySet()) {
            FlatMallOrder o = entry.getValue();
            ExistingOrderRow existing = existingOrders.get(entry.getKey());
            if (existing != null) {
                validateExcelPaymentStatus(o, existing.paymentStatus());
                if (existing.customerId() == null) {
                    throw CrmExcelImport.cellError(o.rowNumber(), "订单编号", "既有订单缺少所属客户，请先核对订单归属");
                }
            }
            String normPhone = normalizePhone(o.phone());
            String displayName = !o.userName().isEmpty() ? o.userName()
                    : (!o.consignee().isEmpty() ? o.consignee() : normPhone);
            String mergeKey = !normPhone.isEmpty() ? "P:" + normPhone
                    : (existing == null ? "N:" + displayName : "C:" + existing.customerId());
            CustomerIntent intent = intentsByKey.computeIfAbsent(mergeKey,
                    k -> new CustomerIntent(o.phone(), normPhone, displayName, o.rowNumber()));
            customerByOrder.put(o.orderNo(), intent);
            if (existing != null) {
                if (intent.resolvedCustomerId != null && !intent.resolvedCustomerId.equals(existing.customerId())) {
                    throw CrmExcelImport.cellError(o.rowNumber(), "订单编号", "表内订单的客户归属冲突，请先核对所属客户");
                }
                intent.resolvedCustomerId = existing.customerId();
            }
        }

        Set<String> phonesToLookup = new LinkedHashSet<>();
        Set<String> namesToLookup = new LinkedHashSet<>();
        for (CustomerIntent intent : intentsByKey.values()) {
            if (!intent.normPhone.isEmpty()) phonesToLookup.add(intent.normPhone);
            else namesToLookup.add(intent.displayName);
        }
        Map<String, List<String>> customersByPhone = loadCustomersByNormalizedPhone(new ArrayList<>(phonesToLookup));
        Map<String, List<String>> customersByName = loadCustomersByName(new ArrayList<>(namesToLookup));

        List<CustomerIntent> newCustomers = new ArrayList<>();
        Set<String> matchedCustomerIds = new LinkedHashSet<>();
        for (CustomerIntent intent : intentsByKey.values()) {
            if (!intent.normPhone.isEmpty()) {
                List<String> hits = customersByPhone.getOrDefault(intent.normPhone, List.of());
                if (hits.size() > 1) {
                    throw CrmExcelImport.cellError(intent.firstRow, "手机号", "该手机号命中多位既有客户，请先在 App 合并重复客户");
                }
                if (hits.size() == 1) {
                    if (intent.resolvedCustomerId != null && !intent.resolvedCustomerId.equals(hits.getFirst())) {
                        throw CrmExcelImport.cellError(intent.firstRow, "手机号", "手机号与既有订单的所属客户不一致，请先核对客户归属");
                    }
                    intent.resolvedCustomerId = hits.getFirst();
                }
            } else if (intent.resolvedCustomerId == null) {
                List<String> hits = customersByName.getOrDefault(intent.displayName, List.of());
                if (hits.size() == 1) {
                    intent.resolvedCustomerId = hits.getFirst();
                }
            }
            if (intent.resolvedCustomerId == null) {
                intent.resolvedCustomerId = newId();
                newCustomers.add(intent);
            } else {
                matchedCustomerIds.add(intent.resolvedCustomerId);
            }
        }

        // Apply supplied membership values in order, including when multiple phone values resolve to one customer.
        Map<String, CustomerIntent> membershipsByCustomer = new LinkedHashMap<>();
        var membershipOrder = Comparator.comparing(FlatMallOrder::orderedAt)
                .thenComparing(FlatMallOrder::membershipEndsOn, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Comparator.comparingInt(FlatMallOrder::rowNumber).reversed());
        for (FlatMallOrder o : orders.stream().sorted(membershipOrder).toList()) {
            CustomerIntent intent = customerByOrder.get(o.orderNo());
            membershipsByCustomer.computeIfAbsent(intent.resolvedCustomerId, id -> intent).mergeOrder(o);
        }
        Map<String, String> existingMallMemberships = loadExistingMallMemberships(new ArrayList<>(matchedCustomerIds));
        List<CustomerIntent> newMemberships = new ArrayList<>();
        List<CustomerIntent> updateMemberships = new ArrayList<>();
        for (CustomerIntent intent : membershipsByCustomer.values()) {
            String existingMemId = existingMallMemberships.get(intent.resolvedCustomerId);
            if (existingMemId != null && (intent.hasMembership || intent.memberSavedAmount != null
                    || intent.activityCount != null || intent.missedPrizeCount != null)) {
                intent.existingMembershipId = existingMemId;
                updateMemberships.add(intent);
            } else if (existingMemId == null && intent.hasMembership) {
                intent.existingMembershipId = newId();
                newMemberships.add(intent);
            }
        }

        // Phase C: JDBC batch writes
        if (!newCustomers.isEmpty()) {
            batchInsertCustomers(newCustomers);
        }
        if (!newMemberships.isEmpty()) {
            batchInsertMemberships(newMemberships, today);
        }
        if (!updateMemberships.isEmpty()) {
            batchUpdateMemberships(updateMemberships, today);
        }

        record NewOrderWrite(String businessId, String revenueId, String customerId, String externalHash, String title, FlatMallOrder order) {}
        record UpdateOrderWrite(ExistingOrderRow existing, String title, FlatMallOrder order) {}

        List<NewOrderWrite> toInsert = new ArrayList<>();
        List<UpdateOrderWrite> toUpdate = new ArrayList<>();
        for (var entry : orderByHash.entrySet()) {
            String hash = entry.getKey();
            FlatMallOrder o = entry.getValue();
            String title = buildOrderTitle(o);
            ExistingOrderRow existing = existingOrders.get(hash);
            if (existing != null) {
                toUpdate.add(new UpdateOrderWrite(existing, title, o));
            } else {
                String customerId = customerByOrder.get(o.orderNo()).resolvedCustomerId;
                toInsert.add(new NewOrderWrite(newId(), newId(), customerId, hash, title, o));
            }
        }

        if (!toInsert.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, notes)
                    VALUES (?, ?, 'MALL_ORDER', ?, ?, ?, '')
                    """, toInsert, BATCH_CHUNK, (ps, item) -> {
                ps.setString(1, item.businessId());
                ps.setString(2, item.customerId());
                ps.setString(3, item.title());
                ps.setDate(4, Date.valueOf(item.order().orderedAt().toLocalDate()));
                ps.setString(5, item.order().status().name());
            });
            jdbc.batchUpdate("""
                    INSERT INTO crm_store_order_details (
                        business_id, order_no, trade_no, consignee, phone, shipping_address,
                        express_company, tracking_no, product_info, order_amount, paid_amount,
                        order_status_raw, payment_status_raw, ordered_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, toInsert, BATCH_CHUNK, (ps, item) -> {
                FlatMallOrder o = item.order();
                ps.setString(1, item.businessId());
                ps.setString(2, o.orderNo());
                ps.setString(3, emptyToNull(o.tradeNo()));
                ps.setString(4, emptyToNull(o.consignee()));
                ps.setString(5, emptyToNull(o.phone()));
                ps.setString(6, emptyToNull(o.shippingAddress()));
                ps.setString(7, emptyToNull(o.expressCompany()));
                ps.setString(8, emptyToNull(o.trackingNo()));
                ps.setString(9, emptyToNull(o.productInfo()));
                ps.setBigDecimal(10, o.orderAmount());
                ps.setBigDecimal(11, o.paidAmount());
                ps.setString(12, o.orderStatusRaw());
                ps.setString(13, o.paymentStatusRaw());
                ps.setTimestamp(14, Timestamp.valueOf(o.orderedAt()));
            });
            jdbc.batchUpdate("""
                    INSERT INTO crm_revenue (id, business_id, source_type, customer_id, entry_date, amount, status, reference_no)
                    VALUES (?, ?, 'MALL_ORDER', ?, ?, ?, ?, ?)
                    """, toInsert, BATCH_CHUNK, (ps, item) -> {
                FlatMallOrder o = item.order();
                ps.setString(1, item.revenueId());
                ps.setString(2, item.businessId());
                ps.setString(3, item.customerId());
                ps.setDate(4, Date.valueOf(o.orderedAt().toLocalDate()));
                ps.setBigDecimal(5, o.paidAmount());
                ps.setString(6, o.paymentStatus().name());
                ps.setString(7, revenueReferenceNo(o.tradeNo(), o.orderNo()));
            });
            final String finalSource = source;
            jdbc.batchUpdate("""
                    INSERT INTO crm_store_orders (source_name, external_id, business_id, revenue_id)
                    VALUES (?, ?, ?, ?)
                    """, toInsert, BATCH_CHUNK, (ps, item) -> {
                ps.setString(1, finalSource);
                ps.setString(2, item.externalHash());
                ps.setString(3, item.businessId());
                ps.setString(4, item.revenueId());
            });
        }

        if (!toUpdate.isEmpty()) {
            jdbc.batchUpdate("UPDATE crm_business SET title=?, business_date=?, status=? WHERE id=?",
                    toUpdate, BATCH_CHUNK, (ps, item) -> {
                        ps.setString(1, item.title());
                        ps.setDate(2, Date.valueOf(item.order().orderedAt().toLocalDate()));
                        ps.setString(3, item.order().status().name());
                        ps.setString(4, item.existing().businessId());
                    });
            jdbc.batchUpdate("UPDATE crm_revenue SET " + CrmFinanceService.RESET_REVIEW + "entry_date=?, amount=?, status=?, reference_no=? WHERE id=?",
                    toUpdate, BATCH_CHUNK, (ps, item) -> {
                        FlatMallOrder o = item.order();
                        ps.setBigDecimal(1, o.paidAmount());
                        ps.setString(2, o.paymentStatus().name());
                        ps.setDate(3, Date.valueOf(o.orderedAt().toLocalDate()));
                        ps.setBigDecimal(4, o.paidAmount());
                        ps.setString(5, o.paymentStatus().name());
                        ps.setString(6, revenueReferenceNo(o.tradeNo(), o.orderNo()));
                        ps.setString(7, item.existing().revenueId());
                    });
            List<UpdateOrderWrite> detailUpdates = toUpdate.stream().filter(u -> u.existing().hasDetail()).toList();
            List<UpdateOrderWrite> detailInserts = toUpdate.stream().filter(u -> !u.existing().hasDetail()).toList();
            if (!detailUpdates.isEmpty()) {
                jdbc.batchUpdate("""
                        UPDATE crm_store_order_details
                        SET order_no=?, trade_no=?, consignee=?, phone=?, shipping_address=?,
                            express_company=?, tracking_no=?, product_info=?, order_amount=?, paid_amount=?,
                            order_status_raw=?, payment_status_raw=?, ordered_at=?
                        WHERE business_id=?
                        """, detailUpdates, BATCH_CHUNK, (ps, item) -> {
                    FlatMallOrder o = item.order();
                    ps.setString(1, o.orderNo());
                    ps.setString(2, emptyToNull(o.tradeNo()));
                    ps.setString(3, emptyToNull(o.consignee()));
                    ps.setString(4, emptyToNull(o.phone()));
                    ps.setString(5, emptyToNull(o.shippingAddress()));
                    ps.setString(6, emptyToNull(o.expressCompany()));
                    ps.setString(7, emptyToNull(o.trackingNo()));
                    ps.setString(8, emptyToNull(o.productInfo()));
                    ps.setBigDecimal(9, o.orderAmount());
                    ps.setBigDecimal(10, o.paidAmount());
                    ps.setString(11, o.orderStatusRaw());
                    ps.setString(12, o.paymentStatusRaw());
                    ps.setTimestamp(13, Timestamp.valueOf(o.orderedAt()));
                    ps.setString(14, item.existing().businessId());
                });
            }
            if (!detailInserts.isEmpty()) {
                jdbc.batchUpdate("""
                        INSERT INTO crm_store_order_details (
                            business_id, order_no, trade_no, consignee, phone, shipping_address,
                            express_company, tracking_no, product_info, order_amount, paid_amount,
                            order_status_raw, payment_status_raw, ordered_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, detailInserts, BATCH_CHUNK, (ps, item) -> {
                    FlatMallOrder o = item.order();
                    ps.setString(1, item.existing().businessId());
                    ps.setString(2, o.orderNo());
                    ps.setString(3, emptyToNull(o.tradeNo()));
                    ps.setString(4, emptyToNull(o.consignee()));
                    ps.setString(5, emptyToNull(o.phone()));
                    ps.setString(6, emptyToNull(o.shippingAddress()));
                    ps.setString(7, emptyToNull(o.expressCompany()));
                    ps.setString(8, emptyToNull(o.trackingNo()));
                    ps.setString(9, emptyToNull(o.productInfo()));
                    ps.setBigDecimal(10, o.orderAmount());
                    ps.setBigDecimal(11, o.paidAmount());
                    ps.setString(12, o.orderStatusRaw());
                    ps.setString(13, o.paymentStatusRaw());
                    ps.setTimestamp(14, Timestamp.valueOf(o.orderedAt()));
                });
            }
        }

        return new ImportResult(newMemberships.size(), updateMemberships.size(), toInsert.size(), toUpdate.size());
    }

    private static void validateExcelPaymentStatus(FlatMallOrder order, RevenueStatus previous) {
        RevenueStatus incoming = order.paymentStatus();
        boolean rollsBackRefund = (previous == RevenueStatus.REFUNDED && incoming != RevenueStatus.REFUNDED)
                || ((previous == RevenueStatus.REVIEW || previous == RevenueStatus.PARTIAL)
                    && (incoming == RevenueStatus.RECEIVED || incoming == RevenueStatus.PENDING));
        if (rollsBackRefund || (previous == RevenueStatus.RECEIVED && incoming == RevenueStatus.PENDING)) {
            throw CrmExcelImport.cellError(order.rowNumber(), "支付状态", "文件会回退已记录的收款或退款状态，请核对并使用最新订单表");
        }
    }

    private void batchInsertCustomers(List<CustomerIntent> list) {
        jdbc.batchUpdate("""
                INSERT INTO crm_customers (id, name, type, tier, phone, phone_normalized, company, notes)
                VALUES (?, ?, 'PERSON', 'NORMAL', ?, ?, '', '')
                """, list, BATCH_CHUNK, (ps, c) -> {
            ps.setString(1, c.resolvedCustomerId);
            ps.setString(2, c.displayName);
            ps.setString(3, c.phone);
            ps.setString(4, c.normPhone.isEmpty() ? null : c.normPhone);
        });
    }

    private void batchInsertMemberships(List<CustomerIntent> list, LocalDate today) {
        jdbc.batchUpdate("""
                INSERT INTO crm_memberships (id, customer_id, kind, tier, starts_on, ends_on, active, notes, saved_amount, activity_count, missed_prize_count)
                VALUES (?, ?, 'MALL', ?, ?, ?, ?, ?, ?, ?, ?)
                """, list, BATCH_CHUNK, (ps, c) -> {
            boolean active = c.membershipEndsOn == null || !c.membershipEndsOn.isBefore(today);
            ps.setString(1, c.existingMembershipId);
            ps.setString(2, c.resolvedCustomerId);
            ps.setString(3, DEFAULT_MALL_TIER);
            if (c.earliestOrderDate != null) ps.setDate(4, Date.valueOf(c.earliestOrderDate));
            else ps.setNull(4, Types.DATE);
            if (c.membershipEndsOn != null) ps.setDate(5, Date.valueOf(c.membershipEndsOn));
            else ps.setNull(5, Types.DATE);
            ps.setBoolean(6, active);
            ps.setString(7, emptyToNull(c.memberNotes));
            ps.setBigDecimal(8, Objects.requireNonNullElse(c.memberSavedAmount, BigDecimal.ZERO));
            ps.setInt(9, Objects.requireNonNullElse(c.activityCount, 0));
            ps.setInt(10, Objects.requireNonNullElse(c.missedPrizeCount, 0));
        });
    }

    private void batchUpdateMemberships(List<CustomerIntent> list, LocalDate today) {
        jdbc.batchUpdate("""
                UPDATE crm_memberships
                SET ends_on = COALESCE(?, ends_on),
                    active = COALESCE(?, active),
                    notes = COALESCE(?, notes),
                    saved_amount = COALESCE(?, saved_amount),
                    activity_count = COALESCE(?, activity_count),
                    missed_prize_count = COALESCE(?, missed_prize_count)
                WHERE id = ?
                """, list, BATCH_CHUNK, (ps, c) -> {
            if (c.membershipEndsOn == null) {
                ps.setNull(1, Types.DATE);
                ps.setNull(2, Types.BOOLEAN);
            } else {
                ps.setDate(1, Date.valueOf(c.membershipEndsOn));
                ps.setBoolean(2, !c.membershipEndsOn.isBefore(today));
            }
            ps.setString(3, emptyToNull(c.memberNotes));
            ps.setBigDecimal(4, c.memberSavedAmount);
            ps.setObject(5, c.activityCount, Types.INTEGER);
            ps.setObject(6, c.missedPrizeCount, Types.INTEGER);
            ps.setString(7, c.existingMembershipId);
        });
    }

    private Map<String, ExistingOrderRow> loadExistingOrders(String source, List<String> hashes) {
        Map<String, ExistingOrderRow> map = new HashMap<>();
        for (int i = 0; i < hashes.size(); i += BATCH_CHUNK) {
            List<String> chunk = hashes.subList(i, Math.min(hashes.size(), i + BATCH_CHUNK));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            Object[] params = new Object[chunk.size() + 1];
            params[0] = source;
            for (int j = 0; j < chunk.size(); j++) params[j + 1] = chunk.get(j);
            jdbc.query("""
                    SELECT o.external_id, o.business_id, b.customer_id, o.revenue_id, r.status,
                           CASE WHEN d.business_id IS NOT NULL THEN TRUE ELSE FALSE END AS has_detail
                    FROM crm_store_orders o
                    JOIN crm_business b ON b.id = o.business_id
                    JOIN crm_revenue r ON r.id = o.revenue_id
                    LEFT JOIN crm_store_order_details d ON d.business_id = o.business_id
                    WHERE o.source_name = ? AND o.external_id IN (""" + placeholders + ") ORDER BY o.external_id FOR UPDATE",
                    rs -> {
                        map.put(rs.getString(1), new ExistingOrderRow(rs.getString(2), rs.getString(3), rs.getString(4),
                                rs.getBoolean(6), RevenueStatus.valueOf(rs.getString(5))));
                    }, params);
        }
        return map;
    }

    private Map<String, List<String>> loadCustomersByNormalizedPhone(List<String> phones) {
        Map<String, List<String>> map = new HashMap<>();
        for (int i = 0; i < phones.size(); i += BATCH_CHUNK) {
            List<String> chunk = phones.subList(i, Math.min(phones.size(), i + BATCH_CHUNK));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT id, phone_normalized FROM crm_customers WHERE phone_normalized IN (" + placeholders + ")",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                            map.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(rs.getString(1)),
                    chunk.toArray());
        }
        return map;
    }

    private Map<String, List<String>> loadCustomersByName(List<String> names) {
        Map<String, List<String>> map = new HashMap<>();
        for (int i = 0; i < names.size(); i += BATCH_CHUNK) {
            List<String> chunk = names.subList(i, Math.min(names.size(), i + BATCH_CHUNK));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            jdbc.query("SELECT id, name FROM crm_customers WHERE name IN (" + placeholders + ")",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                            map.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(rs.getString(1)),
                    chunk.toArray());
        }
        return map;
    }

    private Map<String, String> loadExistingMallMemberships(List<String> customerIds) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i < customerIds.size(); i += BATCH_CHUNK) {
            List<String> chunk = customerIds.subList(i, Math.min(customerIds.size(), i + BATCH_CHUNK));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            jdbc.query("""
                    SELECT id, customer_id FROM crm_memberships
                    WHERE kind = 'MALL' AND customer_id IN (""" + placeholders + ") ORDER BY ends_on DESC, id",
                    (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                            map.putIfAbsent(rs.getString(2), rs.getString(1)),
                    chunk.toArray());
        }
        return map;
    }

    private static String buildOrderTitle(FlatMallOrder o) {
        String info = o.productInfo() == null ? "" : o.productInfo().replaceAll("[\\r\\n]+", " ").strip();
        if (info.isEmpty()) {
            String fallback = "商城订单 " + o.orderNo();
            return fallback.length() <= 150 ? fallback : fallback.substring(0, 150);
        }
        return info.length() <= 120 ? info : info.substring(0, 119) + "…";
    }

    private static String revenueReferenceNo(String tradeNo, String orderNo) {
        String ref = (tradeNo != null && !tradeNo.isBlank()) ? tradeNo.strip() : text(orderNo);
        return ref.length() <= 100 ? ref : ref.substring(0, 100);
    }

    private static String emptyToNull(String value) {
        String s = text(value);
        return s.isEmpty() ? null : s;
    }

    // ============ 兼容商城自动同步（CrmStoreSyncService）与 JSON 协议扩展 ============

    @Transactional
    public ImportResult importBatch(Actor actor, StoreImport batch) {
        actor.require(Permission.MALL_IMPORT);
        String source = sourceName(batch.source());
        Set<String> memberIds = new HashSet<>();
        Set<String> orderIds = new HashSet<>();
        int createdMembers = 0;
        int createdOrders = 0;
        for (StoreMember member : batch.members()) {
            String externalId = key(member.externalId());
            if (!memberIds.add(externalId)) throw invalid("导入文件包含重复的会员编号");
            if (saveMember(source, externalId, member)) createdMembers++;
        }
        for (StoreOrder order : batch.orders()) {
            String externalId = key(order.externalId());
            if (!orderIds.add(externalId)) throw invalid("导入文件包含重复的订单编号");
            if (saveOrder(source, externalId, order)) createdOrders++;
        }
        return new ImportResult(createdMembers, batch.members().size() - createdMembers,
                createdOrders, batch.orders().size() - createdOrders);
    }

    private boolean saveMember(String source, String externalId, StoreMember member) {
        LinkedMember existing = linkedMember(source, externalId);
        var input = new MembershipInput(MembershipKind.MALL, member.tier(), member.startsOn(), member.endsOn(),
                member.active(), null, member.notes(), member.savedAmount(), member.activityCount(), member.missedPrizeCount());
        String localCustomer = text(member.customerId());
        if (existing != null) {
            if (!localCustomer.isEmpty() && !existing.customerId().equals(localCustomer)) {
                throw invalid("已关联的商城会员不能更换客户");
            }
            operations.lockCustomer(existing.customerId());
            operations.updateMembership(existing.membershipId(), input);
            return false;
        }
        if (localCustomer.isEmpty()) {
            String normPhone = normalizePhone(member.phone());
            if (!normPhone.isEmpty()) {
                List<String> matched = db.sql("SELECT id FROM crm_customers WHERE phone_normalized = ?")
                        .param(normPhone).query(String.class).list();
                if (matched.size() == 1) {
                    localCustomer = matched.getFirst();
                    operations.lockCustomer(localCustomer);
                } else if (matched.size() > 1) {
                    throw invalid("该手机号命中多位既有客户，请先在 App 合并重复客户或填写「系统客户编号」");
                }
            }
            if (localCustomer.isEmpty()) {
                if (text(member.name()).isEmpty()) throw invalid("首次建档须填写客户姓名");
                localCustomer = operations.insertCustomer(new CustomerInput(member.name(), CustomerType.PERSON,
                        member.phone(), null, null, null));
            }
        } else {
            operations.lockCustomer(localCustomer);
        }
        String membershipId = operations.insertMembership(localCustomer, input);
        db.sql("INSERT INTO crm_store_members (source_name, external_id, membership_id) VALUES (?, ?, ?)")
                .params(source, externalId, membershipId).update();
        return true;
    }

    private boolean saveOrder(String source, String externalId, StoreOrder order) {
        LinkedMember member = linkedMember(source, key(order.memberExternalId()));
        if (member == null) throw invalid("该来源的商城会员尚未导入");
        LinkedOrder existing = db.sql("""
                SELECT o.business_id, b.customer_id, o.revenue_id
                FROM crm_store_orders o JOIN crm_business b ON b.id=o.business_id
                WHERE o.source_name=? AND o.external_id=? FOR UPDATE
                """).params(source, externalId).query(LinkedOrder.class).optional().orElse(null);
        String businessId = existing == null ? newId() : existing.businessId();
        BigDecimal paidAmt = order.paidAmount() != null ? order.paidAmount() : order.amount();
        BigDecimal orderAmt = order.orderAmount() != null ? order.orderAmount() : order.amount();
        String refNo = revenueReferenceNo(order.tradeNo(), order.externalId().strip());
        RevenueStatus paymentStatus = "部分退款".equals(text(order.paymentStatusRaw())) || order.paymentStatus() == RevenueStatus.PARTIAL
                ? RevenueStatus.REVIEW : order.paymentStatus();
        var payment = new RevenueInput(businessId, order.orderedOn(), paidAmt, paymentStatus, refNo,
                RevenueSourceType.MALL_ORDER, member.customerId(), null);
        if (existing != null) {
            if (!existing.customerId().equals(member.customerId())) throw invalid("既有订单不能更换所属客户");
            db.sql("UPDATE crm_business SET title=?, business_date=?, status=? WHERE id=?")
                    .params(order.title().strip(), order.orderedOn(), order.status().name(), businessId).update();
            finance.update(existing.revenueId(), payment);
            upsertSyncOrderDetail(businessId, order, orderAmt, paidAmt);
            return false;
        }
        db.sql("""
                INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, notes)
                VALUES (?, ?, 'MALL_ORDER', ?, ?, ?, '')
                """).params(businessId, member.customerId(), order.title().strip(),
                order.orderedOn(), order.status().name()).update();
        upsertSyncOrderDetail(businessId, order, orderAmt, paidAmt);
        String revenueId = finance.insert(payment);
        db.sql("INSERT INTO crm_store_orders (source_name, external_id, business_id, revenue_id) VALUES (?, ?, ?, ?)")
                .params(source, externalId, businessId, revenueId).update();
        return true;
    }

    private void upsertSyncOrderDetail(String businessId, StoreOrder order, BigDecimal orderAmt, BigDecimal paidAmt) {
        LocalDateTime orderedAt = order.orderedAt() != null ? order.orderedAt() : order.orderedOn().atStartOfDay();
        int updated = db.sql("""
                UPDATE crm_store_order_details
                SET order_no=?, trade_no=?, consignee=?, phone=?, shipping_address=?,
                    express_company=?, tracking_no=?, product_info=?, order_amount=?, paid_amount=?,
                    order_status_raw=?, payment_status_raw=?, ordered_at=?
                WHERE business_id=?
                """).params(order.externalId().strip(), emptyToNull(order.tradeNo()), emptyToNull(order.consignee()),
                emptyToNull(order.phone()), emptyToNull(order.shippingAddress()), emptyToNull(order.expressCompany()),
                emptyToNull(order.trackingNo()), emptyToNull(order.productInfo() != null ? order.productInfo() : order.title()),
                orderAmt, paidAmt, emptyToNull(order.orderStatusRaw()), emptyToNull(order.paymentStatusRaw()),
                Timestamp.valueOf(orderedAt), businessId).update();
        if (updated == 0) {
            db.sql("""
                    INSERT INTO crm_store_order_details (
                        business_id, order_no, trade_no, consignee, phone, shipping_address,
                        express_company, tracking_no, product_info, order_amount, paid_amount,
                        order_status_raw, payment_status_raw, ordered_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(businessId, order.externalId().strip(), emptyToNull(order.tradeNo()),
                    emptyToNull(order.consignee()), emptyToNull(order.phone()), emptyToNull(order.shippingAddress()),
                    emptyToNull(order.expressCompany()), emptyToNull(order.trackingNo()),
                    emptyToNull(order.productInfo() != null ? order.productInfo() : order.title()),
                    orderAmt, paidAmt, emptyToNull(order.orderStatusRaw()), emptyToNull(order.paymentStatusRaw()),
                    Timestamp.valueOf(orderedAt)).update();
        }
    }

    @Transactional
    public SyncApplyResult applySynced(Actor actor, String batchId, String source, List<CrmStoreSyncClient.Item> items) {
        actor.require(Permission.MALL_IMPORT);
        source = sourceName(source);
        int membersCreated = 0, membersUpdated = 0, ordersCreated = 0, ordersUpdated = 0, skipped = 0;
        for (CrmStoreSyncClient.Item item : items) {
            String externalKey = key(item.externalId());
            SyncState state = db.sql("""
                    SELECT external_updated_at, external_version FROM crm_store_sync_state
                    WHERE source_name=? AND item_kind=? AND external_id=? FOR UPDATE
                    """).params(source, item.kind().name(), externalKey)
                    .query((rs, rowNum) -> new SyncState(OffsetDateTime.parse(rs.getString(1)), rs.getLong(2)))
                    .optional().orElse(null);
            if (state != null && (item.version() < state.externalVersion()
                    || item.version() == state.externalVersion() && !item.updatedAt().isAfter(state.externalUpdatedAt()))) {
                markItem(batchId, item, "SKIPPED", null);
                skipped++;
                continue;
            }
            try {
                if (item.kind() == CrmStoreSyncClient.ItemKind.MEMBER) {
                    StoreMember member = json.treeToValue(item.payload(), StoreMember.class);
                    validateExternal(item.externalId(), member.externalId());
                    validate(member);
                    if (saveMember(source, key(item.externalId()), member)) membersCreated++; else membersUpdated++;
                } else {
                    StoreOrder order = json.treeToValue(item.payload(), StoreOrder.class);
                    validateExternal(item.externalId(), order.externalId());
                    validate(order);
                    if (saveOrder(source, key(item.externalId()), order)) ordersCreated++; else ordersUpdated++;
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw invalid("商城同步明细 " + item.externalId() + " 的数据格式无效");
            }
            int changed = db.sql("""
                    UPDATE crm_store_sync_state SET external_updated_at=?, external_version=?
                    WHERE source_name=? AND item_kind=? AND external_id=?
                    """).params(item.updatedAt().toString(), item.version(), source, item.kind().name(), externalKey).update();
            if (changed == 0) db.sql("""
                    INSERT INTO crm_store_sync_state (source_name,item_kind,external_id,external_updated_at,external_version)
                    VALUES (?,?,?,?,?)
                    """).params(source, item.kind().name(), externalKey, item.updatedAt().toString(), item.version()).update();
            markItem(batchId, item, "APPLIED", null);
        }
        return new SyncApplyResult(new ImportResult(membersCreated, membersUpdated, ordersCreated, ordersUpdated), skipped);
    }

    private void validateExternal(String expected, String actual) {
        if (!expected.equals(actual)) throw invalid("商城同步明细编号与内容编号不一致");
    }

    private void validate(Object value) {
        if (!validator.validate(value).isEmpty()) throw invalid("商城同步明细未通过必填项、长度或数值校验");
    }

    private void markItem(String batchId, CrmStoreSyncClient.Item item, String status, String error) {
        db.sql("UPDATE crm_store_sync_items SET status=?, error=? WHERE batch_id=? AND item_kind=? AND external_id=?")
                .params(status, error, batchId, item.kind().name(), item.externalId()).update();
    }

    String sourceName(String source) {
        source = source.strip().toLowerCase(Locale.ROOT);
        if (!source.matches("[a-z0-9][a-z0-9_-]{0,39}")) throw invalid("商城来源请使用字母、数字、下划线或短横线");
        return source;
    }

    public record SyncState(OffsetDateTime externalUpdatedAt, long externalVersion) {}

    private LinkedMember linkedMember(String source, String key) {
        return db.sql("""
                SELECT m.membership_id, q.customer_id FROM crm_store_members m JOIN crm_memberships q ON q.id=m.membership_id
                WHERE m.source_name=? AND m.external_id=?
                """).params(source, key).query(LinkedMember.class).optional().orElse(null);
    }

    private String key(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.strip().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
