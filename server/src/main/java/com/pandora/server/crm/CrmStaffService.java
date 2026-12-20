package com.pandora.server.crm;

import com.pandora.server.service.NotificationService;
import com.pandora.server.storage.FileStorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.*;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;
import static com.pandora.server.crm.CrmOperationsService.*;

@Service
public class CrmStaffService {
    private static final int MAX_PDF_BYTES = 8 * 1024 * 1024;
    private static final String CONTRACT_COLUMNS = """
            SELECT c.id, c.user_id, u.name AS employee_name, c.contract_type, c.title,
                   c.starts_on, c.ends_on, c.indefinite, CASE WHEN c.active=TRUE AND NOT EXISTS
                     (SELECT 1 FROM crm_contracts n WHERE n.renewed_from_id=c.id AND n.active=TRUE
                     AND n.starts_on<=:effectiveDay) THEN TRUE ELSE FALSE END AS active, c.file_name, c.renewed_from_id
            FROM crm_contracts c JOIN users u ON u.id=c.user_id
            """;

    private final JdbcClient db;
    private final NotificationService notifications;
    private final int reminderDays;
    private final FileStorageService fileStorage;

    public CrmStaffService(JdbcClient db, NotificationService notifications) {
        this(db, notifications, 30, null);
    }

    public CrmStaffService(JdbcClient db, NotificationService notifications, int reminderDays) {
        this(db, notifications, reminderDays, null);
    }

    @Autowired
    public CrmStaffService(JdbcClient db, NotificationService notifications,
                           @Value("${pandora.crm.contract-reminder-days:30}") int reminderDays,
                           @Autowired(required = false) FileStorageService fileStorage) {
        this.db = db;
        this.notifications = notifications;
        this.reminderDays = Math.max(1, Math.min(365, reminderDays));
        this.fileStorage = fileStorage;
    }

