package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.crm.CrmStaffService;
import com.pandora.server.crm.CrmAppSessions;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import com.pandora.server.service.NotificationService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:crm-workflow;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa",
        "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-", "logging.level.root=WARN",
        "pandora.crm.android-signers=6520cc6e961fe34caaf4a0d2cc4b4736ce2a000db4768a3e1aa14faddbd2499e"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Sql("/crm-schema.sql")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrmWorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthService auth;
    @Autowired CrmStaffService staff;
    @Autowired CrmAppSessions sessions;
    @Autowired JdbcClient db;
    @Autowired NotificationService notifications;

    private final Map<String, String> tokens = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    private record Device(String id, PrivateKey privateKey) {}
    private static final String APP = "/api/app/crm";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

    @BeforeAll
    void accounts() throws Exception {
        db.sql("""
                CREATE TABLE IF NOT EXISTS write_receipts (
                    receipt_key VARCHAR(64) PRIMARY KEY, body_hash VARCHAR(64) NOT NULL, resource_id VARCHAR(60)
                )
                """).update();
        String password = "local-crm-fixture";
        String hash = passwords.encode(password);
        for (String id : List.of("crm-admin", "crm-founder", "crm-dept", "crm-team", "crm-ops", "crm-fin", "crm-hr", "crm-other")) {
            User user = new User();
            user.setId(id);
            user.setName(id);
            user.setDepartment(id.equals("crm-other") ? "财务支持" : "业务部");
            user.setRole(switch (id) {
                case "crm-admin" -> User.Role.ADMIN;
                case "crm-founder" -> User.Role.FOUNDER;
                case "crm-dept" -> User.Role.DEPT_MANAGER;
                case "crm-team" -> User.Role.TEAM_LEAD;
                default -> User.Role.EMPLOYEE;
            });
            user.setPasswordHash(hash);
            users.saveAndFlush(user);
            tokens.put(id, auth.authenticate(id, password));
            registerDevice(id);
        }
    }

    @Test
    void crmReadAccessMatchesOrganizationRolesAndAssignedJobs() throws Exception {
        assign("crm-other", List.of());
        assign("crm-ops", List.of("OPERATIONS"));
        assign("crm-fin", List.of("FINANCE"));
        assign("crm-hr", List.of("HR"));
        var paths = Map.of(
                "/api/crm/customers", List.of("crm-ops"),
                "/api/crm/business", List.of("crm-ops"),
                APP + "/employees", List.of("crm-ops"),
                "/api/crm/revenue/business", List.of("crm-fin"),
                "/api/crm/staff", List.of("crm-hr", "crm-dept"),
                "/api/crm/contracts/expiring", List.of("crm-hr"),
                "/api/crm/store/sync", List.<String>of(),
                APP + "/customer-owners", List.of("crm-dept"),
                "/api/admin/crm/customers", List.<String>of());
        for (var endpoint : paths.entrySet()) {
            for (String account : tokens.keySet()) {
                boolean allowed = List.of("crm-admin", "crm-founder").contains(account) || endpoint.getValue().contains(account);
                request("GET", endpoint.getKey(), account, null).andExpect(status().is(allowed ? 200 : 403));
            }
            request("GET", endpoint.getKey(), null, null)
                    .andExpect(status().is(endpoint.getKey().startsWith(APP) ? 403 : 401));
        }
    }

    @Test
    void assignmentsRestrictCustomerVisibilityAndKeepManagementEndpointsProtected() throws Exception {
        assign("crm-ops", List.of("OPERATIONS"));
        assign("crm-fin", List.of("FINANCE"));
        String owned = customer("运营可见客户", "crm-ops");
        String privateId = customer("未分配客户", "");
        String ownedPath = APP + "/customers/" + owned;
        String hiddenPath = APP + "/customers/" + privateId;

        request("GET", "/api/crm/access", "crm-ops", null).andExpect(jsonPath("$.jobs[0]").value("OPERATIONS"));
        request("GET", "/api/crm/customers", "crm-ops", null)
                .andExpect(jsonPath("$[?(@.id == '" + owned + "')]").isNotEmpty())
                .andExpect(jsonPath("$[?(@.id == '" + privateId + "')]").isEmpty());
        request("GET", ownedPath, "crm-ops", null).andExpect(status().isOk())
                .andExpect(jsonPath("$.customer.ownerName").value("crm-ops"));
        JsonNode summary = json.readTree(request("GET", "/api/crm/summary/customers", "crm-ops", null)
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        for (JsonNode row : summary) assertEquals(Set.of("id", "type", "assigned", "department", "tier"), row.properties().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
        mvc.perform(get(ownedPath).header("Authorization", bearer("crm-admin"))
                .header("User-Agent", "PandoraAndroid/0.5.30").header("X-Pandora-App", "true")).andExpect(status().isForbidden());
        request("GET", "/api/crm/customers/" + owned, "crm-admin", null).andExpect(status().isForbidden());
        request("PUT", "/api/admin/crm/customers/" + owned, "crm-admin", Map.of()).andExpect(status().isForbidden());
        request("GET", hiddenPath, "crm-ops", null).andExpect(status().isNotFound());
        request("GET", hiddenPath, "crm-founder", null).andExpect(status().isOk());
        request("GET", ownedPath, "crm-fin", null).andExpect(status().isForbidden());
        request("GET", "/api/admin/users", "crm-ops", null).andExpect(status().isForbidden());
        request("PUT", "/api/admin/crm/roles/crm-ops", "crm-other", Map.of("jobs", List.of("HR")))
                .andExpect(status().isForbidden());
        request("PUT", "/api/admin/crm/roles/crm-ops", "crm-founder", Map.of("jobs", List.of("HR")))
                .andExpect(status().isOk());
        assign("crm-ops", List.of("OPERATIONS"));

        assign("crm-ops", List.of());
        request("GET", ownedPath, "crm-ops", null).andExpect(status().isForbidden());
    }

    @Test
    void tracksMembershipUsageAndSerializesConcurrentRedemptions() throws Exception {
        assign("crm-ops", List.of("OPERATIONS"));
        String customer = customer("票务年卡客户", "crm-ops");
        String base = APP + "/customers/" + customer;
        String membership = id("POST", base + "/memberships", "crm-ops", Map.of(
                "kind", "TICKET_ANNUAL", "tier", "演出年卡", "startsOn", today.minusDays(1), "endsOn", today.plusMonths(3), "active", true));
        String entitlement = id("POST", base + "/memberships/" + membership + "/entitlements", "crm-ops",
                Map.of("name", "观演兑换", "quantity", 1));
        String path = base + "/entitlements/" + entitlement + "/usage";
        Map<String, Object> values = Map.of("usedOn", today, "quantity", 1, "notes", "已兑换本场演出");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> request("POST", path, "crm-ops", values).andReturn().getResponse().getStatus());
            var second = executor.submit(() -> request("POST", path, "crm-ops", values).andReturn().getResponse().getStatus());
            assertEquals(Set.of(200, 400), new HashSet<>(List.of(first.get(), second.get())));
        }
        request("GET", base, "crm-ops", null).andExpect(jsonPath("$.entitlements[0].used").value(1))
                .andExpect(jsonPath("$.usage.length()").value(1));
    }

    @Test
    void linksDeliveryStaffLedgerAndPrivateContracts() throws Exception {
        assign("crm-other", List.of());
        assign("crm-ops", List.of("OPERATIONS"));
        assign("crm-hr", List.of("HR"));
        assign("crm-fin", List.of("FINANCE"));
        String customer = customer("企业参访客户", "crm-ops");
        var business = Map.of("customerId", customer, "kind", "BUSINESS_VISIT", "title", "企业交付", "businessDate", today,
                "status", "COMPLETED", "ownerId", "crm-ops", "participants", List.of("crm-hr"));
        String businessId = id("POST", APP + "/business", "crm-ops", business);
        request("GET", APP + "/business/" + businessId, "crm-ops", null)
                .andExpect(jsonPath("$.participants[0].id").value("crm-hr"));
        request("GET", APP + "/business/" + businessId, "crm-other", null).andExpect(status().isForbidden());
        request("GET", "/api/crm/revenue/business", "crm-fin", null)
                .andExpect(jsonPath("$[0].customerName").doesNotExist())
                .andExpect(jsonPath("$[0].businessNumber").value(org.hamcrest.Matchers.startsWith("SX-")));
        assertNotEquals(new com.pandora.server.crm.CrmData.RevenueBusiness("crm-business-1", null, today).getBusinessNumber(),
                new com.pandora.server.crm.CrmData.RevenueBusiness("crm-business-2", null, today).getBusinessNumber());
        String receipt = id("POST", "/api/crm/revenue", "crm-fin", Map.of("businessId", businessId,
                "entryDate", today, "amount", "125.75", "status", "RECEIVED"));
        id("POST", "/api/crm/revenue", "crm-fin", Map.of("originalRevenueId", receipt, "refundReason", "退差价",
                "entryDate", today, "amount", "25.25", "status", "REFUNDED"));
        id("POST", "/api/crm/revenue", "crm-fin", Map.of("businessId", businessId,
                "entryDate", today, "amount", "19.99", "status", "PENDING"));
        String report = "/api/crm/revenue?from=" + today + "&to=" + today;
        request("GET", report, "crm-ops", null).andExpect(status().isForbidden());
        JsonNode visitTotals = totals(report, "crm-fin", "BUSINESS_VISIT");
        assertEquals(0, new BigDecimal("100.50").compareTo(visitTotals.get("net").decimalValue()));
        assertEquals(0, new BigDecimal("19.99").compareTo(visitTotals.get("pending").decimalValue()));

        String employee = "/api/crm/staff/crm-hr";
        request("PUT", employee, "crm-hr", Map.of("positionName", "行政专员", "duties", "参访登记"))
                .andExpect(status().isOk());
        request("GET", employee, "crm-hr", null)
                .andExpect(jsonPath("$.staff.positionName").value("行政专员"))
                .andExpect(jsonPath("$.participation[0].businessId").value(businessId));
        String contract = id("POST", employee + "/contracts", "crm-hr", Map.of("title", "劳动合同",
                "startsOn", today.minusYears(1), "endsOn", today.plusDays(12), "active", true));
        String file = "/api/crm/contracts/" + contract + "/file";
        byte[] pdf = "%PDF-1.7\n%%EOF".getBytes(StandardCharsets.UTF_8);
        mvc.perform(multipart(org.springframework.http.HttpMethod.PUT, file)
                .file(new MockMultipartFile("file", "劳动合同.pdf", "application/pdf", pdf))
                .header("Authorization", "Bearer " + tokens.get("crm-hr"))).andExpect(status().isOk());
        request("GET", file, "crm-fin", null).andExpect(status().isForbidden());
        var download = request("GET", file, "crm-hr", null)
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
                .andReturn();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(download))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().bytes(pdf));
        request("GET", "/api/crm/contracts/expiring", "crm-hr", null)
                .andExpect(jsonPath("$[?(@.id == '" + contract + "')]").isNotEmpty());

        staff.remindExpiringContracts();
        staff.remindExpiringContracts();
        assertEquals(1, notifications.listOwn("crm-hr").stream().filter(n -> contract.equals(n.getTargetId())).count());
        assertFalse(notifications.listOwn("crm-fin").stream().anyMatch(n -> contract.equals(n.getTargetId())));

        String opsJson = request("GET", "/api/admin/operations", "crm-admin", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(opsJson.contains("新建客户档案"));
        assertTrue(opsJson.contains("登记服务事项"));
        assertTrue(opsJson.contains("登记营收记录"));
        assertTrue(opsJson.contains("维护员工档案"));
        assertTrue(opsJson.contains("登记劳动合同"));
        assertTrue(opsJson.contains("上传合同附件"));
        assertFalse(opsJson.contains("企业参访客户"), "CRM customer name must never leak to operation_logs");
        assertFalse(opsJson.contains("企业交付"), "CRM business title must never leak to operation_logs");
    }

    @Test
    void importsRepeatablyAndRollsBackInvalidBatches() throws Exception {
        var template = request("GET", APP + "/store/template", "crm-admin", null)
                .andExpect(status().isOk()).andExpect(content().contentType(XLSX))
                .andReturn().getResponse().getContentAsByteArray();
        // Verify template is single-sheet 20-column format
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(template))) {
            assertEquals(1, wb.getNumberOfSheets());
            assertEquals("线上商城订单", wb.getSheetName(0));
            assertEquals(20, wb.getSheetAt(0).getRow(0).getLastCellNum());
        }
        var importPath = APP + "/store/import";
        assign("crm-ops", List.of("OPERATIONS"));
        request("GET", APP + "/store/template", "crm-ops", null).andExpect(status().isForbidden());
        request("POST", "/api/crm/store/import", "crm-admin", Map.of()).andExpect(status().isForbidden());

        // Multi-order same customer in one batch -> merges into 1 customer & 1 membership, latest orderedAt wins
        byte[] original = flatWorkbook(template, List.of(
                flatRow("1", "林晓月", today.plusMonths(6).toString(), "老客备注A", "50.00", "2", "1",
                        "ORD-W-001", "林晓月", "13800138001", "上海市徐汇区漕溪北路1号",
                        "TR-W-001", "顺丰速运", "SF001", "联名保温杯 x1", "199.00", "49.99",
                        "已完成", today + " 09:00:00", "已支付"),
                flatRow("2", "林晓月", today.plusYears(1).toString(), "升级备注B", "128.50", "5", "2",
                        "ORD-W-002", "林晓月", "13800138001", "上海市徐汇区漕溪北路1号",
                        "", "中通快递", "ZT002", "年度限定礼盒 x1", "200.00", "150.00",
                        "待发货", today + " 14:00:00", "已支付")
        ));
        upload("crm-ops", original).andExpect(status().isForbidden());
        mvc.perform(post(importPath).header("Authorization", bearer("crm-admin"))
                .contentType(XLSX).content(original)).andExpect(status().isForbidden());

        upload("crm-admin", original)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(1))
                .andExpect(jsonPath("$.ordersCreated").value(2));
        // Idempotent re-import produces 0 creates
        upload("crm-admin", original)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(0))
                .andExpect(jsonPath("$.ordersCreated").value(0));

        // Update paidAmount of ORD-W-001 from 49.99 -> 109.00 and verify net revenue & tradeNo/orderNo referenceNo
        byte[] updated = flatWorkbook(template, java.util.Collections.singletonList(
                flatRow("1", "林晓月", today.plusYears(1).toString(), "升级备注B", "128.50", "5", "2",
                        "ORD-W-001", "林晓月", "13800138001", "上海市徐汇区漕溪北路1号",
                        "TR-W-001", "顺丰速运", "SF001", "联名保温杯 x1", "199.00", "109.00",
                        "已完成", today + " 09:00:00", "已支付")
        ));
        upload("crm-admin", updated)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ordersUpdated").value(1));

        var report = "/api/crm/revenue?from=" + today + "&to=" + today;
        assertEquals(0, new BigDecimal("259.00").compareTo(totals(report, "crm-admin", "MALL_ORDER").get("net").decimalValue()));
        // ORD-W-001 prefers tradeNo 'TR-W-001'; ORD-W-002 falls back to orderNo 'ORD-W-002'
        request("GET", report, "crm-admin", null)
                .andExpect(jsonPath("$.entries[?(@.referenceNo=='TR-W-001')]").isNotEmpty())
                .andExpect(jsonPath("$.entries[?(@.referenceNo=='ORD-W-002')]").isNotEmpty());

        // Non-member order (blank membership fields) creates customer & order without creating membership
        byte[] nonMember = flatWorkbook(template, java.util.Collections.singletonList(
                flatRow("1", "散客小王", "", "", "0", "0", "0",
                        "ORD-W-GUEST", "散客小王", "13911112222", "北京市海淀区中关村",
                        "TR-GUEST", "", "", "单品体验装", "39.00", "39.00",
                        "待付款", today + " 16:00:00", "未支付")
        ));
        upload("crm-admin", nonMember)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(0))
                .andExpect(jsonPath("$.ordersCreated").value(1));

        // Rollback atomicity: invalid row 3 rolls back entire batch (including valid row 2)
        byte[] badBatch = flatWorkbook(template, List.of(
                flatRow("1", "回滚测试客", today.plusMonths(3).toString(), "", "0", "0", "0",
                        "ORD-RB-1", "回滚测试客", "13799990001", "地址", "TR-RB-1", "", "", "商品A",
                        "100.00", "80.00", "已完成", today + " 10:00:00", "已支付"),
                flatRow("2", "回滚测试客2", "", "", "0", "0", "0",
                        "ORD-RB-2", "回滚测试客2", "13799990002", "地址", "TR-RB-2", "", "", "商品B",
                        "100.00", "-5.00", "已完成", today + " 10:05:00", "已支付")
        ));
        upload("crm-admin", badBatch)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("实付金额")));
        // Confirm ORD-RB-1 was NOT persisted
        assertEquals(0, db.sql("SELECT COUNT(*) FROM crm_store_order_details WHERE order_no='ORD-RB-1'")
                .query(Integer.class).single());

        // Match existing customer by phone without creating duplicate customer
        String existing = id("POST", APP + "/customers", "crm-admin",
                Map.of("name", "已有档案客户", "type", "PERSON", "phone", "136-5555-6666"));
        byte[] matchExisting = flatWorkbook(template, java.util.Collections.singletonList(
                flatRow("1", "商城昵称", today.plusYears(1).toString(), "匹配备注", "88.00", "3", "0",
                        "ORD-MATCH-1", "已有档案客户", "13655556666", "广州市天河区",
                        "TR-MATCH-1", "顺丰", "SF888", "定制茶具", "500.00", "412.00",
                        "已完成", today + " 12:00:00", "已支付")
        ));
        upload("crm-admin", matchExisting)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(1));
        request("GET", APP + "/customers/" + existing, "crm-admin", null)
                .andExpect(jsonPath("$.memberships[0].notes").value("匹配备注"))
                .andExpect(jsonPath("$.memberships[0].activityCount").value(org.hamcrest.Matchers.nullValue()));
        request("GET", APP + "/customers/" + existing, "crm-founder", null)
                .andExpect(jsonPath("$.memberships[0].activityCount").value(3));

        // Invalid payload, >20 MiB payload, formula cell, duplicate orderNo, >20,000 rows
        upload("crm-admin", "{invalid JSON}".getBytes(StandardCharsets.UTF_8)).andExpect(status().isBadRequest());
        upload("crm-admin", new byte[20 * 1024 * 1024 + 1]).andExpect(status().isPayloadTooLarge());
        upload("crm-admin", alterWorkbook(original, book -> book.getSheetAt(0).getRow(1).getCell(16).setCellFormula("10+1")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("公式")));
        byte[] dupOrder = flatWorkbook(template, List.of(
                flatRow("1", "重复单号客", "", "", "0", "0", "0",
                        "ORD-DUP-9", "重复单号客", "13511112222", "地址", "", "", "", "商品",
                        "50.00", "50.00", "已完成", today + " 08:00:00", "已支付"),
                flatRow("2", "重复单号客", "", "", "0", "0", "0",
                        "ORD-DUP-9", "重复单号客", "13511112222", "地址", "", "", "", "商品",
                        "50.00", "50.00", "已完成", today + " 08:01:00", "已支付")
        ));
        upload("crm-admin", dupOrder)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("订单编号重复")));

        // CSV upload via App signed endpoint (GBK encoding supported)
        String gbkCsv = "序号,用户名称,会员到期日,会员备注,会员权益已省金额,活动参与次数,未中奖次数,订单编号,收货人,手机号,收货地址,交易单号,快递公司,快递单号,商品信息,订单金额,实付金额,订单状态,下单时间,支付状态\n"
                + "1,GBK用户," + today.plusMonths(3) + ",GBK备注,20,1,0,ORD-GBK-1,GBK收货人,13822223333,成都市高新区,TR-GBK-1,韵达,YD111,熊猫公仔 x1,99,79,已发货," + today + " 13:15:00,已支付\n";
        mvc.perform(signed("POST", APP + "/store/import", "crm-admin",
                        gbkCsv.getBytes(java.nio.charset.Charset.forName("GB18030")), "text/csv", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ordersCreated").value(1));
    }

    @Test
    void operatorCreatesOwnCustomerAndCanReadOnlyTheBusinessTheyParticipateIn() throws Exception {
        assign("crm-ops", List.of("OPERATIONS"));
        assign("crm-other", List.of("OPERATIONS"));
        String owner = "crm-ops";
        String participant = "crm-other";
        var profile = Map.of("name", "运营自建档案", "type", "COMPANY", "phone", "0123456789");
        var key = UUID.randomUUID().toString().replace("-", "");
        var body = json.writeValueAsBytes(profile);
        var first = signed("POST", APP + "/customers", owner, body, MediaType.APPLICATION_JSON_VALUE, key);
        String customer = json.readTree(mvc.perform(first).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsByteArray()).get("id").asText();
        mvc.perform(first).andExpect(status().isForbidden());
        mvc.perform(signed("POST", APP + "/customers", owner, body, MediaType.APPLICATION_JSON_VALUE, key))
                .andExpect(jsonPath("$.id").value(customer));
        request("POST", APP + "/customers", owner, Map.of("name", "禁止改派", "type", "PERSON", "ownerId", participant))
                .andExpect(status().isForbidden());
        request("GET", APP + "/customers/" + customer, owner, null)
                .andExpect(jsonPath("$.customer.ownerId").value(owner));
        request("GET", APP + "/customers/" + customer, participant, null).andExpect(status().isNotFound());
        request("PUT", APP + "/customers/" + customer, owner,
                Map.of("name", "已维护档案", "type", "COMPANY")).andExpect(jsonPath("$.name").value("已维护档案"));
        request("GET", APP + "/employees", owner, null)
                .andExpect(jsonPath("$[?(@.id == 'crm-admin')]").isEmpty())
                .andExpect(jsonPath("$[?(@.id == 'crm-other')]").isNotEmpty());
        var data = new HashMap<String, Object>(Map.of("customerId", customer, "kind", "SALON", "title", "协作活动",
                "businessDate", today, "status", "PLANNED", "ownerId", owner, "participants", List.of(participant,"crm-fin")));
        String business = id("POST", APP + "/business", owner, data);
        request("GET", APP + "/business/" + business, participant, null)
                .andExpect(jsonPath("$.business.title").value("协作活动"))
                .andExpect(jsonPath("$.business.customerName").doesNotExist())
                .andExpect(jsonPath("$.canEdit").value(false));
        request("PUT", APP + "/business/" + business, participant, data).andExpect(status().isForbidden());
        request("GET", "/api/crm/participation/me", "crm-fin", null)
                .andExpect(jsonPath("$[?(@.businessId == '" + business + "')]").isNotEmpty())
                .andExpect(jsonPath("$[0].title").doesNotExist());
        request("GET", APP + "/business/" + business, "crm-fin", null).andExpect(status().isForbidden());
        data.put("ownerId", participant);
        request("PUT", APP + "/business/" + business, owner, data).andExpect(status().isOk());
        request("GET", APP + "/business/" + business, owner, null)
                .andExpect(jsonPath("$.business.recordedBy").value(owner));
        request("PUT", APP + "/business/" + business, participant, data).andExpect(status().isForbidden());
        request("GET", "/api/crm/summary/business", participant, null)
                .andExpect(jsonPath("$[?(@.id == '" + business + "')]").isNotEmpty())
                .andExpect(jsonPath("$[0].title").doesNotExist());
        request("PUT", APP + "/customers/" + customer, "crm-admin",
                Map.of("name", "已维护档案", "type", "COMPANY", "ownerId", participant)).andExpect(status().isOk());
        request("GET", APP + "/customers/" + customer, owner, null).andExpect(status().isNotFound());
        request("GET", APP + "/customers/" + customer, participant, null)
                .andExpect(jsonPath("$.customer.ownerName").value(participant));
    }

    @Test
    void rejectsForgedDeviceCertificatesAndRevokesTheAppSession() throws Exception {
        String actor = "crm-founder";
        String challenge = json.readTree(request("POST", APP + "/session/challenge", actor, null).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray()).get("challenge").asText();
        request("POST", APP + "/session/enroll", actor,
                Map.of("challenge", challenge, "certificates", List.of("fake", "fake"), "signature", "fake"))
                .andExpect(status().isForbidden());
        var old = signed("GET", APP + "/customers", actor, null, null, "");
        request("POST", APP + "/session/revoke", actor, null).andExpect(status().isNoContent());
        mvc.perform(old).andExpect(status().isForbidden());
        registerDevice(actor);
    }

    @Test
    void enforcesWriteIdempotencyFinanceGuardsPhoneImportAndAccountLifecycle() throws Exception {
        assign("crm-ops", List.of("OPERATIONS"));
        assign("crm-fin", List.of("FINANCE"));
        String cust = customer("幂等校验客户", "crm-ops");
        String membership = id("POST", APP + "/customers/" + cust + "/memberships", "crm-ops", Map.of(
                "kind", "SERVICE", "tier", "尊享", "startsOn", today.minusDays(1), "endsOn", today.plusMonths(2), "active", true));
        String ent = id("POST", APP + "/customers/" + cust + "/memberships/" + membership + "/entitlements", "crm-ops",
                Map.of("name", "私宴席位", "quantity", 5));

        // 1. Usage write idempotency: same key replays without double-deducting; different payload conflicts
        String writeKey = UUID.randomUUID().toString().replace("-", "");
        byte[] usagePayload = json.writeValueAsBytes(Map.of("usedOn", today, "quantity", 2, "notes", "首次核销"));
        String firstId = json.readTree(mvc.perform(signed("POST", APP + "/customers/" + cust + "/entitlements/" + ent + "/usage",
                        "crm-ops", usagePayload, MediaType.APPLICATION_JSON_VALUE, writeKey))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("id").asText();
        String replayId = json.readTree(mvc.perform(signed("POST", APP + "/customers/" + cust + "/entitlements/" + ent + "/usage",
                        "crm-ops", usagePayload, MediaType.APPLICATION_JSON_VALUE, writeKey))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).get("id").asText();
        assertEquals(firstId, replayId);
        request("GET", APP + "/customers/" + cust, "crm-ops", null)
                .andExpect(jsonPath("$.entitlements[0].used").value(2));
        byte[] conflictPayload = json.writeValueAsBytes(Map.of("usedOn", today, "quantity", 1, "notes", "篡改内容"));
        mvc.perform(signed("POST", APP + "/customers/" + cust + "/entitlements/" + ent + "/usage",
                        "crm-ops", conflictPayload, MediaType.APPLICATION_JSON_VALUE, writeKey))
                .andExpect(status().isConflict());

        // 2. Finance referenceNo whitelist & refund <= received guard
        String biz = id("POST", APP + "/business", "crm-ops", Map.of(
                "customerId", cust, "kind", "SALON", "title", "财务核对沙龙", "businessDate", today,
                "status", "COMPLETED", "ownerId", "crm-ops", "participants", List.of()));
        request("POST", "/api/crm/revenue", "crm-fin", Map.of("businessId", biz, "entryDate", today,
                "amount", "100.00", "status", "RECEIVED", "referenceNo", "张三13800138000"))
                .andExpect(status().isBadRequest());
        request("POST", "/api/crm/revenue", "crm-fin", Map.of("businessId", biz, "entryDate", today,
                "amount", "100.00", "status", "RECEIVED", "referenceNo", "BANK-2026-09"))
                .andExpect(status().isOk());
        request("POST", "/api/crm/revenue", "crm-fin", Map.of("businessId", biz, "entryDate", today,
                "amount", "150.00", "status", "REFUNDED", "referenceNo", "REF-2026-01"))
                .andExpect(status().isBadRequest());
        request("GET", "/api/crm/revenue?from=" + today + "&to=" + today, "crm-fin", null)
                .andExpect(jsonPath("$.entries[?(@.referenceNo == 'BANK-2026-09')]").isNotEmpty());

        // 3. Disabling user who holds customer grants is no longer blocked and cleans up CRM grants + JWT
        User tempUser = new User();
        tempUser.setId("crm-temp-offboard");
        tempUser.setName("crm-temp-offboard");
        tempUser.setDepartment("市场部");
        tempUser.setRole(User.Role.EMPLOYEE);
        tempUser.setPasswordHash(passwords.encode("temp-pass-123"));
        users.saveAndFlush(tempUser);
        assign("crm-temp-offboard", List.of("OPERATIONS"));
        customer("即将交接客户", "crm-temp-offboard");
        request("PUT", "/api/admin/users/crm-temp-offboard", "crm-admin", Map.of(
                "name", "crm-temp-offboard", "phone", "13900009901", "department", "市场部", "role", "EMPLOYEE", "enabled", false))
                .andExpect(status().isOk());

        // 4. Denied CRM path returns distinct 403 message (not admin-only message)
        request("POST", "/api/crm/store/import", "crm-admin", Map.of())
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("该接口已禁用")));

        // 5. Excel 11-digit numeric phone cell is safely accepted as plain string (no scientific notation)
        var template = request("GET", APP + "/store/template", "crm-admin", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        byte[] numPhoneBook = alterWorkbook(flatWorkbook(template, java.util.Collections.singletonList(
                flatRow("1", "数值手机号客户", today.plusYears(1).toString(), "", "0", "0", "0",
                        "ORD-NUM-PHONE-1", "数值手机号客户", "13812345678", "南京市玄武区",
                        "TR-NP-1", "顺丰", "SF111", "测试商品", "100", "100",
                        "已完成", today.minusDays(2) + " 11:00:00", "已支付")
        )), book -> book.getSheetAt(0).getRow(1).getCell(9).setCellValue(13812345678d));
        upload("crm-admin", numPhoneBook).andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(1))
                .andExpect(jsonPath("$.ordersCreated").value(1));
    }

    private byte[] alterWorkbook(byte[] original, java.util.function.Consumer<XSSFWorkbook> edit) throws Exception {
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(original)); var output = new ByteArrayOutputStream()) {
            edit.accept(book);
            book.write(output);
            return output.toByteArray();
        }
    }

    private static String[] flatRow(String... cols) {
        return cols;
    }

    private byte[] flatWorkbook(byte[] template, List<String[]> rows) throws Exception {
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(template)); var output = new ByteArrayOutputStream()) {
            var sheet = book.getSheetAt(0);
            for (int r = 0; r < rows.size(); r++) {
                var row = sheet.createRow(r + 1);
                String[] vals = rows.get(r);
                for (int c = 0; c < vals.length; c++) {
                    row.createCell(c).setCellValue(vals[c]);
                }
            }
            book.write(output);
            return output.toByteArray();
        }
    }

    private ResultActions upload(String actor, byte[] body) throws Exception {
        return mvc.perform(signed("POST", APP + "/store/import", actor, body, XLSX, ""));
    }

    private void registerDevice(String actor) throws Exception {
        // Seed a verified key so the HTTP test exercises request proofs without a physical Android device.
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var key = generator.generateKeyPair();
        String id = UUID.randomUUID().toString();
        var type = Class.forName(CrmAppSessions.class.getName() + "$DeviceSession");
        var constructor = type.getDeclaredConstructor(String.class, PublicKey.class, long.class, Map.class);
        constructor.setAccessible(true);
        var session = constructor.newInstance(digest(bearer(actor).getBytes(StandardCharsets.UTF_8)),
                key.getPublic(), System.currentTimeMillis() + 600_000, new HashMap<>());
        @SuppressWarnings("unchecked")
        Map<String, Object> registered = (Map<String, Object>) ReflectionTestUtils.getField(sessions, "sessions");
        registered.put(id, session);
        devices.put(actor, new Device(id, key.getPrivate()));
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private String bearer(String actor) {
        return "Bearer " + tokens.get(actor);
    }

    private MockHttpServletRequestBuilder signed(String method, String path, String actor, byte[] body,
                                                  String contentType, String writeKey) throws Exception {
        Device device = devices.get(actor);
        String nonce = System.currentTimeMillis() + "." + UUID.randomUUID().toString().replace("-", "");
        String message = String.join("\n", "PANDORA-CRM", device.id, nonce, method, path,
                digest(body == null ? new byte[0] : body), writeKey);
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(device.privateKey);
        signer.update(message.getBytes(StandardCharsets.UTF_8));
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(
                org.springframework.http.HttpMethod.valueOf(method), path)
                .header("Authorization", bearer(actor)).header("X-Pandora-App-Session", device.id)
                .header("X-Pandora-App-Nonce", nonce).header("X-Pandora-App-Signature", Base64.getEncoder().encodeToString(signer.sign()));
        if (!writeKey.isEmpty()) request.header("X-Pandora-Write-Key", writeKey);
        if (body != null) request.contentType(contentType).content(body);
        return request;
    }

    private JsonNode totals(String path, String user, String kind) throws Exception {
        String body = request("GET", path, user, null).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        for (JsonNode total : json.readTree(body).get("totals")) {
            if (kind.equals(total.get("kind").asText())) return total;
        }
        throw new AssertionError("Missing revenue totals for " + kind);
    }

    private void assign(String user, List<String> jobs) throws Exception {
        request("PUT", "/api/admin/crm/roles/" + user, "crm-admin", Map.of("jobs", jobs)).andExpect(status().isOk());
    }

    private String customer(String name, String owner) throws Exception {
        return id("POST", APP + "/customers", "crm-admin", Map.of("name", name, "type", "PERSON", "ownerId", owner));
    }

    private String id(String method, String path, String user, Object body) throws Exception {
        String text = request(method, path, user, body).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        JsonNode result = json.readTree(text);
        return result.get("id").asText();
    }

    private ResultActions request(String method, String path, String user, Object body) throws Exception {
        if (path.startsWith(APP) && !path.startsWith(APP + "/session/") && user != null) {
            boolean needsWriteKey = "POST".equals(method) && (
                    path.equals(APP + "/customers")
                            || path.equals(APP + "/business")
                            || path.endsWith("/memberships")
                            || path.endsWith("/entitlements")
                            || path.endsWith("/usage"));
            String key = needsWriteKey ? UUID.randomUUID().toString().replace("-", "") : "";
            return mvc.perform(signed(method, path, user, body == null ? null : json.writeValueAsBytes(body),
                    MediaType.APPLICATION_JSON_VALUE, key));
        }
        var request = switch (method) {
            case "POST" -> post(path);
            case "PUT" -> put(path);
            default -> get(path);
        };
        if (user != null) request.header("Authorization", "Bearer " + tokens.get(user));
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(request);
    }
}
