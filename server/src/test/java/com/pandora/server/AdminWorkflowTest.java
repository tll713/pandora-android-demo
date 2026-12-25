package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.config.DataSeeder;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:admin-test;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never",
        "spring.jpa.show-sql=false", "debug=false", "logging.level.root=WARN", "logging.level.org.hibernate.SQL=WARN",
        "pandora.login.max-failures=2"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminWorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired AuthService auth;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.pandora.server.repository.TagRepository tags;
    @Autowired com.pandora.server.service.NotificationStreamRegistry streamRegistry;
    @Autowired com.pandora.server.service.UserService userService;
    @MockBean DataSeeder seeder;
    private String admin, founder, employee, teamLead;

    @BeforeEach
    void setup() {
        // Production schema.sql supplies this database-generated timestamp.
        jdbc.execute("ALTER TABLE tasks ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP");
        for (var role : new User.Role[]{User.Role.ADMIN, User.Role.FOUNDER, User.Role.EMPLOYEE, User.Role.TEAM_LEAD}) {
            User u = new User();
            u.setId(role.name().toLowerCase()); u.setRole(role);
            u.setName(role.name()); u.setDepartment("研发部");
            u.setPasswordHash(encoder.encode("test-pass-123"));
            users.saveAndFlush(u);
        }
        admin = auth.authenticate("ADMIN", "test-pass-123");
        founder = auth.authenticate("FOUNDER", "test-pass-123");
        employee = auth.authenticate("EMPLOYEE", "test-pass-123");
        teamLead = auth.authenticate("TEAM_LEAD", "test-pass-123");
    }

    private JsonNode call(String method, String path, String token, Object body) throws Exception {
        var request = switch (method) {
            case "POST" -> post(path);
            case "PUT" -> put(path);
            default -> get(path);
        };
        request.header("Authorization", "Bearer " + token);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        return json.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void retriedWriteKeepsOneRecordAndIndependentActionsStillWork() throws Exception {
        String date = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString();
        var body = Map.of("date", date, "title", "幂等测试事项");
        String key = "a".repeat(32);
        var first = keyedPost("/api/todos", key, body);
        assertEquals(first.path("id"), keyedPost("/api/todos", key, body).path("id"));
        assertNotEquals(first.path("id"), keyedPost("/api/todos", "b".repeat(32), body).path("id"));
        mvc.perform(post("/api/todos").header("Authorization", "Bearer " + employee).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("date", date, "title", "变更内容"))))
                .andExpect(status().isConflict());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM daily_todos WHERE title = ?", Integer.class, body.get("title")));

        var log = Map.of("values", Map.of("date", date, "content", "幂等测试日志"));
        var firstLog = keyedPost("/api/logs", "c".repeat(32), log);
        var edited = Map.of("logId", firstLog.path("id").asText(),
                "values", Map.of("date", date, "content", "幂等测试日志修订"));
        keyedPost("/api/logs", "d".repeat(32), edited);
        assertEquals(firstLog.path("id"), keyedPost("/api/logs", "d".repeat(32), edited).path("id"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM log_versions WHERE log_id=? AND content=?",
                Integer.class, firstLog.path("id").asText(), "幂等测试日志"));

        String taskId = "idempotency-task";
        jdbc.update("INSERT INTO tasks (id,title,priority,due_at,creator_id,status,revision,deleted) VALUES (?, ?, 'MEDIUM', ?, 'employee','TODO',1,FALSE)",
                taskId, "幂等测试任务", java.time.LocalDate.parse(date).atTime(18, 0));
        jdbc.update("INSERT INTO task_owners (task_id,user_id) VALUES (?, 'employee')", taskId);
        String path = "/api/tasks/" + taskId + "/progress";
        var note = Map.of("text", "幂等测试进展");
        var firstProgress = keyedPost(path, "e".repeat(32), note);
        assertEquals(firstProgress.path("id"), keyedPost(path, "e".repeat(32), note).path("id"));
        keyedPost(path, "f".repeat(32), note);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM task_history WHERE task_id=?", Integer.class, taskId));
        jdbc.update("DELETE FROM task_history WHERE task_id=?", taskId);
        jdbc.update("DELETE FROM task_owners WHERE task_id=?", taskId);
        jdbc.update("DELETE FROM tasks WHERE id=?", taskId);
    }

    private JsonNode keyedPost(String path, String key, Object body) throws Exception {
        var response = mvc.perform(post(path).header("Authorization", "Bearer " + employee).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    @Test
    void logsSearchBeyondFirstFiveHundredAndCountsBusinessDates() throws Exception {
        var today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        jdbc.update("INSERT INTO operation_logs (at, actor_id, actor_name, action, target, summary) VALUES (?, ?, ?, ?, ?, ?)",
                today.minusDays(3).atTime(23, 59), "search-actor", "日志成员", "登录", "", "old-marker");
        var batch = new java.util.ArrayList<Object[]>();
        for (int i = 0; i < 1000; i++) batch.add(new Object[]{today.atStartOfDay(), "search-actor", "日志成员", "登录", "", "new-marker"});
        jdbc.batchUpdate("INSERT INTO operation_logs (at, actor_id, actor_name, action, target, summary) VALUES (?, ?, ?, ?, ?, ?)", batch);
        var old = call("GET", "/api/admin/operations/search?keyword=old-marker&actor=search-actor&from="
                + today.minusDays(3) + "&to=" + today.minusDays(3), admin, null);
        assertEquals(1, old.path("total").asInt());
        assertEquals("old-marker", old.path("items").get(0).path("summary").asText());
        assertTrue(old.path("today").asInt() >= 1000);
        assertTrue(old.path("week").asInt() > old.path("today").asInt());
        var first = call("GET", "/api/admin/operations/search?keyword=new-marker&page=1", admin, null);
        var second = call("GET", "/api/admin/operations/search?keyword=new-marker&page=2", admin, null);
        assertEquals(1000, first.path("total").asInt());
        assertTrue(first.path("items").get(9).path("id").asLong() > second.path("items").get(0).path("id").asLong());
        mvc.perform(get("/api/admin/operations/search").header("Authorization", "Bearer " + employee)).andExpect(status().isForbidden());
    }

    @Test
    void loginLimitIsSharedAndLogoutRevokesOnlyItsOwnSession() throws Exception {
        var invalid = json.writeValueAsString(Map.of("identifier", "FOUNDER", "password", "wrong-password"));
        for (int i = 0; i < 2; i++) mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(invalid))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(invalid))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        jdbc.update("UPDATE login_attempts SET expires_at=CURRENT_TIMESTAMP");
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("identifier", "FOUNDER", "password", "test-pass-123"))))
                .andExpect(status().isOk());
        var login = json.writeValueAsString(Map.of("identifier", "EMPLOYEE", "password", "test-pass-123"));
        var first = json.readTree(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(login))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        String logoutToken = first.path("logoutToken").asText();
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + logoutToken)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("logoutToken", logoutToken)))).andExpect(status().isNoContent());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + first.path("token").asText())).andExpect(status().isUnauthorized());
        call("GET", "/api/auth/me", employee, null);
    }

    @Test
    void sseStreamsDisconnectOnLogoutPasswordChangeResetDisableAndCapPerUser() throws Exception {
        User u = new User();
        u.setId("sse-user"); u.setName("SseUser"); u.setDepartment("研发部");
        u.setRole(User.Role.EMPLOYEE); u.setPasswordHash(encoder.encode("sse-pass-123"));
        users.saveAndFlush(u);
        try {
            // Cap at MAX_EMITTERS_PER_USER (5)
            for (int i = 0; i < 6; i++) streamRegistry.subscribe(u.getId(), "cap-session");
            assertEquals(com.pandora.server.service.NotificationStreamRegistry.MAX_EMITTERS_PER_USER,
                    streamRegistry.activeStreamCount(u.getId()));
            streamRegistry.disconnectUser(u.getId());
            assertEquals(0, streamRegistry.activeStreamCount(u.getId()));

            // Logout disconnects session stream and invalidates issued ticket
            var login1 = auth.login("SseUser", "sse-pass-123");
            String sid1 = auth.extractSessionId(login1.token());
            streamRegistry.subscribe(u.getId(), sid1);
            String ticket1 = json.readTree(mvc.perform(post("/api/notifications/stream-ticket")
                            .header("Authorization", "Bearer " + login1.token()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("ticket").asText();
            mvc.perform(post("/api/auth/logout").contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("logoutToken", login1.logoutToken()))))
                    .andExpect(status().isNoContent());
            assertEquals(0, streamRegistry.activeStreamCount(u.getId()));
            mvc.perform(get("/api/notifications/stream?ticket=" + ticket1)).andExpect(status().isUnauthorized());

            // Password change disconnects all user streams
            var login2 = auth.login("SseUser", "sse-pass-123");
            streamRegistry.subscribe(u.getId(), auth.extractSessionId(login2.token()));
            userService.changePassword(u, "sse-pass-123", "sse-pass-456");
            assertEquals(0, streamRegistry.activeStreamCount(u.getId()));

            // Admin reset password disconnects all user streams
            var login3 = auth.login("SseUser", "sse-pass-456");
            streamRegistry.subscribe(u.getId(), auth.extractSessionId(login3.token()));
            User adminUser = users.findById("admin").orElseThrow();
            userService.resetPassword(adminUser, u.getId(), "sse-pass-789");
            assertEquals(0, streamRegistry.activeStreamCount(u.getId()));

            // Disable disconnects streams and rejects pre-issued ticket
            var login4 = auth.login("SseUser", "sse-pass-789");
            streamRegistry.subscribe(u.getId(), auth.extractSessionId(login4.token()));
            String ticket4 = json.readTree(mvc.perform(post("/api/notifications/stream-ticket")
                            .header("Authorization", "Bearer " + login4.token()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("ticket").asText();
            userService.disableMemberAccount(u.getId(), null);
            assertEquals(0, streamRegistry.activeStreamCount(u.getId()));
            mvc.perform(get("/api/notifications/stream?ticket=" + ticket4)).andExpect(status().isUnauthorized());
        } finally {
            streamRegistry.disconnectUser(u.getId());
        }
    }

    @Test
    void designatedReviewerResolvesMultipleTeamLeadsWithoutChangingOldRequests() throws Exception {
        var secondLead = new User();
        secondLead.setId("second-lead"); secondLead.setName("Second Lead"); secondLead.setDepartment("研发部");
        secondLead.setRole(User.Role.TEAM_LEAD); secondLead.setPasswordHash(encoder.encode("test-pass-123"));
        users.saveAndFlush(secondLead);
        try {
            var profile = new java.util.HashMap<String, Object>(Map.of("name", "Employee",
                    "phone", "13800138099", "gender", "男", "department", "研发部", "role", "EMPLOYEE", "enabled", true));
            profile.put("directReviewerId", "team_lead");
            call("PUT", "/api/admin/users/employee", admin, profile);
            employee = auth.authenticate("Employee", "test-pass-123");
            var due = java.time.LocalDate.now().plusDays(1).atTime(18, 0).toString();
            var input = Map.of("kind", "create", "values", Map.of("title", "指定审核人",
                    "owners", List.of("employee"), "dueAt", due, "priority", "medium"));
            var old = call("POST", "/api/tasks/requests", employee, input);
            assertEquals("team_lead", old.path("reviewers").get(0).asText());

            profile.put("directReviewerId", secondLead.getId());
            call("PUT", "/api/admin/users/employee", admin, profile);
            employee = auth.authenticate("Employee", "test-pass-123");
            var newest = call("POST", "/api/tasks/requests", employee, input);
            assertEquals(secondLead.getId(), newest.path("reviewers").get(0).asText());
            var prior = call("GET", "/api/workspace", employee, null).path("db").path("requests");
            assertEquals("team_lead", java.util.stream.StreamSupport.stream(prior.spliterator(), false)
                    .filter(request -> old.path("id").equals(request.path("id"))).findFirst().orElseThrow()
                    .path("reviewers").get(0).asText());
            secondLead.setEnabled(false); users.saveAndFlush(secondLead);
            mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + employee)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("已指定的直属审核人不可用，请联系管理员重新配置"));
        } finally {
            jdbc.update("UPDATE users SET name='EMPLOYEE', phone=NULL, direct_reviewer_id=NULL WHERE id='employee'");
            users.deleteById(secondLead.getId());
        }
    }

    @Test
    void todoColorPersistsAndOnlyItsOwnerCanChangeIt() throws Exception {
        String date = java.time.LocalDate.now().toString();
        JsonNode todo = call("POST", "/api/todos", employee, Map.of("date", date, "title", "需求复核", "color", "#5C7FA3"));
        assertEquals("#5c7fa3", todo.get("color").asText());
        String path = "/api/todos/" + todo.get("id").asText() + "/color";
        mvc.perform(put(path).contentType(MediaType.APPLICATION_JSON).content("{\"color\":\"#b27368\"}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(path).header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"color\":\"#b27368\"}"))
                .andExpect(status().isBadRequest());
        for (String color : new String[]{"red", "#fff", "<script>"}) {
            mvc.perform(put(path).header("Authorization", "Bearer " + employee)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("color", color))))
                    .andExpect(status().isBadRequest());
        }
        call("POST", "/api/todos/" + todo.get("id").asText() + "/toggle", employee, null);
        JsonNode saved = call("PUT", path, employee, Map.of("color", "#b27368"));
        assertEquals("#b27368", saved.get("color").asText());
        assertTrue(saved.get("done").asBoolean());
        assertEquals(date, saved.get("date").asText());
        assertEquals("需求复核", saved.get("title").asText());
        assertTrue(call("GET", "/api/workspace", employee, null).get("db").get("todos").findValuesAsText("color").contains("#b27368"));
        JsonNode defaultTodo = call("POST", "/api/todos", employee, Map.of("date", date, "title", "默认配色"));
        assertEquals("#567c73", defaultTodo.get("color").asText());
    }

    @Test
    void directorySharesContactDetailsWithoutIdentityNumbersAndOmitsDisabledAccounts() throws Exception {
        User colleague = new User(); colleague.setId("directory-colleague"); colleague.setName("通讯录成员");
        colleague.setDepartment("另一部门"); colleague.setRole(User.Role.EMPLOYEE);
        colleague.setPhone("13800138009"); colleague.setIdNumber("11010119900101001X");
        colleague.setPasswordHash(encoder.encode("test-pass-123"));
        users.saveAndFlush(colleague);
        User disabled = new User(); disabled.setId("directory-disabled"); disabled.setName("停用联系人");
        disabled.setDepartment("另一部门"); disabled.setRole(User.Role.EMPLOYEE); disabled.setEnabled(false);
        disabled.setPasswordHash(encoder.encode("test-pass-123")); users.saveAndFlush(disabled);
        mvc.perform(get("/api/directory")).andExpect(status().isUnauthorized());
        JsonNode directory = call("GET", "/api/directory", employee, null);
        assertTrue(directory.findValuesAsText("phone").contains("13800138009"));
        assertTrue(directory.findValuesAsText("id").contains("directory-colleague"));
        assertFalse(directory.findValuesAsText("id").contains("directory-disabled"));
        assertTrue(directory.findValues("idNumber").isEmpty());
        assertTrue(directory.findValues("passwordHash").isEmpty());
        assertTrue(call("GET", "/api/workspace", employee, null).get("db").get("members").findValues("phone").isEmpty());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void directoryWorkingDataFollowsRolesEvenWithACommonTask() throws Exception {
        String password = "test-pass-123";
        var scopes = Map.of("scope-dept", User.Role.DEPT_MANAGER, "scope-lead", User.Role.TEAM_LEAD,
                "scope-outside", User.Role.EMPLOYEE);
        for (var entry : scopes.entrySet()) {
            var member = new User();
            member.setId(entry.getKey());
            member.setName(entry.getKey());
            member.setRole(entry.getValue());
            member.setDepartment(entry.getKey().equals("scope-outside") ? "外部门" : "研发部");
            member.setPasswordHash(encoder.encode(password));
            users.saveAndFlush(member);
        }
        var demoDay = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(1);
        var owners = List.of("employee", "scope-dept", "scope-lead", "scope-outside");
        for (String owner : owners) {
            jdbc.update("INSERT INTO tasks (id,title,priority,due_at,creator_id,status,revision,deleted) VALUES (?, ?, 'MEDIUM', ?, ?, 'TODO',1,FALSE)",
                    "work-" + owner, "目录权限任务", demoDay.atTime(12, 0), owner);
            jdbc.update("INSERT INTO task_owners (task_id,user_id) VALUES (?,?)", "work-" + owner, owner);
            jdbc.update("INSERT INTO work_logs (id,author_id,date,title,content,is_demo) VALUES (?,?,?,?,?,FALSE)",
                    "log-" + owner, owner, demoDay, "目录权限日志", "测试正文");
        }
        jdbc.update("INSERT INTO tasks (id,title,priority,due_at,creator_id,status,revision,deleted) VALUES ('scope-shared', '共同任务', 'MEDIUM', ?, 'scope-dept','TODO',1,FALSE)",
                demoDay.atTime(12, 0));
        for (String owner : List.of("scope-dept", "team_lead", "employee")) {
            jdbc.update("INSERT INTO task_owners (task_id,user_id) VALUES ('scope-shared',?)", owner);
        }
        var expected = Map.of(admin, owners, founder, owners, auth.authenticate("scope-dept", password),
                owners.subList(0, 3), teamLead, List.of("employee"), employee, List.of("employee"));
        for (var entry : expected.entrySet()) {
            String token = entry.getKey();
            var allowed = entry.getValue();
            var directory = call("GET", "/api/directory", token, null);
            assertTrue(directory.findValuesAsText("id").containsAll(owners));
            var workspace = call("GET", "/api/workspace", token, null).path("db");
            assertTrue(workspace.path("members").findValuesAsText("id").containsAll(owners));
            var taskIds = workspace.path("tasks").findValuesAsText("id");
            assertTrue(taskIds.contains("scope-shared"));
            var history = mvc.perform(get("/api/logs/history").param("before", demoDay.plusDays(1).toString())
                    .header("Authorization", "Bearer " + token)).andExpect(status().isOk()).andReturn();
            var historyIds = json.readTree(history.getResponse().getContentAsByteArray()).findValuesAsText("id");
            for (String owner : owners) {
                boolean visible = allowed.contains(owner);
                assertEquals(visible, taskIds.contains("work-" + owner), "workspace role scope " + owner);
                assertEquals(visible, historyIds.contains("log-" + owner), "history role scope " + owner);
                mvc.perform(get("/api/tasks/work-" + owner).header("Authorization", "Bearer " + token))
                        .andExpect(status().is(visible ? 200 : 403));
                mvc.perform(get("/api/logs/log-" + owner).header("Authorization", "Bearer " + token))
                        .andExpect(status().is(visible ? 200 : 404));
                mvc.perform(get("/api/logs/search").param("author", owner).param("to", demoDay.toString())
                        .header("Authorization", "Bearer " + token)).andExpect(status().is(visible ? 200 : 403));
            }
        }
    }

    @Test
    void todoReschedulingPersistsAndRejectsOtherOwnersAndInvalidDates() throws Exception {
        var currentDay = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        String today = currentDay.toString();
        String nextMonth = currentDay.plusMonths(1).withDayOfMonth(1).toString();
        JsonNode todo = call("POST", "/api/todos", employee, Map.of("date", today, "title", "需要改期的事项"));
        String path = "/api/todos/" + todo.get("id").asText();
        call("POST", path + "/toggle", employee, null);
        mvc.perform(put(path + "/date").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("date", nextMonth))))
                .andExpect(status().isBadRequest());
        mvc.perform(put(path + "/date").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content("{\"date\":\"2026-02-30\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put(path + "/date").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        JsonNode moved = call("PUT", path + "/date", employee, Map.of("date", nextMonth));
        assertEquals(nextMonth, moved.get("date").asText());
        assertTrue(moved.get("done").asBoolean());
        JsonNode workspace = call("GET", "/api/workspace", employee, null);
        assertTrue(java.util.stream.StreamSupport.stream(workspace.get("db").get("todos").spliterator(), false)
                .anyMatch(item -> item.get("id").equals(todo.get("id")) && item.get("date").asText().equals(nextMonth)));
        mvc.perform(put(path + "/date").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("date", currentDay.minusDays(1).toString()))))
                .andExpect(status().isBadRequest());
        String moveToken = moved.get("moveToken").asText();
        mvc.perform(post(path + "/date/undo").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("token", moveToken))))
                .andExpect(status().isBadRequest());
        JsonNode restored = call("POST", path + "/date/undo", employee, Map.of("token", moveToken));
        assertEquals(today, restored.get("date").asText());
        assertTrue(restored.get("done").asBoolean());
        mvc.perform(post(path + "/date/undo").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("token", moveToken))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void dailyReportTagIsSavedAndCanBeClearedOnEdit() throws Exception {
        String today = java.time.LocalDate.now().toString();
        JsonNode log = call("POST", "/api/logs", employee, Map.of("values", Map.of("date", today,
                "content", "【今日完成】\n完成工作\n\n【下一步计划】\n\n\n【问题与协助】", "tagId", "design")));
        assertEquals("design", log.get("tagId").asText());
        jdbc.update("UPDATE work_logs SET is_demo = TRUE WHERE id = ?", log.get("id").asText());
        JsonNode edited = call("POST", "/api/logs", employee, Map.of("logId", log.get("id").asText(), "values",
                Map.of("date", today, "content", "更新工作", "tagId", "")));
        assertTrue(edited.get("tagId").isNull());
        assertFalse(edited.get("demo").asBoolean());
        assertEquals(Boolean.FALSE, jdbc.queryForObject("SELECT is_demo FROM work_logs WHERE id = ?", Boolean.class, log.get("id").asText()));
    }

    @Test
    void accessIsEnforcedAtServerAndStaticAssetsArePublic() throws Exception {
        mvc.perform(get("/app.js")).andExpect(status().isOk());
        mvc.perform(get("/style.css")).andExpect(status().isOk());
        mvc.perform(get("/api/admin/users")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + employee))
                .andExpect(status().isForbidden());
        assertTrue(call("GET", "/api/admin/users", founder, null).isArray());
        mvc.perform(post("/api/admin/users").header("Authorization", "Bearer " + founder)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"越权\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void accountMaintenanceProtectsPrivilegedUsersAndRevokesCredentials() throws Exception {
        String phone = "13800138001";
        JsonNode created = call("POST", "/api/admin/users", admin, Map.of("phone", phone, "name", "新成员", "gender", "女", "idNumber", "11010119900101002X", "department", "研发部", "role", "EMPLOYEE"));
        String id = created.get("id").asText(), password = created.get("temporaryPassword").asText();
        assertEquals(18, password.length());
        assertTrue(password.matches(".*[A-Z].*") && password.matches(".*[a-z].*") && password.matches(".*[0-9].*") && password.matches(".*[^A-Za-z0-9].*"));
        String token = auth.authenticate(phone, password);
        assertEquals(id, auth.validateToken(token));
        assertEquals(id, auth.validateToken(auth.authenticate("新成员", password)));
        var body = Map.of("name", "成员更新", "phone", phone, "department", "产品部", "role", "TEAM_LEAD", "enabled", false);
        mvc.perform(put("/api/admin/users/" + id).header("Authorization", "Bearer " + founder)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/admin/users/founder").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isBadRequest());
        call("PUT", "/api/admin/users/" + id, admin, body);
        assertNull(auth.validateToken(token));
        assertThrows(IllegalArgumentException.class, () -> auth.authenticate(phone, password));
        call("PUT", "/api/admin/users/" + id, admin, Map.of("name", "成员更新", "phone", phone, "department", "产品部", "role", "TEAM_LEAD", "enabled", true));
        assertNull(auth.validateToken(token), "Re-enabling must not revive old tokens");
        String enabledToken = auth.authenticate(phone, password);
        call("POST", "/api/admin/users/" + id + "/password", admin, Map.of("password", "reset-pass-456"));
        assertNull(auth.validateToken(enabledToken));
        assertThrows(IllegalArgumentException.class, () -> auth.authenticate(phone, password));
        assertEquals(id, auth.validateToken(auth.authenticate(phone, "reset-pass-456")));
        JsonNode list = call("GET", "/api/admin/users", admin, null);
        assertTrue(list.findValuesAsText("phone").contains(phone));
        assertTrue(list.findValues("temporaryPassword").isEmpty());
        assertTrue(list.findValues("passwordHash").isEmpty());
    }

    @Test
    void taskCreateEditAndDeleteMustGoThroughAnotherReviewer() throws Exception {
        var values = Map.of("title", "待审核任务", "owners", new String[]{"employee"}, "dueAt", "2027-01-10T18:00", "priority", "high", "detail", "初始说明");
        JsonNode request = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        String requestId = request.get("id").asText(), taskId = request.get("taskId").asText();
        assertFalse(call("GET", "/api/admin/tasks", admin, null).findValuesAsText("id").contains(taskId));
        mvc.perform(post("/api/tasks/requests/" + requestId + "/review").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/tasks/requests/" + requestId + "/review").header("Authorization", "Bearer " + founder)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":false}")).andExpect(status().isBadRequest());
        call("POST", "/api/tasks/requests/" + requestId + "/review", founder, Map.of("approve", true));
        assertTrue(call("GET", "/api/admin/tasks", admin, null).findValuesAsText("id").contains(taskId));

        var edited = Map.of("title", "修改后的任务", "owners", new String[]{"employee"}, "dueAt", "2027-01-11T18:00", "priority", "low", "detail", "修改说明");
        JsonNode edit = call("POST", "/api/tasks/requests", founder, Map.of("kind", "edit", "taskId", taskId, "values", edited, "reviewers", new String[]{"admin"}));
        assertEquals("待审核任务", edit.get("before").get("title").asText());
        assertEquals("修改后的任务", edit.get("after").get("title").asText());
        call("POST", "/api/tasks/requests/" + edit.get("id").asText() + "/review", admin, Map.of("approve", true));
        assertTrue(call("GET", "/api/admin/tasks", founder, null).findValuesAsText("title").contains("修改后的任务"));

        JsonNode deletion = call("POST", "/api/tasks/requests", admin, Map.of("kind", "delete", "taskId", taskId, "reviewers", new String[]{"founder"}));
        call("POST", "/api/tasks/requests/" + deletion.get("id").asText() + "/review", founder, Map.of("approve", false, "reason", "需要保留"));
        assertTrue(call("GET", "/api/admin/tasks", admin, null).findValuesAsText("id").contains(taskId));
        JsonNode retry = call("POST", "/api/tasks/requests", admin, Map.of("kind", "delete", "taskId", taskId, "reviewers", new String[]{"founder"}));
        call("POST", "/api/tasks/requests/" + retry.get("id").asText() + "/review", founder, Map.of("approve", true));
        assertFalse(call("GET", "/api/admin/tasks", admin, null).findValuesAsText("id").contains(taskId));
    }

    @Test
    void taskTagsPersistThroughApprovalAndCanBeChangedOrCleared() throws Exception {
        for (String id : new String[]{"tag-design", "tag-meeting"}) {
            var tag = new com.pandora.server.model.Tag();
            tag.setId(id); tag.setName(id); tag.setColor("#9b59b6"); tags.save(tag);
        }
        var values = new java.util.HashMap<String, Object>(Map.of("title", "标签任务", "owners", new String[]{"employee"},
                "dueAt", "2027-01-10T18:00", "priority", "high", "detail", "标签应随审核生效", "tagId", "tag-design"));
        JsonNode request = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        String taskId = request.get("taskId").asText();
        assertEquals("tag-design", request.path("after").path("tagId").asText());
        call("POST", "/api/tasks/requests/" + request.get("id").asText() + "/review", founder, Map.of("approve", true));
        assertEquals("tag-design", jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, taskId));
        JsonNode workspaceTask = call("GET", "/api/workspace", employee, null).path("db").path("tasks")
                .findParents("id").stream().filter(t -> taskId.equals(t.path("id").asText())).findFirst().orElseThrow();
        assertEquals("tag-design", workspaceTask.path("tagId").asText());

        values.put("tagId", "tag-meeting");
        JsonNode edit = call("POST", "/api/tasks/requests", admin, Map.of("kind", "edit", "taskId", taskId, "values", values, "reviewers", new String[]{"founder"}));
        assertEquals("tag-design", edit.path("before").path("tagId").asText());
        assertEquals("tag-design", jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, taskId));
        call("POST", "/api/tasks/requests/" + edit.get("id").asText() + "/review", founder, Map.of("approve", true));
        assertEquals("tag-meeting", jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, taskId));

        values.remove("tagId");
        JsonNode legacy = call("POST", "/api/tasks/requests", admin, Map.of("kind", "edit", "taskId", taskId, "values", values, "reviewers", new String[]{"founder"}));
        assertEquals("tag-meeting", legacy.path("after").path("tagId").asText());
        var oldSnapshot = legacy.path("after").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) oldSnapshot).remove("tagId");
        jdbc.update("UPDATE change_requests SET after_json=? WHERE id=?", json.writeValueAsString(oldSnapshot), legacy.get("id").asText());
        call("POST", "/api/tasks/requests/" + legacy.get("id").asText() + "/review", founder, Map.of("approve", true));
        assertEquals("tag-meeting", jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, taskId));

        values.put("tagId", "");
        JsonNode clear = call("POST", "/api/tasks/requests", admin, Map.of("kind", "edit", "taskId", taskId, "values", values, "reviewers", new String[]{"founder"}));
        assertTrue(clear.path("after").path("tagId").isNull());
        call("POST", "/api/tasks/requests/" + clear.get("id").asText() + "/review", founder, Map.of("approve", true));
        assertNull(jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, taskId));

        values.put("tagId", "tag-does-not-exist");
        mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("kind", "create", "values", values)))).andExpect(status().isBadRequest());
    }

    @Test
    void deletingTagBeforeApprovalDoesNotRestoreItOnCreateOrEdit() throws Exception {
        JsonNode tag = call("POST", "/api/admin/tags", admin, Map.of("name", "待删除标签", "color", "#a7bfb4"));
        String tagId = tag.path("id").asText();
        var values = Map.of("title", "标签删除测试", "owners", List.of("employee"), "dueAt", "2027-01-10T18:00",
                "priority", "medium", "tagId", tagId);
        JsonNode original = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        call("POST", "/api/tasks/requests/" + original.path("id").asText() + "/review", founder, Map.of("approve", true));
        String taskId = original.path("taskId").asText();

        JsonNode creation = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        JsonNode edit = call("POST", "/api/tasks/requests", admin, Map.of("kind", "edit", "taskId", taskId, "values", values, "reviewers", new String[]{"founder"}));
        mvc.perform(delete("/api/admin/tags/" + tagId).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(1));
        assertFalse(tags.existsById(tagId));

        for (JsonNode request : List.of(creation, edit)) {
            JsonNode approved = call("POST", "/api/tasks/requests/" + request.path("id").asText() + "/review", founder, Map.of("approve", true));
            assertEquals("approved", approved.path("status").asText());
            assertNull(jdbc.queryForObject("SELECT tag_id FROM tasks WHERE id=?", String.class, request.path("taskId").asText()));
        }
    }

    @Test
    void taskIntervalsPersistThroughApprovalAndRejectInvalidDates() throws Exception {
        var values = Map.of("title", "持续一周", "owners", new String[]{"employee"}, "startAt", "2027-01-04T09:00", "dueAt", "2027-01-10T18:00", "priority", "high", "detail", "跨天执行");
        JsonNode request = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        assertEquals("2027-01-04T09:00", request.get("after").get("startAt").asText());
        String taskId = request.get("taskId").asText();
        call("POST", "/api/tasks/requests/" + request.get("id").asText() + "/review", founder, Map.of("approve", true));
        JsonNode task = call("GET", "/api/admin/tasks", admin, null).findParents("id").stream().filter(t -> taskId.equals(t.get("id").asText())).findFirst().orElseThrow();
        assertEquals("2027-01-04T09:00", task.get("startAt").asText());
        assertEquals("2027-01-10T18:00", task.get("dueAt").asText());
        var edited = Map.of("title", "延后一周", "owners", new String[]{"employee"}, "dueAt", "2027-01-17T18:00", "priority", "high");
        JsonNode edit = call("POST", "/api/tasks/requests", founder, Map.of("kind", "edit", "taskId", taskId, "values", edited, "reviewers", new String[]{"admin"}));
        assertEquals("2027-01-04T09:00", edit.get("before").get("startAt").asText());
        assertEquals("2027-01-04T09:00", edit.get("after").get("startAt").asText(), "Legacy clients must preserve start time");
        call("POST", "/api/tasks/requests/" + edit.get("id").asText() + "/review", admin, Map.of("approve", true));
        JsonNode workspace = call("GET", "/api/workspace", employee, null);
        JsonNode saved = workspace.get("db").get("tasks").findParents("id").stream().filter(t -> taskId.equals(t.get("id").asText())).findFirst().orElseThrow();
        assertEquals("2027-01-04T09:00", saved.get("startAt").asText());
        assertEquals("2027-01-17T18:00", saved.get("dueAt").asText());
        for (String invalid : new String[]{"2027-01-11T09:00", "2027-02-30T09:00", "2027-01-04", ""}) {
            var bad = new java.util.HashMap<String, Object>(values); bad.put("startAt", invalid);
            mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("kind", "create", "values", bad)))).andExpect(status().isBadRequest());
        }
    }

    @Test
    void workspaceAndDetailKeepCreatorAccessAfterOwnersTransfer() throws Exception {
        jdbc.update("INSERT INTO tasks (id,title,priority,due_at,status,creator_id,revision,deleted) VALUES (?,?,?,?,?,?,?,?)",
                "owner-transfer", "转部门后的任务", "HIGH", "2027-01-10 18:00:00", "TODO", "team_lead", 1, false);
        jdbc.update("INSERT INTO task_owners (task_id,user_id) VALUES (?,?)", "owner-transfer", "employee");
        jdbc.update("UPDATE users SET department=? WHERE id=?", "其他部门", "employee");
        try {
            for (String token : List.of(teamLead, employee, admin, founder)) {
                JsonNode workspace = call("GET", "/api/workspace", token, null);
                assertTrue(workspace.path("db").path("tasks").findValuesAsText("id").contains("owner-transfer"));
                assertEquals("owner-transfer", call("GET", "/api/tasks/owner-transfer", token, null).path("id").asText());
            }
            String range = "/api/calendar/tasks?from=2027-01-10&to=2027-01-10";
            assertFalse(call("GET", range, teamLead, null).findValuesAsText("id").contains("owner-transfer"));
            assertTrue(call("GET", range, employee, null).findValuesAsText("id").contains("owner-transfer"));
        } finally {
            jdbc.update("DELETE FROM task_owners WHERE task_id=?", "owner-transfer");
            jdbc.update("DELETE FROM tasks WHERE id=?", "owner-transfer");
            jdbc.update("UPDATE users SET department=? WHERE id=?", "研发部", "employee");
        }
    }

    @Test
    void employeeCanRequestOwnTasksButCannotAssignOthersOrReview() throws Exception {
        var values = Map.of("title", "本人创建任务", "owners", new String[]{"employee"}, "dueAt", "2027-01-10T18:00", "priority", "high", "detail", "本人负责");
        JsonNode request = call("POST", "/api/tasks/requests", employee, Map.of("kind", "create", "values", values));
        String taskId = request.get("taskId").asText();
        assertFalse(call("GET", "/api/workspace", employee, null).get("db").get("tasks").findValuesAsText("id").contains(taskId));
        mvc.perform(post("/api/tasks/requests/" + request.get("id").asText() + "/review").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content("{\"approve\":true}")).andExpect(status().isBadRequest());
        var forbiddenValues = Map.of("title", "越权任务", "owners", new String[]{"founder"}, "dueAt", "2027-01-10T18:00", "priority", "high");
        mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("kind", "create", "values", forbiddenValues))))
                .andExpect(status().isBadRequest());
        call("POST", "/api/tasks/requests/" + request.get("id").asText() + "/review", teamLead, Map.of("approve", true));
        assertTrue(call("GET", "/api/workspace", employee, null).get("db").get("tasks").findValuesAsText("id").contains(taskId));
        mvc.perform(post("/api/tasks/requests").header("Authorization", "Bearer " + employee)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("kind", "delete", "taskId", taskId, "reviewers", new String[]{"founder"}))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void profileIsPrivateAndAvatarPersistsWithoutChangingLogin() throws Exception {
        User member = users.findById("employee").orElseThrow();
        member.setPhone("13800138008"); member.setGender("男"); member.setIdNumber("11010119900101001X"); users.saveAndFlush(member);
        JsonNode login = call("POST", "/api/auth/login", "", Map.of("identifier", "138 0013 8008", "password", "test-pass-123"));
        assertEquals("employee", login.get("user").get("id").asText());
        assertEquals("男", login.get("user").get("gender").asText());
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"identifier\":\"employee\",\"password\":\"test-pass-123\"}")).andExpect(status().isBadRequest());
        JsonNode workspace = call("GET", "/api/workspace", employee, null);
        assertEquals(member.getIdNumber(), workspace.get("user").get("idNumber").asText());
        assertTrue(workspace.get("db").get("members").findValues("phone").isEmpty());
        assertTrue(workspace.get("db").get("members").findValues("idNumber").isEmpty());
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
        String avatar = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(bytes.toByteArray());
        call("PUT", "/api/auth/profile/avatar", employee, Map.of("avatarData", avatar));
        JsonNode meAfterAvatar = call("GET", "/api/auth/me", employee, null);
        assertTrue(meAfterAvatar.get("hasAvatar").asBoolean());
        String avatarUrl = meAfterAvatar.get("avatarUrl").asText();
        assertTrue(avatarUrl.startsWith("/api/files/avatars/employee"));
        assertFalse(meAfterAvatar.has("avatarData"));
        assertFalse(call("GET", "/api/workspace", employee, null).get("db").get("members").findValues("avatarData").iterator().hasNext());
        var avatarRes = mvc.perform(get(avatarUrl).header("Authorization", "Bearer " + employee))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_JPEG))
                .andExpect(header().exists("ETag"))
                .andReturn().getResponse();
        assertArrayEquals(bytes.toByteArray(), avatarRes.getContentAsByteArray());
        mvc.perform(get(avatarUrl).header("Authorization", "Bearer " + employee)
                .header("If-None-Match", avatarRes.getHeader("ETag")))
                .andExpect(status().isNotModified());
        mvc.perform(put("/api/auth/profile/avatar").header("Authorization", "Bearer " + employee).contentType(MediaType.APPLICATION_JSON)
                .content("{\"avatarData\":\"data:image/jpeg;base64,dGVzdA==\"}")).andExpect(status().isBadRequest());
        assertEquals(avatarUrl, call("GET", "/api/auth/me", employee, null).get("avatarUrl").asText());
    }

    @Test
    void announcementsCanBeEditedPinnedAndDeletedByBothGlobalRoles() throws Exception {
        JsonNode created = call("POST", "/api/admin/announcements", founder, Map.of("title", "通知", "content", "正文", "category", "通知"));
        String id = created.get("id").asText();
        JsonNode updated = call("PUT", "/api/admin/announcements/" + id, admin,
                Map.of("title", "更新通知", "content", "更新正文", "category", "制度", "pinned", true));
        assertTrue(updated.get("pinned").asBoolean());
        assertEquals("更新正文", updated.get("content").asText());
        assertEquals(id, call("GET", "/api/announcements", founder, null).get(0).get("id").asText());
        mvc.perform(delete("/api/admin/announcements/" + id).header("Authorization", "Bearer " + founder))
                .andExpect(status().isOk());
        assertFalse(call("GET", "/api/announcements", admin, null).findValuesAsText("id").contains(id));
    }

    @Test
    void highlightsRespectSlotsPublicationAudienceAndTaskVisibility() throws Exception {
        mvc.perform(get("/api/admin/highlights")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/highlights").header("Authorization", "Bearer " + employee)).andExpect(status().isForbidden());
        var company = new java.util.HashMap<String, Object>(Map.of("kind", "company", "position", 1, "title", "公司重点", "content", "详细安排", "enabled", true));
        String id = call("POST", "/api/admin/highlights", admin, company).get("id").asText();
        assertEquals("首页事件纪新增事项", notices(employee, id).getFirst().path("summary").asText());
        mvc.perform(post("/api/admin/highlights").header("Authorization", "Bearer " + founder).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(company))).andExpect(status().isBadRequest());
        for (int position = 2; position <= 10; position++) {
            company.put("position", position); call("POST", "/api/admin/highlights", admin, company);
        }
        company.put("position", 11);
        mvc.perform(post("/api/admin/highlights").header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(company))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/admin/highlights").header("Authorization", "Bearer " + founder).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("kind", "personal", "audience", "employee", "position", 1, "title", "个人重点", "content", "只给本人展示"))))
                .andExpect(status().isBadRequest());
        company.put("position", 1); company.put("enabled", false);
        call("PUT", "/api/admin/highlights/" + id, founder, company);
        assertTrue(notices(employee, id).stream().anyMatch(n -> n.path("summary").asText().contains("撤下")));
        assertFalse(call("GET", "/api/workspace", employee, null).get("db").get("highlights").findValuesAsText("id").contains(id));

        var values = Map.of("title", "派发重点测试", "owners", new String[]{"founder"}, "dueAt", "2027-01-10T18:00", "priority", "high", "detail", "事务详情");
        JsonNode request = call("POST", "/api/tasks/requests", founder, Map.of("kind", "create", "values", values));
        String taskId = request.get("taskId").asText();
        var dispatch = Map.of("kind", "dispatch", "position", 1, "title", "派发重点", "content", "关联任务", "taskId", taskId);
        mvc.perform(post("/api/admin/highlights").header("Authorization", "Bearer " + admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(dispatch))).andExpect(status().isBadRequest());
        call("POST", "/api/tasks/requests/" + request.get("id").asText() + "/review", admin, Map.of("approve", true));
        String dispatchId = call("POST", "/api/admin/highlights", admin, dispatch).get("id").asText();
        assertEquals(1, notices(founder, dispatchId).size());
        assertTrue(notices(employee, dispatchId).isEmpty(), "unrelated task updates must not leak through messages");
        assertTrue(call("GET", "/api/workspace", founder, null).get("db").get("highlights").findValuesAsText("id").contains(dispatchId));
        assertFalse(call("GET", "/api/workspace", employee, null).get("db").get("highlights").findValuesAsText("id").contains(dispatchId));
        var disabledDispatch = new java.util.HashMap<String, Object>(dispatch);
        disabledDispatch.put("enabled", false);
        call("PUT", "/api/admin/highlights/" + dispatchId, founder, disabledDispatch);
        assertEquals(2, notices(founder, dispatchId).size());
        assertTrue(notices(founder, dispatchId).stream().allMatch(n -> n.path("kind").asText().equals("tasks")));
        mvc.perform(delete("/api/admin/highlights/" + id).header("Authorization", "Bearer " + employee)).andExpect(status().isForbidden());
        mvc.perform(delete("/api/admin/highlights/" + id).header("Authorization", "Bearer " + admin)).andExpect(status().isOk());
        assertFalse(call("GET", "/api/admin/highlights", founder, null).findValuesAsText("id").contains(id));
    }

    private java.util.List<JsonNode> notices(String token, String targetId) throws Exception {
        return java.util.stream.StreamSupport.stream(call("GET", "/api/workspace", token, null)
                .path("db").path("notifications").spliterator(), false)
                .filter(n -> targetId.equals(n.path("targetId").asText())).toList();
    }

    @Test
    void taskBoardNotificationsPersistForApprovalProgressCompletionAndDeletion() throws Exception {
        var values = Map.of("title", "消息通知测试", "owners", new String[]{"employee"}, "dueAt", "2027-01-10T18:00", "priority", "high");
        JsonNode request = call("POST", "/api/tasks/requests", employee, Map.of("kind", "create", "values", values));
        String taskId = request.path("taskId").asText();
        assertTrue(notices(employee, taskId).isEmpty(), "pending applications do not update the task board");
        call("POST", "/api/tasks/requests/" + request.path("id").asText() + "/review", teamLead, Map.of("approve", true));
        assertEquals(1, notices(employee, taskId).size());
        assertEquals("tasks", notices(employee, taskId).getFirst().path("kind").asText());
        call("POST", "/api/tasks/" + taskId + "/progress", employee, Map.of("text", "完成第一步"));
        call("POST", "/api/tasks/" + taskId + "/complete", employee, Map.of());
        assertEquals(3, notices(employee, taskId).size());
        assertTrue(notices(employee, taskId).stream().anyMatch(n -> n.path("summary").asText().contains("已完成")));
        JsonNode deletion = call("POST", "/api/tasks/requests", admin, Map.of("kind", "delete", "taskId", taskId, "reviewers", new String[]{"founder"}));
        call("POST", "/api/tasks/requests/" + deletion.path("id").asText() + "/review", founder, Map.of("approve", true));
        assertEquals(4, notices(employee, taskId).size(), "notifications remain available after the task is removed");

        User next = new User();
        next.setId("next-owner"); next.setName("下一位负责人"); next.setRole(User.Role.EMPLOYEE);
        next.setDepartment("其他部门"); next.setPasswordHash(encoder.encode("test-pass-123")); users.saveAndFlush(next);
        String nextToken = auth.authenticate(next.getName(), "test-pass-123");
        JsonNode reassigned = call("POST", "/api/tasks/requests", admin, Map.of("kind", "create", "values", values));
        String reassignedId = reassigned.path("taskId").asText();
        call("POST", "/api/tasks/requests/" + reassigned.path("id").asText() + "/review", founder, Map.of("approve", true));
        assertTrue(notices(nextToken, reassignedId).isEmpty());
        var changed = Map.of("title", "新范围任务名称", "owners", new String[]{next.getId()}, "dueAt", "2027-01-10T18:00", "priority", "high");
        JsonNode edit = call("POST", "/api/tasks/requests", admin, Map.of("kind", "edit", "taskId", reassignedId, "values", changed, "reviewers", new String[]{"founder"}));
        call("POST", "/api/tasks/requests/" + edit.path("id").asText() + "/review", founder, Map.of("approve", true));
        assertEquals(2, notices(employee, reassignedId).size());
        assertTrue(notices(employee, reassignedId).stream().noneMatch(n -> n.path("title").asText().equals("新范围任务名称")));
        assertEquals("新范围任务名称", notices(nextToken, reassignedId).getFirst().path("title").asText());
    }

    @Test
    void onlyGlobalRolesCanMaintainSharedTaskTags() throws Exception {
        JsonNode tag = call("POST", "/api/admin/tags", admin, Map.of("name", "共享业务标签", "color", "#a7bfb4"));
        String path = "/api/admin/tags/" + tag.path("id").asText();
        call("PUT", path, founder, Map.of("name", "已更新的共享标签", "color", "#123456"));
        assertTrue(call("GET", "/api/workspace", employee, null).path("db").path("tags")
                .findValuesAsText("name").contains("已更新的共享标签"));
        for (var role : new User.Role[]{User.Role.EMPLOYEE, User.Role.TEAM_LEAD, User.Role.DEPT_MANAGER}) {
            User u = new User();
            u.setId("tag-" + role.name()); u.setName("tag-" + role.name()); u.setRole(role);
            u.setDepartment("研发部"); u.setPasswordHash(encoder.encode("test-pass-123")); users.saveAndFlush(u);
            String token = auth.authenticate(u.getName(), "test-pass-123");
            mvc.perform(post("/api/admin/tags").header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"越权\",\"color\":\"#123456\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(put(path).header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"越权\"}"))
                    .andExpect(status().isForbidden());
        }
        assertEquals("已更新的共享标签", tags.findById(tag.path("id").asText()).orElseThrow().getName());
    }
}
