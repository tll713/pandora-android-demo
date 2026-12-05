package com.pandora.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:calendar-performance;MODE=MySQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.jpa.hibernate.ddl-auto=create-drop", "spring.sql.init.mode=never", "logging.level.root=WARN"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CalendarPerformanceTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired UserRepository users;
    @Autowired AuthService auth;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;

    private String token;

    @BeforeEach
    void setup() {
        jdbc.update("DELETE FROM task_owners");
        jdbc.update("DELETE FROM tasks");
        jdbc.execute("ALTER TABLE tasks ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbc.execute("ALTER TABLE work_logs ALTER COLUMN updated_at SET DEFAULT CURRENT_TIMESTAMP");
        saveUser("employee", "普通员工");
        saveUser("other", "其他员工");
        token = auth.authenticate("普通员工", "test-pass-123");
    }

    @Test
    void calendarReturnsOnlyOwnedTasksInsideRangeWithoutHeavyFields() throws Exception {
        insertTask("inside", "employee", "employee", "2026-07-01T09:00", "2026-07-20T18:00");
        insertTask("before", "employee", "employee", "2026-05-01T09:00", "2026-05-31T18:00");
        insertTask("after", "employee", "employee", "2026-09-01T09:00", "2026-09-02T18:00");
        insertTask("other-owner", "other", "other", "2026-07-10T09:00", "2026-07-11T18:00");
        insertTask("creator-only", "employee", "other", "2026-07-10T09:00", "2026-07-11T18:00");

        mvc.perform(get("/api/calendar/tasks?from=2026-06-28&to=2026-08-08")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].id").value("inside"))
            .andExpect(jsonPath("$[0].detail").doesNotExist())
            .andExpect(jsonPath("$[0].history").doesNotExist())
            .andExpect(jsonPath("$[0].owners[0]").value("employee"));

        mvc.perform(get("/api/tasks/other-owner").header("Authorization", "Bearer " + token))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/tasks/inside").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail").isString())
            .andExpect(jsonPath("$.history").isArray());
        mvc.perform(get("/api/calendar/tasks?from=2026-08-08&to=2026-06-28")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isBadRequest());
    }

    @Test
    void calendarHandlesTenThousandOwnedTasks() throws Exception {
        int count = 10_000;
        jdbc.batchUpdate("INSERT INTO tasks (id,title,detail,priority,start_at,due_at,status,creator_id,created_at,revision,deleted) VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,1,FALSE)", new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                LocalDateTime start = LocalDateTime.of(2026, 7, 1, 9, 0).plusMinutes(i % 20_000);
                ps.setString(1, "bulk-" + i);
                ps.setString(2, "万级任务 " + i);
                ps.setString(3, "不应进入日历轻量响应");
                ps.setString(4, "MEDIUM");
                ps.setTimestamp(5, Timestamp.valueOf(start));
                ps.setTimestamp(6, Timestamp.valueOf(start.plusHours(2)));
                ps.setString(7, "TODO");
                ps.setString(8, "employee");
            }
            @Override public int getBatchSize() { return count; }
        });
        jdbc.batchUpdate("INSERT INTO task_owners (task_id,user_id) VALUES (?,?)", new BatchPreparedStatementSetter() {
            @Override public void setValues(PreparedStatement ps, int i) throws SQLException {
                ps.setString(1, "bulk-" + i); ps.setString(2, "employee");
            }
            @Override public int getBatchSize() { return count; }
        });

        long started = System.nanoTime();
        String body = mvc.perform(get("/api/calendar/tasks?from=2026-06-28&to=2026-08-08")
                .header("Authorization", "Bearer " + token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(count))
            .andReturn().getResponse().getContentAsString();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        JsonNode tasks = json.readTree(body);
        assertEquals(count, tasks.size());
        assertFalse(tasks.get(0).has("detail"));
        assertFalse(tasks.get(0).has("history"));
        assertTrue(elapsed.compareTo(Duration.ofSeconds(5)) < 0, "万级任务日历请求耗时 " + elapsed.toMillis() + "ms");
    }

    private void saveUser(String id, String name) {
        User user = new User();
        user.setId(id); user.setName(name); user.setRole(User.Role.EMPLOYEE); user.setDepartment("产品设计部");
        user.setPhone("employee".equals(id) ? "13900000001" : "13900000002");
        user.setPasswordHash(encoder.encode("test-pass-123"));
        users.saveAndFlush(user);
    }

    private void insertTask(String id, String creator, String owner, String start, String due) {
        jdbc.update("INSERT INTO tasks (id,title,detail,priority,start_at,due_at,status,creator_id,created_at,revision,deleted) VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP,1,FALSE)",
            id, id, "任务说明", "MEDIUM", Timestamp.valueOf(LocalDateTime.parse(start)), Timestamp.valueOf(LocalDateTime.parse(due)), "TODO", creator);
        jdbc.update("INSERT INTO task_owners (task_id,user_id) VALUES (?,?)", id, owner);
    }
}
