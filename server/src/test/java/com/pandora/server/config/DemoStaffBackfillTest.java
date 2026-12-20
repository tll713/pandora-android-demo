package com.pandora.server.config;

import com.pandora.server.model.User;
import com.pandora.server.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:crm-staff-backfill-test;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "pandora.crm.reminders-cron=-",
        "logging.level.root=WARN"
})
@ActiveProfiles("test")
@Sql(scripts = "/crm-schema.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
class DemoStaffBackfillTest {
    private static final String H2_URL = "jdbc:h2:mem:crm-staff-backfill-test;MODE=MySQL;DB_CLOSE_DELAY=-1";
    private static final String DB_NAME = "crm-staff-backfill-test";

    @Autowired UserRepository userRepository;
    @Autowired TaskRepository taskRepository;
    @Autowired TaskOwnerRepository taskOwnerRepository;
    @Autowired TaskHistoryRepository taskHistoryRepository;
    @Autowired ChangeRequestRepository changeRequestRepository;
    @Autowired WorkLogRepository workLogRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired PinRepository pinRepository;
    @Autowired HighlightRepository highlightRepository;
    @Autowired TagRepository tagRepository;
    @Autowired LogCommentRepository logCommentRepository;
    @Autowired DailyTodoRepository dailyTodoRepository;
    @Autowired OperationLogRepository operationLogRepository;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager txManager;

    private DataSeeder dataSeeder() {
        return new DataSeeder(
                userRepository, taskRepository, taskOwnerRepository, taskHistoryRepository,
                changeRequestRepository, workLogRepository, announcementRepository, pinRepository,
                highlightRepository, tagRepository, logCommentRepository, dailyTodoRepository,
                operationLogRepository, passwordEncoder, jdbc
        );
    }

    private DemoStaffBackfillService backfillService(boolean demoEnabled, String url, String expectedDb) {
        return new DemoStaffBackfillService(jdbc, new TransactionTemplate(txManager), demoEnabled, url, expectedDb);
    }

    @BeforeEach
    void resetDatabase() {
        jdbc.sql("SET REFERENTIAL_INTEGRITY FALSE").update();
        for (String table : List.of(
                "crm_contract_attachments", "crm_contract_reminders", "crm_contracts", "crm_staff",
                "crm_permission_grants", "crm_customer_grants", "crm_customer_owners",
                "crm_store_order_details", "crm_store_orders", "crm_revenue", "crm_participants",
                "crm_business", "crm_usage", "crm_entitlements", "crm_memberships", "crm_customers",
                "operation_logs", "log_comments", "log_versions", "work_logs", "daily_todos",
                "pins", "highlights", "announcements", "task_history", "task_owners",
                "change_requests", "tasks", "tags", "users"
        )) {
            jdbc.sql("DELETE FROM " + table).update();
        }
        jdbc.sql("SET REFERENTIAL_INTEGRITY TRUE").update();
    }

    private void seedPresetUsersOnly() {
        for (DataSeeder.DemoStaffProfile p : DataSeeder.DEMO_STAFF_PROFILES) {
            User u = new User();
            u.setId(p.userId());
            u.setName(p.expectedName());
            u.setDepartment(p.expectedDepartment());
            u.setRole(p.expectedRole());
            u.setPasswordHash("fixture-hash");
            userRepository.save(u);
        }
        userRepository.flush();
    }

    @Test
    void freshDemoSeederPopulatesAll16StaffProfilesAndPreservesOriginalFiveDuties() {
        dataSeeder().run(null);

        assertEquals(16, userRepository.count());
        assertEquals(15, jdbc.sql("SELECT COUNT(*) FROM crm_permission_grants").query(Long.class).single());
        assertEquals(5, jdbc.sql("SELECT COUNT(*) FROM crm_contracts").query(Long.class).single());

        Map<String, DemoStaffBackfillService.StaffRow> rows = jdbc.sql(
                "SELECT user_id, position_name, duties, hired_on FROM crm_staff"
        ).query((rs, rowNum) -> Map.entry(
                rs.getString("user_id"),
                new DemoStaffBackfillService.StaffRow(
                        rs.getString("position_name"),
                        rs.getString("duties"),
                        rs.getObject("hired_on", LocalDate.class)
                )
        )).list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        assertEquals(16, rows.size());
        for (DataSeeder.DemoStaffProfile profile : DataSeeder.DEMO_STAFF_PROFILES) {
            DemoStaffBackfillService.StaffRow actual = rows.get(profile.userId());
            assertNotNull(actual, "Missing crm_staff row for " + profile.userId());
            assertEquals(profile.positionName(), actual.positionName());
            assertEquals(profile.duties(), actual.duties());
            assertEquals(profile.hiredOn(), actual.hiredOn());
        }
        assertEquals("负责重点客户日常维护、企业参访与活动执行，定期更新客户档案与服务事项。", rows.get("lin").duties());
        assertEquals("负责会员权益服务、私宴与演出票务事项，统筹客户续约与返还核对。", rows.get("zhao").duties());
        assertEquals("负责营收台账核对、订单结算与退款跟踪，按月输出营收报表。", rows.get("chen").duties());
        assertEquals("负责入职建号、员工档案、合同协议与到期提醒，组织招聘、培训与员工关系工作。", rows.get("wu").duties());
        assertEquals("负责技术方案评审、系统交付与线上稳定性，参与企业参访的技术讲解。", rows.get("li").duties());
    }

    @Test
    void seederSeparatesStaffFromGrantsAndContractsAndPreservesManualEditsOnRestart() {
        DataSeeder seeder = dataSeeder();
        seeder.run(null);

        jdbc.sql("UPDATE crm_staff SET position_name = ?, duties = ?, hired_on = ? WHERE user_id = ?")
                .params("自定义运营岗位", "自定义职责文本", LocalDate.of(2026, 1, 20), "lin").update();
        jdbc.sql("UPDATE crm_staff SET hired_on = NULL WHERE user_id = ?").param("admin").update();
        jdbc.sql("DELETE FROM crm_staff WHERE user_id = ?").param("yang").update();
        jdbc.sql("DELETE FROM crm_permission_grants WHERE user_id = ?").param("wu").update();
        jdbc.sql("UPDATE crm_contracts SET title = ? WHERE id = ?").params("手工调整后的合同标题", "crm-contract-1").update();

        seeder.run(null);

        assertEquals(15, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
        assertEquals("自定义运营岗位", jdbc.sql("SELECT position_name FROM crm_staff WHERE user_id='lin'").query(String.class).single());
        assertEquals("自定义职责文本", jdbc.sql("SELECT duties FROM crm_staff WHERE user_id='lin'").query(String.class).single());
        assertEquals(LocalDate.of(2026, 1, 20), jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='lin'").query(LocalDate.class).single());
        assertNull(jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='admin'").query(LocalDate.class).single());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM crm_staff WHERE user_id='yang'").query(Long.class).single());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM crm_permission_grants WHERE user_id='wu'").query(Long.class).single());
        assertEquals("手工调整后的合同标题", jdbc.sql("SELECT title FROM crm_contracts WHERE id='crm-contract-1'").query(String.class).single());

        // Clear crm_staff while keeping an existing contract: permissions/contracts must not be re-seeded, while staff profiles seed.
        jdbc.sql("DELETE FROM crm_staff").update();
        seeder.run(null);
        assertEquals(16, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM crm_permission_grants WHERE user_id='wu'").query(Long.class).single());
        assertEquals(5, jdbc.sql("SELECT COUNT(*) FROM crm_contracts").query(Long.class).single());
    }

    @Test
    void backfillRejectsDemoDisabledRemoteHostAndWrongDatabase() {
        seedPresetUsersOnly();

        DemoStaffBackfillService disabled = backfillService(false, H2_URL, DB_NAME);
        assertThrows(DemoStaffBackfillService.BackfillValidationException.class, disabled::preview);
        assertThrows(DemoStaffBackfillService.BackfillValidationException.class, disabled::apply);

        DemoStaffBackfillService remote = backfillService(true, "jdbc:mysql://10.0.0.8:3306/pandora", "pandora");
        assertThrows(DemoStaffBackfillService.BackfillValidationException.class, remote::preview);

        DemoStaffBackfillService wrongDb = backfillService(true, "jdbc:mysql://localhost:3306/prod_pandora", "pandora");
        assertThrows(DemoStaffBackfillService.BackfillValidationException.class, wrongDb::preview);

        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
    }

    @Test
    void backfillFillsOnlyMissingFieldsPreservesManualEditsIgnoresNonPresetAndIsIdempotent() {
        seedPresetUsersOnly();
        User nonPreset = new User();
        nonPreset.setId("manual-u1");
        nonPreset.setName("手工成员");
        nonPreset.setDepartment("市场运营部");
        nonPreset.setRole(User.Role.EMPLOYEE);
        nonPreset.setPasswordHash("manual-hash");
        userRepository.saveAndFlush(nonPreset);

        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("lin", "自定义运营岗位", "自定义运营职责", null).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("zhao", "   ", "保留客户成功职责", LocalDate.of(2026, 3, 1)).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("chen", "商务结算专员", "", null).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("wu", "自定义人力岗位", "自定义人力职责", LocalDate.of(2025, 11, 1)).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("li", "技术负责人", "自定义技术职责", null).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("manual-u1", "手工岗位", "手工职责", null).update();
        jdbc.sql("INSERT INTO crm_contracts (id, user_id, contract_type, title, starts_on, ends_on, indefinite, active) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params("c-manual", "manual-u1", "LABOR", "手工成员合同", LocalDate.of(2026, 8, 1), LocalDate.of(2027, 7, 31), false, true).update();
        jdbc.sql("INSERT INTO crm_permission_grants (user_id, permission, data_scope, granted_by, grant_source) VALUES (?, ?, ?, ?, ?)")
                .params("lin", "CUSTOMER_MANAGE", "ASSIGNED", "admin", "GLOBAL").update();

        DemoStaffBackfillService service = backfillService(true, H2_URL, DB_NAME);
        DemoStaffBackfillService.PreviewReport preview = service.preview();
        assertEquals(11, preview.toInsert());
        assertEquals(4, preview.toUpdate());
        assertEquals(1, preview.toSkip());
        assertEquals(6L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());

        DemoStaffBackfillService.ApplyReport first = service.apply();
        assertEquals(11, first.inserted());
        assertEquals(4, first.updated());
        assertEquals(1, first.skipped());
        assertEquals(17L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());

        assertEquals("自定义运营岗位", jdbc.sql("SELECT position_name FROM crm_staff WHERE user_id='lin'").query(String.class).single());
        assertEquals("自定义运营职责", jdbc.sql("SELECT duties FROM crm_staff WHERE user_id='lin'").query(String.class).single());
        assertEquals(LocalDate.of(2026, 1, 1), jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='lin'").query(LocalDate.class).single());

        assertEquals("客户成功主管", jdbc.sql("SELECT position_name FROM crm_staff WHERE user_id='zhao'").query(String.class).single());
        assertEquals("保留客户成功职责", jdbc.sql("SELECT duties FROM crm_staff WHERE user_id='zhao'").query(String.class).single());

        assertEquals("负责营收台账核对、订单结算与退款跟踪，按月输出营收报表。",
                jdbc.sql("SELECT duties FROM crm_staff WHERE user_id='chen'").query(String.class).single());
        assertEquals(LocalDate.of(2026, 2, 1), jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='chen'").query(LocalDate.class).single());

        assertEquals("自定义人力岗位", jdbc.sql("SELECT position_name FROM crm_staff WHERE user_id='wu'").query(String.class).single());
        assertEquals(LocalDate.of(2025, 11, 1), jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='wu'").query(LocalDate.class).single());

        // Non-preset user and non-staff tables remain untouched.
        assertNull(jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='manual-u1'").query(LocalDate.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM crm_contracts").query(Long.class).single());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM crm_permission_grants").query(Long.class).single());

        DemoStaffBackfillService.ApplyReport second = service.apply();
        assertEquals(0, second.inserted());
        assertEquals(0, second.updated());
        assertEquals(16, second.skipped());
    }

    @Test
    void backfillStopsOnIdentityMismatchWithoutLeakingSensitiveFields() {
        seedPresetUsersOnly();
        jdbc.sql("UPDATE users SET phone = ?, id_number = ?, department = ? WHERE id = ?")
                .params("13912345678", "110101199001019999", "错误部门", "lin").update();
        jdbc.sql("DELETE FROM users WHERE id = ?").param("yang").update();

        DemoStaffBackfillService service = backfillService(true, H2_URL, DB_NAME);
        var ex = assertThrows(DemoStaffBackfillService.BackfillValidationException.class, service::apply);
        assertTrue(ex.getMessage().contains("lin"));
        assertTrue(ex.getMessage().contains("yang"));
        assertFalse(ex.getMessage().contains("13912345678"));
        assertFalse(ex.getMessage().contains("110101199001019999"));
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
    }

    @Test
    void backfillRollsBackTransactionOnMidWriteFailure() {
        seedPresetUsersOnly();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("lin", "业务运营专员", "原有职责", null).update();

        DemoStaffBackfillService service = backfillService(true, H2_URL, DB_NAME);
        AtomicInteger writes = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> service.apply(userId -> {
            if (writes.incrementAndGet() == 5) {
                throw new IllegalStateException("simulated mid-transaction failure");
            }
        }));

        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
        assertNull(jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='lin'").query(LocalDate.class).single());
    }

    @Test
    void rollbackRevertsUneditedChangesAndPreservesSubsequentManualEdits(@TempDir Path tempDir) throws Exception {
        seedPresetUsersOnly();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("lin", "业务运营专员", "原林予安职责", null).update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("zhao", "客户成功主管", "原赵敏职责", null).update();

        Path backupFile = tempDir.resolve("backup.json");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int applyCode = DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=apply",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=true",
                "--backup=" + backupFile
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(0, applyCode, errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(backupFile));
        assertEquals(16L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());

        // Subsequent manual edits on 1 inserted row (founder) and 1 updated row (lin)
        jdbc.sql("UPDATE crm_staff SET position_name = ? WHERE user_id = ?").params("联合创始人", "founder").update();
        jdbc.sql("UPDATE crm_staff SET hired_on = ? WHERE user_id = ?").params(LocalDate.of(2026, 1, 15), "lin").update();

        outBytes.reset();
        errBytes.reset();
        int rollbackCode = DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=rollback",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=true",
                "--backup=" + backupFile
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(0, rollbackCode, errBytes.toString(StandardCharsets.UTF_8));
        String rollbackJson = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(rollbackJson.contains("\"deleted\" : 13"));
        assertTrue(rollbackJson.contains("\"reverted\" : 1"));
        assertTrue(rollbackJson.contains("founder"));
        assertTrue(rollbackJson.contains("lin"));

        // 13 untouched inserted rows deleted; founder + lin + zhao remain (3 rows)
        assertEquals(3L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());
        assertEquals("联合创始人", jdbc.sql("SELECT position_name FROM crm_staff WHERE user_id='founder'").query(String.class).single());
        assertEquals(LocalDate.of(2026, 1, 15), jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='lin'").query(LocalDate.class).single());
        assertNull(jdbc.sql("SELECT hired_on FROM crm_staff WHERE user_id='zhao'").query(LocalDate.class).single());
        assertEquals("原赵敏职责", jdbc.sql("SELECT duties FROM crm_staff WHERE user_id='zhao'").query(String.class).single());
    }

    @Test
    void cliPreviewIdempotentApplyAndGuardsWorkWithoutSensitiveOutput(@TempDir Path tempDir) throws Exception {
        seedPresetUsersOnly();
        jdbc.sql("UPDATE users SET phone = ?, id_number = ? WHERE id = ?")
                .params("13800009999", "110101199001018888", "founder").update();
        jdbc.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                .params("lin", "业务运营专员", "保留原职责", null).update();

        Path backupFile = tempDir.resolve("cli-backup.json");
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

        int previewCode = DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=preview",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=true"
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(0, previewCode, errBytes.toString(StandardCharsets.UTF_8));
        String previewJson = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(previewJson.contains("\"toInsert\" : 15"));
        assertTrue(previewJson.contains("\"toUpdate\" : 1"));
        assertFalse(previewJson.contains("13800009999"));
        assertFalse(previewJson.contains("110101199001018888"));
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM crm_staff").query(Long.class).single());

        outBytes.reset();
        errBytes.reset();
        int firstApply = DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=apply",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=true",
                "--backup=" + backupFile
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(0, firstApply, errBytes.toString(StandardCharsets.UTF_8));
        String firstBackupContent = Files.readString(backupFile, StandardCharsets.UTF_8);
        assertFalse(firstBackupContent.contains("13800009999"));
        assertFalse(firstBackupContent.contains("110101199001018888"));

        // Second apply pointing to the same backup file must do 0 changes and preserve the original backup file.
        outBytes.reset();
        errBytes.reset();
        int secondApply = DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=apply",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=true",
                "--backup=" + backupFile
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(0, secondApply, errBytes.toString(StandardCharsets.UTF_8));
        String secondJson = outBytes.toString(StandardCharsets.UTF_8);
        assertTrue(secondJson.contains("\"inserted\" : 0"));
        assertTrue(secondJson.contains("\"updated\" : 0"));
        assertTrue(secondJson.contains("\"skipped\" : 16"));
        assertTrue(secondJson.contains("\"backupWritten\" : false"));
        assertEquals(firstBackupContent, Files.readString(backupFile, StandardCharsets.UTF_8));

        // Guard failures return non-zero exit code
        assertEquals(1, DemoStaffBackfillTool.runCli(new String[]{
                DemoStaffBackfillTool.TRIGGER_FLAG,
                "--mode=preview",
                "--expected-db=" + DB_NAME,
                "--db-url=" + H2_URL,
                "--db-user=sa",
                "--db-password=",
                "--demo-data-enabled=false"
        }, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8)));
    }
}
