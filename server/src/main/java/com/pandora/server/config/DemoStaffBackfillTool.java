package com.pandora.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 显式命令行入口（--demo-staff-backfill）：
 * 不启动 Spring Boot Web 容器与定时/种子 Runner，直接针对指定本地库执行差异预览、事务补录或按备份撤回。
 */
public final class DemoStaffBackfillTool {
    public static final String TRIGGER_FLAG = "--demo-staff-backfill";
    private static final String DEFAULT_MYSQL_URL =
            "jdbc:mysql://localhost:3306/pandora?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true";
    private static final DateTimeFormatter BACKUP_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private DemoStaffBackfillTool() {}

    public static boolean isRequested(String[] args) {
        if (args == null) return false;
        for (String arg : args) {
            if (TRIGGER_FLAG.equals(arg)) return true;
        }
        return false;
    }

    public static void main(String[] args) {
        int code = runCli(args);
        if (code != 0) System.exit(code);
    }

    public static int runCli(String[] args) {
        return runCli(args,
                new PrintStream(System.out, true, StandardCharsets.UTF_8),
                new PrintStream(System.err, true, StandardCharsets.UTF_8));
    }

    static int runCli(String[] args, PrintStream out, PrintStream err) {
        try {
            Map<String, String> flags = parseFlags(args);
            String mode = flags.getOrDefault("mode", "preview").trim().toLowerCase(Locale.ROOT);
            if (!Set.of("preview", "apply", "rollback").contains(mode)) {
                throw new DemoStaffBackfillService.BackfillValidationException("不支持的 --mode 参数: " + mode + "（可选 preview / apply / rollback）");
            }
            Map<String, String> dotEnv = loadEnvFile(flags.get("env-file"));
            String dbUrl = firstNonBlank(flags.get("db-url"), System.getenv("PANDORA_DB_URL"), dotEnv.get("PANDORA_DB_URL"), DEFAULT_MYSQL_URL);
            String dbUser = firstNonBlank(flags.get("db-user"), System.getenv("PANDORA_DB_USERNAME"), dotEnv.get("PANDORA_DB_USERNAME"), "pandora_app");
            String dbPassword = firstPresent(flags.get("db-password"), System.getenv("PANDORA_DB_PASSWORD"), dotEnv.get("PANDORA_DB_PASSWORD"), "");
            String expectedDb = firstNonBlank(flags.get("expected-db"), "pandora");
            boolean demoEnabled = resolveDemoEnabled(flags, dotEnv);

            DriverManagerDataSource ds = new DriverManagerDataSource();
            ds.setUrl(dbUrl);
            ds.setUsername(dbUser);
            ds.setPassword(dbPassword);
            DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
            TransactionTemplate tx = new TransactionTemplate(txManager);
            JdbcClient db = JdbcClient.create(ds);

            DemoStaffBackfillService service = new DemoStaffBackfillService(db, tx, demoEnabled, dbUrl, expectedDb);
            ObjectMapper mapper = new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .enable(SerializationFeature.INDENT_OUTPUT);

            switch (mode) {
                case "preview" -> {
                    var report = service.preview();
                    out.println(mapper.writeValueAsString(report));
                }
                case "apply" -> {
                    String backupArg = flags.get("backup");
                    Path backupPath = Path.of(backupArg != null && !backupArg.isBlank()
                            ? backupArg.trim()
                            : "tmp/demo-staff-backfill-backup-" + BACKUP_TS.format(LocalDateTime.now(ZoneId.of("Asia/Shanghai"))) + ".json");
                    var preview = service.preview();
                    boolean hasChanges = preview.toInsert() > 0 || preview.toUpdate() > 0;
                    var report = service.apply();
                    boolean backupWritten = false;
                    if (hasChanges || !Files.exists(backupPath)) {
                        Path parent = backupPath.toAbsolutePath().getParent();
                        if (parent != null) Files.createDirectories(parent);
                        mapper.writeValue(backupPath.toFile(), report.backup());
                        backupWritten = true;
                    }
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("database", report.database());
                    summary.put("inserted", report.inserted());
                    summary.put("updated", report.updated());
                    summary.put("skipped", report.skipped());
                    summary.put("backupPath", backupPath.toString().replace('\\', '/'));
                    summary.put("backupWritten", backupWritten);
                    summary.put("beforeCounts", report.beforeCounts());
                    summary.put("afterCounts", report.afterCounts());
                    summary.put("entries", report.entries());
                    out.println(mapper.writeValueAsString(summary));
                }
                case "rollback" -> {
                    String backupArg = flags.get("backup");
                    if (backupArg == null || backupArg.isBlank()) {
                        throw new DemoStaffBackfillService.BackfillValidationException("rollback 模式必须通过 --backup=<文件路径> 指定备份快照");
                    }
                    Path backupPath = Path.of(backupArg.trim());
                    if (!Files.isRegularFile(backupPath)) {
                        throw new DemoStaffBackfillService.BackfillValidationException("备份快照文件不存在: " + backupPath);
                    }
                    var snapshot = mapper.readValue(backupPath.toFile(), DemoStaffBackfillService.BackupSnapshot.class);
                    var report = service.rollback(snapshot);
                    out.println(mapper.writeValueAsString(report));
                }
                default -> throw new IllegalStateException("Unexpected mode: " + mode);
            }
            return 0;
        } catch (Exception ex) {
            err.println("演示档案补录执行失败: " + sanitizeError(ex));
            return 1;
        }
    }

