package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.crm.CrmAccessService;
import com.pandora.server.crm.CrmData;
import com.pandora.server.crm.CrmExportService;
import com.pandora.server.crm.CrmFinanceService;
import com.pandora.server.crm.CrmOperationsService;
import com.pandora.server.crm.CrmStaffService;
import com.pandora.server.model.Task;
import com.pandora.server.model.TaskOwner;
import com.pandora.server.model.User;
import com.pandora.server.repository.TaskRepository;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import com.pandora.server.service.NotificationService;
import com.pandora.server.storage.FileStorageService;
import com.pandora.server.storage.LocalFileStorageService;
import com.pandora.server.storage.S3FileStorageService;
import com.pandora.server.storage.StorageProperties;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:scale-storage-push-partner;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "pandora.crm.attestation-mode=compat",
        "logging.level.root=WARN"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ScaleStoragePushAndPartnerRbacTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired TaskRepository tasks;
    @Autowired AuthService auth;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationService notificationService;
    @Autowired CrmAccessService crmAccess;
    @Autowired CrmOperationsService crmOps;
    @Autowired CrmFinanceService crmFinance;
    @Autowired CrmStaffService crmStaff;
    @Autowired CrmExportService crmExport;
    @Autowired FileStorageService fileStorage;

    private static boolean crmSchemaInitialized = false;

    @BeforeEach
    void setup() throws Exception {
        if (!crmSchemaInitialized) {
            String ddl = new ClassPathResource("crm-schema.sql").getContentAsString(StandardCharsets.UTF_8);
            for (String statement : ddl.split(";")) {
                if (!statement.isBlank()) jdbc.execute(statement);
            }
            crmSchemaInitialized = true;
        }
        jdbc.update("DELETE FROM operation_logs");
        jdbc.update("DELETE FROM workspace_notifications");
        jdbc.update("DELETE FROM crm_revenue");
        jdbc.update("DELETE FROM crm_participants");
        jdbc.update("DELETE FROM crm_store_order_details");
        jdbc.update("DELETE FROM crm_business");
        jdbc.update("DELETE FROM crm_customer_grants");
        jdbc.update("DELETE FROM crm_customer_owners");
        jdbc.update("DELETE FROM crm_customers");
        jdbc.update("DELETE FROM crm_contract_attachments");
        jdbc.update("DELETE FROM crm_contracts");
        jdbc.update("DELETE FROM crm_permission_grants");
        jdbc.update("DELETE FROM crm_roles");
        jdbc.update("DELETE FROM pins");
        jdbc.update("DELETE FROM task_owners");
        jdbc.update("DELETE FROM tasks");
        jdbc.update("DELETE FROM users");
    }

    private User saveUser(String id, String name, String dept, User.Role role, String phone) {
        User u = new User();
        u.setId(id);
        u.setName(name);
        u.setDepartment(dept);
        u.setRole(role);
        u.setPhone(phone);
        u.setGender("男");
        u.setIdNumber("11010119900101" + String.format("%04d", Math.abs(id.hashCode()) % 10000));
        u.setAvatar(name.substring(name.length() - 1));
        u.setColor("blue");
        u.setEnabled(true);
        u.setPasswordHash(encoder.encode("test-pass-123"));
        return users.saveAndFlush(u);
    }

    private void saveTask(String id, String title, User owner, LocalDateTime dueAt, Task.Status status, Task.Priority priority) {
        jdbc.update("""
                INSERT INTO tasks (id, title, detail, priority, start_at, due_at, status, creator_id, created_at, revision, deleted)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, FALSE)
                """, id, title, "详情-" + title, priority.name(),
                java.sql.Timestamp.valueOf(dueAt.minusHours(2)),
                java.sql.Timestamp.valueOf(dueAt),
                status.name(),
                owner.getId(),
                java.sql.Timestamp.valueOf(LocalDateTime.of(2026, 12, 1, 9, 0)));
        jdbc.update("INSERT INTO task_owners (task_id, user_id) VALUES (?, ?)", id, owner.getId());
    }

    @Test
    void workspaceCompactSummaryCalendarAggregationAndTaskSearchWork() throws Exception {
        User emp = saveUser("emp1", "林一", "研发部", User.Role.EMPLOYEE, "13800000001");
        LocalDateTime day5 = LocalDateTime.of(2026, 12, 5, 14, 0);
        for (int i = 1; i <= 25; i++) {
            saveTask("t-" + String.format("%02d", i),
                    i == 25 ? "关键冲刺任务" : "日常任务-" + i,
                    emp,
                    i <= 6 ? day5 : day5.plusDays(i),
                    i == 1 ? Task.Status.DONE : Task.Status.DOING,
                    i <= 6 ? Task.Priority.HIGH : Task.Priority.MEDIUM);
        }
        String token = auth.authenticate("林一", "test-pass-123");

        String wsJson = mvc.perform(get("/api/workspace?includeTasks=false")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Pandora-Workspace", "compact"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode ws = json.readTree(wsJson);
        JsonNode db = ws.get("db");
        assertTrue(db.get("calendarMonthSummaryApi").asBoolean());
        assertTrue(db.get("taskSearchApi").asBoolean());
        assertFalse(db.has("tasks"));
        assertEquals(20, db.get("taskSummary").get("boardItems").size());
        assertEquals(24, db.get("taskSummary").get("counts").get("pending").asInt());

        String summaryJson = mvc.perform(get("/api/calendar/month-summary?month=2026-12")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode summary = json.readTree(summaryJson);
        assertEquals(6, summary.get("days").get("2026-12-05").get("count").asInt());
        assertEquals(3, summary.get("days").get("2026-12-05").get("items").size());

        String dayPageJson = mvc.perform(get("/api/calendar/day-tasks?date=2026-12-05&page=2&size=4")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode dayPage = json.readTree(dayPageJson);
        assertEquals(6, dayPage.get("total").asInt());
        assertEquals(2, dayPage.get("items").size());

        String searchJson = mvc.perform(get("/api/tasks/search?q=关键冲刺&status=doing&page=1&size=10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode search = json.readTree(searchJson);
        assertEquals(1, search.get("total").asInt());
        assertEquals("t-25", search.get("items").get(0).get("id").asText());

        mvc.perform(post("/api/tasks/t-25/pin").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/tasks/search?scope=mine&status=focus&q=冲刺&priority=medium")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value("t-25"));
        mvc.perform(get("/api/tasks/search?scope=mine&status=focus&priority=high")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void memberTaskViewsReturnCompletedTasksAndRespectDirectoryPermissions() throws Exception {
        User employee = saveUser("emp1", "测试员工", "研发部", User.Role.EMPLOYEE, "13800000001");
        User lead = saveUser("lead1", "研发团队长", "研发部", User.Role.TEAM_LEAD, "13800000002");
        LocalDateTime dueAt = LocalDateTime.of(2026, 12, 5, 14, 0);
        saveTask("finished", "完成的任务", employee, dueAt, Task.Status.DONE, Task.Priority.HIGH);
        saveTask("pending", "未完成任务", employee, dueAt, Task.Status.TODO, Task.Priority.HIGH);
        saveTask("shared", "共同任务", lead, dueAt, Task.Status.DONE, Task.Priority.HIGH);
        jdbc.update("INSERT INTO task_owners (task_id, user_id) VALUES ('shared', ?)", employee.getId());

        String employeeToken = auth.authenticate(employee.getName(), "test-pass-123");
        String leadToken = auth.authenticate(lead.getName(), "test-pass-123");
        String search = "/api/tasks/search?status=done&size=1&owner=";
        String calendar = "/api/calendar/tasks?from=2026-12-05&to=2026-12-05&owner=";
        for (String token : List.of(employeeToken, leadToken)) {
            mvc.perform(get(search + employee.getId() + "&page=2").header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.totalPages").value(2)).andExpect(jsonPath("$.items[0].id").value("shared"));
            mvc.perform(get(calendar + employee.getId()).header("Authorization", "Bearer " + token))
                    .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value("finished"));
        }
        for (String path : List.of(search, calendar)) {
            mvc.perform(get(path + lead.getId()).header("Authorization", "Bearer " + employeeToken))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void storageServiceBlocksTraversalSupportsS3SigningAndStreamsContractsWithLegacyFallback(@TempDir Path tempDir) throws Exception {
        LocalFileStorageService local = new LocalFileStorageService(tempDir);
        FileStorageService.StoredObject obj = local.put("contracts", "test.pdf", "application/pdf",
                new ByteArrayInputStream("%PDF-1.4\nhello".getBytes(StandardCharsets.UTF_8)), 14);
        assertNotNull(obj.storageKey());
        assertNotNull(obj.sha256());
        assertThrows(IllegalArgumentException.class, () -> local.openStream("../secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> local.openStream("/etc/passwd"));
        try (var in = local.openStream(obj.storageKey())) {
            assertEquals("%PDF-1.4\nhello", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }

        StorageProperties.S3 s3Props = new StorageProperties.S3();
        s3Props.setEndpoint("https://oss-cn-hangzhou.aliyuncs.com");
        s3Props.setBucket("pandora-demo");
        s3Props.setRegion("cn-hangzhou");
        s3Props.setAccessKey("AKIDTEST");
        s3Props.setSecretKey("SECRETKEYTEST");
        s3Props.setPathStyle(false);
        assertDoesNotThrow(() -> new S3FileStorageService(s3Props));

        User admin = saveUser("admin1", "管理员", "管理中心", User.Role.ADMIN, "13800000002");
        User hr = saveUser("hr1", "人事", "人事部", User.Role.EMPLOYEE, "13800000003");
        CrmAccessService.Actor adminActor = crmAccess.actor(admin.getId());
        crmAccess.assign(adminActor, hr.getId(), Set.of(CrmData.Job.HR));
        CrmAccessService.Actor hrActor = crmAccess.actor(hr.getId());

        String contractId = crmStaff.saveContract(hrActor, hr.getId(), null,
                new CrmData.ContractInput("劳动合同", LocalDate.of(2026, 1, 1), LocalDate.of(2027, 1, 1), true));
        byte[] pdfBytes = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile pdf = new MockMultipartFile("file", "contract.pdf", "application/pdf", pdfBytes);
        crmStaff.saveFile(hrActor, contractId, pdf);

        String storedKey = jdbc.queryForObject("SELECT storage_key FROM crm_contracts WHERE id=?", String.class, contractId);
        byte[] dbBlob = jdbc.queryForObject("SELECT file_data FROM crm_contracts WHERE id=?", byte[].class, contractId);
        assertNotNull(storedKey);
        assertNull(dbBlob);

        String hrToken = auth.authenticate("人事", "test-pass-123");
        var downloadMvc = mvc.perform(get("/api/crm/contracts/" + contractId + "/file")
                        .header("Authorization", "Bearer " + hrToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        byte[] downloaded = mvc.perform(asyncDispatch(downloadMvc))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(pdfBytes, downloaded);

        // 验证历史 LONGBLOB 合同仍可平滑下载
        String legacyId = crmStaff.saveContract(hrActor, admin.getId(), null,
                new CrmData.ContractInput("老合同", LocalDate.of(2025, 1, 1), LocalDate.of(2026, 12, 31), true));
        jdbc.update("UPDATE crm_contracts SET file_name=?, file_data=?, storage_key=NULL WHERE id=?",
                "legacy.pdf", pdfBytes, legacyId);
        var legacyMvc = mvc.perform(get("/api/crm/contracts/" + legacyId + "/file")
                        .header("Authorization", "Bearer " + hrToken))
                .andExpect(request().asyncStarted())
                .andReturn();
        byte[] legacyDownloaded = mvc.perform(asyncDispatch(legacyMvc))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(pdfBytes, legacyDownloaded);

        Long auditDownloads = jdbc.queryForObject(
                "SELECT COUNT(*) FROM operation_logs WHERE action = '下载合同附件'", Long.class);
        assertEquals(2L, auditDownloads);
    }

    @Test
    void notificationsSyncReadAcrossDevicesAndIssueSingleUseSseTicket() throws Exception {
        User u = saveUser("u1", "王五", "运营部", User.Role.EMPLOYEE, "13800000004");
        notificationService.publish(List.of(u.getId()), "tasks", "t-1", "新任务", "请及时查看");
        String token = auth.authenticate("王五", "test-pass-123");

        JsonNode ws1 = json.readTree(mvc.perform(get("/api/workspace?includeTasks=false")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode firstNotice = ws1.get("db").get("notifications").get(0);
        assertTrue(firstNotice.get("readAt").isNull());
        String noticeId = firstNotice.get("id").asText();

        mvc.perform(post("/api/notifications/read")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("ids", List.of(noticeId)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(1));

        JsonNode ws2 = json.readTree(mvc.perform(get("/api/workspace?includeTasks=false")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertFalse(ws2.get("db").get("notifications").get(0).get("readAt").isNull());

        String ticketJson = mvc.perform(post("/api/notifications/stream-ticket")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String ticket = json.readTree(ticketJson).get("ticket").asText();

        mvc.perform(get("/api/notifications/stream?ticket=" + ticket))
                .andExpect(status().isOk());
        // 票据单次有效，复用返回 401
        mvc.perform(get("/api/notifications/stream?ticket=" + ticket))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/notifications/stream?ticket=invalid-ticket"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void partnerRolesShareholderBoundaryTieredExportMaskingAndAuditsEnforced() throws Exception {
        User admin = saveUser("adm", "管理员", "管理中心", User.Role.ADMIN, "13800000010");
        User shareholder = saveUser("sh", "股东甲", "投资部", User.Role.SHAREHOLDER, "13800000011");
        User opsPartner = saveUser("op", "运营合伙人甲", "战略部", User.Role.OPERATIONS_PARTNER, "13800000012");
        User resPartner = saveUser("rp", "资源合伙人甲", "资源部", User.Role.RESOURCE_PARTNER, "13800000013");
        User empOps = saveUser("eo", "普通运营甲", "市场部", User.Role.EMPLOYEE, "13800000014");

        CrmAccessService.Actor adminActor = crmAccess.actor(admin.getId());
        // 1. 组织身份与工作权限完全解耦：OPERATIONS_PARTNER / RESOURCE_PARTNER 默认无硬编码 CRM 权限
        assertTrue(crmAccess.actor(opsPartner.getId()).access().permissions().isEmpty());
        assertTrue(crmAccess.actor(resPartner.getId()).access().permissions().isEmpty());
        assertThrows(ResponseStatusException.class, () -> crmOps.customers(crmAccess.actor(opsPartner.getId())));

        // 2. 通过动态权限中心分别授予细粒度权限与数据范围
        crmAccess.savePermissions(adminActor, empOps.getId(), new CrmData.PermissionAssignmentInput(List.of(
                new CrmData.PermissionItemInput(CrmData.Permission.CUSTOMER_MANAGE, CrmData.DataScope.ASSIGNED),
                new CrmData.PermissionItemInput(CrmData.Permission.CONFIDENTIAL_CUSTOMER_VIEW, CrmData.DataScope.ASSIGNED),
                new CrmData.PermissionItemInput(CrmData.Permission.SERVICE_ITEM_MANAGE, CrmData.DataScope.ASSIGNED),
                new CrmData.PermissionItemInput(CrmData.Permission.MALL_ORDER_VIEW, CrmData.DataScope.ASSIGNED)
        ), null));
        crmAccess.savePermissions(adminActor, opsPartner.getId(), new CrmData.PermissionAssignmentInput(List.of(
                new CrmData.PermissionItemInput(CrmData.Permission.CUSTOMER_MANAGE, CrmData.DataScope.ALL),
                new CrmData.PermissionItemInput(CrmData.Permission.SERVICE_ITEM_MANAGE, CrmData.DataScope.ALL),
                new CrmData.PermissionItemInput(CrmData.Permission.MALL_ORDER_VIEW, CrmData.DataScope.ALL)
        ), null));
        crmAccess.savePermissions(adminActor, resPartner.getId(), new CrmData.PermissionAssignmentInput(List.of(
                new CrmData.PermissionItemInput(CrmData.Permission.CUSTOMER_MANAGE, CrmData.DataScope.ASSIGNED),
                new CrmData.PermissionItemInput(CrmData.Permission.SERVICE_ITEM_MANAGE, CrmData.DataScope.ASSIGNED),
                new CrmData.PermissionItemInput(CrmData.Permission.FINANCE_VIEW, CrmData.DataScope.ASSIGNED)
        ), null));

        CrmAccessService.Actor eoActor = crmAccess.actor(empOps.getId());
        CrmAccessService.Actor opActor = crmAccess.actor(opsPartner.getId());
        CrmAccessService.Actor rpActor = crmAccess.actor(resPartner.getId());

        // 普通运营名下：一个普通客户 + 一个机密客户
        CrmData.Customer eoNormal = crmOps.saveCustomer(eoActor, null,
                new CrmData.CustomerInput("张三", CrmData.CustomerType.PERSON, "13812345678", "甲公司", "", empOps.getId(), CrmData.CustomerTier.NORMAL));
        CrmData.Customer eoConf = crmOps.saveCustomer(eoActor, null,
                new CrmData.CustomerInput("核心大客户", CrmData.CustomerType.COMPANY, "13999998888", "机密集团", "", empOps.getId(), CrmData.CustomerTier.CONFIDENTIAL));

        // 资源合伙人名下：一个客户 + 一条业务 + 一条营收
        CrmData.Customer rpCust = crmOps.saveCustomer(rpActor, null,
                new CrmData.CustomerInput("李四", CrmData.CustomerType.COMPANY, "13766665555", "资源客户", "", resPartner.getId(), CrmData.CustomerTier.VIP));
        String rpBizId = crmOps.saveBusiness(rpActor, null, new CrmData.BusinessInput(
                rpCust.id(), CrmData.BusinessKind.PRIVATE_BANQUET, "资源私宴", LocalDate.of(2026, 12, 8),
                CrmData.BusinessStatus.COMPLETED, resPartner.getId(), Set.of(), ""));
        String eoBizId = crmOps.saveBusiness(eoActor, null, new CrmData.BusinessInput(
                eoNormal.id(), CrmData.BusinessKind.SALON, "市场沙龙", LocalDate.of(2026, 12, 8),
                CrmData.BusinessStatus.COMPLETED, empOps.getId(), Set.of(), ""));

        crmFinance.save(adminActor, null, new CrmData.RevenueInput(rpBizId, LocalDate.of(2026, 12, 8),
                new BigDecimal("8800.00"), CrmData.RevenueStatus.RECEIVED, "PAY-RP-01"));
        crmFinance.save(adminActor, null, new CrmData.RevenueInput(eoBizId, LocalDate.of(2026, 12, 8),
                new BigDecimal("5000.00"), CrmData.RevenueStatus.RECEIVED, "PAY-EO-01"));

        // 1. 获 ALL 范围（无机密权）的合伙人跨部门可见普通客户，不可见他人机密客户，禁止访问全局营收
        assertEquals(eoNormal.id(), crmOps.customer(opActor, eoNormal.id()).id());
        assertThrows(ResponseStatusException.class, () -> crmOps.customer(opActor, eoConf.id()));
        assertThrows(ResponseStatusException.class,
                () -> crmFinance.report(opActor, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 1, 20, null, null, null));

        // 2. 获 ASSIGNED + FINANCE_VIEW(ASSIGNED) 权限的合伙人仅看本人授权客户与关联营收，禁止看他人客户及写营收
        assertThrows(ResponseStatusException.class, () -> crmOps.customer(rpActor, eoNormal.id()));
        CrmData.RevenueReport rpReport = crmFinance.report(rpActor, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31), 1, 20, null, null, null);
        assertEquals(1, rpReport.entries().size());
        assertEquals("PAY-RP-01", rpReport.entries().get(0).referenceNo());
        assertEquals(new BigDecimal("8800.00"), crmOps.customerDetail(rpActor, rpCust.id()).stats().receivedTotal());
        assertEquals(1, crmOps.businessDetail(rpActor, rpBizId).payments().size());
        assertThrows(ResponseStatusException.class, () -> crmFinance.save(rpActor, null,
                new CrmData.RevenueInput(rpBizId, LocalDate.of(2026, 12, 8), BigDecimal.TEN, CrmData.RevenueStatus.RECEIVED, "X")));

        // 3. 股东调用 /api/directory 隐藏员工明文手机号
        String shToken = auth.authenticate("股东甲", "test-pass-123");
        JsonNode dir = json.readTree(mvc.perform(get("/api/directory").header("Authorization", "Bearer " + shToken))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        for (JsonNode contact : dir) {
            assertTrue(contact.get("phone").isNull());
        }

        // 4. App 导出分级脱敏：普通运营掩码手机号，管理员/创始人保留明文（列 4 为负责部门，列 5 为联系电话）
        byte[] maskedXlsx = crmExport.exportAppCustomersAndBusiness(eoActor);
        try (var wb = WorkbookFactory.create(new ByteArrayInputStream(maskedXlsx))) {
            assertEquals("138****5678", wb.getSheet("客户档案").getRow(1).getCell(5).getStringCellValue());
        }
        byte[] plainXlsx = crmExport.exportAppCustomersAndBusiness(adminActor);
        try (var wb = WorkbookFactory.create(new ByteArrayInputStream(plainXlsx))) {
            boolean foundPlain = false;
            for (int r = 1; r <= wb.getSheet("客户档案").getLastRowNum(); r++) {
                if ("13812345678".equals(wb.getSheet("客户档案").getRow(r).getCell(5).getStringCellValue())) {
                    foundPlain = true;
                }
            }
            assertTrue(foundPlain);
        }

        // 5. 营收导出与员工参与导出写入脱敏审计日志
        String admToken = auth.authenticate("管理员", "test-pass-123");
        mvc.perform(get("/api/crm/revenue/export?from=2026-12-01&to=2026-12-31")
                        .header("Authorization", "Bearer " + admToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/crm/staff/participation/export?from=2026-01-01&to=2026-12-31")
                        .header("Authorization", "Bearer " + admToken))
                .andExpect(status().isOk());
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM operation_logs WHERE action = '导出营收台账'", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM operation_logs WHERE action = '导出员工参与统计'", Long.class));
    }
}
