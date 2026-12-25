package com.pandora.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.model.*;
import com.pandora.server.repository.*;
import com.pandora.server.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:security-concurrency;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never", "logging.level.root=WARN"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SecurityAndConcurrencyTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired TaskRepository tasks;
    @Autowired TaskOwnerRepository taskOwners;
    @Autowired TaskHistoryRepository taskHistory;
    @Autowired ChangeRequestRepository requests;
    @Autowired TaskService service;
    @Autowired LogService logs;
    @Autowired AuthService auth;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService accounts;
    @Autowired WorkLogRepository workLogs;
    @Autowired PinRepository pins;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    User admin, founder, employee, teamLead;

    @BeforeEach
    void setup() {
        // 并发用例必须提交真实独立事务，不能使用类级 @Transactional 回滚隔离。
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        try {
            for (String table : jdbc.queryForList("SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = 'PUBLIC'", String.class))
                jdbc.execute("TRUNCATE TABLE \"" + table + "\"");
        } finally {
            jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
        jdbc.execute("ALTER TABLE tasks ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP");
        String department = "部门-" + UUID.randomUUID().toString().substring(0, 8);
        admin = member(User.Role.ADMIN, department);
        founder = member(User.Role.FOUNDER, department);
        teamLead = member(User.Role.TEAM_LEAD, department);
        employee = member(User.Role.EMPLOYEE, department);
    }

    User member(User.Role role, String department) {
        User u = new User();
        u.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 30));
        u.setName(u.getId()); u.setRole(role); u.setDepartment(department);
        u.setPhone("1" + ThreadLocalRandom.current().nextLong(1000000000L, 9999999999L));
        u.setPasswordHash(encoder.encode("test-pass-123"));
        return users.saveAndFlush(u);
    }

    Map<String, Object> values(String title) {
        return Map.of("title", title, "owners", List.of(employee.getId()), "dueAt", "2027-01-10T18:00", "priority", "medium");
    }

    String createTask(User... additionalOwners) {
        Map<String, Object> input = new HashMap<>(values("并发任务"));
        List<String> owners = new ArrayList<>();
        owners.add(employee.getId());
        for (User owner : additionalOwners) owners.add(owner.getId());
        input.put("owners", owners);
        ChangeRequest r = service.requestTaskChange(admin, "create", input, null);
        service.reviewTaskChange(founder, r.getId(), true, "");
        return r.getTaskId();
    }

    @Test
    void publicRegistrationCannotCreateAccountsOrReadWorkspace() throws Exception {
        long before = users.count();
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content("{\"phone\":\"13999990001\",\"password\":\"test-pass-123\"}"))
            .andExpect(status().isForbidden()).andExpect(jsonPath("$.token").doesNotExist());
        assertEquals(before, users.count());
        for (String path : List.of("/api/workspace", "/api/auth/me"))
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(put("/api/auth/profile").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void personalProfileCannotChangeAuthorizationScope() throws Exception {
        User manager = member(User.Role.DEPT_MANAGER, "部门甲");
        User outsider = member(User.Role.EMPLOYEE, "部门乙");
        logs.saveLog(outsider, Map.of("date", LocalDate.now().toString(), "content", "其他部门机密"), null);
        String token = auth.authenticate(manager.getName(), "test-pass-123");
        for (String key : List.of("department", "role", "phone", "enabled")) {
            var body = new HashMap<String, String>(Map.of("name", manager.getName(), "gender", "男", "idNumber", "11010119900101001X"));
            body.put(key, key.equals("department") ? "部门乙" : "ADMIN");
            mvc.perform(put("/api/auth/profile").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andExpect(status().isForbidden());
        }
        assertEquals("部门甲", users.findById(manager.getId()).orElseThrow().getDepartment());
        mvc.perform(get("/api/workspace").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.db.logs").isEmpty());
        mvc.perform(put("/api/auth/profile").header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("name", "已补充资料", "gender", "男", "idNumber", "11010119900101001X"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.department").value("部门甲"));
    }

    @Test
    void concurrentReviewsOnlyApplyOneDecision() throws Exception {
        String taskId = createTask();
        ChangeRequest request = service.requestTaskChange(admin, "edit", values("独立审核"), taskId);
        request.setReviewersJson(null); request.setReviewsJson(null); requests.saveAndFlush(request);
        List<Boolean> results = race(
            () -> service.reviewTaskChange(admin, request.getId(), true, ""),
            () -> service.reviewTaskChange(founder, request.getId(), false, "需调整"));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        ChangeRequest saved = requests.findById(request.getId()).orElseThrow();
        assertEquals(saved.getStatus() == ChangeRequest.Status.APPROVED ? "独立审核" : "并发任务",
                tasks.findById(request.getTaskId()).orElseThrow().getTitle());
    }

    @Test
    void concurrentChangesCannotCreateTwoPendingRequests() throws Exception {
        String id = createTask();
        List<Boolean> results = race(
            () -> service.requestTaskChange(admin, "edit", values("新名称"), id),
            () -> service.requestTaskChange(founder, "delete", null, id));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, requests.findByStatus(ChangeRequest.Status.PENDING).stream().filter(r -> id.equals(r.getTaskId())).count());
    }

    @Test
    void completionCannotBeOverwrittenByConcurrentProgress() throws Exception {
        String id = createTask();
        race(() -> service.completeTask(employee, id), () -> service.updateTaskDetail(employee, id, "进展记录"));
        Task saved = tasks.findById(id).orElseThrow();
        assertEquals(Task.Status.DONE, saved.getStatus());
        assertNotNull(saved.getCompletedAt());
        assertEquals(1, taskHistory.findByTaskIdOrderByAtAsc(id).stream().filter(h -> h.getText().contains("标记任务完成")).count());
    }

    private String avatar() throws Exception {
        var image = new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpg", bytes);
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private void disable(User target) {
        accounts.updateUser(admin, target.getId(), target.getName(), target.getPhone(), null, null,
                target.getDepartment(), target.getRole().name(), false);
    }

    @Test
    void staleAvatarProfileAndPasswordWritesCannotRestoreOldCredentialsOrReenableAccount() throws Exception {
        String token = auth.authenticate(employee.getName(), "test-pass-123");
        User stale = users.findById(employee.getId()).orElseThrow();
        accounts.resetPassword(admin, employee.getId(), "new-password-456");
        String image = avatar();
        accounts.updateAvatar(stale, image);
        accounts.updateProfile(stale, employee.getName(), "男", "11010119900101001X");
        assertThrows(IllegalArgumentException.class, () -> accounts.changePassword(stale, "test-pass-123", "try-to-restore-789"));
        User saved = users.findById(employee.getId()).orElseThrow();
        assertTrue(encoder.matches("new-password-456", saved.getPasswordHash()));
        assertTrue(saved.getAuthVersion() > stale.getAuthVersion());
        assertNull(auth.validateToken(token));
        assertThrows(IllegalArgumentException.class, () -> auth.authenticate(employee.getName(), "test-pass-123"));
        disable(saved);
        assertThrows(IllegalArgumentException.class, () -> accounts.updateAvatar(stale, image));
        assertThrows(IllegalArgumentException.class, () -> accounts.updateProfile(stale, "旧请求", "男", "11010119900101001X"));
        assertFalse(users.findById(employee.getId()).orElseThrow().isEnabled());
        assertNull(auth.validateToken(token));
    }

    @Test
    void concurrentAvatarAndAccountMaintenanceKeepDisableAndResetEffective() throws Exception {
        String token = auth.authenticate(employee.getName(), "test-pass-123"), image = avatar();
        race(() -> accounts.updateAvatar(employee, image), () -> {
            accounts.resetPassword(admin, employee.getId(), "reset-password-456");
            disable(employee); return null;
        });
        User saved = users.findById(employee.getId()).orElseThrow();
        assertFalse(saved.isEnabled());
        assertTrue(encoder.matches("reset-password-456", saved.getPasswordHash()));
        assertEquals(2, saved.getAuthVersion());
        assertNull(auth.validateToken(token));
    }

    @Test
    void accountEditRefreshesAnAlreadyManagedUserBeforeSaving() throws Exception {
        String image = avatar();
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            User cached = users.findById(employee.getId()).orElseThrow();
            try (var pool = Executors.newSingleThreadExecutor()) {
                pool.submit(() -> accounts.updateAvatar(employee, image)).get(10, TimeUnit.SECONDS);
            } catch (Exception e) { throw new RuntimeException(e); }
            assertNull(cached.getAvatarStorageKey(), "simulate an old OSIV entity");
            accounts.updateUser(admin, employee.getId(), employee.getName(), employee.getPhone(), null, null,
                    employee.getDepartment(), "EMPLOYEE", true);
        });
        User updated = users.findById(employee.getId()).orElseThrow();
        assertNotNull(updated.getAvatarStorageKey());
        assertNotNull(updated.getAvatarSha256());
        assertNull(updated.getAvatarData());
    }

    @Test
    void concurrentLogEditsPreserveBothSavedContentsInVersionHistory() throws Exception {
        String today = LocalDate.now().toString();
        WorkLog original = logs.saveLog(employee, Map.of("date", today, "content", "原始日报"), null);
        List<Boolean> results = race(
                () -> logs.saveLog(employee, Map.of("date", today, "content", "并发内容甲"), original.getId()),
                () -> logs.saveLog(employee, Map.of("date", today, "content", "并发内容乙"), original.getId()));
        assertEquals(List.of(true, true), results);
        WorkLog saved = workLogs.findById(original.getId()).orElseThrow();
        Set<String> contents = new HashSet<>(); contents.add(saved.getContent());
        var versions = jdbc.queryForList("SELECT content FROM log_versions WHERE log_id = ?", String.class, saved.getId());
        contents.addAll(versions);
        assertEquals(Set.of("原始日报", "并发内容甲", "并发内容乙"), contents);
        assertEquals(2, versions.size());
    }

    @Test
    void editingLogContentPreservesCompletedTaskAndAllowsExplicitUnlink() {
        String taskId = createTask();
        String today = LocalDate.now().toString();
        WorkLog log = logs.saveLog(employee, Map.of("date", today, "content", "原始日报", "taskId", taskId), null);
        service.completeTask(employee, taskId);

        logs.saveLog(employee, Map.of("date", today, "content", "补充进展"), log.getId());
        assertEquals(taskId, workLogs.findById(log.getId()).orElseThrow().getTaskId());

        logs.saveLog(employee, Map.of("date", today, "content", "补充进展", "taskId", ""), log.getId());
        assertEquals("", workLogs.findById(log.getId()).orElseThrow().getTaskId());
    }

    @Test
    void concurrentFirstLogWritesProduceOneDailyLogAndKeepTheOtherVersion() throws Exception {
        String today = LocalDate.now().toString();
        assertEquals(List.of(true, true), race(
                () -> logs.saveLog(employee, Map.of("date", today, "content", "首次内容甲"), null),
                () -> logs.saveLog(employee, Map.of("date", today, "content", "首次内容乙"), null)));
        WorkLog saved = workLogs.findByAuthorIdAndDate(employee.getId(), LocalDate.now()).orElseThrow();
        var versions = jdbc.queryForList("SELECT content FROM log_versions WHERE log_id = ?", String.class, saved.getId());
        assertEquals(1, versions.size());
        assertEquals(Set.of("首次内容甲", "首次内容乙"), Set.of(saved.getContent(), versions.getFirst()));
    }

    @Test
    void duplicateConcurrentCreateRequestsShareOnePendingRequest() throws Exception {
        var input = values("双击提交");
        assertEquals(List.of(true, true), race(
                () -> service.requestTaskChange(employee, "create", input, null),
                () -> service.requestTaskChange(employee, "create", input, null)));
        var pending = requests.findByProposerId(employee.getId()).stream()
                .filter(r -> r.getStatus() == ChangeRequest.Status.PENDING).toList();
        assertEquals(1, pending.size());
        service.reviewTaskChange(teamLead, pending.getFirst().getId(), true, "");
        assertTrue(tasks.existsById(pending.getFirst().getTaskId()));
    }

    @Test
    void archivedPinsAreRemovedAndLegacyInvalidPinsDoNotConsumeTheQuota() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 11; i++) ids.add(createTask());
        for (int i = 0; i < 10; i++) service.togglePin(employee, ids.get(i));
        ChangeRequest deletion = service.requestTaskChange(admin, "delete", null, ids.getFirst());
        service.reviewTaskChange(founder, deletion.getId(), true, "");
        assertTrue(pins.findByUserIdAndTaskId(employee.getId(), ids.getFirst()).isEmpty());
        assertEquals(9, service.getUserPins(employee.getId()).size());
        Pin stale = new Pin(); stale.setUserId(employee.getId()); stale.setTaskId(ids.getFirst()); pins.saveAndFlush(stale);
        assertEquals(9, service.togglePin(employee, ids.getFirst()).size(), "an unavailable task can still be unpinned");
        Pin legacy = new Pin(); legacy.setUserId(employee.getId()); legacy.setTaskId(ids.getFirst()); pins.saveAndFlush(legacy);
        assertEquals(10, service.togglePin(employee, ids.getLast()).size());
        assertTrue(pins.findByUserIdAndTaskId(employee.getId(), ids.getFirst()).isEmpty());
    }

    @Test
    void disabledOwnerBlocksCreateAndEditApprovalButAllowsRejection() {
        ChangeRequest creation = service.requestTaskChange(admin, "create", values("待审批创建"), null);
        disable(employee);
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, creation.getId(), true, ""));
        assertFalse(tasks.existsById(creation.getTaskId()));
        assertEquals(ChangeRequest.Status.PENDING, requests.findById(creation.getId()).orElseThrow().getStatus());
        service.reviewTaskChange(founder, creation.getId(), false, "负责人已停用，请更换");
        accounts.updateUser(admin, employee.getId(), employee.getName(), employee.getPhone(), null, null,
                employee.getDepartment(), "EMPLOYEE", true);
        String id = createTask();
        ChangeRequest edit = service.requestTaskChange(admin, "edit", values("待审批修改"), id);
        disable(employee);
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, edit.getId(), true, ""));
        assertEquals("并发任务", tasks.findById(id).orElseThrow().getTitle());
        service.reviewTaskChange(founder, edit.getId(), false, "更换负责人后重新申请");
    }

    @Test
    void withdrawingAfterReviewerDisablePreservesVotesAndAllowsResubmission() throws Exception {
        User departmentManager = member(User.Role.DEPT_MANAGER, employee.getDepartment());
        String taskId = createTask(departmentManager);
        ChangeRequest pending = service.requestTaskChange(departmentManager, "delete", null, taskId,
                List.of(founder.getId(), employee.getId()));
        String endpoint = "/api/tasks/requests/" + pending.getId() + "/withdraw";
        String adminToken = auth.authenticate(admin.getName(), "test-pass-123");
        String reviewerToken = auth.authenticate(employee.getName(), "test-pass-123");
        mvc.perform(post(endpoint).header("Authorization", "Bearer " + adminToken)).andExpect(status().isBadRequest());
        mvc.perform(post(endpoint).header("Authorization", "Bearer " + reviewerToken)).andExpect(status().isBadRequest());

        service.reviewTaskChange(founder, pending.getId(), true, "同意归档");
        disable(employee);
        mvc.perform(post(endpoint).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("withdrawn"))
                .andExpect(jsonPath("$.reviews[0].reason").value("同意归档"));
        assertFalse(tasks.findById(taskId).orElseThrow().getDeleted());
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(employee, pending.getId(), true, ""));

        ChangeRequest replacement = service.requestTaskChange(departmentManager, "delete", null, taskId, List.of(founder.getId()));
        assertEquals(ChangeRequest.Status.WITHDRAWN, service.withdrawTaskChange(departmentManager, replacement.getId()).getStatus());
    }

    @Test
    void deletionRequiresTaskParticipationForNonGlobalManagers() throws Exception {
        String taskId = createTask();
        User manager = member(User.Role.DEPT_MANAGER, employee.getDepartment());
        User teamLead = member(User.Role.TEAM_LEAD, employee.getDepartment());
        for (User requester : List.of(manager, teamLead)) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.requestTaskChange(requester, "delete", null, taskId, List.of(founder.getId())));
        }

        ChangeRequest edit = service.requestTaskChange(manager, "edit", values("保留原编辑权限"), taskId,
                List.of(founder.getId()));
        assertEquals(ChangeRequest.Status.PENDING, edit.getStatus());
        service.withdrawTaskChange(manager, edit.getId());

        String managerToken = auth.authenticate(manager.getName(), "test-pass-123");
        mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + managerToken)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "kind", "delete", "taskId", taskId, "reviewers", List.of(founder.getId())))))
                .andExpect(status().isBadRequest());

        String participatingTaskId = createTask(manager);
        ChangeRequest participating = service.requestTaskChange(manager, "delete", null, participatingTaskId,
                List.of(founder.getId()));
        assertEquals(ChangeRequest.Status.PENDING, participating.getStatus());
        service.withdrawTaskChange(manager, participating.getId());

        for (User global : List.of(admin, founder)) {
            User reviewer = global == admin ? founder : admin;
            ChangeRequest deletion = service.requestTaskChange(global, "delete", null, taskId, List.of(reviewer.getId()));
            assertEquals(ChangeRequest.Status.PENDING, deletion.getStatus());
            service.withdrawTaskChange(global, deletion.getId());
        }
    }

    @Test
    void finalApprovalChecksCurrentAssignmentScopeForCreateAndEdit() {
        String taskId = createTask();
        User manager = member(User.Role.DEPT_MANAGER, employee.getDepartment());
        admin.setEnabled(false); users.saveAndFlush(admin);
        ChangeRequest creation = service.requestTaskChange(manager, "create", values("等待调岗后审批"), null);
        admin.setEnabled(true); users.saveAndFlush(admin);
        ChangeRequest edit = service.requestTaskChange(manager, "edit", values("等待调岗后修改"), taskId, List.of(founder.getId()));
        accounts.updateUser(admin, employee.getId(), employee.getName(), employee.getPhone(), null, null,
                "其他部门", employee.getRole().name(), true);

        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, creation.getId(), true, ""));
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, edit.getId(), true, ""));
        for (ChangeRequest request : List.of(creation, edit)) {
            ChangeRequest stored = requests.findById(request.getId()).orElseThrow();
            assertEquals(ChangeRequest.Status.PENDING, stored.getStatus());
            assertTrue(service.reviews(stored).isEmpty());
        }
        assertFalse(tasks.existsById(creation.getTaskId()));
        assertEquals("并发任务", tasks.findById(taskId).orElseThrow().getTitle());
    }

    @Test
    void concurrentPinAndArchiveCannotLeaveAnArchivedPin() throws Exception {
        String id = createTask();
        ChangeRequest deletion = service.requestTaskChange(admin, "delete", null, id);
        race(() -> service.togglePin(employee, id),
                () -> service.reviewTaskChange(founder, deletion.getId(), true, ""));
        assertTrue(tasks.findById(id).orElseThrow().getDeleted());
        assertTrue(pins.findByUserIdAndTaskId(employee.getId(), id).isEmpty());
        assertTrue(service.getUserPins(employee.getId()).isEmpty());
    }

    @Test
    void selectedReviewersMustAllApproveAndCannotRepeatOrBeReplaced() {
        String taskId = createTask();
        User other = member(User.Role.ADMIN, "审核部");
        ChangeRequest r = service.requestTaskChange(teamLead, "edit", values("会签修改"), taskId,
                List.of(admin.getId(), founder.getId(), admin.getId()));
        assertEquals(2, service.reviewers(r).size());
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(other, r.getId(), true, ""));
        ChangeRequest partial = service.reviewTaskChange(admin, r.getId(), true, "已核对");
        assertEquals(ChangeRequest.Status.PENDING, partial.getStatus());
        assertEquals(1, service.reviews(partial).size());
        assertEquals("并发任务", tasks.findById(r.getTaskId()).orElseThrow().getTitle());
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(admin, r.getId(), true, "重复"));
        assertEquals(ChangeRequest.Status.APPROVED, service.reviewTaskChange(founder, r.getId(), true, "同意").getStatus());
        assertEquals("会签修改", tasks.findById(r.getTaskId()).orElseThrow().getTitle());
        assertEquals(2, service.reviews(requests.findById(r.getId()).orElseThrow()).size());
    }

    @Test
    void invalidReviewerListsAreRejectedAndLegacyRequestsRemainReviewable() {
        User disabled = member(User.Role.ADMIN, "已停用");
        disabled.setEnabled(false); users.saveAndFlush(disabled);
        String taskId = createTask();
        for (Object selection : List.of(List.of(), List.of(disabled.getId()), List.of("missing"), "admin", List.of(123))) {
            assertThrows(IllegalArgumentException.class, () -> service.requestTaskChange(admin, "edit", values("非法"), taskId, selection));
        }
        assertThrows(IllegalArgumentException.class, () -> service.requestTaskChange(admin, "edit", values("自审"), taskId, List.of(admin.getId())));
        ChangeRequest legacy = service.requestTaskChange(admin, "create", values("旧版兼容"), null);
        legacy.setReviewersJson(null); legacy.setReviewsJson(null); requests.saveAndFlush(legacy);
        assertEquals(ChangeRequest.Status.APPROVED, service.reviewTaskChange(founder, legacy.getId(), true, "").getStatus());
    }

    @Test
    void rejectionEndsMultiReviewerDeletionWithoutChangingTask() {
        String id = createTask();
        User other = member(User.Role.ADMIN, "审核部");
        ChangeRequest r = service.requestTaskChange(admin, "delete", null, id, List.of(founder.getId(), other.getId()));
        service.reviewTaskChange(founder, r.getId(), true, "同意归档");
        assertFalse(tasks.findById(id).orElseThrow().getDeleted());
        assertEquals(ChangeRequest.Status.REJECTED, service.reviewTaskChange(other, r.getId(), false, "继续执行").getStatus());
        assertFalse(tasks.findById(id).orElseThrow().getDeleted());
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, r.getId(), true, ""));
    }

    @Test
    void concurrentSelectedApprovalsApplyExactlyOnce() throws Exception {
        String taskId = createTask();
        ChangeRequest r = service.requestTaskChange(teamLead, "edit", values("并发会签"), taskId, List.of(admin.getId(), founder.getId()));
        assertEquals(List.of(true,true), race(() -> service.reviewTaskChange(admin, r.getId(), true, ""),
                () -> service.reviewTaskChange(founder, r.getId(), true, "")));
        ChangeRequest saved = requests.findById(r.getId()).orElseThrow();
        assertEquals(ChangeRequest.Status.APPROVED, saved.getStatus());
        assertEquals(2, service.reviews(saved).size());
        assertEquals(2, tasks.findById(r.getTaskId()).orElseThrow().getRevision());
    }

    @Test
    void failedFinalApprovalRollsBackOnlyThatReviewAndAllowsRejection() {
        String taskId = createTask();
        ChangeRequest r = service.requestTaskChange(teamLead, "edit", values("会签回滚"), taskId, List.of(admin.getId(), founder.getId()));
        service.reviewTaskChange(admin, r.getId(), true, "已通过");
        disable(employee);
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(founder, r.getId(), true, ""));
        ChangeRequest saved = requests.findById(r.getId()).orElseThrow();
        assertEquals(ChangeRequest.Status.PENDING, saved.getStatus());
        assertEquals(1, service.reviews(saved).size());
        assertTrue(service.canReviewRequest(founder, saved));
        service.reviewTaskChange(founder, r.getId(), false, "负责人已停用");
        assertEquals("并发任务", tasks.findById(r.getTaskId()).orElseThrow().getTitle());
    }

    @Test
    void reviewerSelectionAndProgressAreAvailableThroughApi() throws Exception {
        String taskId = createTask();
        String token = auth.authenticate(teamLead.getName(), "test-pass-123");
        mvc.perform(get("/api/workspace").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.db.allowedReviewers").isArray());
        var body = Map.of("kind", "edit", "taskId", taskId, "values", values("接口会签"), "reviewers", List.of(admin.getId(), founder.getId()));
        var response = mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.reviewers.length()").value(2)).andReturn();
        String id = json.readTree(response.getResponse().getContentAsString()).get("id").asText();
        String reviewerToken = auth.authenticate(admin.getName(), "test-pass-123");
        mvc.perform(post("/api/tasks/requests/" + id + "/review").header("Authorization", "Bearer " + reviewerToken)
            .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true,\"reason\":\"已核对\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("pending"))
            .andExpect(jsonPath("$.reviews[0].reviewer").value(admin.getId()));
        mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"edit\",\"taskId\":\"" + taskId + "\",\"reviewers\":null}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void ordinaryMembersAcrossDepartmentsCanReviewAssignedRequestsOnly() throws Exception {
        User colleague = member(User.Role.EMPLOYEE, "其他部门");
        User unrelated = member(User.Role.EMPLOYEE, "无关部门");
        assertTrue(service.getAllowedReviewers(admin).stream().anyMatch(u -> u.getId().equals(colleague.getId())));
        String taskId = createTask(), hiddenTaskId = createTask();
        ChangeRequest r = service.requestTaskChange(admin, "edit", values("成员会签"), taskId,
                List.of(employee.getId(), colleague.getId()));
        ChangeRequest hidden = service.requestTaskChange(admin, "edit", values("其他指定申请"), hiddenTaskId,
                List.of(founder.getId()));
        assertTrue(service.getVisibleRequests(employee).stream().anyMatch(v -> v.getId().equals(r.getId())));
        assertFalse(service.getVisibleRequests(employee).stream().anyMatch(v -> v.getId().equals(hidden.getId())));
        assertFalse(service.getVisibleRequests(unrelated).stream().anyMatch(v -> v.getId().equals(r.getId())));
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(unrelated, r.getId(), true, ""));
        String employeeToken = auth.authenticate(employee.getName(), "test-pass-123");
        mvc.perform(post("/api/tasks/requests/" + r.getId() + "/review").header("Authorization", "Bearer " + employeeToken)
            .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true,\"reason\":\"同意\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("pending"));
        assertEquals("并发任务", tasks.findById(r.getTaskId()).orElseThrow().getTitle());
        service.reviewTaskChange(colleague, r.getId(), true, "跨部门核对通过");
        assertEquals("成员会签", tasks.findById(r.getTaskId()).orElseThrow().getTitle());
        assertTrue(service.getVisibleRequests(colleague).stream().anyMatch(v -> v.getId().equals(r.getId())));
        assertThrows(IllegalArgumentException.class, () -> service.reviewTaskChange(employee, hidden.getId(), true, ""));
        ChangeRequest legacy = service.requestTaskChange(admin, "create", values("未指定申请"), null);
        assertFalse(service.canReviewRequest(employee, legacy));
    }

    @Test
    void deptManagerCannotSeeSameDeptFounderAdminOrPartnerTasksAndLogs() {
        String dept = "隔离部-" + UUID.randomUUID().toString().substring(0, 6);
        User mgr = member(User.Role.DEPT_MANAGER, dept);
        User peerMgr = member(User.Role.DEPT_MANAGER, dept);
        User lead = member(User.Role.TEAM_LEAD, dept);
        User emp = member(User.Role.EMPLOYEE, dept);
        User deptFounder = founder;
        User deptAdmin = admin;
        deptFounder.setDepartment(dept);
        deptAdmin.setDepartment(dept);
        users.saveAllAndFlush(List.of(deptFounder, deptAdmin));
        User deptPartner = member(User.Role.OPERATIONS_PARTNER, dept);

        List<User> visible = List.of(peerMgr, lead, emp);
        List<User> hidden = List.of(deptFounder, deptAdmin, deptPartner);
        Map<String, String> taskByUser = new HashMap<>();
        for (User owner : java.util.stream.Stream.concat(visible.stream(), hidden.stream()).toList()) {
            if (owner.getRole() == User.Role.ADMIN) {
                Task t = new Task();
                t.setId("t-admin-" + UUID.randomUUID().toString().substring(0, 8));
                t.setTitle("任务-" + owner.getRole());
                t.setDetail("隔离校验");
                t.setPriority(Task.Priority.MEDIUM);
                java.time.LocalDateTime due = java.time.LocalDateTime.parse("2027-01-10T18:00");
                t.setStartAt(due);
                t.setDueAt(due);
                t.setStatus(Task.Status.TODO);
                t.setCreatorId(deptFounder.getId());
                t.setRevision(1);
                t.setDeleted(false);
                t.setCreatedAt(java.time.LocalDateTime.now());
                tasks.saveAndFlush(t);
                taskOwners.saveAndFlush(new TaskOwner(t, owner));
                taskByUser.put(owner.getId(), t.getId());
            } else {
                Map<String, Object> input = Map.of("title", "任务-" + owner.getRole(), "owners", List.of(owner.getId()),
                        "dueAt", "2027-01-10T18:00", "priority", "medium");
                ChangeRequest r = service.requestTaskChange(deptAdmin, "create", input, null);
                service.reviewTaskChange(deptFounder, r.getId(), true, "");
                taskByUser.put(owner.getId(), r.getTaskId());
            }
            logs.saveLog(owner, Map.of("date", LocalDate.now().toString(), "content", "日志-" + owner.getRole()), null);
        }

        Set<String> visibleTaskIds = service.getVisibleTasks(mgr).stream()
                .map(Task::getId).collect(java.util.stream.Collectors.toSet());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> searchItems = (List<Map<String, Object>>) service
                .searchTasks(mgr, "all", null, null, null, null, 1, 50).get("items");
        Set<String> searchTaskIds = searchItems.stream().map(m -> (String) m.get("id")).collect(java.util.stream.Collectors.toSet());
        Set<String> visibleLogAuthors = logs.getVisibleLogs(mgr).stream()
                .map(WorkLog::getAuthorId).collect(java.util.stream.Collectors.toSet());

        for (User target : visible) {
            assertTrue(service.canSeeUser(mgr, target.getId()), "should see " + target.getRole());
            assertTrue(visibleTaskIds.contains(taskByUser.get(target.getId())));
            assertTrue(searchTaskIds.contains(taskByUser.get(target.getId())));
            assertTrue(logs.canViewLog(mgr, target.getId()));
            assertTrue(visibleLogAuthors.contains(target.getId()));
        }
        for (User target : hidden) {
            assertFalse(service.canSeeUser(mgr, target.getId()), "must hide " + target.getRole());
            assertFalse(visibleTaskIds.contains(taskByUser.get(target.getId())));
            assertFalse(searchTaskIds.contains(taskByUser.get(target.getId())));
            assertFalse(logs.canViewLog(mgr, target.getId()));
            assertFalse(visibleLogAuthors.contains(target.getId()));
        }
    }

    private List<Boolean> race(Callable<?> first, Callable<?> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (Callable<?> action : List.of(first, second)) futures.add(pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try { action.call(); return true; }
                catch (IllegalArgumentException expected) { return false; }
            }));
            List<Boolean> results = new ArrayList<>();
            for (Future<Boolean> future : futures) results.add(future.get(20, TimeUnit.SECONDS));
            return results;
        }
    }
}
