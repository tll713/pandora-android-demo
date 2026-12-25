package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.crm.CrmAppSessions;
import com.pandora.server.crm.CrmStaffService;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import com.pandora.server.service.NotificationService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:company-ops-rbac;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-",
        "logging.level.root=WARN",
        "pandora.crm.android-signers=6520cc6e961fe34caaf4a0d2cc4b4736ce2a000db4768a3e1aa14faddbd2499e"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Sql(scripts = "/crm-schema.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CompanyOpsOnboardingRbacAndVisibilityTest {

    @Test
    void eventNotesBelongToReaderOnly() throws Exception {
        db.sql("INSERT INTO highlights(id,kind,audience,position,title,content,enabled) VALUES('co-event','company','',9,'event','original',TRUE)").update();
        String path = "/api/events/co-event/my-note";
        req("PUT", path, "co-sub-a", Map.of("content","仅本人可见")).andExpect(status().isOk());
        req("GET", path, "co-admin", null).andExpect(jsonPath("$.content").value(""));
        req("GET", path, "co-sub-a", null).andExpect(jsonPath("$.content").value("仅本人可见"));
        req("PUT", path, "co-sub-a", Map.of("content","")).andExpect(jsonPath("$.content").value(""));
    }

    static final Path tempStorageDir;
    static {
        try {
            tempStorageDir = Files.createTempDirectory("pandora-co-storage-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void registerStorageProps(DynamicPropertyRegistry registry) {
        registry.add("pandora.storage.local-dir", () -> tempStorageDir.toAbsolutePath().toString());
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthService auth;
    @Autowired CrmAppSessions sessions;
    @Autowired CrmStaffService staffService;
    @Autowired NotificationService notifications;
    @Autowired JdbcClient db;
    @Autowired com.pandora.server.service.TaskService taskService;

    private final Map<String, String> tokens = new HashMap<>();
    private final Map<String, Device> devices = new HashMap<>();
    private record Device(String id, PrivateKey privateKey) {}
    private static final String APP = "/api/app/crm";
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
    private final byte[] validPdf = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF".getBytes(StandardCharsets.UTF_8);

    @BeforeAll
    void setupAccounts() throws Exception {
        db.sql("""
                CREATE TABLE IF NOT EXISTS write_receipts (
                    receipt_key VARCHAR(64) PRIMARY KEY, body_hash VARCHAR(64) NOT NULL, resource_id VARCHAR(60),
                    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """).update();
        db.sql("ALTER TABLE write_receipts ADD COLUMN IF NOT EXISTS created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP").update();
        createSeedUser("co-founder", "创始人甲", "管理中心", User.Role.FOUNDER, "13910000001", "110101198501010011");
        createSeedUser("co-admin", "管理员甲", "管理中心", User.Role.ADMIN, "13910000002", "110101198601010012");
        createSeedUser("co-partner", "合伙人甲", "战略发展部", User.Role.PARTNER, "13910000003", "110101198701010013");
        createSeedUser("co-hr", "人事专员甲", "人力行政部", User.Role.EMPLOYEE, "13910000004", "110101199101010014");
        createSeedUser("co-dept-a", "市场主管", "市场一部", User.Role.DEPT_MANAGER, "13910000005", "110101198801010015");
        createSeedUser("co-sub-a", "市场专员甲", "市场一部", User.Role.EMPLOYEE, "13910000006", "110101199201010016");
        createSeedUser("co-dept-b", "运营员工乙", "市场二部", User.Role.EMPLOYEE, "13910000007", "110101199301010017");
        createSeedUser("co-rebate", "返还核对员", "财务结算部", User.Role.EMPLOYEE, "13910000008", "110101199401010018");
        createSeedUser("co-basic", "基础客服员", "客服中心", User.Role.EMPLOYEE, "13910000009", "110101199501010019");

        // co-hr gets HR_ONBOARDING
        grantGlobal("co-hr", List.of(Map.of("permission", "HR_ONBOARDING", "dataScope", "ALL")));
        // co-dept-a gets CUSTOMER_MANAGE(DEPARTMENT) + SERVICE_ITEM_MANAGE(DEPARTMENT)
        grantGlobal("co-dept-a", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "DEPARTMENT"),
                Map.of("permission", "SERVICE_ITEM_MANAGE", "dataScope", "DEPARTMENT")
        ));
        // co-rebate (Tier 3)
        grantGlobal("co-rebate", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ALL"),
                Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL"),
                Map.of("permission", "REBATE_AMOUNT_VIEW", "dataScope", "ALL")
        ));
        // co-basic (Tier 4)
        grantGlobal("co-basic", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ALL"),
                Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL")
        ));
    }

    private void createSeedUser(String id, String name, String dept, User.Role role, String phone, String idNo) throws Exception {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setDepartment(dept);
        u.setRole(role);
        u.setPhone(phone);
        u.setGender("女");
        u.setIdNumber(idNo);
        u.setAvatar(name.substring(name.length() - 1));
        u.setColor("green");
        u.setEnabled(true);
        String pw = "Pass-" + id + "-2026!";
        u.setPasswordHash(passwords.encode(pw));
        users.saveAndFlush(u);
        tokens.put(id, auth.authenticate(phone, pw));
        registerDevice(id);
    }

    @AfterAll
    void cleanupTempStorage() {
        try (var s = Files.walk(tempStorageDir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private void grantGlobal(String userId, List<Map<String, String>> grants) throws Exception {
        req("PUT", "/api/crm/permissions/" + userId, "co-admin", Map.of("grants", grants)).andExpect(status().isOk());
    }

    // ======================== 1. 原子入职建号 + 无固定期限合同 + 回滚删 PDF ========================

    @Test
    void atomicOnboardingEnforcesPdfContractsRoleBoundaryAndCompensationCleanup() throws Exception {
        // Missing PDF rejected -> zero user created
        Map<String, Object> badPayload = new LinkedHashMap<>();
        badPayload.put("name", "缺件新员工");
        badPayload.put("phone", "13899000001");
        badPayload.put("gender", "男");
        badPayload.put("idNumber", "110101199901010011");
        badPayload.put("department", "市场一部");
        badPayload.put("role", "EMPLOYEE");
        badPayload.put("positionName", "商务专员");
        badPayload.put("hiredOn", today.toString());
        badPayload.put("contractType", "LABOR");
        badPayload.put("contractTitle", "劳动合同-缺件");
        badPayload.put("startsOn", today.toString());
        badPayload.put("endsOn", null);
        badPayload.put("indefinite", true);
        mvc.perform(multipart("/api/hr/onboarding")
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(badPayload)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isBadRequest());
        assertEquals(0L, countUsersByPhone("13899000001"));

        // Non-PDF file rejected -> zero user/file created
        long filesBefore = countStoredFiles();
        mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "fake.pdf", "application/pdf",
                                "not-a-pdf-content".getBytes(StandardCharsets.UTF_8)))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(badPayload)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isBadRequest());
        assertEquals(0L, countUsersByPhone("13899000001"));
        assertEquals(filesBefore, countStoredFiles());

        // HR_ONBOARDING holder cannot create ADMIN, FOUNDER, or DEPT_MANAGER, nor grant FINANCE_MANAGE/ALL
        Map<String, Object> escalateRole = new LinkedHashMap<>(badPayload);
        escalateRole.put("phone", "13899000002");
        escalateRole.put("idNumber", "110101199901010022");
        escalateRole.put("role", "DEPT_MANAGER");
        mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "signed.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(escalateRole)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isForbidden());
        assertEquals(filesBefore, countStoredFiles());

        Map<String, Object> escalatePerm = new LinkedHashMap<>(badPayload);
        escalatePerm.put("phone", "13899000003");
        escalatePerm.put("idNumber", "110101199901010033");
        escalatePerm.put("initialPermissions", List.of(Map.of("permission", "FINANCE_MANAGE", "dataScope", "ALL")));
        mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "signed.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(escalatePerm)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isForbidden());
        // Verify orphan stored PDF was deleted on transaction rollback
        assertEquals(filesBefore, countStoredFiles());
        assertEquals(0L, countUsersByPhone("13899000003"));

        // Duplicate phone DB failure also triggers compensation cleanup (no orphan PDF!)
        Map<String, Object> dupPhone = new LinkedHashMap<>(badPayload);
        dupPhone.put("phone", "13910000006"); // belongs to co-sub-a
        dupPhone.put("idNumber", "110101199901010044");
        mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "signed.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(dupPhone)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isBadRequest());
        assertEquals(filesBefore, countStoredFiles());

        // Happy path: HR creates a PARTNER with indefinite SHAREHOLDER agreement & initial OPS permission
        Map<String, Object> okInput = new LinkedHashMap<>();
        okInput.put("name", "周新合伙人");
        okInput.put("phone", "13899000099");
        okInput.put("gender", "女");
        okInput.put("idNumber", "110101199001010099");
        okInput.put("department", "战略发展部");
        okInput.put("role", "PARTNER");
        okInput.put("positionName", "高级合伙人");
        okInput.put("hiredOn", today.toString());
        okInput.put("duties", "产业协同与客户资源引入");
        okInput.put("contractType", "SHAREHOLDER");
        okInput.put("contractTitle", "合伙及股东长期协议");
        okInput.put("startsOn", today.toString());
        okInput.put("endsOn", null);
        okInput.put("indefinite", true);
        okInput.put("initialPermissions", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED")
        ));
        String onboardResp = mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "partner-agreement.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(okInput)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("PARTNER"))
                .andExpect(jsonPath("$.temporaryPassword").isNotEmpty())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode created = json.readTree(onboardResp);
        String newUserId = created.get("userId").asText();
        String contractId = created.get("contractId").asText();

        // Contract stored PDF downloads cleanly & indefinite contract is excluded from expiring alerts
        req("GET", "/api/crm/contracts/" + contractId + "/file", "co-hr", null).andExpect(status().isOk());
        req("GET", "/api/crm/contracts/expiring", "co-hr", null)
                .andExpect(jsonPath("$[?(@.id == '" + contractId + "')]").isEmpty());
        staffService.remindExpiringContracts();
        assertTrue(notifications.listOwn("co-hr").stream().noneMatch(n -> contractId.equals(n.getTargetId())));

        // Staff detail shows indefinite/active contract and overview shows INDEFINITE status and missingContractPdf=false
        req("GET", "/api/crm/staff/" + newUserId, "co-hr", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.contracts[0].indefinite").value(true))
                .andExpect(jsonPath("$.contracts[0].contractType").value("SHAREHOLDER"))
                .andExpect(jsonPath("$.contracts[0].active").value(true));

        String staffListJson = req("GET", "/api/crm/staff", "co-hr", null)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode onboardedStaff = null;
        for (JsonNode s : json.readTree(staffListJson)) {
            if (newUserId.equals(s.path("id").asText())) {
                onboardedStaff = s;
                break;
            }
        }
        assertNotNull(onboardedStaff);
        assertEquals("INDEFINITE", onboardedStaff.path("contractStatus").asText());
        assertFalse(onboardedStaff.path("missingContractPdf").asBoolean());
    }

    // ======================== 2. 离职停用一键交接与非阻断 + 合同归档 ========================

    @Test
    void offboardWithCustomerGrantsSucceedsTransfersToSuccessorArchivesContractsAndRevokesJwt() throws Exception {
        // Onboard temporary employee + contract
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("name", "离职交接测试员");
        input.put("phone", "13899000101");
        input.put("gender", "男");
        input.put("idNumber", "110101199101010101");
        input.put("department", "市场一部");
        input.put("role", "EMPLOYEE");
        input.put("positionName", "客户顾问");
        input.put("hiredOn", today.toString());
        input.put("contractType", "LABOR");
        input.put("contractTitle", "劳动合同-即将离职");
        input.put("startsOn", today.minusMonths(2).toString());
        input.put("endsOn", today.plusMonths(10).toString());
        input.put("indefinite", false);
        input.put("initialPermissions", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED")
        ));
        JsonNode emp = json.readTree(mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "emp.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(input)))
                        .header("Authorization", bearer("co-admin")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        String leavingId = emp.get("userId").asText();
        String leavingContractId = emp.get("contractId").asText();
        String leavingJwt = auth.authenticate("13899000101", emp.get("temporaryPassword").asText());

        // Grant a customer directly to leavingId
        String custId = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "交接测试客户", "type", "PERSON", "department", "市场一部", "grantedUserIds", List.of(leavingId)));

        req("GET", "/api/hr/users/" + leavingId + "/offboard", "co-admin", null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.contracts").value(1));
        db.sql("INSERT INTO crm_business(id,kind,title,business_date,status,owner_id,recorded_by,notes) VALUES('exit-work','OTHER','交接',CURRENT_DATE,'PLANNED',?,?,'')")
                .params(leavingId, leavingId).update();
        db.sql("INSERT INTO crm_permission_grants(user_id,permission,data_scope,granted_by,grant_source) SELECT ?, 'SERVICE_ITEM_MANAGE','ASSIGNED','co-admin','GLOBAL' WHERE NOT EXISTS (SELECT 1 FROM crm_permission_grants WHERE user_id=? AND permission='SERVICE_ITEM_MANAGE')")
                .params(leavingId,leavingId).update();
        db.sql("INSERT INTO tasks(id,title,priority,due_at,status,creator_id,revision,deleted) VALUES('exit-task','交接','MEDIUM',CURRENT_TIMESTAMP,'TODO','co-admin',1,FALSE)").update();
        db.sql("INSERT INTO task_owners(task_id,user_id) VALUES('exit-task',?)").param(leavingId).update();
        // Offboard leavingId with handover to co-sub-a + archiveActiveContracts=true
        req("POST", "/api/hr/users/" + leavingId + "/offboard", "co-admin",
                Map.of("successorUserId", "co-sub-a", "archiveActiveContracts", true))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transferredPermissions").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.transferredCustomers").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));

        assertEquals("co-sub-a",db.sql("SELECT user_id FROM crm_item_successors WHERE business_id='exit-work'").query(String.class).single());
        assertEquals(leavingId,db.sql("SELECT recorded_by FROM crm_business WHERE id='exit-work'").query(String.class).single());
        assertEquals("co-sub-a",db.sql("SELECT user_id FROM task_owners WHERE task_id='exit-task'").query(String.class).single());
        // co-sub-a now holds the transferred customer grant
        long subGrant = db.sql("SELECT COUNT(*) FROM crm_customer_grants WHERE customer_id=? AND user_id=?")
                .params(custId, "co-sub-a").query(Long.class).single();
        assertEquals(1L, subGrant);

        // leavingId has 0 grants, archived contract (active=false), and invalidated JWT (401)
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM crm_permission_grants WHERE user_id=?").param(leavingId).query(Long.class).single());
        assertEquals(0L, db.sql("SELECT COUNT(*) FROM crm_customer_grants WHERE user_id=?").param(leavingId).query(Long.class).single());
        assertFalse(db.sql("SELECT active FROM crm_contracts WHERE id=?").param(leavingContractId).query(Boolean.class).single());
        mvc.perform(get("/api/crm/access").header("Authorization", "Bearer " + leavingJwt)).andExpect(status().isUnauthorized());
    }

    // ======================== 3. 动态解耦 + 分级转授 + 级联失效 + 一键移交 ========================

    @Test
    void partnerZeroHardcodeDepartmentDelegationCascadeRevocationAndHandover() throws Exception {
        // Partner defaults to ZERO permissions
        req("GET", "/api/crm/access", "co-partner", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions.length()").value(0));

        // Create a dedicated dept manager & subordinate in 市场一部 for cascade test
        User mgr = new User();
        mgr.setId("co-mgr-temp");
        mgr.setName("临时主管");
        mgr.setDepartment("市场一部");
        mgr.setRole(User.Role.DEPT_MANAGER);
        mgr.setPhone("13910000077");
        mgr.setGender("男");
        mgr.setIdNumber("110101198801010077");
        mgr.setAvatar("管");
        mgr.setColor("green");
        mgr.setPasswordHash(passwords.encode("MgrPass123!"));
        users.saveAndFlush(mgr);
        tokens.put("co-mgr-temp", auth.authenticate("13910000077", "MgrPass123!"));

        grantGlobal("co-mgr-temp", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "DEPARTMENT"),
                Map.of("permission", "SERVICE_ITEM_MANAGE", "dataScope", "DEPARTMENT")
        ));

        var global = List.of(Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ALL"));
        grantGlobal("co-sub-a", global);
        req("PUT", "/api/crm/permissions/co-sub-a", "co-mgr-temp", Map.of("grants", List.of()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.grants[0].grantSource").value("GLOBAL"))
                .andExpect(jsonPath("$.grants[0].dataScope").value("ALL"));
        grantGlobal("co-sub-a", List.of());
        // Dept manager delegates subset (CUSTOMER_MANAGE / ASSIGNED) to same-department subordinate co-sub-a -> DEPT_DELEGATED
        req("PUT", "/api/crm/permissions/co-sub-a", "co-mgr-temp", Map.of(
                "grants", List.of(Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.grants[0].grantSource").value("DEPT_DELEGATED"));

        // Dept manager cannot delegate HR_ONBOARDING, LOTTERY_METRICS_VIEW, MALL_IMPORT, or FINANCE_MANAGE, nor cross-dept (co-dept-b)
        req("PUT", "/api/crm/permissions/co-sub-a", "co-mgr-temp", Map.of(
                "grants", List.of(Map.of("permission", "HR_ONBOARDING", "dataScope", "DEPARTMENT"))))
                .andExpect(status().isForbidden());
        req("PUT", "/api/crm/permissions/co-sub-a", "co-mgr-temp", Map.of(
                "grants", List.of(Map.of("permission", "LOTTERY_METRICS_VIEW", "dataScope", "DEPARTMENT"))))
                .andExpect(status().isForbidden());
        req("PUT", "/api/crm/permissions/co-dept-b", "co-mgr-temp", Map.of(
                "grants", List.of(Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED"))))
                .andExpect(status().isForbidden());

        // Move co-mgr-temp out of 市场一部 via PUT /api/hr/users -> cascade-revokes co-sub-a's DEPT_DELEGATED grant!
        req("PUT", "/api/hr/users/co-mgr-temp", "co-admin", Map.of(
                "name", "临时主管", "phone", "13910000077", "gender", "男", "idNumber", "110101198801010077",
                "department", "市场二部", "role", "DEPT_MANAGER", "enabled", true))
                .andExpect(status().isOk());
        long remainingDelegated = db.sql("SELECT COUNT(*) FROM crm_permission_grants WHERE user_id='co-sub-a' AND grant_source='DEPT_DELEGATED'")
                .query(Long.class).single();
        assertEquals(0L, remainingDelegated);

        req("POST", "/api/crm/permissions/handover", "co-admin", Map.of(
                "fromUserId", "co-dept-b", "toUserId", "co-partner", "transferAll", true))
                .andExpect(status().isBadRequest());
    }

    // ======================== 4. 去“业务”化拆分与 4 类来源财务记账 ========================

    @Test
    void serviceItemsExcludeMallOrdersAllowOptionalCustomerAndFinanceSupportsFourSources() throws Exception {
        // Optional customerId + OTHER category works with SX- prefix
        String itemId = id("POST", APP + "/service-items", "co-dept-a", Map.of(
                "kind", "OTHER", "title", "无特定客户周年庆沙龙筹备",
                "businessDate", today.toString(), "status", "PLANNED",
                "participants", List.of("co-sub-a","co-dept-a"), "recordedBy","co-sub-a", "notes", "公开筹备事项"));
        assertEquals(0, db.sql("SELECT COUNT(*) FROM crm_business WHERE id=? AND customer_id IS NOT NULL")
                .param(itemId).query(Long.class).single().longValue());
        req("GET", APP + "/service-items/" + itemId, "co-dept-a", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.business.recordedBy").value("co-dept-a"))
                .andExpect(jsonPath("$.participants.length()").value(1))
                .andExpect(jsonPath("$.business.itemNumber").value(org.hamcrest.Matchers.startsWith("SX-")))
                .andExpect(jsonPath("$.business.customerId").isEmpty());

        // Attempting MALL_ORDER via /service-items is rejected (400)
        req("POST", APP + "/service-items", "co-admin", Map.of(
                "kind", "MALL_ORDER", "title", "企图混入订单",
                "businessDate", today.toString(), "status", "COMPLETED", "participants", List.of()))
                .andExpect(status().isBadRequest());

        // /participation/me includes SX- service item and excludes MALL_ORDER
        String partJson = req("POST", APP + "/participation/me", "co-dept-a",
                Map.of("from", today.minusDays(1).toString(), "to", today.plusDays(1).toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(partJson.contains("SX-"));
        assertFalse(partJson.contains("MALL_ORDER"));

        // 4-source revenue: MEMBERSHIP_FEE (customerId, null businessId) & OTHER (description, null businessId/customerId)
        String custId = id("POST", APP + "/customers", "co-admin", Map.of("name", "会费客户", "type", "PERSON", "department", "市场一部"));
        req("POST", "/api/crm/revenue", "co-admin", Map.of(
                "sourceType", "MEMBERSHIP_FEE", "customerId", custId, "entryDate", today.toString(),
                "amount", "2980.00", "status", "RECEIVED", "referenceNo", "FEE-2026-01", "description", "年费会员收款"))
                .andExpect(status().isOk());
        req("POST", "/api/crm/revenue", "co-admin", Map.of(
                "sourceType", "OTHER", "entryDate", today.toString(),
                "amount", "1500.00", "status", "RECEIVED", "referenceNo", "OTH-2026-01", "description", "场地合作赞助款"))
                .andExpect(status().isOk());
        // Phone number guard in description
        req("POST", "/api/crm/revenue", "co-admin", Map.of(
                "sourceType", "OTHER", "entryDate", today.toString(),
                "amount", "100.00", "status", "RECEIVED", "referenceNo", "OTH-2026-02", "description", "联系13800138000"))
                .andExpect(status().isBadRequest());

        req("GET", "/api/crm/revenue?from=" + today + "&to=" + today + "&sourceType=MEMBERSHIP_FEE", "co-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[0].sourceType").value("MEMBERSHIP_FEE"));
    }

    // ======================== 5. 四层敏感字段裁剪 + Web 脱敏概览 + 导出列裁剪 ========================

    @Test
    void fourTierFieldVisibilityAcrossAppJsonWebMemberMetricsAndExcelExport() throws Exception {
        byte[] template = req("GET", APP + "/store/template", "co-founder", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        byte[] mallImport = buildSingleOrderWorkbook(template,
                "1", "四层测试贵宾", today.plusMonths(6).toString(), "高价值备注",
                "320.00", "8", "2",
                "ORD-TIER-001", "四层收货人", "13755556666", "上海市浦东新区陆家嘴88号",
                "TR-TIER-001", "顺丰速运", "SF990011", "私宴臻享礼盒 x1",
                "500.00", "380.00", "已完成", today + " 10:00:00", "已支付");

        mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "tier.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mallImport))
                        .header("Authorization", bearer("co-founder")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ordersCreated").value(1));

        // Find imported customer & mall order ids via Founder search
        JsonNode custPage = json.readTree(req("POST", APP + "/customers/query", "co-founder", Map.of("keyword", "ORD-TIER-001", "page", 1, "size", 10))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        if (custPage.get("items").isEmpty()) {
            custPage = json.readTree(req("POST", APP + "/customers/query", "co-founder", Map.of("keyword", "13755556666", "page", 1, "size", 10))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        String customerId = custPage.get("items").get(0).get("id").asText();
        JsonNode orderPage = json.readTree(req("POST", APP + "/mall-orders/query", "co-founder", Map.of("keyword", "ORD-TIER-001", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        String mallOrderId = orderPage.get("items").get(0).get("id").asText();

        // Tier 1: FOUNDER -> sees lottery + rebate/amounts + payments + desensitized member-metrics overview
        req("GET", APP + "/customers/" + customerId, "co-founder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberships[0].activityCount").value(8))
                .andExpect(jsonPath("$.memberships[0].missedPrizeCount").value(2))
                .andExpect(jsonPath("$.memberships[0].savedAmount").value(320.0))
                .andExpect(jsonPath("$.stats.receivedTotal").value(380.0));
        req("GET", APP + "/mall-orders/" + mallOrderId, "co-founder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeOrder.orderAmount").value(500.0))
                .andExpect(jsonPath("$.storeOrder.paidAmount").value(380.0))
                .andExpect(jsonPath("$.payments.length()").value(1));

        String metricsJson = req("GET", "/api/crm/overview/member-metrics?page=1&size=20", "co-founder", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalActivityCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(8)))
                .andExpect(jsonPath("$.totalSavedAmount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(320.0)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(metricsJson.contains("四层测试贵宾"));
        assertFalse(metricsJson.contains("13755556666"));
        assertFalse(metricsJson.contains("陆家嘴"));

        List<String> founderHeaders = exportMallSheetHeaders("co-founder");
        assertTrue(founderHeaders.containsAll(List.of("返还/已省金额", "活动参与次数", "未中奖次数", "订单金额", "实付金额", "支付状态")));

        // Tier 2: ADMIN (default) -> NO lottery metrics, YES rebate/amounts; cannot self-grant LOTTERY_METRICS_VIEW
        req("GET", APP + "/customers/" + customerId, "co-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberships[0].activityCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.memberships[0].missedPrizeCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.memberships[0].savedAmount").value(320.0));
        List<String> adminDefaultHeaders = exportMallSheetHeaders("co-admin");
        assertTrue(adminDefaultHeaders.containsAll(List.of("返还/已省金额", "订单金额", "实付金额")));
        assertFalse(adminDefaultHeaders.contains("活动参与次数"));
        assertFalse(adminDefaultHeaders.contains("未中奖次数"));

        req("PUT", "/api/crm/permissions/co-admin", "co-admin",
                Map.of("grants", List.of(Map.of("permission", "LOTTERY_METRICS_VIEW", "dataScope", "ALL"))))
                .andExpect(status().is4xxClientError());
        req("PUT", "/api/crm/permissions/co-sub-a", "co-admin",
                Map.of("grants", List.of(Map.of("permission", "LOTTERY_METRICS_VIEW", "dataScope", "ALL"))))
                .andExpect(status().isForbidden());

        // Founder explicitly grants LOTTERY_METRICS_VIEW to ADMIN -> ADMIN now sees lottery fields & Excel headers
        req("PUT", "/api/crm/permissions/co-admin", "co-founder",
                Map.of("grants", List.of(Map.of("permission", "LOTTERY_METRICS_VIEW", "dataScope", "ALL"))))
                .andExpect(status().isOk());
        req("GET", APP + "/customers/" + customerId, "co-admin", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberships[0].activityCount").value(8));
        assertTrue(exportMallSheetHeaders("co-admin").contains("活动参与次数"));

        // Tier 3: REBATE_AMOUNT_VIEW staff -> YES savedAmount/orderAmount/paidAmount, NO lottery metrics
        req("GET", APP + "/customers/" + customerId, "co-rebate", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberships[0].savedAmount").value(320.0))
                .andExpect(jsonPath("$.memberships[0].activityCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.memberships[0].missedPrizeCount").value(org.hamcrest.Matchers.nullValue()));
        req("GET", APP + "/mall-orders/" + mallOrderId, "co-rebate", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeOrder.orderAmount").value(500.0))
                .andExpect(jsonPath("$.storeOrder.paidAmount").value(380.0))
                .andExpect(jsonPath("$.payments.length()").value(1));
        List<String> rebateHeaders = exportMallSheetHeaders("co-rebate");
        assertTrue(rebateHeaders.containsAll(List.of("返还/已省金额", "订单金额", "实付金额")));
        assertFalse(rebateHeaders.contains("活动参与次数"));

        // Tier 4: Basic staff -> BOTH lottery AND rebate/orderAmount/paidAmount/payments omitted (null / empty)
        req("GET", APP + "/customers/" + customerId, "co-basic", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.memberships[0].savedAmount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.memberships[0].activityCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.memberships[0].missedPrizeCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.stats.receivedTotal").value(org.hamcrest.Matchers.nullValue()));
        req("GET", APP + "/mall-orders/" + mallOrderId, "co-basic", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storeOrder.orderAmount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.storeOrder.paidAmount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.storeOrder.paymentStatusRaw").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.payments.length()").value(0));
        req("GET", "/api/crm/overview/member-metrics", "co-basic", null).andExpect(status().isForbidden());

        List<String> basicHeaders = exportMallSheetHeaders("co-basic");
        assertTrue(basicHeaders.containsAll(List.of("订单编号", "快递单号", "商品信息")));
        assertFalse(basicHeaders.contains("返还/已省金额"));
        assertFalse(basicHeaders.contains("活动参与次数"));
        assertFalse(basicHeaders.contains("未中奖次数"));
        assertFalse(basicHeaders.contains("订单金额"));
        assertFalse(basicHeaders.contains("实付金额"));
        assertFalse(basicHeaders.contains("支付状态"));
    }

    // ======================== Helpers ========================

    private List<String> exportMallSheetHeaders(String actor) throws Exception {
        byte[] bytes = req("GET", APP + "/export", actor, null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            Sheet sheet = wb.getSheet("线上商城订单");
            assertNotNull(sheet);
            Row header = sheet.getRow(0);
            List<String> cols = new ArrayList<>();
            for (int c = 0; c < header.getLastCellNum(); c++) {
                cols.add(header.getCell(c).getStringCellValue());
            }
            return cols;
        }
    }

    private byte[] buildSingleOrderWorkbook(byte[] template, String... cols) throws Exception {
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(template)); var out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheetAt(0);
            Row r = sheet.createRow(1);
            for (int i = 0; i < cols.length; i++) r.createCell(i).setCellValue(cols[i]);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private long countUsersByPhone(String phone) {
        return db.sql("SELECT COUNT(*) FROM users WHERE phone=?").param(phone).query(Long.class).single();
    }

    private long countStoredFiles() throws Exception {
        if (!Files.exists(tempStorageDir)) return 0L;
        try (var s = Files.walk(tempStorageDir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void partialRefundNeedsEvidenceAndSurvivesSameImport() throws Exception {
        String day = "2026-02-17";
        byte[] template = req("GET", APP + "/store/template", "co-founder", null).andReturn().getResponse().getContentAsByteArray();
        for (int i = 0; i < 3; i++) {
            byte[] book = buildSingleOrderWorkbook(template, "1", "退款测试", "", "", "0", "0", "0",
                    "ORD-PARTIAL", "测试", "13755558888", "", "TR-PARTIAL", "", "", "商品",
                    "1000.00", i == 2 ? "900.00" : "1000.00", "已完成", day + " 10:00:00", "部分退款");
            mvc.perform(multipart("/api/crm/store/import-excel")
                    .file(new MockMultipartFile("file", "refund.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", book))
                    .header("Authorization", bearer("co-admin"))).andExpect(status().isOk());
            String report = "/api/crm/revenue?from=" + day + "&to=" + day;
            var result = req("GET", report, "co-admin", null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.entries[0].status").value(i == 1 ? "PARTIAL" : "REVIEW"))
                    .andExpect(jsonPath("$.totals[0].reviewCount").value(i == 1 ? 0 : 1))
                    .andExpect(jsonPath("$.totals[0].refunded").value(i == 1 ? 200.0 : 0.0))
                    .andExpect(jsonPath("$.totals[0].net").value(i == 1 ? 800.0 : 0.0));
            String order = db.sql("SELECT business_id FROM crm_store_order_details WHERE order_no='ORD-PARTIAL'")
                    .query(String.class).single();
            String customer = db.sql("SELECT customer_id FROM crm_business WHERE id=?").param(order).query(String.class).single();
            req("GET", APP + "/customers/" + customer, "co-founder", null).andExpect(status().isOk())
                    .andExpect(jsonPath("$.stats.receivedTotal").value(i == 1 ? 1000.0 : 0.0));
            var detail = req("GET", APP + "/mall-orders/" + order, "co-founder", null).andExpect(status().isOk());
            if (i == 1) {
                detail.andExpect(jsonPath("$.payments[0].status").value("RECEIVED"))
                        .andExpect(jsonPath("$.payments[0].amount").value(1000.0))
                        .andExpect(jsonPath("$.payments[1].status").value("REFUNDED"))
                        .andExpect(jsonPath("$.payments[1].amount").value(200.0));
            } else {
                detail.andExpect(jsonPath("$.payments[0].status").value("REVIEW"));
            }
            if (i == 0) {
                String rid = json.readTree(result.andReturn().getResponse().getContentAsByteArray()).at("/entries/0/id").asText();
                String path = "/api/crm/revenue/" + rid + "/confirm-refund";
                req("POST", path, "co-admin", Map.of("amount", 1000, "reason", "超额")).andExpect(status().isBadRequest());
                req("POST", path, "co-admin", Map.of("amount", 200, "reason", "凭证 R1")).andExpect(status().isNoContent());
            }
        }
    }

    @Test
    void manualRefundLocksOriginalAcrossMonths() throws Exception {
        String endpoint = "/api/crm/revenue";
        var paid = Map.of("entryDate", "2026-01-31", "status", "RECEIVED", "amount", 100, "description", "场地费");
        String receipt = id("POST", endpoint, "co-admin", paid);
        req("PUT", endpoint + "/" + receipt, "co-admin", paid).andExpect(status().isBadRequest());
        req("POST", endpoint, "co-admin", Map.of("entryDate", "2026-02-01", "amount", 10,
                "refundReason", "无原单", "status", "REFUNDED")).andExpect(status().isBadRequest());
        var start = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Integer> request = () -> {
            start.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return req("POST", endpoint, "co-admin", Map.of("entryDate", "2026-02-01", "amount", 70,
                    "originalRevenueId", receipt, "refundReason", "场地调整", "status", "REFUNDED"))
                    .andReturn().getResponse().getStatus();
        };
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var a = pool.submit(request);
            var b = pool.submit(request);
            assertEquals(List.of(200, 400), java.util.stream.Stream.of(a.get(), b.get()).sorted().toList());
        }
        req("GET", endpoint + "?from=2026-02-01&to=2026-02-01", "co-admin", null)
                .andExpect(jsonPath("$.totals[0].net").value(-70.0))
                .andExpect(jsonPath("$.entries[0].originalRevenueId").value(receipt));
    }

    @Test
    void retryingAReferencedReceiptOrRefundDoesNotChangeLedgerTotals() throws Exception {
        String endpoint = "/api/crm/revenue";
        String day = "2026-11-23";
        var paid = Map.of("entryDate", day, "status", "RECEIVED", "amount", 100,
                "referenceNo", "RETRY-PAID-01", "description", "测试收款");
        String receipt = id("POST", endpoint, "co-admin", paid);
        assertEquals(receipt, id("POST", endpoint, "co-admin", paid));

        var refund = Map.of("entryDate", day, "status", "REFUNDED", "amount", 30,
                "referenceNo", "RETRY-REFUND-01", "originalRevenueId", receipt, "refundReason", "测试退款");
        String refundId = id("POST", endpoint, "co-admin", refund);
        assertEquals(refundId, id("POST", endpoint, "co-admin", refund));
        req("GET", endpoint + "?from=" + day + "&to=" + day, "co-admin", null)
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.totals[0].received").value(100.0))
                .andExpect(jsonPath("$.totals[0].refunded").value(30.0))
                .andExpect(jsonPath("$.totals[0].net").value(70.0));
    }

    @Test
    void retryingRevenueWithoutReferenceUsesTheSubmissionKey() throws Exception {
        String endpoint = "/api/crm/revenue";
        String day = "2026-11-24";
        String key = UUID.randomUUID().toString().replace("-", "");
        var paid = new HashMap<>(Map.of("entryDate", day, "status", "RECEIVED", "amount", 100, "description", "测试收款"));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(endpoint).header("Authorization", bearer("co-admin"))
                            .header("X-Pandora-Write-Key", key).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsBytes(paid)))
                    .andExpect(status().isOk());
        }
        paid.put("amount", 200);
        mvc.perform(post(endpoint).header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(paid)))
                .andExpect(status().isConflict());
        req("GET", endpoint + "?from=" + day + "&to=" + day, "co-admin", null)
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.totals[0].net").value(100.0));
    }

    @Test
    void outdatedMallWorkbookCannotUndoRefund() throws Exception {
        String day = "2026-11-25";
        byte[] template = req("GET", "/api/crm/store/template", "co-admin", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        String[] order = {"1", "退款导入测试", "", "", "", "", "", "ORD-REFUND-STALE", "测试",
                "13000000021", "", "TR-REFUND-STALE", "", "", "商品", "100", "100", "已完成", day + " 10:00:00", "已支付"};
        byte[] outdated = buildSingleOrderWorkbook(template, order);
        uploadMallWorkbook(outdated).andExpect(status().isOk());
        order[17] = "已退款";
        order[19] = "已退款";
        uploadMallWorkbook(buildSingleOrderWorkbook(template, order)).andExpect(status().isOk());
        uploadMallWorkbook(outdated).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("支付状态")));
        req("GET", "/api/crm/revenue?from=" + day + "&to=" + day, "co-admin", null)
                .andExpect(jsonPath("$.entries[0].status").value("REFUNDED"))
                .andExpect(jsonPath("$.totals[0].refunded").value(100.0))
                .andExpect(jsonPath("$.totals[0].net").value(0.0));
    }

    @Test
    void partialMallMembershipUpdatePreservesValuesAndOrderCustomer() throws Exception {
        byte[] template = req("GET", "/api/crm/store/template", "co-admin", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        String[] order = {"1", "会员更新测试", "2027-10-01", "旧备注", "360", "9", "2", "ORD-MEMBER-UPDATE", "测试",
                "13000000022", "", "TR-MEMBER-UPDATE", "", "", "商品", "100", "100", "已完成", "2026-11-26 10:00:00", "已支付"};
        uploadMallWorkbook(buildSingleOrderWorkbook(template, order)).andExpect(status().isOk());
        var membership = db.sql("""
                SELECT m.id, m.customer_id, m.saved_amount, m.activity_count, m.missed_prize_count, m.notes
                FROM crm_memberships m JOIN crm_business b ON b.customer_id=m.customer_id
                JOIN crm_store_order_details d ON d.business_id=b.id WHERE d.order_no='ORD-MEMBER-UPDATE'
                """);
        var before = membership.query().singleRow();
        order[2] = "";
        order[3] = "新备注";
        order[4] = order[5] = order[6] = "";
        order[9] = "13000000023";
        uploadMallWorkbook(buildSingleOrderWorkbook(template, order)).andExpect(status().isOk())
                .andExpect(jsonPath("$.membersCreated").value(0)).andExpect(jsonPath("$.membersUpdated").value(1));
        Map<String, Object> expected = new HashMap<>(before);
        expected.put("NOTES", "新备注");
        assertEquals(expected, membership.query().singleRow());
        assertEquals(1, db.sql("SELECT COUNT(*) FROM crm_customers WHERE name='会员更新测试'").query(Integer.class).single());
        assertEquals(order[9], db.sql("SELECT phone FROM crm_store_order_details WHERE order_no='ORD-MEMBER-UPDATE'")
                .query(String.class).single());

        db.sql("INSERT INTO crm_customers(id,name,type,phone,phone_normalized) VALUES ('co-other-phone','其他客户','PERSON',?,?)")
                .params("13000000024", "13000000024").update();
        order[9] = "13000000024";
        uploadMallWorkbook(buildSingleOrderWorkbook(template, order)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("手机号")));
        assertEquals(expected, membership.query().singleRow());

        order[9] = "13000000023";
        order[4] = order[5] = order[6] = "0";
        uploadMallWorkbook(buildSingleOrderWorkbook(template, order)).andExpect(status().isOk());
        var cleared = membership.query().singleRow();
        assertEquals("0.00", cleared.get("SAVED_AMOUNT").toString());
        assertEquals(0, cleared.get("ACTIVITY_COUNT"));
        assertEquals(0, cleared.get("MISSED_PRIZE_COUNT"));
    }

    private ResultActions uploadMallWorkbook(byte[] workbook) throws Exception {
        return mvc.perform(multipart("/api/crm/store/import-excel")
                .file(new MockMultipartFile("file", "orders.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", workbook))
                .header("Authorization", bearer("co-admin")));
    }

    @Test
    void explicitGrantDeltaPreservesOtherPagesAndRevocationIsFinal() throws Exception {
        createSeedUser("co-pages", "分页", "市场一部", User.Role.EMPLOYEE, "13910000086", "110101198801010086");
        for (int i = 0; i < 102; i++) {
            db.sql("INSERT INTO crm_customers(id,name,type) VALUES (?,'分页','PERSON')").param("page-" + i).update();
            if (i < 101) db.sql("INSERT INTO crm_customer_grants(customer_id,user_id) VALUES (?,'co-pages')")
                    .param("page-" + i).update();
        }
        db.sql("INSERT INTO crm_roles(user_id,role) VALUES ('co-pages','HR')").update();
        db.sql("INSERT INTO crm_customer_owners(customer_id,user_id) VALUES ('page-0','co-pages')").update();
        String url = "/api/crm/permissions/co-pages";
        var grants = List.of(Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED"));
        req("PUT", url, "co-admin", Map.of("grants", grants)).andExpect(jsonPath("$.customerIds.length()").value(101));
        req("PUT", url, "co-admin", Map.of("grants", grants, "customerIds", List.of("page-1")))
                .andExpect(status().isBadRequest());
        req("PUT", url, "co-admin", Map.of("grants", List.of(), "addCustomerIds", List.of("page-101"),
                "removeCustomerIds", List.of("page-0"))).andExpect(status().isOk());
        new com.pandora.server.crm.CrmSchemaMigrationRunner(db).migrateLegacyData();
        req("GET", url, "co-admin", null).andExpect(jsonPath("$.customerIds.length()").value(101))
                .andExpect(jsonPath("$.customerIds").value(org.hamcrest.Matchers.hasItem("page-101")))
                .andExpect(jsonPath("$.customerIds").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("page-0"))));
        req("GET", "/api/crm/access", "co-pages", null).andExpect(jsonPath("$.permissions.length()").value(0));
    }

    @Test
    void ordinaryHrCannotPromoteOrTransferAndDisabledReviewersFallBackSafely() throws Exception {
        createSeedUser("co-exit", "离任主管", "审查组", User.Role.DEPT_MANAGER, "13910000087", "110101198801010087");
        createSeedUser("co-next", "新任主管", "审查组", User.Role.DEPT_MANAGER, "13910000088", "110101198801010088");
        createSeedUser("co-junior", "组员", "审查组", User.Role.EMPLOYEE, "13910000089", "110101198801010089");
        createSeedUser("co-investor", "股东", "审查组", User.Role.SHAREHOLDER, "13910000090", "110101198801010090");
        User member = users.findById("co-junior").orElseThrow();
        member.setDirectReviewerId("co-exit");
        users.saveAndFlush(member);
        for (String role : List.of("DEPT_MANAGER", "SHAREHOLDER", "ADMIN", "FOUNDER")) {
            req("PUT", "/api/hr/users/co-junior", "co-hr", Map.of("name", "组员", "phone", member.getPhone(),
                    "gender", "女", "department", "审查组", "role", role, "enabled", true))
                    .andExpect(status().isForbidden());
        }
        req("POST", "/api/hr/users/co-investor/offboard", "co-hr", Map.of()).andExpect(status().isForbidden());
        req("POST", "/api/hr/users/co-junior/offboard", "co-hr", Map.of("successorUserId", "co-next"))
                .andExpect(status().isForbidden());
        assertTrue(users.findById("co-junior").orElseThrow().isEnabled());
        req("POST", "/api/hr/users/co-exit/offboard", "co-admin", Map.of()).andExpect(status().isOk());
        User repaired = users.findById("co-junior").orElseThrow();
        assertNull(repaired.getDirectReviewerId());
        assertEquals(List.of("co-next"), taskService.getDirectReviewers(repaired).stream().map(User::getId).toList());
        repaired.setDirectReviewerId("co-exit");
        assertEquals(List.of("co-next"), taskService.getDirectReviewers(repaired).stream().map(User::getId).toList());
        createSeedUser("co-other", "另一主管", "审查组", User.Role.DEPT_MANAGER, "13910000091", "110101198801010091");
        createSeedUser("co-alt", "另一候选", "审查组", User.Role.DEPT_MANAGER, "13910000092", "110101198801010092");
        repaired.setDirectReviewerId("co-next");
        users.saveAndFlush(repaired);
        req("POST", "/api/hr/users/co-next/offboard", "co-admin", Map.of("successorUserId", "co-other"))
                .andExpect(status().isOk());
        assertEquals("co-other", users.findById("co-junior").orElseThrow().getDirectReviewerId());
        req("POST", "/api/hr/users/co-junior/offboard", "co-hr", Map.of()).andExpect(status().isOk());
        assertFalse(users.findById("co-junior").orElseThrow().isEnabled());
    }

    @Test
    void androidListFiltersAcceptLegacyEmptyAndOmittedOptions() throws Exception {
        String[] routes = {"customers", "service-items", "mall-orders"};
        String[][] options = {{"customerType", "customerTier"}, {"businessKind", "businessStatus", "dateFrom", "dateTo"},
                {"orderStatus", "paymentStatus", "dateFrom", "dateTo"}};
        for (int i = 0; i < routes.length; i++) {
            String path = APP + "/" + routes[i] + "/query";
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("page", 1);
            body.put("size", 50);
            body.put("keyword", "");
            if (i == 0) {
                body.put("expiringOnly", false);
                body.put("department", "");
            }
            var expected = req("POST", path, "co-admin", body).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            for (String empty : new String[]{"", null}) {
                for (var key : options[i]) body.put(key, empty);
                var actual = req("POST", path, "co-admin", body).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsByteArray();
                assertEquals(json.readTree(expected), json.readTree(actual));
            }
            for (var key : options[i]) body.put(key, "");
            body.put(options[i][0], new String[]{"PERSON", "SALON", "COMPLETED"}[i]);
            if (i > 0) body.put("dateFrom", "2026-01-01");
            if (i == 2) body.put("paymentStatus", "RECEIVED");
            req("POST", path, "co-admin", body).andExpect(status().isOk()).andExpect(jsonPath("$.page").value(1));
        }
    }

    @Test
    void androidListFiltersRejectInvalidOrTamperedQueries() throws Exception {
        for (String path : List.of("/customers/query", "/service-items/query", "/mall-orders/query")) {
            String field = path.contains("customers") ? "customerTier" : path.contains("service-items") ? "businessStatus" : "paymentStatus";
            req("POST", APP + path, "co-admin", Map.of(field, "PRIVATE_BAD_INPUT")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_FILTER"))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("PRIVATE_BAD_INPUT"))));
            var tampered = signed("POST", APP + path, "co-admin", "{}".getBytes(StandardCharsets.UTF_8),
                    MediaType.APPLICATION_JSON_VALUE, "");
            mvc.perform(tampered.content("{\"page\":1}")).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("APP_AUTH"));
        }
        req("POST", APP + "/service-items/query", "co-admin", Map.of("dateFrom", "2026-02-30"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        req("POST", APP + "/mall-orders/query", "co-admin", Map.of("dateFrom", "2026-12-02","dateTo","2026-12-01"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        req("POST", APP + "/customers/query", "co-basic", Map.of("customerTier", "CONFIDENTIAL"))
                .andExpect(status().isForbidden());
        req("POST", APP + "/mall-orders/query", "co-basic", Map.of("paymentStatus", "RECEIVED"))
                .andExpect(status().isForbidden());
    }

    @Test
    void mallOnlyAndMixedScopeDoNotLeakCustomerPiiOrServiceItems() throws Exception {
        createSeedUser("co-p0-mall", "商城专员甲", "物流中心", User.Role.EMPLOYEE, "13910000801", "110101199101010801");
        createSeedUser("co-p0-mixed", "混合运营甲", "市场一部", User.Role.EMPLOYEE, "13910000102", "110101199101010102");
        grantGlobal("co-p0-mall", List.of(
                Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL")
        ));
        grantGlobal("co-p0-mixed", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ASSIGNED"),
                Map.of("permission", "SERVICE_ITEM_MANAGE", "dataScope", "ASSIGNED"),
                Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL"),
                Map.of("permission", "REBATE_AMOUNT_VIEW", "dataScope", "ALL")
        ));

        byte[] template = req("GET", APP + "/store/template", "co-founder", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        byte[] mallImport = buildSingleOrderWorkbook(template,
                "1", "P0普通客户张三丰", today.plusMonths(3).toString(), "绝密会员私人备注P0",
                "120.00", "3", "1",
                "ORD-P0-ISOL-1", "收货人甲", "13766660101", "上海市静安区1号",
                "TR-P0-ISOL-1", "顺丰速运", "SF010101", "普通商城礼盒",
                "200.00", "180.00", "已完成", today + " 11:00:00", "已支付");
        mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "p0-isol.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", mallImport))
                        .header("Authorization", bearer("co-founder")))
                .andExpect(status().isOk());

        JsonNode custNode = json.readTree(req("POST", APP + "/customers/query", "co-founder",
                Map.of("keyword", "P0普通客户张三丰", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        String customerId = custNode.get("items").get(0).get("id").asText();

        String banquetId = id("POST", APP + "/service-items", "co-founder", Map.of(
                "customerId", customerId, "kind", "PRIVATE_BANQUET", "title", "P0隔离客户私宴",
                "businessDate", today.toString(), "status", "PLANNED", "participants", List.of(), "notes", "不应泄露"));

        // 1. MALL_ORDER_VIEW(ALL)-only user cannot see or search customerName, cannot see service item, and gets blank memberNotes on export
        JsonNode mallRes = json.readTree(req("POST", APP + "/mall-orders/query", "co-p0-mall",
                Map.of("keyword", "ORD-P0-ISOL-1", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(1, mallRes.get("items").size());
        assertTrue(mallRes.get("items").get(0).get("customerName").isNull());

        req("POST", APP + "/mall-orders/query", "co-p0-mall",
                Map.of("keyword", "P0普通客户张三丰", "page", 1, "size", 10))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));

        String bizLegacyApp = req("GET", APP + "/business", "co-p0-mall", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(bizLegacyApp.contains(banquetId));
        assertFalse(bizLegacyApp.contains("P0普通客户张三丰"));

        String bizQueryLegacy = req("POST", APP + "/business/query", "co-p0-mall",
                Map.of("keyword", "P0隔离客户私宴", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(bizQueryLegacy.contains(banquetId));

        String webSummary = req("GET", "/api/crm/summary/business", "co-p0-mall", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(webSummary.contains(banquetId));

        byte[] mallExport = req("GET", APP + "/export", "co-p0-mall", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(mallExport))) {
            assertNull(wb.getSheet("服务事项"));
            Sheet ms = wb.getSheet("线上商城订单");
            Row header = ms.getRow(0);
            int userCol = -1, notesCol = -1, orderCol = -1;
            for (int c = 0; c < header.getLastCellNum(); c++) {
                String h = header.getCell(c).getStringCellValue();
                if ("用户名称".equals(h)) userCol = c;
                if ("会员备注".equals(h)) notesCol = c;
                if ("订单编号".equals(h)) orderCol = c;
            }
            boolean found = false;
            for (int r = 1; r <= ms.getLastRowNum(); r++) {
                Row row = ms.getRow(r);
                if (row != null && "ORD-P0-ISOL-1".equals(row.getCell(orderCol).getStringCellValue())) {
                    found = true;
                    assertEquals("受保护客户", row.getCell(userCol).getStringCellValue());
                    assertEquals("", row.getCell(notesCol).getStringCellValue());
                }
            }
            assertTrue(found);
        }

        // 2. Mixed user: CUSTOMER_MANAGE(ASSIGNED) + SERVICE_ITEM_MANAGE(ASSIGNED) + MALL_ORDER_VIEW(ALL)
        String mixedItems = req("POST", APP + "/service-items/query", "co-p0-mixed",
                Map.of("keyword", "P0隔离客户私宴", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(mixedItems.contains(banquetId));

        String mixedItemsList = req("GET", APP + "/service-items", "co-p0-mixed", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(mixedItemsList.contains(banquetId));

        String metrics = req("GET", "/api/crm/overview/member-metrics?page=1&size=50", "co-p0-mixed", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(metrics.contains(customerId));
    }

    @Test
    void confidentialIsolationAcrossServiceItemsMallOrdersRemindersOnboardingAndFinance() throws Exception {
        createSeedUser("co-p0-mall2", "商城无密甲", "物流中心", User.Role.EMPLOYEE, "13910000103", "110101199101010103");
        createSeedUser("co-p0-fin-dept", "部门财务甲", "市场一部", User.Role.EMPLOYEE, "13910000104", "110101199101010104");
        createSeedUser("co-p0-conf-mgr", "机密客户专员", "市场一部", User.Role.EMPLOYEE, "13910000105", "110101199101010105");
        createSeedUser("co-p0-fin-all", "全司财务甲", "财务中心", User.Role.EMPLOYEE, "13910000106", "110101199101010106");
        grantGlobal("co-p0-mall2", List.of(Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL")));
        grantGlobal("co-p0-fin-dept", List.of(Map.of("permission", "FINANCE_VIEW", "dataScope", "DEPARTMENT")));
        grantGlobal("co-p0-fin-all", List.of(Map.of("permission", "FINANCE_VIEW", "dataScope", "ALL")));
        grantGlobal("co-p0-conf-mgr", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "DEPARTMENT"),
                Map.of("permission", "CONFIDENTIAL_CUSTOMER_VIEW", "dataScope", "ALL")
        ));

        // Seed CONFIDENTIAL customer in 市场一部
        String confCustId = id("POST", APP + "/customers", "co-founder", Map.of(
                "name", "P0机密核心客户", "type", "COMPANY", "tier", "CONFIDENTIAL",
                "department", "市场一部", "phone", "13766660199"));
        // Membership expiring in 10 days
        id("POST", APP + "/customers/" + confCustId + "/memberships", "co-founder", Map.of(
                "kind", "MALL", "tier", "尊享黑卡", "startsOn", today.minusMonths(1).toString(),
                "endsOn", today.plusDays(10).toString(), "active", true));
        // Service item linked to CONFIDENTIAL customer in 市场一部
        String confItemId = id("POST", APP + "/service-items", "co-founder", Map.of(
                "customerId", confCustId, "kind", "PRIVATE_BANQUET", "title", "P0机密闭门私宴",
                "businessDate", today.toString(), "status", "PLANNED", "department", "市场一部",
                "participants", List.of(), "notes", "机密详情"));
        // Mall order linked to CONFIDENTIAL customer via 20-col import
        byte[] template = req("GET", APP + "/store/template", "co-founder", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        byte[] confImport = buildSingleOrderWorkbook(template,
                "1", "P0机密核心客户", today.plusDays(10).toString(), "机密订单备注",
                "0.00", "0", "0",
                "ORD-P0-CONF-1", "机密收货人", "13766660199", "秘密地址1号",
                "TR-P0-CONF-1", "顺丰速运", "SF999111", "机密专属商品",
                "1000.00", "900.00", "已完成", today + " 12:00:00", "已支付");
        mvc.perform(multipart("/api/crm/store/import-excel")
                        .file(new MockMultipartFile("file", "p0-conf.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", confImport))
                        .header("Authorization", bearer("co-founder")))
                .andExpect(status().isOk());
        JsonNode confOrderNode = json.readTree(req("POST", APP + "/mall-orders/query", "co-founder",
                Map.of("keyword", "ORD-P0-CONF-1", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        String confOrderId = confOrderNode.get("items").get(0).get("id").asText();

        // Revenue entry linked to confidential service item
        String confRevId = id("POST", "/api/crm/revenue", "co-founder", Map.of(
                "sourceType", "SERVICE_ITEM", "businessId", confItemId, "entryDate", today.toString(),
                "amount", "8888.00", "status", "RECEIVED", "referenceNo", "REV-P0-CONF-1"));

        // 1. Same-dept user with SERVICE_ITEM_MANAGE(DEPARTMENT) and NO CONFIDENTIAL_CUSTOMER_VIEW cannot see/edit/delete
        String deptItems = req("POST", APP + "/service-items/query", "co-dept-a",
                Map.of("keyword", "P0机密", "page", 1, "size", 10))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(deptItems.contains(confItemId));
        req("GET", APP + "/service-items/" + confItemId, "co-dept-a", null).andExpect(status().isNotFound());
        req("PUT", APP + "/service-items/" + confItemId, "co-dept-a", Map.of(
                "customerId", confCustId, "kind", "PRIVATE_BANQUET", "title", "篡改",
                "businessDate", today.toString(), "status", "PLANNED", "participants", List.of()))
                .andExpect(status().isNotFound());
        req("DELETE", APP + "/service-items/" + confItemId, "co-dept-a", null).andExpect(status().isNotFound());

        // 2. MALL_ORDER_VIEW(ALL) user without CONFIDENTIAL_CUSTOMER_VIEW cannot see confidential mall order
        req("POST", APP + "/mall-orders/query", "co-p0-mall2",
                Map.of("keyword", "ORD-P0-CONF-1", "page", 1, "size", 10))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        req("GET", APP + "/mall-orders/" + confOrderId, "co-p0-mall2", null).andExpect(status().isNotFound());
        String summaryMall2 = req("GET", "/api/crm/summary/business", "co-p0-mall2", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(summaryMall2.contains(confOrderId));
        byte[] exportMall2 = req("GET", APP + "/export", "co-p0-mall2", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var wb = new XSSFWorkbook(new ByteArrayInputStream(exportMall2))) {
            Sheet ms = wb.getSheet("线上商城订单");
            for (int r = 1; r <= ms.getLastRowNum(); r++) {
                Row row = ms.getRow(r);
                if (row != null) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        if (row.getCell(c) != null) {
                            assertNotEquals("ORD-P0-CONF-1", row.getCell(c).toString());
                        }
                    }
                }
            }
        }

        // 3. Confidential membership expiry reminder goes to admin/founder and CONFIDENTIAL_CUSTOMER_VIEW holder only
        db.sql("DELETE FROM workspace_notifications WHERE target_id = ?").param(confCustId).update();
        db.sql("DELETE FROM crm_membership_reminders WHERE membership_id IN (SELECT id FROM crm_memberships WHERE customer_id = ?)")
                .param(confCustId).update();
        // Trigger via Spring bean looked up cleanly
        remindMemberships();
        List<String> notified = db.sql("SELECT recipient_id FROM workspace_notifications WHERE target_id = ?")
                .param(confCustId).query(String.class).list();
        assertTrue(notified.contains("co-admin"));
        assertTrue(notified.contains("co-founder"));
        assertTrue(notified.contains("co-p0-conf-mgr"));
        assertFalse(notified.contains("co-dept-a"));

        // 4. Non-global HR without CUSTOMER_MANAGE cannot assign customerIds (including confidential) on onboarding
        long filesBefore = countStoredFiles();
        Map<String, Object> hrOnboardPayload = new LinkedHashMap<>();
        hrOnboardPayload.put("name", "越权入职测试");
        hrOnboardPayload.put("phone", "13899000199");
        hrOnboardPayload.put("gender", "女");
        hrOnboardPayload.put("idNumber", "110101199901010199");
        hrOnboardPayload.put("department", "市场一部");
        hrOnboardPayload.put("role", "EMPLOYEE");
        hrOnboardPayload.put("positionName", "运营专员");
        hrOnboardPayload.put("hiredOn", today.toString());
        hrOnboardPayload.put("contractType", "LABOR");
        hrOnboardPayload.put("contractTitle", "劳动合同-越权");
        hrOnboardPayload.put("startsOn", today.toString());
        hrOnboardPayload.put("indefinite", true);
        hrOnboardPayload.put("customerIds", List.of(confCustId));
        mvc.perform(multipart("/api/hr/onboarding")
                        .file(new MockMultipartFile("contractFile", "conf.pdf", "application/pdf", validPdf))
                        .part(new org.springframework.mock.web.MockPart("payload", json.writeValueAsBytes(hrOnboardPayload)))
                        .header("Authorization", bearer("co-hr")))
                .andExpect(status().isForbidden());
        assertEquals(0L, countUsersByPhone("13899000199"));
        assertEquals(filesBefore, countStoredFiles());

        // 5. Non-global FINANCE_VIEW(DEPARTMENT) hides confidential revenue; ALL finance retains full ledger
        String deptFin = req("GET", "/api/crm/revenue?from=" + today + "&to=" + today, "co-p0-fin-dept", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(deptFin.contains(confRevId));
        assertFalse(deptFin.contains("REV-P0-CONF-1"));
        String allFin = req("GET", "/api/crm/revenue?from=" + today + "&to=" + today, "co-p0-fin-all", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(allFin.contains(confRevId));
        assertFalse(allFin.contains("P0机密核心客户"));
    }

    @Test
    void ordinaryHrCannotModifySelfOrToggleAccountEnabled() throws Exception {
        createSeedUser("co-p0-hr-target", "人事目标甲", "人力行政部", User.Role.EMPLOYEE, "13910000107", "110101199101010107");

        // Self-modification / self-promotion rejected with 403
        req("PUT", "/api/hr/users/co-hr", "co-hr", Map.of(
                "name", "人事专员甲", "phone", "13910000004", "gender", "女",
                "department", "人力行政部", "role", "TEAM_LEAD", "enabled", true))
                .andExpect(status().isForbidden());
        assertEquals(User.Role.EMPLOYEE, users.findById("co-hr").orElseThrow().getRole());

        // Non-global HR cannot disable an enabled member via updateMember
        req("PUT", "/api/hr/users/co-p0-hr-target", "co-hr", Map.of(
                "name", "人事目标甲", "phone", "13910000107", "gender", "女",
                "department", "人力行政部", "role", "EMPLOYEE", "enabled", false))
                .andExpect(status().isForbidden());
        assertTrue(users.findById("co-p0-hr-target").orElseThrow().isEnabled());

        // Disable via admin offboard, then HR cannot re-enable
        req("POST", "/api/hr/users/co-p0-hr-target/offboard", "co-admin", Map.of()).andExpect(status().isOk());
        assertFalse(users.findById("co-p0-hr-target").orElseThrow().isEnabled());

        req("PUT", "/api/hr/users/co-p0-hr-target", "co-hr", Map.of(
                "name", "人事目标甲", "phone", "13910000107", "gender", "女",
                "department", "人力行政部", "role", "EMPLOYEE", "enabled", true))
                .andExpect(status().isForbidden());
        assertFalse(users.findById("co-p0-hr-target").orElseThrow().isEnabled());

        // Admin can still re-enable disabled member
        req("PUT", "/api/hr/users/co-p0-hr-target", "co-admin", Map.of(
                "name", "人事目标甲", "phone", "13910000107", "gender", "女",
                "department", "人力行政部", "role", "EMPLOYEE", "enabled", true))
                .andExpect(status().isOk());
        assertTrue(users.findById("co-p0-hr-target").orElseThrow().isEnabled());
    }

    @Test
    void financeDeleteAllowsRecreateAndSameReferenceWithDistinctWriteKeys() throws Exception {
        String key1 = "1".repeat(32);
        String key2 = "2".repeat(32);
        String firstRes = mvc.perform(post("/api/crm/revenue")
                        .header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "sourceType", "OTHER", "entryDate", today.toString(),
                                "amount", "500.00", "status", "PENDING",
                                "referenceNo", "REF-P1-5A", "description", "待收活动定金"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String firstId = json.readTree(firstRes).get("id").asText();
        req("DELETE", "/api/crm/revenue/" + firstId, "co-admin", null).andExpect(status().isNoContent());

        String secondRes = mvc.perform(post("/api/crm/revenue")
                        .header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(Map.of(
                                "sourceType", "OTHER", "entryDate", today.toString(),
                                "amount", "500.00", "status", "PENDING",
                                "referenceNo", "REF-P1-5A", "description", "待收活动定金"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String secondId = json.readTree(secondRes).get("id").asText();
        assertNotEquals(firstId, secondId);
        assertEquals(1L, db.sql("SELECT COUNT(*) FROM crm_revenue WHERE id=?").param(secondId).query(Long.class).single());

        String paidId = id("POST", "/api/crm/revenue", "co-admin", Map.of(
                "sourceType", "OTHER", "entryDate", today.toString(),
                "amount", "100.00", "status", "RECEIVED",
                "referenceNo", "PAID-P1-5", "description", "原已收款"));
        String key3 = "3".repeat(32);
        String key4 = "4".repeat(32);
        Map<String, Object> refundBody = Map.of(
                "sourceType", "OTHER", "entryDate", today.toString(),
                "amount", "30.00", "status", "REFUNDED",
                "referenceNo", "BATCH-REF-1", "originalRevenueId", paidId, "refundReason", "部分退款");
        String refund1 = json.readTree(mvc.perform(post("/api/crm/revenue")
                        .header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key3)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(refundBody)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asText();
        String refund1Retry = json.readTree(mvc.perform(post("/api/crm/revenue")
                        .header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key3)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(refundBody)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asText();
        String refund2 = json.readTree(mvc.perform(post("/api/crm/revenue")
                        .header("Authorization", bearer("co-admin"))
                        .header("X-Pandora-Write-Key", key4)
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(refundBody)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asText();
        assertEquals(refund1, refund1Retry);
        assertNotEquals(refund1, refund2);
        assertEquals(new java.math.BigDecimal("60.00"), db.sql("SELECT SUM(amount) FROM crm_revenue WHERE original_revenue_id=?")
                .param(paidId).query(java.math.BigDecimal.class).single());
    }

    @Test
    void financeChoicesAndSaveRespectScopeAndZeroPii() throws Exception {
        createSeedUser("co-p1-fin-dept", "部门财务甲", "市场一部", User.Role.EMPLOYEE, "13910000901", "110101199201010901");
        grantGlobal("co-p1-fin-dept", List.of(Map.of("permission", "FINANCE_MANAGE", "dataScope", "DEPARTMENT")));

        String custDept1 = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "市场部普通客A", "type", "PERSON", "tier", "NORMAL", "department", "市场一部", "phone", "13790000901"));
        String custDept2 = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "市场部普通客B", "type", "PERSON", "tier", "NORMAL", "department", "市场一部", "phone", "13790000902"));
        String custOther = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "二部普通客", "type", "PERSON", "tier", "NORMAL", "department", "市场二部", "phone", "13790000903"));
        String custConf = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "一部机密客", "type", "PERSON", "tier", "CONFIDENTIAL", "department", "市场一部", "phone", "13790000904"));

        String bizDept = id("POST", APP + "/service-items", "co-admin", Map.of(
                "customerId", custDept1, "kind", "SALON", "title", "机密标题不应出现在Web",
                "businessDate", today.toString(), "status", "PLANNED", "department", "市场一部", "participants", List.of()));
        String bizOther = id("POST", APP + "/service-items", "co-admin", Map.of(
                "customerId", custOther, "kind", "SALON", "title", "二部事项",
                "businessDate", today.toString(), "status", "PLANNED", "department", "市场二部", "participants", List.of()));
        String bizConf = id("POST", APP + "/service-items", "co-admin", Map.of(
                "customerId", custConf, "kind", "SALON", "title", "机密客户事项",
                "businessDate", today.toString(), "status", "PLANNED", "department", "市场一部", "participants", List.of()));

        JsonNode choices = json.readTree(req("GET", "/api/crm/revenue/business", "co-p1-fin-dept", null)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        Set<String> ids = new HashSet<>();
        for (JsonNode item : choices) {
            ids.add(item.get("id").asText());
            assertTrue(item.path("title").isNull() || item.path("title").isMissingNode());
        }
        assertTrue(ids.contains(bizDept));
        assertFalse(ids.contains(bizOther));
        assertFalse(ids.contains(bizConf));

        req("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "OTHER", "entryDate", today.toString(), "amount", "10.00",
                "status", "PENDING", "description", "无全局权越权")).andExpect(status().isForbidden());
        req("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "SERVICE_ITEM", "businessId", bizOther, "entryDate", today.toString(),
                "amount", "10.00", "status", "PENDING")).andExpect(status().isNotFound());
        req("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "SERVICE_ITEM", "businessId", bizConf, "entryDate", today.toString(),
                "amount", "10.00", "status", "PENDING")).andExpect(status().isNotFound());
        req("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "SERVICE_ITEM", "businessId", bizDept, "entryDate", today.toString(),
                "amount", "10.00", "status", "PENDING")).andExpect(status().isOk());
        req("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "MEMBERSHIP_FEE", "customerId", custOther, "entryDate", today.toString(),
                "amount", "100.00", "status", "PENDING")).andExpect(status().isNotFound());

        String feeId = id("POST", "/api/crm/revenue", "co-p1-fin-dept", Map.of(
                "sourceType", "MEMBERSHIP_FEE", "customerId", custDept1, "entryDate", today.toString(),
                "amount", "100.00", "status", "PENDING"));
        req("PUT", "/api/crm/revenue/" + feeId, "co-p1-fin-dept", Map.of(
                "sourceType", "MEMBERSHIP_FEE", "customerId", custDept2, "entryDate", today.toString(),
                "amount", "100.00", "status", "PENDING")).andExpect(status().isBadRequest());
    }

    @Test
    void rebateScopeAppliesPerRowAndSaveMembershipHandlesNullDatesAndGuardsFields() throws Exception {
        createSeedUser("co-p1-mixed", "局部返还员", "市场一部", User.Role.EMPLOYEE, "13910000902", "110101199201010902");
        grantGlobal("co-p1-mixed", List.of(
                Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ALL"),
                Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL"),
                Map.of("permission", "REBATE_AMOUNT_VIEW", "dataScope", "ASSIGNED")
        ));

        String custGranted = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "已授权返还客", "type", "PERSON", "tier", "NORMAL", "department", "市场一部", "phone", "13790000911"));
        String custOther = id("POST", APP + "/customers", "co-admin", Map.of(
                "name", "未授权返还客", "type", "PERSON", "tier", "NORMAL", "department", "市场二部", "phone", "13790000912"));
        req("PUT", "/api/crm/permissions/co-p1-mixed", "co-admin", Map.of(
                "grants", List.of(
                        Map.of("permission", "CUSTOMER_MANAGE", "dataScope", "ALL"),
                        Map.of("permission", "MALL_ORDER_VIEW", "dataScope", "ALL"),
                        Map.of("permission", "REBATE_AMOUNT_VIEW", "dataScope", "ASSIGNED")),
                "addCustomerIds", List.of(custGranted))).andExpect(status().isOk());

        String mGranted = id("POST", APP + "/customers/" + custGranted + "/memberships", "co-founder", Map.of(
                "kind", "MALL", "tier", "金卡", "startsOn", today.toString(), "endsOn", today.plusMonths(6).toString(),
                "active", true, "savedAmount", "88.00", "activityCount", 5, "missedPrizeCount", 2));
        String mOther = id("POST", APP + "/customers/" + custOther + "/memberships", "co-founder", Map.of(
                "kind", "MALL", "tier", "金卡", "startsOn", today.toString(), "endsOn", today.plusMonths(6).toString(),
                "active", true, "savedAmount", "199.00", "activityCount", 9, "missedPrizeCount", 4));

        String ordGranted = "ord-p1-granted";
        String ordOther = "ord-p1-other";
        db.sql("INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, department, notes) VALUES (?, ?, 'MALL_ORDER', '授权订单', ?, 'COMPLETED', '市场一部', '')")
                .params(ordGranted, custGranted, today).update();
        db.sql("INSERT INTO crm_business (id, customer_id, kind, title, business_date, status, department, notes) VALUES (?, ?, 'MALL_ORDER', '未授权订单', ?, 'COMPLETED', '市场二部', '')")
                .params(ordOther, custOther, today).update();
        db.sql("INSERT INTO crm_store_order_details (business_id, order_no, order_amount, paid_amount, payment_status_raw, ordered_at) VALUES (?, 'P1-NO-G', 100.00, 88.00, '已支付', CURRENT_TIMESTAMP)")
                .param(ordGranted).update();
        db.sql("INSERT INTO crm_store_order_details (business_id, order_no, order_amount, paid_amount, payment_status_raw, ordered_at) VALUES (?, 'P1-NO-O', 300.00, 266.00, '已支付', CURRENT_TIMESTAMP)")
                .param(ordOther).update();
        db.sql("INSERT INTO crm_revenue (id, business_id, source_type, customer_id, entry_date, amount, status, reference_no) VALUES (?, ?, 'MALL_ORDER', ?, ?, 88.00, 'RECEIVED', 'P1-REV-G')")
                .params("rev-p1-g", ordGranted, custGranted, today).update();
        db.sql("INSERT INTO crm_revenue (id, business_id, source_type, customer_id, entry_date, amount, status, reference_no) VALUES (?, ?, 'MALL_ORDER', ?, ?, 266.00, 'RECEIVED', 'P1-REV-O')")
                .params("rev-p1-o", ordOther, custOther, today).update();

        var mixed = crmOperations.getClass();
        var mixedActor = accessService.actor("co-p1-mixed");

        var grantedDetail = crmOperations.customerDetail(mixedActor, custGranted);
        assertEquals(new java.math.BigDecimal("88.00"), grantedDetail.memberships().getFirst().savedAmount());
        assertNull(grantedDetail.memberships().getFirst().activityCount());
        assertEquals(new java.math.BigDecimal("88.00"), grantedDetail.stats().receivedTotal());

        var otherDetail = crmOperations.customerDetail(mixedActor, custOther);
        assertNull(otherDetail.memberships().getFirst().savedAmount());
        assertNull(otherDetail.stats().receivedTotal());

        var summaries = crmOperations.mallOrderSummariesPage(mixedActor, 1, 50, "P1-NO-", null, null, null).items();
        var sumG = summaries.stream().filter(i -> i.id().equals(ordGranted)).findFirst().orElseThrow();
        var sumO = summaries.stream().filter(i -> i.id().equals(ordOther)).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("88.00"), sumG.storeOrder().paidAmount());
        assertNull(sumO.storeOrder().paidAmount());

        assertFalse(crmOperations.businessDetail(mixedActor, ordGranted).payments().isEmpty());
        assertTrue(crmOperations.businessDetail(mixedActor, ordOther).payments().isEmpty());
        assertNull(crmOperations.businessDetail(mixedActor, ordOther).storeOrder().paidAmount());

        var filtered = crmOperations.mallOrdersPage(mixedActor, new com.pandora.server.crm.CrmData.MallOrderQueryInput(
                1, 50, "P1-NO-", null, com.pandora.server.crm.CrmData.RevenueStatus.RECEIVED, null, null)).items();
        assertEquals(List.of(ordGranted), filtered.stream().map(com.pandora.server.crm.CrmData.Business::id).toList());

        var metrics = crmOperations.memberMetricsOverview(mixedActor, 1, 200, null, null);
        var mItemG = metrics.page().items().stream().filter(i -> i.customerId().equals(custGranted)).findFirst().orElseThrow();
        var mItemO = metrics.page().items().stream().filter(i -> i.customerId().equals(custOther)).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("88.00"), mItemG.savedAmount());
        assertNull(mItemO.savedAmount());

        var exported = crmOperations.appMallOrdersForExport(mixedActor);
        var expG = exported.stream().filter(r -> "P1-NO-G".equals(r.orderNo())).findFirst().orElseThrow();
        var expO = exported.stream().filter(r -> "P1-NO-O".equals(r.orderNo())).findFirst().orElseThrow();
        assertEquals(new java.math.BigDecimal("88.00"), expG.paidAmount());
        assertNull(expO.paidAmount());
        assertNull(expO.memberSavedAmount());

        // Null dates update does not NPE 500; unauthorized user preserves existing metrics on null and gets 403 on tamper
        Map<String, Object> nullDateUpdate = new LinkedHashMap<>();
        nullDateUpdate.put("kind", "MALL");
        nullDateUpdate.put("tier", "金卡更新");
        nullDateUpdate.put("startsOn", null);
        nullDateUpdate.put("endsOn", null);
        nullDateUpdate.put("active", true);
        req("PUT", APP + "/customers/" + custOther + "/memberships/" + mOther, "co-p1-mixed", nullDateUpdate)
                .andExpect(status().isOk());
        assertEquals(new java.math.BigDecimal("199.00"), db.sql("SELECT saved_amount FROM crm_memberships WHERE id=?")
                .param(mOther).query(java.math.BigDecimal.class).single());
        assertEquals(9, db.sql("SELECT activity_count FROM crm_memberships WHERE id=?")
                .param(mOther).query(Integer.class).single());

        Map<String, Object> tamperRebate = new LinkedHashMap<>(nullDateUpdate);
        tamperRebate.put("savedAmount", "1.00");
        req("PUT", APP + "/customers/" + custOther + "/memberships/" + mOther, "co-p1-mixed", tamperRebate)
                .andExpect(status().isForbidden());

        Map<String, Object> tamperLottery = new LinkedHashMap<>(nullDateUpdate);
        tamperLottery.put("activityCount", 99);
        req("PUT", APP + "/customers/" + custGranted + "/memberships/" + mGranted, "co-p1-mixed", tamperLottery)
                .andExpect(status().isForbidden());

        Map<String, Object> createTamper = new LinkedHashMap<>();
        createTamper.put("kind", "MALL");
        createTamper.put("tier", "新卡");
        createTamper.put("active", true);
        createTamper.put("savedAmount", "50.00");
        req("POST", APP + "/customers/" + custOther + "/memberships", "co-p1-mixed", createTamper)
                .andExpect(status().isForbidden());
        assertNotNull(mixed);
    }

    @Autowired com.pandora.server.crm.CrmOperationsService crmOperations;
    @Autowired com.pandora.server.crm.CrmAccessService accessService;

    private void remindMemberships() {
        crmOperations.remindExpiringMemberships();
    }

    private String bearer(String actor) {
        return "Bearer " + tokens.get(actor);
    }

    private String id(String method, String path, String actor, Object body) throws Exception {
        String res = req(method, path, actor, body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(res).get("id").asText();
    }

    private ResultActions req(String method, String path, String actor, Object body) throws Exception {
        if (path.startsWith(APP) && !path.startsWith(APP + "/session/") && actor != null) {
            boolean needsWriteKey = "POST".equals(method) && (
                    path.equals(APP + "/customers") || path.equals(APP + "/service-items") || path.endsWith("/memberships"));
            String key = needsWriteKey ? UUID.randomUUID().toString().replace("-", "") : "";
            return mvc.perform(signed(method, path, actor, body == null ? null : json.writeValueAsBytes(body),
                    MediaType.APPLICATION_JSON_VALUE, key));
        }
        MockHttpServletRequestBuilder r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(HttpMethod.valueOf(method), path);
        if (actor != null) r.header("Authorization", bearer(actor));
        if (body != null) r.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        return mvc.perform(r);
    }

    private void registerDevice(String actor) throws Exception {
        var gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = gen.generateKeyPair();
        String id = UUID.randomUUID().toString();
        var type = Class.forName(CrmAppSessions.class.getName() + "$DeviceSession");
        var ctor = type.getDeclaredConstructor(String.class, PublicKey.class, long.class, Map.class);
        ctor.setAccessible(true);
        var session = ctor.newInstance(digest(bearer(actor).getBytes(StandardCharsets.UTF_8)),
                pair.getPublic(), System.currentTimeMillis() + 600_000, new HashMap<>());
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) ReflectionTestUtils.getField(sessions, "sessions");
        map.put(id, session);
        devices.put(actor, new Device(id, pair.getPrivate()));
    }

    private MockHttpServletRequestBuilder signed(String method, String path, String actor, byte[] body,
                                                 String contentType, String writeKey) throws Exception {
        Device d = devices.get(actor);
        String nonce = System.currentTimeMillis() + "." + UUID.randomUUID().toString().replace("-", "");
        String msg = String.join("\n", "PANDORA-CRM", d.id, nonce, method, path,
                digest(body == null ? new byte[0] : body), writeKey);
        var sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(d.privateKey);
        sig.update(msg.getBytes(StandardCharsets.UTF_8));
        var r = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .request(HttpMethod.valueOf(method), path)
                .header("Authorization", bearer(actor))
                .header("X-Pandora-App-Session", d.id)
                .header("X-Pandora-App-Nonce", nonce)
                .header("X-Pandora-App-Signature", Base64.getEncoder().encodeToString(sig.sign()));
        if (!writeKey.isEmpty()) r.header("X-Pandora-Write-Key", writeKey);
        if (body != null) r.contentType(contentType).content(body);
        return r;
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