    public List<StaffOverview> staff(Actor actor) {
        boolean fullHr = actor.managementRead() || actor.hasPermission(Permission.HR_ONBOARDING);
        if (!fullHr && !actor.canDelegateDepartment()) {
            throw forbidden();
        }
        boolean canSeeSensitiveIdentity = actor.managementWrite() || actor.hasPermission(Permission.HR_ONBOARDING);
        LocalDate today = today();

        Map<String, List<PermissionGrant>> permMap = new HashMap<>();
        db.sql("SELECT user_id, permission, data_scope, granted_by, grant_source FROM crm_permission_grants ORDER BY permission")
                .query((rs, row) -> {
                    permMap.computeIfAbsent(rs.getString("user_id"), k -> new ArrayList<>()).add(new PermissionGrant(
                            Permission.valueOf(rs.getString("permission")),
                            DataScope.valueOf(rs.getString("data_scope")),
                            rs.getString("granted_by"),
                            GrantSource.valueOf(rs.getString("grant_source"))
                    ));
                    return row;
                }).list();

        var jobs = new HashMap<String, Set<Job>>();
        permMap.forEach((uid, grants) -> jobs.put(uid, CrmAccessService.deriveCompatJobs(
                grants.stream().map(PermissionGrant::permission).collect(java.util.stream.Collectors.toSet()))));

        Map<String, Long> custGrantCounts = new HashMap<>();
        db.sql("SELECT user_id, COUNT(*) AS cnt FROM crm_customer_grants GROUP BY user_id")
                .query((rs, row) -> custGrantCounts.put(rs.getString("user_id"), rs.getLong("cnt"))).list();

        Map<String, ContractType> latestContractType = new HashMap<>();
        db.sql("SELECT user_id, contract_type FROM crm_contracts ORDER BY active DESC, COALESCE(ends_on, '9999-12-31') DESC, id")
                .query((rs, row) -> latestContractType.putIfAbsent(
                        rs.getString("user_id"), parseContractType(rs.getString("contract_type")))).list();

        StringBuilder sql = new StringBuilder("""
                SELECT u.id, u.name, u.department, u.role, u.enabled, u.phone, u.gender, u.id_number, u.direct_reviewer_id,
                       p.position_name, p.duties, p.hired_on,
                  CASE WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id
                       AND c.active=TRUE AND c.starts_on<=:today AND c.indefinite=TRUE) THEN 'INDEFINITE'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id
                       AND c.active=TRUE AND c.starts_on<=:today AND c.ends_on>:cutoff) THEN 'VALID'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id
                       AND c.active=TRUE AND c.starts_on<=:today AND c.ends_on>=:today) THEN 'EXPIRING'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id AND c.active=TRUE AND c.starts_on>:today) THEN 'PENDING'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id AND c.indefinite=FALSE AND c.ends_on<:today AND c.active=TRUE) THEN 'EXPIRED'
                       ELSE 'MISSING' END AS contract_status,
                  CASE WHEN NOT EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id) THEN TRUE
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id AND c.active=TRUE
                            AND c.file_name IS NULL AND c.storage_key IS NULL AND c.file_data IS NULL) THEN TRUE
                       ELSE FALSE END AS missing_pdf
                FROM users u LEFT JOIN crm_staff p ON u.id=p.user_id
                """);
        if (!fullHr) {
            sql.append(" WHERE u.department = :dept");
        }
        sql.append(" ORDER BY u.department, u.name, u.id");

        var spec = db.sql(sql.toString())
                .param("today", today)
                .param("cutoff", today.plusDays(reminderDays));
        if (!fullHr) {
            spec = spec.param("dept", actor.department());
        }
        return spec.query((rs, row) -> {
            String uid = rs.getString("id");
            return new StaffOverview(
                    uid,
                    rs.getString("name"),
                    rs.getString("department"),
                    rs.getBoolean("enabled"),
                    rs.getString("position_name"),
                    rs.getString("duties"),
                    rs.getObject("hired_on", LocalDate.class),
                    rs.getString("contract_status"),
                    jobs.getOrDefault(uid, Set.of()),
                    rs.getString("role"),
                    canSeeSensitiveIdentity ? rs.getString("phone") : null,
                    canSeeSensitiveIdentity ? rs.getString("gender") : null,
                    canSeeSensitiveIdentity ? rs.getString("id_number") : null,
                    canSeeSensitiveIdentity ? rs.getString("direct_reviewer_id") : null,
                    latestContractType.getOrDefault(uid, ContractType.LABOR),
                    rs.getBoolean("missing_pdf"),
                    permMap.getOrDefault(uid, List.of()),
                    custGrantCounts.getOrDefault(uid, 0L)
            );
        }).list();
    }

    public StaffDetail detail(Actor actor, String userId) {
        return detail(actor, userId, null, null);
    }

