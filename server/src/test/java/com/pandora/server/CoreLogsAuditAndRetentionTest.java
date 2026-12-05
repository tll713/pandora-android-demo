package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.config.DataSeeder;
import com.pandora.server.model.Tag;
import com.pandora.server.model.Task;
import com.pandora.server.model.User;
import com.pandora.server.model.WorkLog;
import com.pandora.server.model.WorkspaceNotification;
import com.pandora.server.repository.LogCommentRepository;
import com.pandora.server.repository.OperationLogRepository;
import com.pandora.server.repository.TagRepository;
import com.pandora.server.repository.TaskRepository;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.repository.WorkLogRepository;
import com.pandora.server.repository.WorkspaceNotificationRepository;
import com.pandora.server.service.AuthService;
import com.pandora.server.service.NotificationService;
import com.pandora.server.service.WriteReceiptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:core-audit-test;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
        "spring.jpa.show-sql=false", "debug=false", "logging.level.root=WARN",
        "pandora.security.allowed-origins=http://192.168.10.25:5173",
        "server.forward-headers-strategy=none",
        "pandora.login.max-failures=5"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CoreLogsAuditAndRetentionTest {
    @MockBean DataSeeder seeder;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AuthService auth;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired WorkLogRepository workLogs;
    @Autowired LogCommentRepository logComments;
    @Autowired TagRepository tags;
    @Autowired TaskRepository tasks;
    @Autowired OperationLogRepository operationLogs;
    @Autowired WorkspaceNotificationRepository notificationRepo;
    @Autowired NotificationService notificationService;
    @Autowired WriteReceiptService writeReceipts;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void initDefaults() {
        jdbc.execute("ALTER TABLE tasks ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP");
    }

    private User ensureUser(String id, String name, User.Role role, String dept) {
        return users.findById(id).orElseGet(() -> {
            User u = new User();
            u.setId(id);
            u.setName(name);
            u.setDepartment(dept);
            u.setRole(role);
            u.setPasswordHash(encoder.encode("pass-123456"));
            u.setEnabled(true);
            return users.saveAndFlush(u);
        });
    }

    @Test
    void logEditPreservesOmittedTaskAndTagAndRecordsVersionTagSnapshot() throws Exception {
        ensureUser("c1-emp", "日志保值员工", User.Role.EMPLOYEE, "研发部");
        String empToken = auth.authenticate("日志保值员工", "pass-123456");

        Tag tag = new Tag();
        tag.setId("tag-keep-1");
        tag.setName("保留标签");
        tag.setColor("#336699");
        tags.saveAndFlush(tag);

        Task task = new Task();
        task.setId("task-keep-1");
        task.setTitle("保留关联任务");
        task.setCreatorId("c1-emp");
        task.setPriority(Task.Priority.MEDIUM);
        task.setStatus(Task.Status.TODO);
        task.setDueAt(LocalDateTime.now().plusDays(1));
        tasks.saveAndFlush(task);

        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        String createBody = json.writeValueAsString(Map.of("values", Map.of(
                "date", today, "title", "初始日报", "content", "【今日完成】\n初始完成",
                "taskId", "task-keep-1", "tagId", "tag-keep-1"
        )));
        JsonNode created = json.readTree(mvc.perform(post("/api/logs")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON).content(createBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String logId = created.get("id").asText();
        assertEquals("task-keep-1", created.get("taskId").asText());
        assertEquals("tag-keep-1", created.get("tagId").asText());

        // Edit without taskId and tagId keys -> must preserve both and snapshot tagId in log_versions
        String editBody = json.writeValueAsString(Map.of("logId", logId, "values", Map.of(
                "date", today, "title", "更新日报", "content", "【今日完成】\n更新后内容"
        )));
        JsonNode edited = json.readTree(mvc.perform(post("/api/logs")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON).content(editBody))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals("task-keep-1", edited.get("taskId").asText());
        assertEquals("tag-keep-1", edited.get("tagId").asText());
        assertEquals("tag-keep-1", edited.path("versions").get(0).path("tagId").asText());
    }

    @Test
    void commentSupportsLongLogIdsAndIdempotencyKey() throws Exception {
        ensureUser("c1-admin", "日志评阅管理", User.Role.ADMIN, "管理中心");
        ensureUser("c1-author", "日志作者长ID", User.Role.EMPLOYEE, "研发部");
        String adminToken = auth.authenticate("日志评阅管理", "pass-123456");

        String longLogId = "log-" + "a".repeat(46); // 50 chars
        WorkLog log = new WorkLog();
        log.setId(longLogId);
        log.setAuthorId("c1-author");
        log.setDate(LocalDate.now(ZoneId.of("Asia/Shanghai")));
        log.setTitle("超长ID日志");
        log.setContent("【今日完成】\n测试长ID评论");
        workLogs.saveAndFlush(log);

        String key = UUID.randomUUID().toString().replace("-", "");
        String payload = json.writeValueAsString(Map.of("content", "审阅通过，请继续"));
        JsonNode first = json.readTree(mvc.perform(post("/api/logs/" + longLogId + "/comments")
                        .header("Authorization", "Bearer " + adminToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode replay = json.readTree(mvc.perform(post("/api/logs/" + longLogId + "/comments")
                        .header("Authorization", "Bearer " + adminToken)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());

        assertEquals(first.get("id").asText(), replay.get("id").asText());
        assertTrue(first.get("id").asText().length() > 36);
        assertEquals(1, logComments.findByLogIdOrderByCreatedAtDesc(longLogId).size());
    }

    @Test
    void auditCoversDeleteTodoWithoutLeakingTitleAndAdminUpdateUserAndHighlights() throws Exception {
        ensureUser("c1-audit-admin", "审计管理员", User.Role.ADMIN, "管理中心");
        User target = ensureUser("c1-audit-emp", "被编辑成员", User.Role.EMPLOYEE, "研发部");
        String adminToken = auth.authenticate("审计管理员", "pass-123456");
        String empToken = auth.authenticate("被编辑成员", "pass-123456");

        String secretTitle = "绝密个人私人安排-不要写入日志";
        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        JsonNode todo = json.readTree(mvc.perform(post("/api/todos")
                        .header("Authorization", "Bearer " + empToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("date", today, "title", secretTitle))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        mvc.perform(delete("/api/todos/" + todo.get("id").asText())
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isOk());

        mvc.perform(put("/api/admin/users/" + target.getId())
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "name", "被编辑成员", "phone", "13900139099", "department", "产品部",
                                "role", "EMPLOYEE", "enabled", true))))
                .andExpect(status().isOk());

        JsonNode hl = json.readTree(mvc.perform(post("/api/admin/highlights")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "kind", "company", "position", 9, "title", "审计测试事件", "content", "事件内容", "enabled", true))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        mvc.perform(delete("/api/admin/highlights/" + hl.get("id").asText())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());

        var logs = operationLogs.findAll();
        assertTrue(logs.stream().anyMatch(l -> "删除每日事项".equals(l.getAction())));
        assertTrue(logs.stream().noneMatch(l -> String.valueOf(l.getTarget()).contains(secretTitle)
                || String.valueOf(l.getSummary()).contains(secretTitle)), "personal todo title must never leak to operation_logs");
        assertTrue(logs.stream().anyMatch(l -> "编辑成员".equals(l.getAction()) && "被编辑成员".equals(l.getTarget())));
        assertTrue(logs.stream().anyMatch(l -> "新增十大内容".equals(l.getAction()) && "审计测试事件".equals(l.getTarget())));
        assertTrue(logs.stream().anyMatch(l -> "删除十大内容".equals(l.getAction())));
    }

    @Test
    void extraConfiguredOriginIsAllowedAndUnlistedOriginIsRejected() throws Exception {
        mvc.perform(options("/api/tags")
                        .header("Origin", "http://192.168.10.25:5173")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://192.168.10.25:5173"));

        mvc.perform(options("/api/tags")
                        .header("Origin", "https://evil.example.com")
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void spoofedForwardedForCannotBypassLoginRateLimitWhenForwardHeadersDisabled() throws Exception {
        ensureUser("c1-lock-emp", "防爆破测试号", User.Role.EMPLOYEE, "研发部");
        for (int i = 0; i < 6; i++) {
            var req = post("/api/auth/login")
                    .header("X-Forwarded-For", "203.0.113." + (10 + i))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("identifier", "防爆破测试号", "password", "wrong-pass-" + i)));
            if (i < 5) {
                mvc.perform(req).andExpect(status().isBadRequest());
            } else {
                mvc.perform(req).andExpect(status().isTooManyRequests());
            }
        }
    }

    @Test
    void retentionTasksPurgeExpiredReceiptsAndNotificationsAndKeepRecentOnes() {
        String oldKey = "old-receipt-" + UUID.randomUUID();
        String freshKey = "fresh-receipt-" + UUID.randomUUID();
        jdbc.update("INSERT INTO write_receipts (receipt_key, body_hash, resource_id, created_at) VALUES (?, ?, ?, ?)",
                oldKey, "hash", "res-old", Timestamp.from(Instant.now().minus(10, ChronoUnit.DAYS)));
        jdbc.update("INSERT INTO write_receipts (receipt_key, body_hash, resource_id, created_at) VALUES (?, ?, ?, ?)",
                freshKey, "hash", "res-fresh", Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)));

        writeReceipts.removeExpired();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM write_receipts WHERE receipt_key = ?", Integer.class, oldKey));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM write_receipts WHERE receipt_key = ?", Integer.class, freshKey));

        WorkspaceNotification oldNotif = new WorkspaceNotification();
        oldNotif.setId("notif-old-" + UUID.randomUUID().toString().substring(0, 8));
        oldNotif.setRecipientId("u1");
        oldNotif.setKind("tasks");
        oldNotif.setTargetId("t1");
        oldNotif.setTitle("旧通知");
        oldNotif.setSummary("91天前");
        oldNotif.setCreatedAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")).minusDays(95));
        notificationRepo.saveAndFlush(oldNotif);

        WorkspaceNotification freshNotif = new WorkspaceNotification();
        freshNotif.setId("notif-fresh-" + UUID.randomUUID().toString().substring(0, 8));
        freshNotif.setRecipientId("u1");
        freshNotif.setKind("tasks");
        freshNotif.setTargetId("t1");
        freshNotif.setTitle("新通知");
        freshNotif.setSummary("1天前");
        freshNotif.setCreatedAt(LocalDateTime.now(ZoneId.of("Asia/Shanghai")).minusDays(1));
        notificationRepo.saveAndFlush(freshNotif);

        notificationService.purgeExpired();
        assertFalse(notificationRepo.existsById(oldNotif.getId()));
        assertTrue(notificationRepo.existsById(freshNotif.getId()));
    }

    @Test
    void taskRequestPreservesProposeReasonSeparatelyAndAuditLogsReadableTitle() throws Exception {
        ensureUser("c1-lead", "申请原因团队长", User.Role.TEAM_LEAD, "研发部");
        ensureUser("c1-mgr", "申请原因经理", User.Role.DEPT_MANAGER, "研发部");
        String leadToken = auth.authenticate("申请原因团队长", "pass-123456");
        String mgrToken = auth.authenticate("申请原因经理", "pass-123456");

        String taskTitle = "季度复盘准备";
        String due = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusDays(2).withSecond(0).withNano(0).toString().substring(0, 16);
        String start = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).plusDays(1).withSecond(0).withNano(0).toString().substring(0, 16);

        // 1. Create request and approve -> audit log target must be task title
        JsonNode createdReq = json.readTree(mvc.perform(post("/api/tasks/requests")
                        .header("Authorization", "Bearer " + leadToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "kind", "create",
                                "values", Map.of("title", taskTitle, "detail", "初始说明", "priority", "medium",
                                        "startAt", start, "dueAt", due, "owners", java.util.List.of("c1-lead"))
                        ))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String createReqId = createdReq.get("id").asText();
        String taskId = createdReq.get("taskId").asText();

        mvc.perform(post("/api/tasks/requests/" + createReqId + "/review")
                        .header("Authorization", "Bearer " + mgrToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("approve", true, "reason", "同意创建"))))
                .andExpect(status().isOk());

        // 2. Edit request WITH proposeReason -> reject -> both proposeReason and rejection reason preserved
        String editTitle = "季度复盘准备-更新";
        JsonNode editReq = json.readTree(mvc.perform(post("/api/tasks/requests")
                        .header("Authorization", "Bearer " + leadToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "kind", "edit",
                                "taskId", taskId,
                                "proposeReason", "客户提前了复盘时间，需同步调整",
                                "reviewers", java.util.List.of("c1-mgr"),
                                "values", Map.of("title", editTitle, "detail", "更新说明", "priority", "high",
                                        "startAt", start, "dueAt", due, "owners", java.util.List.of("c1-lead"))
                        ))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("客户提前了复盘时间，需同步调整", editReq.get("proposeReason").asText());

        JsonNode rejected = json.readTree(mvc.perform(post("/api/tasks/requests/" + editReq.get("id").asText() + "/review")
                        .header("Authorization", "Bearer " + mgrToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("approve", false, "reason", "请补充参会名单"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("客户提前了复盘时间，需同步调整", rejected.get("proposeReason").asText());
        assertEquals("请补充参会名单", rejected.get("reason").asText());

        // 3. Delete request WITHOUT proposeReason -> withdraw -> audit log target is readable title
        JsonNode deleteReq = json.readTree(mvc.perform(post("/api/tasks/requests")
                        .header("Authorization", "Bearer " + leadToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "kind", "delete",
                                "taskId", taskId,
                                "reviewers", java.util.List.of("c1-mgr")
                        ))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertTrue(deleteReq.path("proposeReason").isNull());

        mvc.perform(post("/api/tasks/requests/" + deleteReq.get("id").asText() + "/withdraw")
                        .header("Authorization", "Bearer " + leadToken))
                .andExpect(status().isOk());

        var logs = operationLogs.findAll();
        assertTrue(logs.stream().anyMatch(l -> "通过任务申请".equals(l.getAction()) && taskTitle.equals(l.getTarget())));
        assertTrue(logs.stream().anyMatch(l -> "驳回任务申请".equals(l.getAction()) && editTitle.equals(l.getTarget())));
        assertTrue(logs.stream().anyMatch(l -> "撤回任务申请".equals(l.getAction()) && taskTitle.equals(l.getTarget())));
        assertTrue(logs.stream().noneMatch(l -> java.util.Set.of("通过任务申请", "驳回任务申请", "撤回任务申请").contains(l.getAction())
                && taskId.equals(l.getTarget())), "audit target should use readable title instead of raw taskId");
    }
}
