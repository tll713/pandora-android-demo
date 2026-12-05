package com.pandora.server.crm;

import com.pandora.server.service.NotificationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;

import static com.pandora.server.crm.CrmAccessService.*;
import static com.pandora.server.crm.CrmData.*;
import static com.pandora.server.crm.CrmOperationsService.*;

@Service
public class CrmStaffService {
    private static final int MAX_PDF_BYTES = 8 * 1024 * 1024;
    private static final String CONTRACT_COLUMNS = """
            SELECT c.id, c.user_id, u.name AS employee_name, c.title, c.starts_on, c.ends_on, c.active, c.file_name, c.renewed_from_id
            FROM crm_contracts c JOIN users u ON u.id=c.user_id
            """;

    private final JdbcClient db;
    private final NotificationService notifications;
    private final int reminderDays;

    public CrmStaffService(JdbcClient db, NotificationService notifications) {
        this(db, notifications, 30);
    }

    @Autowired
    public CrmStaffService(JdbcClient db, NotificationService notifications,
                           @Value("${pandora.crm.contract-reminder-days:30}") int reminderDays) {
        this.db = db;
        this.notifications = notifications;
        this.reminderDays = Math.max(1, Math.min(365, reminderDays));
    }

    public List<StaffOverview> staff(Actor actor) {
        actor.requireRead(Job.HR);
        LocalDate today = today();
        var jobs = new HashMap<String, Set<Job>>();
        db.sql("SELECT user_id, role FROM crm_roles").query((rs, row) -> {
            jobs.computeIfAbsent(rs.getString(1), key -> EnumSet.noneOf(Job.class))
                    .add(Job.valueOf(rs.getString(2)));
            return row;
        }).list();
        return db.sql("""
                SELECT u.id, u.name, u.department, u.enabled, p.position_name, p.duties, p.hired_on,
                  CASE WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id
                       AND c.active=TRUE AND c.starts_on<=:today AND c.ends_on>:cutoff) THEN 'VALID'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id
                       AND c.active=TRUE AND c.starts_on<=:today AND c.ends_on>=:today) THEN 'EXPIRING'
                       WHEN EXISTS (SELECT 1 FROM crm_contracts c WHERE c.user_id=u.id AND c.ends_on<:today) THEN 'EXPIRED'
                       ELSE 'MISSING' END AS contract_status
                FROM users u LEFT JOIN crm_staff p ON u.id=p.user_id ORDER BY u.department, u.name, u.id
                """).param("today", today).param("cutoff", today.plusDays(reminderDays))
                .query((rs, row) -> new StaffOverview(
                        rs.getString("id"), rs.getString("name"), rs.getString("department"),
                        rs.getBoolean("enabled"), rs.getString("position_name"), rs.getString("duties"),
                        rs.getObject("hired_on", LocalDate.class),
                        rs.getString("contract_status"), jobs.getOrDefault(rs.getString("id"), Set.of()))).list();
    }

    public StaffDetail detail(Actor actor, String userId) {
        return detail(actor, userId, null, null);
    }

    public StaffDetail detail(Actor actor, String userId, LocalDate from, LocalDate to) {
        actor.requireRead(Job.HR);
        if (from != null && to != null) dates(from, to);
        boolean canSeePhone = !actor.isShareholder();
        Staff staff = db.sql("""
                SELECT u.id, u.name, u.department, u.enabled, p.position_name, p.duties, p.hired_on, u.phone
                FROM users u LEFT JOIN crm_staff p ON u.id=p.user_id WHERE u.id=?
                """).param(userId).query((rs, row) -> new Staff(
                rs.getString("id"), rs.getString("name"), rs.getString("department"), rs.getBoolean("enabled"),
                rs.getString("position_name"), rs.getString("duties"),
                rs.getObject("hired_on", LocalDate.class),
                canSeePhone ? rs.getString("phone") : null
        )).optional().orElseThrow(() -> missing("员工"));

        Map<String, List<ContractAttachment>> attMap = new HashMap<>();
        db.sql("""
                SELECT a.id, a.contract_id, a.file_name
                FROM crm_contract_attachments a
                JOIN crm_contracts c ON c.id = a.contract_id
                WHERE c.user_id = ? ORDER BY a.uploaded_at DESC, a.id
                """).param(userId).query(ContractAttachment.class).list()
                .forEach(a -> attMap.computeIfAbsent(a.contractId(), k -> new ArrayList<>()).add(a));

        List<Contract> contracts = db.sql(CONTRACT_COLUMNS + "WHERE c.user_id=? ORDER BY c.ends_on DESC, c.id")
                .param(userId).query((rs, row) -> new Contract(
                        rs.getString("id"), rs.getString("user_id"), rs.getString("employee_name"),
                        rs.getString("title"), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), rs.getBoolean("active"),
                        rs.getString("file_name"), rs.getString("renewed_from_id"),
                        attMap.getOrDefault(rs.getString("id"), List.of())
                )).list();