    public StaffDetail detail(Actor actor, String userId, LocalDate from, LocalDate to) {
        boolean fullHr = actor.managementRead() || actor.hasPermission(Permission.HR_ONBOARDING);
        if (!fullHr && !actor.canDelegateDepartment()) {
            throw forbidden();
        }
        if (from != null && to != null) dates(from, to);
        boolean canSeeSensitiveIdentity = (actor.managementWrite() || actor.hasPermission(Permission.HR_ONBOARDING)) && !actor.isShareholder();
        Staff staff = db.sql("""
                SELECT u.id, u.name, u.department, u.enabled, u.role, u.gender, u.id_number, u.direct_reviewer_id,
                       p.position_name, p.duties, p.hired_on, u.phone
                FROM users u LEFT JOIN crm_staff p ON u.id=p.user_id WHERE u.id=?
                """).param(userId).query((rs, row) -> {
            String dept = rs.getString("department");
            if (!fullHr && !Objects.equals(dept, actor.department())) {
                throw forbidden();
            }
            return new Staff(
                    rs.getString("id"), rs.getString("name"), dept, rs.getBoolean("enabled"),
                    rs.getString("position_name"), rs.getString("duties"),
                    rs.getObject("hired_on", LocalDate.class),
                    actor.isShareholder() ? null : rs.getString("phone"),
                    rs.getString("role"),
                    canSeeSensitiveIdentity ? rs.getString("gender") : null,
                    canSeeSensitiveIdentity ? rs.getString("id_number") : null,
                    canSeeSensitiveIdentity ? rs.getString("direct_reviewer_id") : null
            );
        }).optional().orElseThrow(() -> missing("员工"));

        Map<String, List<ContractAttachment>> attMap = new HashMap<>();
        db.sql("""
                SELECT a.id, a.contract_id, a.file_name
                FROM crm_contract_attachments a
                JOIN crm_contracts c ON c.id = a.contract_id
                WHERE c.user_id = ? ORDER BY a.uploaded_at DESC, a.id
                """).param(userId).query(ContractAttachment.class).list()
                .forEach(a -> attMap.computeIfAbsent(a.contractId(), k -> new ArrayList<>()).add(a));

        List<Contract> contracts = db.sql(CONTRACT_COLUMNS + "WHERE c.user_id=:staffId ORDER BY COALESCE(c.ends_on, '9999-12-31') DESC, c.id")
                .param("staffId",userId).param("effectiveDay",today()).query((rs, row) -> new Contract(
                        rs.getString("id"), rs.getString("user_id"), rs.getString("employee_name"),
                        rs.getString("title"), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), rs.getBoolean("active"),
                        rs.getString("file_name"), rs.getString("renewed_from_id"),
                        attMap.getOrDefault(rs.getString("id"), List.of()),
                        parseContractType(rs.getString("contract_type")),
                        rs.getBoolean("indefinite")
                )).list();

        StringBuilder pSql = new StringBuilder("""
                SELECT b.id AS business_id, b.kind, b.status, b.business_date,
                       CASE WHEN COALESCE(b.recorded_by, b.owner_id)=:user THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:user
                WHERE b.kind <> 'MALL_ORDER' AND (COALESCE(b.recorded_by, b.owner_id)=:user OR p.user_id=:user)
                """);
        if (from != null) pSql.append(" AND b.business_date >= :from");
        if (to != null) pSql.append(" AND b.business_date <= :to");
        pSql.append(" ORDER BY b.business_date DESC, b.id");
        var spec = db.sql(pSql.toString()).param("user", userId);
        if (from != null) spec = spec.param("from", from);
        if (to != null) spec = spec.param("to", to);
        List<StaffParticipation> participation = spec.query(StaffParticipation.class).list();

        List<PermissionGrant> perms = db.sql("""
                SELECT permission, data_scope, granted_by, grant_source
                FROM crm_permission_grants WHERE user_id = ? ORDER BY permission
                """).param(userId).query((rs, row) -> new PermissionGrant(
                Permission.valueOf(rs.getString("permission")),
                DataScope.valueOf(rs.getString("data_scope")),
                rs.getString("granted_by"),
                GrantSource.valueOf(rs.getString("grant_source"))
        )).list();
        long custGrantCount = db.sql("SELECT COUNT(*) FROM crm_customer_grants WHERE user_id = ?")
                .param(userId).query(Long.class).single();

