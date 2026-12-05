package com.pandora.server.service;

import com.pandora.server.model.OperationLog;
import com.pandora.server.repository.OperationLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;

@Service
public class OperationLogService {

    private final OperationLogRepository repository;
    private final JdbcClient db;
    private final Clock clock;

    public OperationLogService(OperationLogRepository repository, JdbcClient db, Clock clock) {
        this.repository = repository;
        this.db = db;
        this.clock = clock;
    }

    /** 记录一条操作流水；写失败不影响业务主流程。 */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void record(String actorId, String actorName, String action, String target, String summary) {
        if (actorId == null || action == null) return;
        OperationLog log = new OperationLog();
        log.setAt(LocalDateTime.now(clock));
        log.setActorId(actorId);
        log.setActorName(trim(actorName, 30));
        log.setAction(trim(action, 40));
        log.setTarget(trim(target, 160));
        log.setSummary(trim(summary, 600));
        repository.save(log);
    }

    @Transactional(readOnly = true)
    public List<OperationLog> recent() {
        return repository.findTop500ByOrderByAtDescIdDesc();
    }

    @Transactional(readOnly = true)
    public List<OperationLog> recentOf(String actorId) {
        return actorId == null || actorId.isBlank()
                ? recent() : repository.findTop500ByActorIdOrderByAtDescIdDesc(actorId);
    }

    public record Report(List<OperationLog> items, long total, long today, long week, long actors, int page) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Report search(LocalDate from, LocalDate to, String actor, List<String> actions, String keyword, int page) {
        if (from != null && to != null && from.isAfter(to)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        if (page < 1 || (actions != null && actions.size() > 30) || (keyword != null && keyword.length() > 160)) {
            throw new IllegalArgumentException("查询条件无效");
        }
        var conditions = new ArrayList<String>();
        var args = new ArrayList<>();
        if (from != null) { conditions.add("at >= ?"); args.add(from.atStartOfDay()); }
        if (to != null) { conditions.add("at < ?"); args.add(to.plusDays(1).atStartOfDay()); }
        if (actor != null && !actor.isBlank()) { conditions.add("actor_id = ?"); args.add(actor); }
        if (actions != null && !actions.isEmpty()) {
            conditions.add("action IN (" + String.join(",", java.util.Collections.nCopies(actions.size(), "?")) + ")");
            args.addAll(actions);
        }
        if (keyword != null && !keyword.isBlank()) {
            conditions.add("LOWER(CONCAT(actor_name, ' ', action, ' ', target, ' ', summary)) LIKE ? ESCAPE '!'");
            args.add("%" + keyword.strip().toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String filter = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        long[] count = db.sql("SELECT COUNT(*), COUNT(DISTINCT actor_id) FROM operation_logs" + filter)
                .params(args).query((rs, row) -> new long[]{rs.getLong(1), rs.getLong(2)}).single();
        int actualPage = (int) Math.min(page, Math.max(1, (count[0] + 9) / 10));
        args.add((actualPage - 1L) * 10);
        var items = db.sql("SELECT * FROM operation_logs" + filter + " ORDER BY at DESC, id DESC LIMIT 10 OFFSET ?")
                .params(args).query(OperationLog.class).list();
        LocalDate today = LocalDate.now(clock);
        return new Report(items, count[0], countFrom(today, today.plusDays(1)),
                countFrom(today.minusDays(6), today.plusDays(1)), count[1], actualPage);
    }

    private long countFrom(LocalDate from, LocalDate until) {
        return db.sql("SELECT COUNT(*) FROM operation_logs WHERE at >= ? AND at < ?")
                .params(from.atStartOfDay(), until.atStartOfDay()).query(Long.class).single();
    }

    private static String trim(String value, int max) {
        String text = value == null ? "" : value.trim().replaceAll("\\s+", " ");
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}
