package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.crm.CrmAppSessions;
import com.pandora.server.crm.CrmOperationsService;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import com.pandora.server.service.NotificationService;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:crm-phase2;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa",
        "spring.datasource.password=", "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-", "logging.level.root=WARN",
        "pandora.crm.android-signers=6520cc6e961fe34caaf4a0d2cc4b4736ce2a000db4768a3e1aa14faddbd2499e"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Sql(scripts = "/crm-schema.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CrmPhase2WorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthService auth;
    @Autowired CrmAppSessions sessions;
    @Autowired CrmOperationsService operations;
    @Autowired JdbcClient db;
    @Autowired NotificationService notifications;

    private final Map<String, String> tokens = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    private record Device(String id, PrivateKey privateKey) {}
    private static final String APP = "/api/app/crm";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

    @BeforeAll
    void setupAccounts() throws Exception {
        db.sql("""
                CREATE TABLE IF NOT EXISTS write_receipts (
                    receipt_key VARCHAR(64) PRIMARY KEY, body_hash VARCHAR(64) NOT NULL, resource_id VARCHAR(60)
                )
                """).update();
        String password = "phase2-crm-fixture";
        String hash = passwords.encode(password);
        for (String id : List.of("p2-admin", "p2-shareholder", "p2-dept", "p2-lead", "p2-emp1", "p2-emp2", "p2-other-dept", "p2-plain")) {
            User user = new User();
            user.setId(id);
            user.setName(id);
            user.setPhone(id.equals("p2-emp1") ? "13900139001" : null);
            user.setDepartment(id.equals("p2-other-dept") ? "财务支持" : "运营一部");
            user.setRole(switch (id) {
                case "p2-admin" -> User.Role.ADMIN;
                case "p2-shareholder" -> User.Role.SHAREHOLDER;
                case "p2-dept" -> User.Role.DEPT_MANAGER;
                case "p2-lead" -> User.Role.TEAM_LEAD;
                default -> User.Role.EMPLOYEE;
            });
            user.setPasswordHash(hash);
            users.saveAndFlush(user);
            tokens.put(id, auth.authenticate(id, password));
            registerDevice(id);
        }
        for (String opsUser : List.of("p2-dept", "p2-lead", "p2-emp1", "p2-emp2", "p2-other-dept")) {
            req("PUT", "/api/admin/crm/roles/" + opsUser, "p2-admin", Map.of("jobs", List.of("OPERATIONS")))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void shareholderHasStrictReadOnlyAccessAcrossSummariesReportsAndExports() throws Exception {
        String cId = createCustomer("p2-admin", "股东测试客户", "13800001111", "星海文化", "VIP", "p2-emp1");
        String bId = createBusiness("p2-admin", cId, "PRIVATE_BANQUET", "春季高端私宴", "COMPLETED", "p2-emp1", List.of("p2-emp2"));
        String rId = id("POST", "/api/crm/revenue", "p2-admin", Map.of(
                "businessId", bId, "entryDate", today.toString(), "amount", 8800, "status", "RECEIVED", "referenceNo", "SH-001"));
        String contractId = id("POST", "/api/crm/staff/p2-emp1/contracts", "p2-admin", Map.of(
                "title", "劳动合同-2026", "startsOn", today.minusDays(10).toString(), "endsOn", today.plusDays(20).toString(), "active", true));
        MockMultipartFile pdf = new MockMultipartFile("file", "contract.pdf", "application/pdf",
                "%PDF-1.7\ncontract".getBytes(StandardCharsets.US_ASCII));
        mvc.perform(multipart("/api/crm/contracts/" + contractId + "/file").file(pdf)
                .with(r -> { r.setMethod("PUT"); return r; })
                .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isOk());

        // Access flags
        req("GET", "/api/crm/access", "p2-shareholder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.managementRead").value(true))
                .andExpect(jsonPath("$.managementWrite").value(false))
                .andExpect(jsonPath("$.management").value(false));

        // Read-only summaries, overview, reports, sync status, exports succeed & leak zero customer PII
        req("GET", "/api/crm/summary/customers", "p2-shareholder", null).andExpect(status().isOk());
        req("GET", "/api/admin/crm/customers", "p2-shareholder", null).andExpect(status().isOk());
        req("GET", "/api/crm/summary/business", "p2-shareholder", null).andExpect(status().isOk());
        req("GET", "/api/crm/overview/business", "p2-shareholder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(6));
        req("GET", "/api/crm/revenue?from=" + today.minusDays(1) + "&to=" + today.plusDays(1), "p2-shareholder", null)
                .andExpect(status().isOk());
        req("GET", "/api/crm/staff", "p2-shareholder", null).andExpect(status().isOk());
        // Staff detail for shareholder hides personal phone
        String staffDetailJson = req("GET", "/api/crm/staff/p2-emp1", "p2-shareholder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staff.phone").doesNotExist())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(staffDetailJson.contains("13900139001"));
        req("GET", "/api/crm/store/sync", "p2-shareholder", null).andExpect(status().isOk());

        // Revenue & staff participation exports work for shareholder and contain no customer PII
        byte[] revXlsx = req("GET", "/api/crm/revenue/export?from=" + today.minusDays(1) + "&to=" + today.plusDays(1),
                "p2-shareholder", null).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(revXlsx))) {
            assertEquals(2, wb.getNumberOfSheets());
            String allText = workbookText(wb);
            assertTrue(allText.contains("高端私宴"));
            assertFalse(allText.contains("股东测试客户"));
            assertFalse(allText.contains("13800001111"));
        }
        byte[] staffXlsx = req("GET", "/api/crm/staff/participation/export", "p2-shareholder", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(staffXlsx))) {
            assertTrue(workbookText(wb).contains("p2-emp1"));
            assertFalse(workbookText(wb).contains("股东测试客户"));
        }

        // All write endpoints & contract PDF downloads return 403 for shareholder
        req("POST", "/api/crm/revenue", "p2-shareholder", Map.of(
                "businessId", bId, "entryDate", today.toString(), "amount", 100, "status", "PENDING")).andExpect(status().isForbidden());
        req("DELETE", "/api/crm/revenue/" + rId, "p2-shareholder", null).andExpect(status().isForbidden());
        req("PUT", "/api/crm/staff/p2-emp1", "p2-shareholder", Map.of("positionName", "测试")).andExpect(status().isForbidden());
        req("POST", "/api/crm/staff/p2-emp1/contracts", "p2-shareholder", Map.of(
                "title", "非法", "startsOn", today.toString(), "endsOn", today.plusDays(30).toString(), "active", true)).andExpect(status().isForbidden());
        req("GET", "/api/crm/contracts/" + contractId + "/file", "p2-shareholder", null).andExpect(status().isForbidden());
        req("POST", "/api/crm/store/sync", "p2-shareholder", null).andExpect(status().isForbidden());
        req("POST", "/api/crm/store/import-excel", "p2-shareholder", null).andExpect(status().isForbidden());
        req("GET", "/api/admin/users", "p2-shareholder", null).andExpect(status().isForbidden());
        req("POST", APP + "/session/challenge", "p2-shareholder", null).andExpect(status().isForbidden());
    }

    @Test
    void teamScopedVisibilityAndConfidentialIsolationAndDuplicateCheckAndMerge() throws Exception {
        // Grant CONFIDENTIAL_CUSTOMER_VIEW(ASSIGNED) to p2-emp1 only
        req("PUT", "/api/crm/permissions/p2-emp1", "p2-admin", Map.of(
                "grants", List.of(
                        Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED"),
                        Map.of("permission", "CONFIDENTIAL_CUSTOMER_VIEW", "dataScope", "ASSIGNED"),
                        Map.of("permission", "SERVICE_ITEM_MANAGE", "dataScope", "ASSIGNED"),
                        Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ASSIGNED")
                ))).andExpect(status().isOk());
        String normalEmp1 = createCustomer("p2-emp1", "普通客户甲", "13711112222", "明朗科技", "NORMAL", "p2-emp1");
        String secretEmp1 = createCustomer("p2-emp1", "机密大客户乙", "13711113333", "隐秘资本", "CONFIDENTIAL", "p2-emp1");
        String deptOwn = createCustomer("p2-dept", "部门经理自建客户", "13711114444", "星光集团", "VIP", "p2-dept");
        String otherDeptCust = createCustomer("p2-other-dept", "跨部门客户", "13711115555", "跨区贸易", "NORMAL", "p2-other-dept");

        // Dept manager (DEPARTMENT scope) sees dept customers (normalEmp1 + deptOwn), NOT secretEmp1, NOT otherDeptCust
        Set<String> deptVisible = ids(req("GET", APP + "/customers", "p2-dept", null));
        assertTrue(deptVisible.contains(normalEmp1));
        assertTrue(deptVisible.contains(deptOwn));
        assertFalse(deptVisible.contains(secretEmp1));
        assertFalse(deptVisible.contains(otherDeptCust));

        // Team lead with DEPARTMENT scope also sees same-dept non-confidential customers, NOT CONFIDENTIAL
        Set<String> leadVisible = ids(req("GET", APP + "/customers", "p2-lead", null));
        assertTrue(leadVisible.contains(normalEmp1));
        assertFalse(leadVisible.contains(secretEmp1));
        assertFalse(leadVisible.contains(otherDeptCust));

        // Assigned employee (p2-emp2) does NOT see other employee's customers without explicit grant
        Set<String> emp2Visible = ids(req("GET", APP + "/customers", "p2-emp2", null));
        assertFalse(emp2Visible.contains(normalEmp1));
        assertFalse(emp2Visible.contains(deptOwn));

        // Direct owner with CONFIDENTIAL_CUSTOMER_VIEW still sees own CONFIDENTIAL customer
        Set<String> emp1Visible = ids(req("GET", APP + "/customers", "p2-emp1", null));
        assertTrue(emp1Visible.contains(secretEmp1));

        // Duplicate check: p2-lead checks phone of normalEmp1 (accessible) -> returned in accessibleMatches
        req("POST", APP + "/customers/check-duplicate", "p2-lead", Map.of("phone", "137-1111-2222"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasDuplicate").value(true))
                .andExpect(jsonPath("$.accessibleMatches[0].id").value(normalEmp1))
                .andExpect(jsonPath("$.hiddenCount").value(0));

        // Duplicate check: p2-lead checks phone of secretEmp1 (inaccessible) -> hiddenCount=1, zero PII leak
        String hiddenRes = req("POST", APP + "/customers/check-duplicate", "p2-lead", Map.of("phone", "13711113333"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasDuplicate").value(true))
                .andExpect(jsonPath("$.accessibleMatches.length()").value(0))
                .andExpect(jsonPath("$.hiddenCount").value(1))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(hiddenRes.contains("机密大客户乙"));
        assertFalse(hiddenRes.contains("隐秘资本"));

        // Customer merge: create duplicate customer with membership & business, merge into normalEmp1
        String dupId = createCustomer("p2-admin", "重复档案甲", "13711112222", "明朗科技", "NORMAL", "p2-emp1");
        String dupMem = id("POST", APP + "/customers/" + dupId + "/memberships", "p2-admin", Map.of(
                "kind", "SERVICE", "tier", "尊享年卡", "startsOn", today.toString(), "endsOn", today.plusDays(90).toString(), "active", true));
        String dupBiz = createBusiness("p2-admin", dupId, "SALON", "合并迁移沙龙", "PLANNED", "p2-emp1", List.of());

        // Non-manager cannot merge
        req("POST", APP + "/customers/" + normalEmp1 + "/merge", "p2-emp1", Map.of("sourceCustomerId", dupId))
                .andExpect(status().isForbidden());
        // Admin merges successfully; memberships & businesses migrate cleanly
        req("POST", APP + "/customers/" + normalEmp1 + "/merge", "p2-admin", Map.of("sourceCustomerId", dupId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(normalEmp1));
        req("GET", APP + "/customers/" + dupId, "p2-admin", null).andExpect(status().isNotFound());
        String mergedDetail = req("GET", APP + "/customers/" + normalEmp1, "p2-admin", null)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(mergedDetail.contains(dupMem));
        assertTrue(mergedDetail.contains(dupBiz));
    }

    @Test
    void membershipTemplatesUsageTrackingVoidingAndExpiryReminder() throws Exception {
        String cId = createCustomer("p2-admin", "年卡会员客户", "13622223333", "海风演艺", "VIP", "p2-emp1");
        String bId = createBusiness("p2-admin", cId, "TICKETING", "音乐节 VIP 场次", "IN_PROGRESS", "p2-emp1", List.of());

        // Preset templates available
        req("GET", APP + "/membership-templates", "p2-emp1", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));

        // Create membership with initial entitlements and expiring within 30 days
        String mId = id("POST", APP + "/customers/" + cId + "/memberships", "p2-emp1", Map.of(
                "kind", "TICKET_ANNUAL", "tier", "演出年卡",
                "startsOn", today.minusDays(30).toString(), "endsOn", today.plusDays(15).toString(), "active", true,
                "initialEntitlements", List.of(Map.of("name", "演艺票务兑换", "quantity", 4))));

        // Fetch customer detail -> verify initial entitlement + stats
        JsonNode detail = json.readTree(req("GET", APP + "/customers/" + cId, "p2-emp1", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, detail.get("entitlements").size());
        String entId = detail.get("entitlements").get(0).get("id").asText();
        assertEquals(4, detail.get("entitlements").get(0).get("quantity").asInt());
        assertEquals(0, detail.get("entitlements").get(0).get("used").asInt());
        assertEquals(1, detail.get("stats").get("businessCount").asInt());

        // Add usage linked to business with SCHEDULED status
        String usageId = id("POST", APP + "/customers/" + cId + "/entitlements/" + entId + "/usage", "p2-emp1", Map.of(
                "usedOn", today.toString(), "quantity", 2, "notes", "预留两张内场票",
                "businessId", bId, "serviceStatus", "SCHEDULED"));

        // Update service status to COMPLETED
        req("PUT", APP + "/customers/" + cId + "/usage/" + usageId, "p2-emp1", Map.of(
                "serviceStatus", "COMPLETED", "voided", false)).andExpect(status().isNoContent());

        JsonNode afterUse = json.readTree(req("GET", APP + "/customers/" + cId, "p2-emp1", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(2, afterUse.get("entitlements").get(0).get("used").asInt());
        assertEquals("COMPLETED", afterUse.get("usage").get(0).get("serviceStatus").asText());
        assertEquals("音乐节 VIP 场次", afterUse.get("usage").get(0).get("businessTitle").asText());

        // Cannot delete business while linked to active usage
        req("DELETE", APP + "/business/" + bId, "p2-emp1", null).andExpect(status().isBadRequest());

        // Void usage -> restores remaining quota back to 0 used
        req("PUT", APP + "/customers/" + cId + "/usage/" + usageId, "p2-emp1", Map.of(
                "voided", true, "voidReason", "演出延期冲正")).andExpect(status().isNoContent());
        JsonNode afterVoid = json.readTree(req("GET", APP + "/customers/" + cId, "p2-emp1", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(0, afterVoid.get("entitlements").get(0).get("used").asInt());
        assertTrue(afterVoid.get("usage").get(0).get("voided").asBoolean());

        // Now empty business can be deleted cleanly
        req("DELETE", APP + "/business/" + bId, "p2-emp1", null).andExpect(status().isNoContent());

        // Trigger 30-day membership expiry reminder twice -> deduplicated notification to owner & admin
        operations.remindExpiringMemberships();
        operations.remindExpiringMemberships();
        long emp1Alerts = notifications.listOwn("p2-emp1").stream()
                .filter(n -> "membership-expiry".equals(n.getKind()) && cId.equals(n.getTargetId())).count();
        assertEquals(1, emp1Alerts);

        // App Excel ledger export produces valid 3-sheet workbook (客户档案, 业务记录, 线上商城订单)
        byte[] appXlsx = req("GET", APP + "/export", "p2-emp1", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(appXlsx))) {
            assertEquals(3, wb.getNumberOfSheets());
            assertEquals("线上商城订单", wb.getSheetName(2));
            assertTrue(workbookText(wb).contains("年卡会员客户"));
        }
        assertNotNull(mId);
    }

    @Test
    void storePhoneAutoMatchWebNoEchoImportControlledDeletesAndContractRenewal() throws Exception {
        // Existing customer with unique phone -> auto-matched on 20-col Excel import
        String existingCust = createCustomer("p2-admin", "商城自动匹配客户", "13588889999", "清风商贸", "NORMAL", "p2-emp1");
        byte[] workbook = buildFlatMallWorkbook(Collections.singletonList(new String[]{
                "1", "商城自动匹配客户", today.plusDays(60).toString(), "金卡老客", "128.00", "4", "1",
                "ORD-P2-1", "商城自动匹配客户", "13588889999", "杭州市西湖区文三路88号",
                "TR-P2-1", "顺丰速运", "SF99887766", "商城礼盒订单 x2",
                "399.00", "299.00", "已完成", today + " 10:30:00", "已支付"
        }));

        MockMultipartFile file = new MockMultipartFile("file", "mall.xlsx", XLSX, workbook);
        String importResp = mvc.perform(multipart("/api/crm/store/import-excel").file(file)
                        .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(1))
                .andExpect(jsonPath("$.ordersCreated").value(1))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        // Privacy redline: Web import response MUST NOT echo customer name, phone, consignee, or address
        assertFalse(importResp.contains("商城自动匹配客户"));
        assertFalse(importResp.contains("13588889999"));
        assertFalse(importResp.contains("杭州市西湖区"));
        // Verify membership bound to existingCust rather than creating a second customer
        long custCount = db.sql("SELECT COUNT(*) FROM crm_customers WHERE phone_normalized='13588889999'").query(Long.class).single();
        assertEquals(1, custCount);

        // Verify Web business summary & paginated query expose masked mall order details without PII
        String webSummary = req("GET", "/api/crm/summary/business?page=1&size=20&keyword=ORD-P2-1", "p2-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].storeOrder.orderNo").value("ORD-P2-1"))
                .andExpect(jsonPath("$.items[0].storeOrder.tradeNo").value("TR-P2-1"))
                .andExpect(jsonPath("$.items[0].storeOrder.trackingNo").value("SF99887766"))
                .andExpect(jsonPath("$.items[0].storeOrder.paidAmount").value(299.0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(webSummary.contains("商城自动匹配客户"));
        assertFalse(webSummary.contains("13588889999"));
        assertFalse(webSummary.contains("杭州市西湖区"));

        // Verify App paginated query & full store order detail (including consignee/phone/address)
        String bizId = json.readTree(webSummary).get("items").get(0).get("id").asText();
        req("GET", APP + "/business/" + bizId, "p2-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeOrder.orderNo").value("ORD-P2-1"))
                .andExpect(jsonPath("$.storeOrder.consignee").value("商城自动匹配客户"))
                .andExpect(jsonPath("$.storeOrder.phone").value("13588889999"))
                .andExpect(jsonPath("$.storeOrder.shippingAddress").value("杭州市西湖区文三路88号"));
        req("POST", APP + "/business/query", "p2-admin", Map.of("page", 1, "size", 10, "keyword", "ORD-P2-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        req("POST", APP + "/customers/query", "p2-admin", Map.of("page", 1, "size", 10, "keyword", "13588889999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));

        // Web revenue server-side pagination & filtering (totals stay full-range, zero PII)
        String pagedRev = req("GET", "/api/crm/revenue?from=" + today + "&to=" + today + "&page=1&size=1&kind=MALL_ORDER&status=RECEIVED", "p2-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(1))
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.total").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.totals").isArray())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(pagedRev.contains("商城自动匹配客户"));
        assertFalse(pagedRev.contains("13588889999"));
        assertFalse(pagedRev.contains("杭州市西湖区"));

        // Web revenue export includes masked orderNo & orderAmount but zero PII
        byte[] webRevXlsx = req("GET", "/api/crm/revenue/export?from=" + today + "&to=" + today, "p2-admin", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(webRevXlsx))) {
            String txt = workbookText(wb);
            assertTrue(txt.contains("ORD-P2-1"));
            assertTrue(txt.contains("TR-P2-1"));
            assertFalse(txt.contains("商城自动匹配客户"));
            assertFalse(txt.contains("13588889999"));
            assertFalse(txt.contains("杭州市西湖区"));
        }

        // Two existing customers sharing phone -> import returns row error without leaking phone/name
        createCustomer("p2-admin", "重复手机甲", "13577776666", "", "NORMAL", "p2-emp1");
        createCustomer("p2-admin", "重复手机乙", "13577776666", "", "NORMAL", "p2-emp1");
        byte[] dupWorkbook = buildFlatMallWorkbook(Collections.singletonList(new String[]{
                "1", "重复手机甲", today.plusDays(60).toString(), "", "0", "0", "0",
                "ORD-P2-DUP", "重复手机甲", "13577776666", "上海市浦东新区",
                "TR-P2-DUP", "", "", "测试商品",
                "100.00", "100.00", "待发货", today + " 11:00:00", "已支付"
        }));
        String dupErr = mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "dup.xlsx", XLSX, dupWorkbook))
                        .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(dupErr.contains("命中多位既有客户"));
        assertFalse(dupErr.contains("13577776666"));
        assertFalse(dupErr.contains("重复手机甲"));

        // Legacy 3-sheet workbook is explicitly rejected
        byte[] legacyWb = buildLegacyThreeSheetWorkbook();
        mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "legacy.xlsx", XLSX, legacyWb))
                        .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("20 列单表")));

        // CSV upload via Web multipart (UTF-8 with BOM + GBK)
        String csvText = "\uFEFF序号,用户名称,会员到期日,会员备注,会员权益已省金额,活动参与次数,未中奖次数,订单编号,收货人,手机号,收货地址,交易单号,快递公司,快递单号,商品信息,订单金额,实付金额,订单状态,下单时间,支付状态\n"
                + "1,CSV访客,,非会员测试,0,0,0,ORD-CSV-1,CSV访客,13566665555,深圳市南山区科技园,,中通快递,ZT123456,无线耳机 x1,299.00,199.00,已发货," + today + " 15:20:00,已支付\n";
        mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "orders.csv", "text/csv", csvText.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ordersCreated").value(1));

        // Controlled revenue delete: create received + refund, both confirmed entries are immutable
        String biz = createBusiness("p2-emp1", existingCust, "BUSINESS_VISIT", "企业参访专场", "COMPLETED", "p2-emp1", List.of("p2-plain"));
        String recId = id("POST", "/api/crm/revenue", "p2-admin", Map.of(
                "businessId", biz, "entryDate", today.toString(), "amount", 5000, "status", "RECEIVED", "referenceNo", "REV-1"));
        String refId = id("POST", "/api/crm/revenue", "p2-admin", Map.of(
                "businessId", biz, "entryDate", today.toString(), "amount", 1000, "status", "REFUNDED", "referenceNo", "REF-1", "originalRevenueId", recId, "refundReason", "客户取消"));
        req("DELETE", "/api/crm/revenue/" + recId, "p2-admin", null).andExpect(status().isBadRequest());
        req("DELETE", "/api/crm/revenue/" + refId, "p2-admin", null).andExpect(status().isBadRequest());
        String pending = id("POST", "/api/crm/revenue", "p2-admin", Map.of(
                "businessId", biz, "entryDate", today.toString(), "amount", 100, "status", "PENDING"));
        req("DELETE", "/api/crm/revenue/" + pending, "p2-admin", null).andExpect(status().isNoContent());

        // Staff hiredOn, contract renew + supplementary attachment + controlled delete
        req("PUT", "/api/crm/staff/p2-plain", "p2-admin", Map.of(
                "positionName", "活动策划", "duties", "负责沙龙与企业参访执行", "hiredOn", "2024-05-01")).andExpect(status().isOk());
        String oldContract = id("POST", "/api/crm/staff/p2-plain/contracts", "p2-admin", Map.of(
                "title", "首签合同", "startsOn", "2024-05-01", "endsOn", "2026-05-01", "active", true));
        // Active contract cannot be deleted directly
        req("DELETE", "/api/crm/staff/p2-plain/contracts/" + oldContract, "p2-admin", null).andExpect(status().isBadRequest());
        String renewPath = "/api/crm/staff/p2-plain/contracts/" + oldContract + "/renew";
        var renewal = Map.of("title", "续签合同", "startsOn", "2026-05-02", "endsOn", "2028-05-01", "active", true);
        req("POST", renewPath, "p2-admin", renewal).andExpect(status().isBadRequest());
        String renewed = json.readTree(mvc.perform(multipart(renewPath)
                .file(new MockMultipartFile("payload", "", "application/json", json.writeValueAsBytes(renewal)))
                .file(new MockMultipartFile("file", "signed.pdf", "application/pdf", "%PDF-1.7".getBytes()))
                .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("id").asText();
        // Old contract referenced by renewal cannot be deleted
        req("DELETE", "/api/crm/staff/p2-plain/contracts/" + oldContract, "p2-admin", null).andExpect(status().isBadRequest());
        // Upload & download supplementary attachment
        MockMultipartFile supPdf = new MockMultipartFile("file", "addon.pdf", "application/pdf",
                "%PDF-1.7\naddon".getBytes(StandardCharsets.US_ASCII));
        String attId = json.readTree(mvc.perform(multipart("/api/crm/contracts/" + renewed + "/attachments").file(supPdf)
                        .header("Authorization", "Bearer " + tokens.get("p2-admin")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asText();
        req("GET", "/api/crm/contracts/attachments/" + attId, "p2-admin", null).andExpect(status().isOk());

        // Create archived draft contract and delete cleanly
        String draftContract = id("POST", "/api/crm/staff/p2-plain/contracts", "p2-admin", Map.of(
                "title", "草稿合同", "startsOn", "2026-06-01", "endsOn", "2026-12-31", "active", false));
        req("DELETE", "/api/crm/staff/p2-plain/contracts/" + draftContract, "p2-admin", null).andExpect(status().isNoContent());

        // Staff participation date-range summary (Web) and App participation (with title & canOpenDetail)
        req("GET", "/api/crm/staff/p2-plain?from=" + today.minusDays(1) + "&to=" + today.plusDays(1), "p2-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staff.hiredOn").value("2024-05-01"))
                .andExpect(jsonPath("$.summary.total").value(1))
                .andExpect(jsonPath("$.summary.completedCount").value(1));
        req("GET", "/api/crm/participation/me?from=" + today.minusDays(1) + "&to=" + today.plusDays(1), "p2-plain", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        req("POST", APP + "/participation/me", "p2-emp1", Map.of("from", today.minusDays(1).toString(), "to", today.plusDays(1).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").isNotEmpty())
                .andExpect(jsonPath("$[0].canOpenDetail").value(true));
    }

    private String createCustomer(String actor, String name, String phone, String company, String tier, String ownerId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", "PERSON");
        body.put("tier", tier);
        body.put("phone", phone);
        body.put("company", company);
        if (ownerId != null) body.put("ownerId", ownerId);
        return id("POST", APP + "/customers", actor, body);
    }

    private String createBusiness(String actor, String customerId, String kind, String title, String status,
                                  String ownerId, List<String> participants) throws Exception {
        return id("POST", APP + "/business", actor, Map.of(
                "customerId", customerId, "kind", kind, "title", title,
                "businessDate", today.toString(), "status", status,
                "ownerId", ownerId, "participants", participants));
    }

    private Set<String> ids(ResultActions action) throws Exception {
        JsonNode array = json.readTree(action.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        Set<String> out = new HashSet<>();
        for (JsonNode n : array) out.add(n.get("id").asText());
        return out;
    }

    private String id(String method, String path, String actor, Object body) throws Exception {
        String text = req(method, path, actor, body).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(text).get("id").asText();
    }

    private ResultActions req(String method, String path, String actor, Object body) throws Exception {
        if (path.startsWith(APP) && !path.startsWith(APP + "/session/") && actor != null) {
            boolean needsWriteKey = "POST".equals(method) && (
                    path.equals(APP + "/customers")
                            || path.equals(APP + "/business")
                            || path.endsWith("/memberships")
                            || path.endsWith("/entitlements")
                            || path.endsWith("/usage"));
            String key = needsWriteKey ? UUID.randomUUID().toString().replace("-", "") : "";
            return mvc.perform(signed(method, path, actor, body == null ? null : json.writeValueAsBytes(body),
                    MediaType.APPLICATION_JSON_VALUE, key));
        }
        MockHttpServletRequestBuilder r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(HttpMethod.valueOf(method), path);
        if (actor != null) r.header("Authorization", "Bearer " + tokens.get(actor));
        if (body != null) r.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(r);
    }

    @SuppressWarnings("unchecked")
    private void registerDevice(String actor) throws Exception {
        var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        var keys = gen.generateKeyPair();
        String sessionId = UUID.randomUUID().toString();
        var map = (Map<String, Object>) ReflectionTestUtils.getField(sessions, "sessions");
        Class<?> sessionClass = Class.forName(CrmAppSessions.class.getName() + "$DeviceSession");
        var ctor = sessionClass.getDeclaredConstructor(String.class, java.security.PublicKey.class, long.class, Map.class);
        ctor.setAccessible(true);
        String tokenHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("Bearer " + tokens.get(actor)).getBytes(StandardCharsets.UTF_8)));
        map.put(sessionId, ctor.newInstance(tokenHash, keys.getPublic(), System.currentTimeMillis() + 600_000L, new HashMap<>()));
        devices.put(actor, new Device(sessionId, keys.getPrivate()));
    }

    private MockHttpServletRequestBuilder signed(String method, String path, String actor, byte[] body, String contentType, String writeKey) throws Exception {
        Device device = devices.get(actor);
        String nonce = System.currentTimeMillis() + "." + UUID.randomUUID().toString().replace("-", "");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body == null ? new byte[0] : body));
        String message = String.join("\n", "PANDORA-CRM", device.id, nonce, method, path, digest, writeKey);
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(device.privateKey);
        signer.update(message.getBytes(StandardCharsets.UTF_8));
        var r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(HttpMethod.valueOf(method), path)
                .header("Authorization", "Bearer " + tokens.get(actor))
                .header("X-Pandora-App-Session", device.id)
                .header("X-Pandora-App-Nonce", nonce)
                .header("X-Pandora-App-Signature", Base64.getEncoder().encodeToString(signer.sign()));
        if (!writeKey.isEmpty()) r.header("X-Pandora-Write-Key", writeKey);
        if (body != null) r.contentType(contentType).content(body);
        return r;
    }

    private static byte[] buildFlatMallWorkbook(List<String[]> rows) throws Exception {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("线上商城订单");
            String[] headers = {
                    "序号", "用户名称", "会员到期日", "会员备注", "会员权益已省金额",
                    "活动参与次数", "未中奖次数", "订单编号", "收货人", "手机号",
                    "收货地址", "交易单号", "快递公司", "快递单号", "商品信息",
                    "订单金额", "实付金额", "订单状态", "下单时间", "支付状态"
            };
            var hr = sheet.createRow(0);
            for (int i = 0; i < headers.length; i++) hr.createCell(i).setCellValue(headers[i]);
            for (int r = 0; r < rows.size(); r++) {
                var row = sheet.createRow(r + 1);
                for (int c = 0; c < rows.get(r).length; c++) row.createCell(c).setCellValue(rows.get(r)[c]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] buildLegacyThreeSheetWorkbook() throws Exception {
        try (var wb = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            wb.createSheet("导入说明").createRow(0).createCell(0).setCellValue("旧模板");
            wb.createSheet("会员").createRow(0).createCell(0).setCellValue("外部会员编号");
            wb.createSheet("订单").createRow(0).createCell(0).setCellValue("外部订单编号");
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static String workbookText(XSSFWorkbook wb) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            wb.getSheetAt(i).forEach(row -> row.forEach(cell -> sb.append(cell.toString()).append(' ')));
        }
        return sb.toString();
    }
}