        StringBuilder pSql = new StringBuilder("""
                SELECT b.id AS business_id, b.kind, b.status, b.business_date,
                       CASE WHEN b.owner_id=:user THEN TRUE ELSE FALSE END AS responsible
                FROM crm_business b LEFT JOIN crm_participants p ON p.business_id=b.id AND p.user_id=:user
                WHERE (b.owner_id=:user OR p.user_id=:user)
                """);
        if (from != null) pSql.append(" AND b.business_date >= :from");
        if (to != null) pSql.append(" AND b.business_date <= :to");
        pSql.append(" ORDER BY b.business_date DESC, b.id");
        var spec = db.sql(pSql.toString()).param("user", userId);
        if (from != null) spec = spec.param("from", from);
        if (to != null) spec = spec.param("to", to);
        List<StaffParticipation> participation = spec.query(StaffParticipation.class).list();

        return new StaffDetail(staff, contracts, participation, summarizeParticipation(participation));
    }

    /** 单条聚合 SQL 统计全部员工的业务参与汇总，避免员工导出产生 N+1 查询。 */
    public Map<String, ParticipationSummary> participationSummaries(Actor actor, LocalDate from, LocalDate to) {
        actor.requireRead(Job.HR);
        if (from != null && to != null) dates(from, to);
        StringBuilder sql = new StringBuilder("""
                SELECT u_id, kind,
                       COUNT(*) AS total_cnt,
                       SUM(CASE WHEN is_resp = 1 THEN 1 ELSE 0 END) AS resp_cnt,
                       SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END) AS comp_cnt
                FROM (
                    SELECT b.owner_id AS u_id, b.id AS bid, b.kind, b.status, b.business_date, 1 AS is_resp
                    FROM crm_business b
                    WHERE b.owner_id IS NOT NULL
                    UNION ALL
                    SELECT p.user_id AS u_id, b.id AS bid, b.kind, b.status, b.business_date, 0 AS is_resp
                    FROM crm_participants p
                    JOIN crm_business b ON b.id = p.business_id
                    WHERE b.owner_id IS NULL OR b.owner_id <> p.user_id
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
        actor.require(Job.HR);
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
        actor.require(Job.HR);
        dates(input.startsOn(), input.endsOn());
        lockEmployee(userId);
        if (id == null) {
            id = newId();
            db.sql("""
                    INSERT INTO crm_contracts (id, user_id, title, starts_on, ends_on, active)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """).params(id, userId, input.title().strip(), input.startsOn(), input.endsOn(), input.active()).update();
        } else {
            db.sql("SELECT id FROM crm_contracts WHERE id=? AND user_id=? FOR UPDATE")
                    .params(id, userId).query(String.class).optional().orElseThrow(() -> missing("合同"));
            db.sql("UPDATE crm_contracts SET title=?, starts_on=?, ends_on=?, active=? WHERE id=?")
                    .params(input.title().strip(), input.startsOn(), input.endsOn(), input.active(), id).update();
        }
        return id;
    }

    @Transactional
    public String renewContract(Actor actor, String userId, String oldContractId, ContractInput input) {
        actor.require(Job.HR);
        dates(input.startsOn(), input.endsOn());
        lockEmployee(userId);
        db.sql("SELECT id FROM crm_contracts WHERE id=? AND user_id=? FOR UPDATE")
                .params(oldContractId, userId).query(String.class).optional().orElseThrow(() -> missing("原劳动合同"));
        db.sql("UPDATE crm_contracts SET active=FALSE WHERE id=?").param(oldContractId).update();
        String newContractId = newId();
        db.sql("""
                INSERT INTO crm_contracts (id, user_id, title, starts_on, ends_on, active, renewed_from_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(newContractId, userId, input.title().strip(), input.startsOn(), input.endsOn(),
                input.active(), oldContractId).update();
        return newContractId;
    }

    @Transactional
    public void deleteContract(Actor actor, String userId, String contractId) {
        actor.require(Job.HR);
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
        db.sql("DELETE FROM crm_contract_reminders WHERE contract_id=?").param(contractId).update();
        db.sql("DELETE FROM crm_contract_attachments WHERE contract_id=?").param(contractId).update();
        db.sql("DELETE FROM crm_contracts WHERE id=?").param(contractId).update();
    }

    public record ContractFile(String fileName, byte[] fileData) {}

    private ContractFile validatePdf(MultipartFile file) throws IOException {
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
        actor.require(Job.HR);
        ContractFile pdf = validatePdf(file);
        db.sql("SELECT id FROM crm_contracts WHERE id=? FOR UPDATE").param(contractId)
                .query(String.class).optional().orElseThrow(() -> missing("合同"));
        db.sql("UPDATE crm_contracts SET file_name=?, file_data=? WHERE id=?")
                .params(pdf.fileName(), pdf.fileData(), contractId).update();
    }

    @Transactional
    public String addAttachment(Actor actor, String contractId, MultipartFile file) throws IOException {
        actor.require(Job.HR);
        ContractFile pdf = validatePdf(file);
        db.sql("SELECT id FROM crm_contracts WHERE id=? FOR UPDATE").param(contractId)
                .query(String.class).optional().orElseThrow(() -> missing("合同"));
        String attId = newId();
        db.sql("INSERT INTO crm_contract_attachments (id, contract_id, file_name, file_data) VALUES (?, ?, ?, ?)")
                .params(attId, contractId, pdf.fileName(), pdf.fileData()).update();
        return attId;
    }

    public ContractFile file(Actor actor, String contractId) {
        actor.require(Job.HR);
        return db.sql("SELECT file_name, file_data FROM crm_contracts WHERE id=? AND file_data IS NOT NULL")
                .param(contractId).query(ContractFile.class).optional().orElseThrow(() -> missing("合同附件"));
    }

    public ContractFile attachmentFile(Actor actor, String attachmentId) {
        actor.require(Job.HR);
        return db.sql("SELECT file_name, file_data FROM crm_contract_attachments WHERE id=?")
                .param(attachmentId).query(ContractFile.class).optional().orElseThrow(() -> missing("补充合同附件"));
    }

    public List<Contract> expiring(Actor actor) {
        actor.requireRead(Job.HR);
        LocalDate today = today();
        return db.sql(CONTRACT_COLUMNS + "WHERE c.active=TRUE AND c.ends_on BETWEEN ? AND ? ORDER BY c.ends_on, c.id")
                .params(today, today.plusDays(reminderDays))
                .query((rs, row) -> new Contract(
                        rs.getString("id"), rs.getString("user_id"), rs.getString("employee_name"),
                        rs.getString("title"), rs.getObject("starts_on", LocalDate.class),
                        rs.getObject("ends_on", LocalDate.class), rs.getBoolean("active"),
                        rs.getString("file_name"), rs.getString("renewed_from_id"), List.of()
                )).list();
    }

    public record ExpiringContract(String id, LocalDate endsOn) {}

    @Scheduled(cron = "${pandora.crm.reminders-cron:0 0 9 * * *}", zone = "Asia/Shanghai")
    @Transactional
    public void remindExpiringContracts() {
        List<String> recipients = db.sql("""
                SELECT u.id FROM users u WHERE u.enabled=TRUE AND
                (u.role IN ('ADMIN', 'FOUNDER') OR EXISTS
                 (SELECT 1 FROM crm_roles r WHERE r.user_id=u.id AND r.role='HR'))
                """).query(String.class).list();
        if (recipients.isEmpty()) return;
        LocalDate today = today();
        List<ExpiringContract> contracts = db.sql("""
                SELECT id, ends_on FROM crm_contracts
                WHERE active=TRUE AND ends_on BETWEEN ? AND ? ORDER BY ends_on, id FOR UPDATE
                """).params(today, today.plusDays(reminderDays)).query(ExpiringContract.class).list();
        for (ExpiringContract contract : contracts) {
            boolean sent = db.sql("SELECT contract_id FROM crm_contract_reminders WHERE contract_id=? AND ends_on=? FOR UPDATE")
                    .params(contract.id(), contract.endsOn()).query(String.class).optional().isPresent();
            if (sent) continue;
            db.sql("INSERT INTO crm_contract_reminders (contract_id, ends_on) VALUES (?, ?)")
                    .params(contract.id(), contract.endsOn()).update();
            notifications.publish(recipients, "contract-expiry", contract.id(), "劳动合同到期提醒",
                    "有劳动合同将在 " + reminderDays + " 天内到期，请在 Web 管理端的员工档案查看。");
        }
    }

    private void lockEmployee(String id) {
        db.sql("SELECT id FROM users WHERE id=? FOR UPDATE").param(id).query(String.class).optional()
                .orElseThrow(() -> missing("员工"));
    }
}