        return new StaffDetail(staff, contracts, participation, summarizeParticipation(participation), perms, custGrantCount);
    }

    /** 单条聚合 SQL 统计全部员工的服务事项参与汇总（排除线上商城导入订单），避免导出 N+1 查询。 */
    public Map<String, ParticipationSummary> participationSummaries(Actor actor, LocalDate from, LocalDate to) {
        actor.requireRead(Permission.HR_ONBOARDING);
        if (from != null && to != null) dates(from, to);
        StringBuilder sql = new StringBuilder("""
                SELECT u_id, kind,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN is_resp = 1 THEN 1 ELSE 0 END) AS resp_cnt,
                       SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END) AS comp_cnt
                FROM (
                    SELECT COALESCE(b.recorded_by, b.owner_id) AS u_id, b.id AS bid, b.kind, b.status, b.business_date, 1 AS is_resp
                    FROM crm_business b
                    WHERE b.kind <> 'MALL_ORDER' AND COALESCE(b.recorded_by, b.owner_id) IS NOT NULL
                    UNION ALL
                    SELECT p.user_id AS u_id, b.id AS bid, b.kind, b.status, b.business_date, 0 AS is_resp
                    FROM crm_participants p
                    JOIN crm_business b ON b.id = p.business_id
                    WHERE b.kind <> 'MALL_ORDER'
                      AND (COALESCE(b.recorded_by, b.owner_id) IS NULL OR COALESCE(b.recorded_by, b.owner_id) <> p.user_id)
                ) t
                WHERE 1=1
                """);
        if (from != null) sql.append(" AND t.business_date >= :from");
        if (to != null) sql.append(" AND t.business_date <= :to");
        sql.append(" GROUP BY u_id, kind");
        var spec = db.sql(sql.toString());
        if (from != null) spec = spec.param("from", from);
        if (to != null) spec = spec.param("to", to);

        record AggRow(String userId, BusinessKind kind, long total, long responsible, long completed) {}
        List<AggRow> rows = spec.query((rs, rowNum) -> new AggRow(
                rs.getString("u_id"),
                BusinessKind.valueOf(rs.getString("kind")),
                rs.getLong("total_cnt"),
                rs.getLong("resp_cnt"),
                rs.getLong("comp_cnt")
        )).list();

        Map<String, long[]> counters = new HashMap<>();
        Map<String, Map<BusinessKind, Long>> byKindMap = new HashMap<>();
        for (AggRow r : rows) {
            long[] c = counters.computeIfAbsent(r.userId(), k -> new long[3]);
            c[0] += r.total();
            c[1] += r.responsible();
            c[2] += r.completed();
            byKindMap.computeIfAbsent(r.userId(), k -> new EnumMap<>(BusinessKind.class))
                    .merge(r.kind(), r.total(), Long::sum);
        }
        Map<String, ParticipationSummary> result = new HashMap<>();
        for (var entry : counters.entrySet()) {
            long[] c = entry.getValue();
            result.put(entry.getKey(), new ParticipationSummary(
                    c[0], c[1], c[0] - c[1], c[2], byKindMap.getOrDefault(entry.getKey(), Map.of())
            ));
        }
        return result;
    }

    static ParticipationSummary summarizeParticipation(List<StaffParticipation> list) {
        long responsible = list.stream().filter(StaffParticipation::responsible).count();
        long completed = list.stream().filter(p -> p.status() == BusinessStatus.COMPLETED).count();
        Map<BusinessKind, Long> byKind = new EnumMap<>(BusinessKind.class);
        for (StaffParticipation p : list) {
            byKind.merge(p.kind(), 1L, Long::sum);
        }
        return new ParticipationSummary(list.size(), responsible, list.size() - responsible, completed, byKind);
    }

    @Transactional
    public void saveStaff(Actor actor, String id, StaffInput input) {
        actor.require(Permission.HR_ONBOARDING);
        lockEmployee(id);
        boolean exists = db.sql("SELECT COUNT(*) FROM crm_staff WHERE user_id=?").param(id).query(Long.class).single() > 0;
        if (exists) {
            db.sql("UPDATE crm_staff SET position_name=?, duties=?, hired_on=? WHERE user_id=?")
                    .params(input.positionName().strip(), text(input.duties()), input.hiredOn(), id).update();
        } else {
            db.sql("INSERT INTO crm_staff (position_name, duties, hired_on, user_id) VALUES (?, ?, ?, ?)")
                    .params(input.positionName().strip(), text(input.duties()), input.hiredOn(), id).update();
        }
    }

    @Transactional
    public String saveContract(Actor actor, String userId, String id, ContractInput input) {
        actor.require(Permission.HR_ONBOARDING);
        boolean indefinite = Boolean.TRUE.equals(input.indefinite());
        ContractType type = input.contractType() == null ? ContractType.LABOR : input.contractType();
        LocalDate endsOn = validateContractDates(input.startsOn(), input.endsOn(), indefinite);
        lockEmployee(userId);
        if (id == null) {
            id = newId();
            db.sql("""
                    INSERT INTO crm_contracts (id, user_id, contract_type, title, starts_on, ends_on, indefinite, active)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(id, userId, type.name(), input.title().strip(), input.startsOn(), endsOn, indefinite, input.active()).update();
        } else {
            db.sql("SELECT id FROM crm_contracts WHERE id=? AND user_id=? FOR UPDATE")
                    .params(id, userId).query(String.class).optional().orElseThrow(() -> missing("合同"));
            if (input.active()) {
                String parent = db.sql("SELECT COALESCE(renewed_from_id,'') FROM crm_contracts WHERE id=?")
                        .param(id).query(String.class).single();
                if (!parent.isEmpty()) {
                    if (db.sql("SELECT COUNT(*) FROM crm_contracts WHERE id=? AND storage_key IS NULL AND file_data IS NULL")
                            .param(id).query(Integer.class).single() > 0) throw invalid("正式续签须先上传已签 PDF");
                    checkRenewal(parent, id, input.startsOn());
                }
                if (db.sql("SELECT COUNT(*) FROM crm_contracts WHERE renewed_from_id=? AND active=TRUE AND (?=TRUE OR starts_on<=?)")
                        .params(id, indefinite, endsOn == null ? input.startsOn() : endsOn).query(Integer.class).single()>0)
                    throw invalid("原合同与续签日期重叠");
            }
            db.sql("UPDATE crm_contracts SET contract_type=?, title=?, starts_on=?, ends_on=?, indefinite=?, active=? WHERE id=?")
                    .params(type.name(), input.title().strip(), input.startsOn(), endsOn, indefinite, input.active(), id).update();
        }
        return id;
    }

    /** 供原子入职建号在单事务内创建首份合同并绑定已校验的 PDF 文件。 */
    public String insertContractWithStoredPdf(String userId, ContractType contractType, String title,
                                              LocalDate startsOn, LocalDate endsOn, boolean indefinite,
                                              ContractFile pdf, FileStorageService.StoredObject stored) {
        String contractId = newId();
        ContractType type = contractType == null ? ContractType.LABOR : contractType;
        LocalDate finalEnd = validateContractDates(startsOn, endsOn, indefinite);
        if (stored != null) {
            db.sql("""
                    INSERT INTO crm_contracts (id, user_id, contract_type, title, starts_on, ends_on, indefinite, active,
                                               file_name, file_data, storage_key, file_size, file_sha256)
                    VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, NULL, ?, ?, ?)
                    """).params(contractId, userId, type.name(), title.strip(), startsOn, finalEnd, indefinite,
                    pdf.fileName(), stored.storageKey(), stored.size(), stored.sha256()).update();
        } else {
            db.sql("""
                    INSERT INTO crm_contracts (id, user_id, contract_type, title, starts_on, ends_on, indefinite, active,
                                               file_name, file_data)
                    VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?)
                    """).params(contractId, userId, type.name(), title.strip(), startsOn, finalEnd, indefinite,
                    pdf.fileName(), pdf.fileData()).update();
        }
        return contractId;
    }

    private void checkRenewal(String parent, String id, LocalDate start) {
        if (db.sql("SELECT COUNT(*) FROM crm_contracts WHERE id=? AND (ends_on IS NULL OR ends_on>=?)")
                .params(parent, start).query(Integer.class).single()>0) throw invalid("续签日期须晚于原合同结束日");
        if (db.sql("SELECT COUNT(*) FROM crm_contracts WHERE renewed_from_id=? AND active=TRUE AND id<>?")
                .params(parent,id).query(Integer.class).single()>0) throw invalid("已有正式续签合同");
    }

    @Transactional(rollbackFor = IOException.class)
    public String renewContract(Actor actor, String userId, String oldContractId, ContractInput input, MultipartFile file) throws IOException {
        actor.require(Permission.HR_ONBOARDING);
        boolean indefinite = Boolean.TRUE.equals(input.indefinite());
        ContractType type = input.contractType() == null ? ContractType.LABOR : input.contractType();
        LocalDate endsOn = validateContractDates(input.startsOn(), input.endsOn(), indefinite);
        lockEmployee(userId);
        db.sql("SELECT id FROM crm_contracts WHERE id=? AND user_id=? FOR UPDATE")
                .params(oldContractId, userId).query(String.class).optional().orElseThrow(() -> missing("原合同"));
        if (input.active()) {
            validatePdf(file);
            checkRenewal(oldContractId, "", input.startsOn());
        }
        String newContractId = newId();
        db.sql("""
                INSERT INTO crm_contracts (id, user_id, contract_type, title, starts_on, ends_on, indefinite, active, renewed_from_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(newContractId, userId, type.name(), input.title().strip(), input.startsOn(), endsOn, indefinite,
                input.active(), oldContractId).update();
        if (file != null && !file.isEmpty()) saveFile(actor, newContractId, file);
        return newContractId;
    }

    @Transactional
    public void deleteContract(Actor actor, String userId, String contractId) {
        actor.require(Permission.HR_ONBOARDING);
        lockEmployee(userId);
        Boolean active = db.sql("SELECT active FROM crm_contracts WHERE id=? AND user_id=? FOR UPDATE")
                .params(contractId, userId).query(Boolean.class).optional().orElseThrow(() -> missing("合同"));
        if (Boolean.TRUE.equals(active)) {
            throw invalid("生效中的合同不可直接删除，请先停用归档后再删除草稿/归档合同");
        }
        long renewedCount = db.sql("SELECT COUNT(*) FROM crm_contracts WHERE renewed_from_id=?")
                .param(contractId).query(Long.class).single();
        if (renewedCount > 0) {
            throw invalid("该合同已被后续续签合同引用，不可删除");
        }
        List<String> keysToDelete = new ArrayList<>();
        String contractKey = db.sql("SELECT storage_key FROM crm_contracts WHERE id=?").param(contractId).query(String.class).optional().orElse(null);
        if (contractKey != null && !contractKey.isBlank()) keysToDelete.add(contractKey);
        db.sql("SELECT storage_key FROM crm_contract_attachments WHERE contract_id=? AND storage_key IS NOT NULL")
                .param(contractId).query(String.class).list().forEach(keysToDelete::add);
        db.sql("DELETE FROM crm_contract_reminders WHERE contract_id=?").param(contractId).update();
        db.sql("DELETE FROM crm_contract_attachments WHERE contract_id=?").param(contractId).update();
        db.sql("DELETE FROM crm_contracts WHERE id=?").param(contractId).update();
        if (fileStorage != null) keysToDelete.forEach(fileStorage::delete);
    }

    public int archiveActiveContracts(String userId) {
        return db.sql("UPDATE crm_contracts SET active = FALSE WHERE user_id = ? AND active = TRUE")
                .param(userId).update();
    }

    public record ContractFile(String fileName, byte[] fileData) {}
    public record ContractStream(String fileName, String storageKey, byte[] legacyData) {
        public InputStream open(FileStorageService storage) throws IOException {
            if (storage != null && storageKey != null && !storageKey.isBlank()) {
                return storage.openStream(storageKey);
            }
            return new ByteArrayInputStream(legacyData == null ? new byte[0] : legacyData);
        }
    }

    public ContractFile validatePdf(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw invalid("请上传已签合同 PDF 扫描件");
        }
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".pdf") ||
                filename.length() > 200 || filename.chars().anyMatch(c -> c < 32 || c == 127 || c == '/' || c == '\\')) {
            throw invalid("请上传文件名有效的 PDF 合同");
        }
        if (file.getSize() < 5 || file.getSize() > MAX_PDF_BYTES) throw invalid("合同 PDF 大小不能超过 8 MB");
        byte[] bytes = file.getBytes();
        if (bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F' || bytes[4] != '-') {
            throw invalid("文件不是有效的 PDF 合同");
        }
        return new ContractFile(filename, bytes);
    }

    @Transactional
    public void saveFile(Actor actor, String contractId, MultipartFile file) throws IOException {
        actor.require(Permission.HR_ONBOARDING);
        ContractFile pdf = validatePdf(file);
        String oldKey = db.sql("SELECT COALESCE(storage_key, '') FROM crm_contracts WHERE id=? FOR UPDATE").param(contractId)
                .query(String.class).optional().orElseThrow(() -> missing("合同"));
        if (fileStorage != null) {
            FileStorageService.StoredObject stored = fileStorage.put(
                    "contracts", pdf.fileName(), "application/pdf", new ByteArrayInputStream(pdf.fileData()), pdf.fileData().length);
            db.sql("UPDATE crm_contracts SET file_name=?, file_data=NULL, storage_key=?, file_size=?, file_sha256=? WHERE id=?")
                    .params(pdf.fileName(), stored.storageKey(), stored.size(), stored.sha256(), contractId).update();
            if (oldKey != null && !oldKey.isBlank() && !oldKey.equals(stored.storageKey())) {
                fileStorage.delete(oldKey);
            }
            return;
        }
        db.sql("UPDATE crm_contracts SET file_name=?, file_data=? WHERE id=?")
                .params(pdf.fileName(), pdf.fileData(), contractId).update();
    }

    @Transactional
    public String addAttachment(Actor actor, String contractId, MultipartFile file) throws IOException {
        actor.require(Permission.HR_ONBOARDING);
        ContractFile pdf = validatePdf(file);
        db.sql("SELECT id FROM crm_contracts WHERE id=? FOR UPDATE").param(contractId)
                .query(String.class).optional().orElseThrow(() -> missing("合同"));
        String attId = newId();
        if (fileStorage != null) {
            FileStorageService.StoredObject stored = fileStorage.put(
                    "contracts", pdf.fileName(), "application/pdf", new ByteArrayInputStream(pdf.fileData()), pdf.fileData().length);
            db.sql("INSERT INTO crm_contract_attachments (id, contract_id, file_name, file_data, storage_key, file_size, file_sha256) VALUES (?, ?, ?, NULL, ?, ?, ?)")
                    .params(attId, contractId, pdf.fileName(), stored.storageKey(), stored.size(), stored.sha256()).update();
            return attId;
        }
        db.sql("INSERT INTO crm_contract_attachments (id, contract_id, file_name, file_data) VALUES (?, ?, ?, ?)")
                .params(attId, contractId, pdf.fileName(), pdf.fileData()).update();
        return attId;
    }

    public ContractStream fileStream(Actor actor, String contractId) {
        actor.require(Permission.HR_ONBOARDING);
        return db.sql("""
                SELECT file_name, storage_key, file_data
                FROM crm_contracts
                WHERE id=? AND (storage_key IS NOT NULL OR file_data IS NOT NULL)
                """).param(contractId)
                .query((rs, row) -> new ContractStream(
                        rs.getString("file_name"), rs.getString("storage_key"), rs.getBytes("file_data")))
                .optional().orElseThrow(() -> missing("合同附件"));
    }

    public ContractStream attachmentStream(Actor actor, String attachmentId) {
        actor.require(Permission.HR_ONBOARDING);
        return db.sql("""
                SELECT file_name, storage_key, file_data
                FROM crm_contract_attachments
                WHERE id=? AND (storage_key IS NOT NULL OR file_data IS NOT NULL)
                """).param(attachmentId)
                .query((rs, row) -> new ContractStream(
                        rs.getString("file_name"), rs.getString("storage_key"), rs.getBytes("file_data")))
                .optional().orElseThrow(() -> missing("补充合同附件"));
    }

    public ContractFile file(Actor actor, String contractId) {
        ContractStream stream = fileStream(actor, contractId);
        try (InputStream in = stream.open(fileStorage)) {
            return new ContractFile(stream.fileName(), in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("合同附件读取失败", e);
        }
    }

    public ContractFile attachmentFile(Actor actor, String attachmentId) {
        ContractStream stream = attachmentStream(actor, attachmentId);
        try (InputStream in = stream.open(fileStorage)) {
            return new ContractFile(stream.fileName(), in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("补充合同附件读取失败", e);
        }
    }

    public List<Contract> expiring(Actor actor) {
        actor.requireRead(Permission.HR_ONBOARDING);
        LocalDate today = today();
        return db.sql(CONTRACT_COLUMNS + """
                WHERE c.active=TRUE AND c.indefinite=FALSE AND c.ends_on IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM crm_contracts n WHERE n.renewed_from_id=c.id AND n.active=TRUE)
                  AND c.starts_on<=:effectiveDay AND c.ends_on BETWEEN :effectiveDay AND :endDay
                ORDER BY c.ends_on, c.id
                """).param("effectiveDay",today).param("endDay",today.plusDays(reminderDays))
                .query((rs, row) -> new Contract(
                        rs.getString("id"), rs.getString("user_id"), rs.getString("employee_name"),
                        rs.getString("title"), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), rs.getBoolean("active"),
                        rs.getString("file_name"), rs.getString("renewed_from_id"), List.of(),
                        parseContractType(rs.getString("contract_type")),
                        rs.getBoolean("indefinite")
                )).list();
    }

    public record ExpiringContract(String id, LocalDate endsOn) {}

    @Scheduled(cron = "${pandora.crm.reminders-cron:0 0 9 * * *}", zone = "Asia/Shanghai")
    @Transactional
    public void remindExpiringContracts() {
        List<String> recipients = db.sql("""
                SELECT u.id FROM users u WHERE u.enabled=TRUE AND
                (u.role IN ('ADMIN', 'FOUNDER')
                 OR EXISTS (SELECT 1 FROM crm_permission_grants g WHERE g.user_id=u.id AND g.permission='HR_ONBOARDING'))
                """).query(String.class).list();
        if (recipients.isEmpty()) return;
        LocalDate today = today();
        List<ExpiringContract> contracts = db.sql("""
                SELECT id, ends_on FROM crm_contracts c
                WHERE NOT EXISTS (SELECT 1 FROM crm_contracts n WHERE n.renewed_from_id=c.id AND n.active=TRUE)
                  AND active=TRUE AND indefinite=FALSE AND ends_on IS NOT NULL
                  AND starts_on<=? AND ends_on BETWEEN ? AND ?
                ORDER BY ends_on, id FOR UPDATE
                """).params(today,today, today.plusDays(reminderDays)).query(ExpiringContract.class).list();
        for (ExpiringContract contract : contracts) {
            boolean sent = db.sql("SELECT contract_id FROM crm_contract_reminders WHERE contract_id=? AND ends_on=? FOR UPDATE")
                    .params(contract.id(), contract.endsOn()).query(String.class).optional().isPresent();
            if (sent) continue;
            db.sql("INSERT INTO crm_contract_reminders (contract_id, ends_on) VALUES (?, ?)")
                    .params(contract.id(), contract.endsOn()).update();
            notifications.publish(recipients, "contract-expiry", contract.id(), "合同到期提醒",
                    "有成员合同将在 " + reminderDays + " 天内到期，请在 Web 管理端「人事与账号」查看并续签。");
        }
    }

    private static LocalDate validateContractDates(LocalDate startsOn, LocalDate endsOn, boolean indefinite) {
        if (startsOn == null) throw invalid("请填写合同开始日期");
        if (indefinite) return null;
        if (endsOn == null) throw invalid("固定期限合同必须填写结束日期");
        dates(startsOn, endsOn);
        return endsOn;
    }

    private static ContractType parseContractType(String raw) {
        if (raw == null || raw.isBlank()) return ContractType.LABOR;
        try {
            return ContractType.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return ContractType.LABOR;
        }
    }

    private void lockEmployee(String id) {
        db.sql("SELECT id FROM users WHERE id=? FOR UPDATE").param(id).query(String.class).optional()
                .orElseThrow(() -> missing("员工"));
    }
}