    private static Map<String, String> parseFlags(String[] args) {
        Map<String, String> flags = new LinkedHashMap<>();
        if (args == null) return flags;
        for (String arg : args) {
            if (arg == null || TRIGGER_FLAG.equals(arg) || !arg.startsWith("--")) continue;
            int eq = arg.indexOf('=');
            if (eq > 2) {
                flags.put(arg.substring(2, eq), arg.substring(eq + 1));
            } else if (arg.length() > 2) {
                flags.put(arg.substring(2), "true");
            }
        }
        return flags;
    }

    private static Map<String, String> loadEnvFile(String explicitPath) throws IOException {
        Path path = null;
        if (explicitPath != null && !explicitPath.isBlank()) {
            path = Path.of(explicitPath.trim());
            if (!Files.isRegularFile(path)) {
                throw new DemoStaffBackfillService.BackfillValidationException("指定的环境配置文件不存在: " + path);
            }
        } else if (Files.isRegularFile(Path.of(".env"))) {
            path = Path.of(".env");
        } else if (Files.isRegularFile(Path.of("..", ".env"))) {
            path = Path.of("..", ".env");
        }
        if (path == null) return Map.of();
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            if (!key.isEmpty()) values.put(key, value);
        }
        return values;
    }

    private static boolean resolveDemoEnabled(Map<String, String> flags, Map<String, String> dotEnv) {
        String explicit = firstNonBlank(
                flags.get("demo-data-enabled"),
                System.getenv("PANDORA_DEMO_DATA_ENABLED"),
                dotEnv.get("PANDORA_DEMO_DATA_ENABLED")
        );
        if (explicit != null) {
            if ("true".equalsIgnoreCase(explicit)) return true;
            if ("false".equalsIgnoreCase(explicit)) return false;
            throw new DemoStaffBackfillService.BackfillValidationException("demo-data-enabled 取值无效: " + explicit);
        }
        String profiles = firstNonBlank(
                flags.get("profiles"),
                System.getenv("SPRING_PROFILES_ACTIVE"),
                dotEnv.get("SPRING_PROFILES_ACTIVE")
        );
        if (profiles == null) return false;
        for (String token : profiles.split(",")) {
            if ("demo".equalsIgnoreCase(token.trim())) return true;
        }
        return false;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c.trim();
        }
        return null;
    }

    private static String firstPresent(String... candidates) {
        for (String c : candidates) {
            if (c != null) return c;
        }
        return "";
    }

    private static String sanitizeError(Exception ex) {
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) return ex.getClass().getSimpleName();
        return msg.replaceAll("password=[^&\\s]+", "password=<REDACTED>");
    }
}
