package com.pandora.server.config;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 显式执行的演示员工档案补录服务：
 * 仅在启用演示数据且目标为本机演示库（或隔离测试内存库）时运行，
 * 复用 {@link DataSeeder#DEMO_STAFF_PROFILES}，只补全缺失字段与缺失档案，保留已有人工编辑并在单事务内验证与回滚。
 */
public class DemoStaffBackfillService {
    private static final Pattern MYSQL_URL_PATTERN =
            Pattern.compile("^jdbc:mysql://([^/:?#]+)(?::\\d+)?/([^?;#]+).*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_MEM_URL_PATTERN =
            Pattern.compile("^jdbc:h2:mem:([^;?#]+).*$", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter TS_FORMAT =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneId.of("Asia/Shanghai"));

    public enum Action { INSERT, UPDATE, SKIP }

    public record StaffRow(String positionName, String duties, LocalDate hiredOn) {}

    public record PlanEntry(
            String userId,
            String name,
            String department,
            String role,
            Action action,
            StaffRow before,
            List<String> filledFields,
            StaffRow after
    ) {}

    public record TableCounts(
            long users,
            long crmStaff,
            long crmContracts,
            long crmContractAttachments,
            long crmPermissionGrants,
            long crmCustomerGrants
    ) {}

    public record PreviewReport(
            String database,
            List<PlanEntry> entries,
            int toInsert,
            int toUpdate,
            int toSkip,
            TableCounts baselineCounts
    ) {}

    public record BackupEntry(
            String userId,
            Action action,
            StaffRow before,
            List<String> filledFields,
            StaffRow written
    ) {}

    public record BackupSnapshot(
            int schemaVersion,
            String createdAt,
            String database,
            TableCounts baselineCounts,
            List<BackupEntry> entries
    ) {}

    public record ApplyReport(
            String database,
            int inserted,
            int updated,
            int skipped,
            List<PlanEntry> entries,
            BackupSnapshot backup,
            TableCounts beforeCounts,
            TableCounts afterCounts
    ) {}

    public record PreservedEdit(String userId, List<String> changedFields, String reason) {}

    public record RollbackReport(
            String database,
            int deleted,
            int reverted,
            int skipped,
            List<PreservedEdit> preservedManualEdits
    ) {}

    public static class BackfillValidationException extends IllegalStateException {
        public BackfillValidationException(String message) {
            super(message);
        }

        public BackfillValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record UserIdentity(String id, String name, String department, String role) {}

    private final JdbcClient db;
    private final TransactionOperations tx;
    private final boolean demoDataEnabled;
    private final String datasourceUrl;
    private final String expectedDatabase;

    public DemoStaffBackfillService(JdbcClient db,
                                    TransactionOperations tx,
                                    boolean demoDataEnabled,
                                    String datasourceUrl,
                                    String expectedDatabase) {
        this.db = Objects.requireNonNull(db, "db");
        this.tx = Objects.requireNonNull(tx, "tx");
        this.demoDataEnabled = demoDataEnabled;
        this.datasourceUrl = datasourceUrl == null ? "" : datasourceUrl.trim();
        this.expectedDatabase = expectedDatabase == null ? "" : expectedDatabase.trim();
    }

    /** 校验演示模式、本地连接与数据库名称，并确认所需基础表已存在。 */
    public String validateEnvironment() {
        if (!demoDataEnabled) {
            throw new BackfillValidationException("未启用演示数据配置（pandora.demo-data.enabled=true），禁止执行演示档案补录");
        }
        String database = resolveAndVerifyDatabase();
        try {
            db.sql("SELECT COUNT(*) FROM users WHERE 1 = 0").query(Long.class).single();
            db.sql("SELECT COUNT(*) FROM crm_staff WHERE 1 = 0").query(Long.class).single();
        } catch (DataAccessException ex) {
            throw new BackfillValidationException("目标数据库缺少 users 或 crm_staff 表，请先初始化表结构", ex);
        }
        return database;
    }

    /** 只读预览差异：核对 16 个预置账号身份后计算将插入、更新和跳过的档案字段。 */
    public PreviewReport preview() {
        String database = validateEnvironment();
        Map<String, UserIdentity> identities = loadIdentities(false);
        verifyIdentities(identities);
        Map<String, StaffRow> existing = loadExistingStaff(false);
        List<PlanEntry> entries = buildPlan(identities, existing);
        TableCounts baseline = readTableCounts();
        int toInsert = (int) entries.stream().filter(e -> e.action() == Action.INSERT).count();
        int toUpdate = (int) entries.stream().filter(e -> e.action() == Action.UPDATE).count();
        int toSkip = (int) entries.stream().filter(e -> e.action() == Action.SKIP).count();
        return new PreviewReport(database, entries, toInsert, toUpdate, toSkip, baseline);
    }

    /** 在单事务内锁定预置成员与档案行，仅补全空缺项并提交前校验 16 份档案完整性。 */
    public ApplyReport apply() {
        return apply(null);
    }

    ApplyReport apply(Consumer<String> afterWriteHook) {
        String database = validateEnvironment();
        return tx.execute(status -> {
            Map<String, UserIdentity> identities = loadIdentities(true);
            verifyIdentities(identities);
            TableCounts beforeCounts = readTableCounts();
            Map<String, StaffRow> existing = loadExistingStaff(true);
            List<PlanEntry> entries = buildPlan(identities, existing);

            int inserted = 0;
            int updated = 0;
            int skipped = 0;
            List<BackupEntry> backupEntries = new ArrayList<>(entries.size());
            for (PlanEntry entry : entries) {
                switch (entry.action()) {
                    case INSERT -> {
                        db.sql("INSERT INTO crm_staff (user_id, position_name, duties, hired_on) VALUES (?, ?, ?, ?)")
                                .params(entry.userId(), entry.after().positionName(), entry.after().duties(), entry.after().hiredOn())
                                .update();
                        inserted++;
                    }
                    case UPDATE -> {
                        db.sql("UPDATE crm_staff SET position_name = ?, duties = ?, hired_on = ? WHERE user_id = ?")
                                .params(entry.after().positionName(), entry.after().duties(), entry.after().hiredOn(), entry.userId())
                                .update();
                        updated++;
                    }
                    case SKIP -> skipped++;
                }
                backupEntries.add(new BackupEntry(
                        entry.userId(),
                        entry.action(),
                        entry.before(),
                        entry.filledFields(),
                        entry.action() == Action.SKIP ? null : entry.after()
                ));
                if (afterWriteHook != null && entry.action() != Action.SKIP) {
                    afterWriteHook.accept(entry.userId());
                }
            }

            verifyPostWriteIntegrity();
            TableCounts afterCounts = readTableCounts();
            verifyProtectedTablesUnchanged(beforeCounts, afterCounts);

            BackupSnapshot backup = new BackupSnapshot(
                    1,
                    TS_FORMAT.format(Instant.now()),
                    database,
                    beforeCounts,
                    backupEntries
            );
            return new ApplyReport(database, inserted, updated, skipped, entries, backup, beforeCounts, afterCounts);
        });
    }

    /** 按备份快照在单事务内撤回未受后续人工编辑影响的补录改动，保留后续人工调整。 */
    public RollbackReport rollback(BackupSnapshot snapshot) {
        if (snapshot == null || snapshot.entries() == null) {
            throw new BackfillValidationException("备份快照无效或缺少条目");
        }
        String database = validateEnvironment();
        if (snapshot.database() == null || !snapshot.database().equalsIgnoreCase(database)) {
            throw new BackfillValidationException("备份快照目标数据库与当前库不匹配: " + snapshot.database() + " vs " + database);
        }

        return tx.execute(status -> {
            int deleted = 0;
            int reverted = 0;
            int skipped = 0;
            List<PreservedEdit> preserved = new ArrayList<>();

            for (BackupEntry entry : snapshot.entries()) {
                if (entry.action() == Action.SKIP || entry.written() == null) {
                    skipped++;
                    continue;
                }
                StaffRow current = db.sql("""
                        SELECT position_name, duties, hired_on
                        FROM crm_staff WHERE user_id = ? FOR UPDATE
                        """)
                        .param(entry.userId())
                        .query((rs, rowNum) -> new StaffRow(
                                rs.getString("position_name"),
                                rs.getString("duties"),
                                rs.getObject("hired_on", LocalDate.class)
                        ))
                        .optional()
                        .orElse(null);

                if (entry.action() == Action.INSERT) {
                    if (current == null) {
                        skipped++;
                        continue;
                    }
                    List<String> changed = diffFields(current, entry.written());
                    if (changed.isEmpty()) {
                        db.sql("DELETE FROM crm_staff WHERE user_id = ?").param(entry.userId()).update();
                        deleted++;
                    } else {
                        skipped++;
                        preserved.add(new PreservedEdit(entry.userId(), changed, "新增档案在补录后被人工修改，已保留"));
                    }
                } else if (entry.action() == Action.UPDATE) {
                    if (current == null) {
                        skipped++;
                        preserved.add(new PreservedEdit(entry.userId(), List.of("row"), "原更新档案已不存在，无法自动还原"));
                        continue;
                    }
                    if (entry.before() == null) {
                        throw new BackfillValidationException("备份快照缺少更新前原值: " + entry.userId());
                    }
                    String targetPos = current.positionName();
                    String targetDuties = current.duties();
                    LocalDate targetHiredOn = current.hiredOn();
                    boolean revertedAny = false;
                    List<String> changed = new ArrayList<>();
                    Set<String> filled = new LinkedHashSet<>(entry.filledFields() == null ? List.of() : entry.filledFields());

                    if (filled.contains("positionName")) {
                        if (Objects.equals(current.positionName(), entry.written().positionName())) {
                            targetPos = entry.before().positionName();
                            revertedAny = true;
                        } else {
                            changed.add("positionName");
                        }
                    }
                    if (filled.contains("duties")) {
                        if (Objects.equals(current.duties(), entry.written().duties())) {
                            targetDuties = entry.before().duties();
                            revertedAny = true;
                        } else {
                            changed.add("duties");
                        }
                    }
                    if (filled.contains("hiredOn")) {
                        if (Objects.equals(current.hiredOn(), entry.written().hiredOn())) {
                            targetHiredOn = entry.before().hiredOn();
                            revertedAny = true;
                        } else {
                            changed.add("hiredOn");
                        }
                    }

                    if (revertedAny) {
                        db.sql("UPDATE crm_staff SET position_name = ?, duties = ?, hired_on = ? WHERE user_id = ?")
                                .params(targetPos, targetDuties, targetHiredOn, entry.userId())
                                .update();
                        reverted++;
                    } else {
                        skipped++;
                    }
                    if (!changed.isEmpty()) {
                        preserved.add(new PreservedEdit(entry.userId(), changed, "补录字段在写入后被人工修改，已保留人工值"));
                    }
                }
            }
            return new RollbackReport(database, deleted, reverted, skipped, preserved);
        });
    }

    private String resolveAndVerifyDatabase() {
        Matcher mysql = MYSQL_URL_PATTERN.matcher(datasourceUrl);
        if (mysql.matches()) {
            String host = mysql.group(1);
            String dbName = mysql.group(2);
            if (!"localhost".equalsIgnoreCase(host) && !"127.0.0.1".equals(host)) {
                throw new BackfillValidationException("仅允许针对本机 MySQL（localhost/127.0.0.1）执行演示档案补录，当前主机: " + host);
            }
            if (expectedDatabase.isBlank()) {
                throw new BackfillValidationException("必须明确指定预期数据库名称（--expected-db）");
            }
            if (!expectedDatabase.equals(dbName)) {
                throw new BackfillValidationException("目标数据库名称与预期不一致: 实际 " + dbName + "，预期 " + expectedDatabase);
            }
            return dbName;
        }
        Matcher h2 = H2_MEM_URL_PATTERN.matcher(datasourceUrl);
        if (h2.matches()) {
            String dbName = h2.group(1);
            if (!expectedDatabase.isBlank() && !expectedDatabase.equalsIgnoreCase(dbName)) {
                throw new BackfillValidationException("测试内存库名称与预期不一致: 实际 " + dbName + "，预期 " + expectedDatabase);
            }
            return dbName;
        }
        throw new BackfillValidationException("不支持或受限的数据库连接地址，仅支持本机 MySQL 或隔离 H2 内存库");
    }

    private Map<String, UserIdentity> loadIdentities(boolean lockRows) {
        List<String> ids = DataSeeder.DEMO_STAFF_PROFILES.stream()
                .map(DataSeeder.DemoStaffProfile::userId)
                .toList();
        String sql = "SELECT id, name, department, role FROM users WHERE id IN (:ids) ORDER BY id"
                + (lockRows ? " FOR UPDATE" : "");
        Map<String, UserIdentity> map = new LinkedHashMap<>();
        db.sql(sql).param("ids", ids).query((rs, rowNum) -> {
            UserIdentity u = new UserIdentity(
                    rs.getString("id"),
                    rs.getString("name"),
                    rs.getString("department"),
                    rs.getString("role")
            );
            map.put(u.id(), u);
            return u;
        }).list();
        return map;
    }

    private void verifyIdentities(Map<String, UserIdentity> identities) {
        List<String> issues = new ArrayList<>();
        for (DataSeeder.DemoStaffProfile profile : DataSeeder.DEMO_STAFF_PROFILES) {
            UserIdentity actual = identities.get(profile.userId());
            if (actual == null) {
                issues.add(profile.userId() + "(缺失账号)");
                continue;
            }
            List<String> fields = new ArrayList<>();
            if (!Objects.equals(profile.expectedName(), actual.name())) fields.add("姓名");
            if (!Objects.equals(profile.expectedDepartment(), actual.department())) fields.add("部门");
            if (!Objects.equals(profile.expectedRole().name(), actual.role())) fields.add("身份");
            if (!fields.isEmpty()) {
                issues.add(profile.userId() + "(" + String.join("/", fields) + "不符)");
            }
        }
        if (!issues.isEmpty()) {
            throw new BackfillValidationException("预置演示账号核对失败，已中止补录，请核对账号范围: " + String.join("，", issues));
        }
    }

    private Map<String, StaffRow> loadExistingStaff(boolean lockRows) {
        List<String> ids = DataSeeder.DEMO_STAFF_PROFILES.stream()
                .map(DataSeeder.DemoStaffProfile::userId)
                .toList();
        String sql = "SELECT user_id, position_name, duties, hired_on FROM crm_staff WHERE user_id IN (:ids) ORDER BY user_id"
                + (lockRows ? " FOR UPDATE" : "");
        Map<String, StaffRow> map = new LinkedHashMap<>();
        db.sql(sql).param("ids", ids).query((rs, rowNum) -> {
            StaffRow row = new StaffRow(
                    rs.getString("position_name"),
                    rs.getString("duties"),
                    rs.getObject("hired_on", LocalDate.class)
            );
            map.put(rs.getString("user_id"), row);
            return row;
        }).list();
        return map;
    }

    private List<PlanEntry> buildPlan(Map<String, UserIdentity> identities, Map<String, StaffRow> existing) {
        List<PlanEntry> entries = new ArrayList<>(DataSeeder.DEMO_STAFF_PROFILES.size());
        for (DataSeeder.DemoStaffProfile profile : DataSeeder.DEMO_STAFF_PROFILES) {
            UserIdentity user = identities.get(profile.userId());
            StaffRow before = existing.get(profile.userId());
            if (before == null) {
                StaffRow after = new StaffRow(profile.positionName(), profile.duties(), profile.hiredOn());
                entries.add(new PlanEntry(
                        profile.userId(), user.name(), user.department(), user.role(),
                        Action.INSERT, null, List.of("positionName", "duties", "hiredOn"), after
                ));
                continue;
            }
            List<String> filled = new ArrayList<>(3);
            boolean missingPos = isBlank(before.positionName());
            boolean missingDuties = isBlank(before.duties());
            boolean missingHiredOn = before.hiredOn() == null;
            if (missingPos) filled.add("positionName");
            if (missingDuties) filled.add("duties");
            if (missingHiredOn) filled.add("hiredOn");

            if (filled.isEmpty()) {
                entries.add(new PlanEntry(
                        profile.userId(), user.name(), user.department(), user.role(),
                        Action.SKIP, before, List.of(), before
                ));
            } else {
                StaffRow after = new StaffRow(
                        missingPos ? profile.positionName() : before.positionName(),
                        missingDuties ? profile.duties() : before.duties(),
                        missingHiredOn ? profile.hiredOn() : before.hiredOn()
                );
                entries.add(new PlanEntry(
                        profile.userId(), user.name(), user.department(), user.role(),
                        Action.UPDATE, before, List.copyOf(filled), after
                ));
            }
        }
        return entries;
    }

    private void verifyPostWriteIntegrity() {
        Map<String, StaffRow> after = loadExistingStaff(false);
        if (after.size() != DataSeeder.DEMO_STAFF_PROFILES.size()) {
            throw new IllegalStateException("提交前校验失败：预置员工档案数量应为 " + DataSeeder.DEMO_STAFF_PROFILES.size() + "，实际为 " + after.size());
        }
        for (DataSeeder.DemoStaffProfile profile : DataSeeder.DEMO_STAFF_PROFILES) {
            StaffRow row = after.get(profile.userId());
            if (row == null || isBlank(row.positionName()) || isBlank(row.duties()) || row.hiredOn() == null) {
                throw new IllegalStateException("提交前校验失败：预置员工档案字段仍不完整: " + profile.userId());
            }
        }
    }

    private void verifyProtectedTablesUnchanged(TableCounts before, TableCounts after) {
        if (before.users() != after.users()
                || before.crmContracts() != after.crmContracts()
                || before.crmContractAttachments() != after.crmContractAttachments()
                || before.crmPermissionGrants() != after.crmPermissionGrants()
                || before.crmCustomerGrants() != after.crmCustomerGrants()) {
            throw new IllegalStateException("提交前校验失败：检测到非目标表计数发生变化，已回滚事务");
        }
    }

    private TableCounts readTableCounts() {
        return new TableCounts(
                countTable("users"),
                countTable("crm_staff"),
                countTable("crm_contracts"),
                countTable("crm_contract_attachments"),
                countTable("crm_permission_grants"),
                countTable("crm_customer_grants")
        );
    }

    private long countTable(String table) {
        return db.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private static List<String> diffFields(StaffRow a, StaffRow b) {
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(a.positionName(), b.positionName())) changed.add("positionName");
        if (!Objects.equals(a.duties(), b.duties())) changed.add("duties");
        if (!Objects.equals(a.hiredOn(), b.hiredOn())) changed.add("hiredOn");
        return changed;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
