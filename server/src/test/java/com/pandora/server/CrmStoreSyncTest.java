package com.pandora.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.crm.CrmAccessService;
import com.pandora.server.crm.CrmData;
import com.pandora.server.crm.CrmStoreService;
import com.pandora.server.crm.CrmStoreSyncClient;
import com.pandora.server.crm.CrmStoreSyncProperties;
import com.pandora.server.crm.CrmStoreSyncService;
import com.pandora.server.crm.CrmStoreSyncService.SyncBatch;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.pandora.server.crm.CrmStoreSyncClient.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:crm-store-sync;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa",
        "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-", "pandora.crm.store-sync.cron=-",
        "pandora.crm.store-sync.enabled=false", "logging.level.root=WARN"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Sql("/crm-schema.sql")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrmStoreSyncTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthService auth;
    @Autowired CrmAccessService access;
    @Autowired CrmStoreSyncService sync;
    @Autowired CrmStoreService store;
    @Autowired CrmStoreSyncProperties properties;
    @Autowired JdbcClient db;
    @MockBean CrmStoreSyncClient client;

    private final Map<String, String> tokens = new HashMap<>();
    private final LocalDate today = LocalDate.now();

    @BeforeAll
    void accounts() {
        String password = "store-sync-fixture";
        String hash = passwords.encode(password);
        for (String id : List.of("sync-admin", "sync-employee")) {
            User user = new User();
            user.setId(id);
            user.setName(id);
            user.setDepartment("业务部");
            user.setRole(id.equals("sync-admin") ? User.Role.ADMIN : User.Role.EMPLOYEE);
            user.setPasswordHash(hash);
            users.saveAndFlush(user);
            tokens.put(id, auth.authenticate(id, password));
        }
    }

    @BeforeEach
    void resetClient() {
        reset(client);
        properties.setMaxPages(100);
    }

    @Test
    void pollsPagesDeduplicatesAppliesMembersBeforeOrdersAndSkipsRepeats() throws Exception {
        String source = "sync-pages";
        OffsetDateTime t1 = OffsetDateTime.parse("2026-11-23T10:00:00Z");
        OffsetDateTime t2 = t1.plusMinutes(1);
        OffsetDateTime t3 = t1.plusMinutes(2);
        Item memberV1 = member("pages-member", "普通会员", t1, 1);
        Item memberV2 = member("pages-member", "年费会员", t3, 2);
        Item order = order("pages-order", "pages-member", t2, 1);
        Cursor firstCursor = new Cursor(t2, "pages-order");
        Cursor target = new Cursor(t3, "pages-member");
        when(client.fetch(nullable(Cursor.class), anyBoolean())).thenReturn(
                new Page(List.of(order, memberV1), firstCursor, true),
                new Page(List.of(memberV2), target, false));

        SyncBatch batch = run(source);

        assertEquals("SUCCEEDED", batch.status());
        assertEquals(2, batch.pages());
        assertEquals(2, batch.itemCount());
        assertEquals(2, batch.appliedCount());
        assertEquals(0, batch.skippedCount());
        assertEquals(target, sync.status(admin()).cursor().cursor());
        assertEquals("年费会员", db.sql("""
                SELECT q.tier FROM crm_store_members m JOIN crm_memberships q ON q.id=m.membership_id
                WHERE m.source_name=?
                """).param(source).query(String.class).single());
        assertEquals(1, count("crm_store_members", source));
        assertEquals(1, count("crm_store_orders", source));
        assertEquals(2, count("crm_store_sync_state", source));

        reset(client);
        when(client.fetch(nullable(Cursor.class), anyBoolean())).thenReturn(new Page(List.of(memberV2, order), target, false));
        SyncBatch repeated = run(source);
        assertEquals("SUCCEEDED", repeated.status());
        assertEquals(0, repeated.appliedCount());
        assertEquals(2, repeated.skippedCount());
        assertEquals(1, count("crm_store_members", source));
        assertEquals(1, count("crm_store_orders", source));
    }

    @Test
    void ignoresOlderVersionsAndRepeatedTimestampsButAppliesLaterSameVersion() throws Exception {
        String source = "sync-versions";
        OffsetDateTime t1 = OffsetDateTime.parse("2026-11-23T11:00:00Z");
        Item initial = member("versions-member", "第二版", t1, 2);
        respond(new Page(List.of(initial), new Cursor(t1, initial.externalId()), false));
        assertEquals(1, run(source).appliedCount());

        Item older = member("versions-member", "旧版本", t1.plusMinutes(1), 1);
        respond(new Page(List.of(older), new Cursor(older.updatedAt(), older.externalId()), false));
        SyncBatch stale = run(source);
        assertEquals(1, stale.skippedCount());
        assertEquals("第二版", memberTier(source));

        respond(new Page(List.of(initial), new Cursor(t1, initial.externalId()), false));
        assertEquals(1, run(source).skippedCount());

        Item later = member("versions-member", "同版新时间", t1.plusMinutes(2), 2);
        respond(new Page(List.of(later), new Cursor(later.updatedAt(), later.externalId()), false));
        SyncBatch applied = run(source);
        assertEquals(1, applied.appliedCount());
        assertEquals("同版新时间", memberTier(source));
    }

    @Test
    void rollsBackFailedBatchRetriesStagedItemsAndAdvancesCursorOnlyAfterSuccess() throws Exception {
        String source = "sync-retry";
        OffsetDateTime t1 = OffsetDateTime.parse("2026-11-23T12:00:00Z");
        OffsetDateTime t2 = t1.plusMinutes(1);
        Item firstMember = member("retry-member-1", "会员一", t1, 1);
        Item secondMember = member("retry-member-2", "会员二", t1, 1);
        Item order = order("retry-order", "retry-member-2", t2, 1);
        respond(new Page(List.of(firstMember, order), new Cursor(t2, order.externalId()), false));

        SyncBatch failed = run(source);

        assertEquals("FAILED", failed.status());
        assertTrue(failed.staged());
        assertNull(sync.status(admin()).cursor().cursor());
        assertEquals(0, count("crm_store_members", source));
        assertEquals(0, count("crm_store_orders", source));
        assertEquals(0, count("crm_store_sync_state", source));
        assertTrue(sync.detail(admin(), failed.id()).items().stream().allMatch(item -> item.status().equals("FAILED")));

        respond(new Page(List.of(firstMember, secondMember), new Cursor(t1, secondMember.externalId()), false));
        assertEquals("SUCCEEDED", run(source).status());
        SyncBatch retried = sync.retry(admin(), failed.id());
        assertEquals("SUCCEEDED", retried.status());
        assertEquals(1, retried.appliedCount());
        assertEquals(1, retried.skippedCount());
        assertEquals(new Cursor(t2, order.externalId()), sync.status(admin()).cursor().cursor());
        assertEquals(2, count("crm_store_members", source));
        assertEquals(1, count("crm_store_orders", source));
    }

    @Test
    void resumesFailedFetchWithoutAdvancingCursor() throws Exception {
        String source = "sync-fetch-retry";
        when(client.fetch(nullable(Cursor.class), anyBoolean())).thenThrow(new java.io.IOException("private-merchant-marker"));

        SyncBatch failed = run(source);

        assertEquals("FAILED", failed.status());
        assertFalse(failed.staged());
        mvc.perform(get("/api/crm/store/sync/" + failed.id()).header("Authorization", "Bearer " + tokens.get("sync-admin")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.error").value("同步未完成，请检查商城配置或稍后重试"))
                .andExpect(jsonPath("$.items").doesNotExist()).andExpect(jsonPath("$.targetCursor").doesNotExist())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-merchant-marker"))));
        assertEquals(0, failed.itemCount());
        assertNull(sync.status(admin()).cursor().cursor());
        OffsetDateTime time = OffsetDateTime.parse("2026-11-23T13:00:00Z");
        Item member = member("fetch-member", "恢复会员", time, 1);
        respond(new Page(List.of(member), new Cursor(time, member.externalId()), false));
        properties.setSource("different-mall");
        var error = assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> sync.retry(admin(), failed.id()));
        assertEquals(400, error.getStatusCode().value());
        assertEquals("FAILED", sync.detail(admin(), failed.id()).batch().status());
        properties.setSource(source);
        SyncBatch retried = sync.retry(admin(), failed.id());
        assertEquals("SUCCEEDED", retried.status());
        assertEquals(1, retried.appliedCount());
        assertEquals(new Cursor(time, member.externalId()), sync.status(admin()).cursor().cursor());
    }

    @Test
    void excelAndAutomaticSyncCanUpdateTheSameSourceWithoutDuplicates() throws Exception {
        String source = "sync-with-excel";
        OffsetDateTime when = OffsetDateTime.parse("2026-11-23T13:00:00Z");
        Item member = new Item(ItemKind.MEMBER, "phone:13800138123", when, 1, json.readTree(json.writeValueAsString(Map.ofEntries(
                Map.entry("externalId", "phone:13800138123"), Map.entry("name", "商城联调客户"),
                Map.entry("phone", "13800138123"), Map.entry("tier", "商城会员"),
                Map.entry("startsOn", today), Map.entry("endsOn", today.plusYears(1)), Map.entry("active", true),
                Map.entry("notes", "年度老客"), Map.entry("savedAmount", "188.50"),
                Map.entry("activityCount", 5), Map.entry("missedPrizeCount", 1)))));
        Item order = new Item(ItemKind.ORDER, "000001", when, 1, json.readTree(json.writeValueAsString(Map.ofEntries(
                Map.entry("externalId", "000001"),
                Map.entry("memberExternalId", "phone:13800138123"),
                Map.entry("title", "同步商城礼盒"),
                Map.entry("orderedOn", today),
                Map.entry("status", "COMPLETED"),
                Map.entry("amount", "49.99"),
                Map.entry("orderAmount", "69.99"),
                Map.entry("paidAmount", "49.99"),
                Map.entry("paymentStatus", "RECEIVED"),
                Map.entry("tradeNo", "TR-SYNC-0001"),
                Map.entry("consignee", "商城联调客户"),
                Map.entry("phone", "13800138123"),
                Map.entry("shippingAddress", "上海市静安区南京西路100号"),
                Map.entry("expressCompany", "顺丰速运"),
                Map.entry("trackingNo", "SF10000001"),
                Map.entry("productInfo", "同步商城礼盒 x1"),
                Map.entry("orderStatusRaw", "已完成"),
                Map.entry("paymentStatusRaw", "已支付")
        ))));
        respond(new Page(List.of(member, order), new Cursor(when, order.externalId()), false));
        properties.setSource(source);
        var actor = admin();

        // 1. Automatic sync writes extended member + order details
        assertEquals("SUCCEEDED", sync.syncNow(actor).status());
        assertEquals(1, count("crm_store_members", source));
        assertEquals(1, count("crm_store_orders", source));
        assertEquals("SF10000001", db.sql("SELECT tracking_no FROM crm_store_order_details WHERE order_no='000001'")
                .query(String.class).single());
        assertEquals(5, db.sql("SELECT activity_count FROM crm_memberships WHERE notes='年度老客'")
                .query(Integer.class).single());

        // 2. Subsequent 20-col Excel flat import updates the same order/member idempotently without duplicates
        var flatUpdate = new CrmData.FlatMallOrder(
                2, "1", "商城联调客户", today.plusYears(2), "续费备注", new java.math.BigDecimal("299.00"),
                8, 2, "000001", "商城联调客户", "13800138123", "上海市静安区南京西路100号",
                "TR-SYNC-0001", "顺丰速运", "SF10000002", "同步商城礼盒 x1（升级版）",
                new java.math.BigDecimal("89.99"), new java.math.BigDecimal("59.99"),
                CrmData.BusinessStatus.COMPLETED, "已完成", today.atTime(12, 0),
                CrmData.RevenueStatus.RECEIVED, "已支付");
        var result = store.importFlatOrders(actor, source, List.of(flatUpdate));
        assertEquals(0, result.ordersCreated());
        assertEquals(1, result.ordersUpdated());
        assertEquals(1, count("crm_store_members", source));
        assertEquals(1, count("crm_store_orders", source));
        assertEquals("SF10000002", db.sql("SELECT tracking_no FROM crm_store_order_details WHERE order_no='000001'")
                .query(String.class).single());
        assertEquals(1, db.sql("""
                SELECT COUNT(*) FROM crm_store_orders o JOIN crm_revenue r ON r.id=o.revenue_id
                WHERE o.source_name=?
                """).param(source).query(Integer.class).single());

        // 3. Concurrent Excel flat import (disjoint order) & automatic sync succeed without global lock contention
        OffsetDateTime t2 = when.plusMinutes(5);
        Item order2 = order("000002", "phone:13800138123", t2, 2);
        respond(new Page(List.of(order2), new Cursor(t2, order2.externalId()), false));
        var flatNew = new CrmData.FlatMallOrder(
                2, "2", "并发导入客户", today.plusMonths(6), "", java.math.BigDecimal.ZERO,
                1, 0, "000003", "并发导入客户", "13800138999", "北京市朝阳区建国路88号",
                "TR-FLAT-0003", "圆通速递", "YT90000003", "并发测试商品 x1",
                new java.math.BigDecimal("120.00"), new java.math.BigDecimal("99.00"),
                CrmData.BusinessStatus.IN_PROGRESS, "待发货", today.atTime(14, 30),
                CrmData.RevenueStatus.RECEIVED, "已支付");
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var imported = workers.submit(() -> {
                start.await();
                return store.importFlatOrders(actor, source, List.of(flatNew));
            });
            var synced = workers.submit(() -> {
                start.await();
                return sync.syncNow(actor);
            });
            var r2 = imported.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, r2.ordersCreated());
            assertEquals("SUCCEEDED", synced.get(15, java.util.concurrent.TimeUnit.SECONDS).status());
        }
        assertEquals(3, count("crm_store_orders", source));
    }

    @Test
    void syncEndpointsRequireManagement() throws Exception {
        properties.setSource("sync-api");
        String employee = "Bearer " + tokens.get("sync-employee");
        mvc.perform(get("/api/crm/store/sync").header("Authorization", employee)).andExpect(status().isForbidden());
        mvc.perform(post("/api/crm/store/sync").header("Authorization", employee)).andExpect(status().isForbidden());
        mvc.perform(post("/api/crm/store/sync/missing/retry").header("Authorization", employee)).andExpect(status().isForbidden());
        mvc.perform(get("/api/crm/store/sync/missing").header("Authorization", employee)).andExpect(status().isForbidden());
        mvc.perform(get("/api/crm/store/sync").header("Authorization", "Bearer " + tokens.get("sync-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.cursor").doesNotExist());
    }

    private SyncBatch run(String source) {
        properties.setSource(source);
        return sync.syncNow(admin());
    }

    @Test
    void httpClientAppliesOverlapOnlyOnInitialPage() throws Exception {
        List<String> queries = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        OffsetDateTime t1 = OffsetDateTime.parse("2026-11-23T10:00:00Z");
        OffsetDateTime t2 = t1.plusMinutes(5);
        String page1Json = json.writeValueAsString(Map.of(
                "items", List.of(),
                "cursor", Map.of("updatedAt", t2.toString(), "externalId", "ord-2"),
                "hasMore", true));
        String page2Json = json.writeValueAsString(Map.of(
                "items", List.of(),
                "cursor", Map.of("updatedAt", t2.plusMinutes(1).toString(), "externalId", "ord-3"),
                "hasMore", false));
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/sync", exchange -> {
                queries.add(exchange.getRequestURI().getRawQuery());
                byte[] body = (queries.size() == 1 ? page1Json : page2Json).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
            CrmStoreSyncProperties props = new CrmStoreSyncProperties();
            props.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/sync");
            props.setOverlapSeconds(30);
            props.setPageSize(2);
            props.setTimeoutSeconds(5);
            var ctor = Class.forName("com.pandora.server.crm.HttpCrmStoreSyncClient")
                    .getDeclaredConstructor(CrmStoreSyncProperties.class, ObjectMapper.class);
            ctor.setAccessible(true);
            CrmStoreSyncClient httpClient = (CrmStoreSyncClient) ctor.newInstance(props, json);

            Cursor initial = new Cursor(t1, "ord-1");
            Page first = httpClient.fetch(initial, true);
            assertTrue(first.hasMore());
            assertEquals(new Cursor(t2, "ord-2"), first.cursor());
            httpClient.fetch(first.cursor(), false);

            assertEquals(2, queries.size());
            String q1 = java.net.URLDecoder.decode(queries.get(0), java.nio.charset.StandardCharsets.UTF_8);
            String q2 = java.net.URLDecoder.decode(queries.get(1), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(q1.contains("updatedSince=" + t1.minusSeconds(30)), "initial page should subtract overlap: " + q1);
            assertFalse(q1.contains("afterId="), "initial overlapped page must omit afterId: " + q1);
            assertTrue(q2.contains("updatedSince=" + t2), "continuation page must keep exact updatedAt: " + q2);
            assertTrue(q2.contains("afterId=ord-2"), "continuation page must carry afterId: " + q2);
        } finally {
            server.stop(0);
        }
    }

    private void respond(Page page) throws Exception {
        reset(client);
        when(client.fetch(nullable(Cursor.class), anyBoolean())).thenReturn(page);
    }

    private CrmAccessService.Actor admin() {
        return access.actor("sync-admin");
    }

    private Item member(String id, String tier, OffsetDateTime updatedAt, long version) throws Exception {
        return new Item(ItemKind.MEMBER, id, updatedAt, version, json.readTree(json.writeValueAsString(Map.of(
                "externalId", id, "name", "客户-" + id, "tier", tier,
                "startsOn", today, "endsOn", today.plusYears(1), "active", true))));
    }

    private Item order(String id, String memberId, OffsetDateTime updatedAt, long version) throws Exception {
        return new Item(ItemKind.ORDER, id, updatedAt, version, json.readTree(json.writeValueAsString(Map.of(
                "externalId", id, "memberExternalId", memberId, "title", "线上订单", "orderedOn", today,
                "status", "COMPLETED", "amount", "49.99", "paymentStatus", "RECEIVED"))));
    }

    private String memberTier(String source) {
        return db.sql("""
                SELECT q.tier FROM crm_store_members m JOIN crm_memberships q ON q.id=m.membership_id
                WHERE m.source_name=?
                """).param(source).query(String.class).single();
    }

    private int count(String table, String source) {
        return db.sql("SELECT COUNT(*) FROM " + table + " WHERE source_name=?")
                .param(source).query(Integer.class).single();
    }
}
