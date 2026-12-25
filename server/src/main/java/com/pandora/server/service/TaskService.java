package com.pandora.server.service;

import com.pandora.server.model.*;
import com.pandora.server.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.LockModeType;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class TaskService {

    private final TaskRepository taskRepository;
    private final TaskOwnerRepository taskOwnerRepository;
    private final TaskHistoryRepository taskHistoryRepository;
    private final ChangeRequestRepository changeRequestRepository;
    private final UserRepository userRepository;
    private final PinRepository pinRepository;
    private final TagRepository tagRepository;
    private final NotificationService notifications;
    private final JdbcClient db;
    private final Clock businessClock;
    @PersistenceContext private EntityManager entityManager;

    public TaskService(TaskRepository taskRepository, TaskOwnerRepository taskOwnerRepository,
                       TaskHistoryRepository taskHistoryRepository, ChangeRequestRepository changeRequestRepository,
                       UserRepository userRepository, PinRepository pinRepository, TagRepository tagRepository,
                       NotificationService notifications, JdbcClient db, Clock businessClock) {
        this.taskRepository = taskRepository;
        this.taskOwnerRepository = taskOwnerRepository;
        this.taskHistoryRepository = taskHistoryRepository;
        this.changeRequestRepository = changeRequestRepository;
        this.userRepository = userRepository;
        this.pinRepository = pinRepository;
        this.tagRepository = tagRepository;
        this.notifications = notifications;
        this.db = db;
        this.businessClock = businessClock;
    }

    // ============ 查询 ============

    private static final List<User.Role> DEPT_MANAGEABLE_ROLES = List.of(
            User.Role.DEPT_MANAGER, User.Role.TEAM_LEAD, User.Role.EMPLOYEE);

    public List<Task> getVisibleTasks(User user) {
        if (user.isGlobal()) return taskRepository.findByDeletedFalse();
        if (user.isManager()) return taskRepository.findVisibleToCreatorOrDepartmentOwner(
                user.getId(), user.getDepartment(), user.getRole() == User.Role.DEPT_MANAGER,
                DEPT_MANAGEABLE_ROLES, User.Role.EMPLOYEE);
        return taskRepository.findVisibleToCreatorOrOwner(user.getId());
    }

    public String visibleTaskVersion(User user) {
        String select = "SELECT t.id, t.revision, t.status, t.tag_id FROM tasks t WHERE t.deleted = FALSE";
        var query = user.isGlobal() ? db.sql(select) : db.sql(select + "\n" + """
                AND (t.creator_id = :actor OR EXISTS (
                    SELECT 1 FROM task_owners o JOIN users u ON u.id=o.user_id
                    WHERE o.task_id=t.id AND (o.user_id=:actor OR (u.department=:department
                        AND ((:departmentManager=TRUE AND u.role IN ('DEPT_MANAGER', 'TEAM_LEAD', 'EMPLOYEE'))
                             OR (:teamLead=TRUE AND u.role='EMPLOYEE'))))
                ))
                """).param("actor", user.getId()).param("departmentManager", user.getRole() == User.Role.DEPT_MANAGER)
                .param("teamLead", user.getRole() == User.Role.TEAM_LEAD).param("department", user.getDepartment());
        return taskVersion(query.query((rs, row) -> new VersionRow(rs.getString(1), rs.getInt(2),
                rs.getString(3), rs.getString(4))).list());
    }

    public String loadedTaskVersion(List<Task> tasks) {
        return taskVersion(tasks.stream().map(task -> new VersionRow(task.getId(), task.getRevision(),
                task.getStatus().name(), task.getTagId())).toList());
    }

    private record VersionRow(String id, int revision, String status, String tagId) {}

    private String taskVersion(List<VersionRow> rows) {
        StringBuilder versionData = new StringBuilder();
        rows.stream().sorted(Comparator.comparing(VersionRow::id)).forEach(row ->
                versionData.append(row.id()).append('|').append(row.revision()).append('|')
                        .append(row.status()).append('|').append(row.tagId()).append('|').append('\n'));
        return WriteReceiptService.hash(versionData.toString());
    }

    /** 日历只返回指定成员负责且与所选范围相交的任务。 */
    public List<Task> getCalendarTasks(String owner, java.time.LocalDate from, java.time.LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) throw new IllegalArgumentException("日期范围无效");
        return taskRepository.findCalendarTasks(owner, from.atStartOfDay(), to.plusDays(1).atStartOfDay());
    }

    /** 精简工作台摘要：供万级任务场景下免全量拉取返回看板 Top-20 与核心计数。 */
    public Map<String, Object> getWorkspaceTaskSummary(User user) {
        LocalDateTime now = LocalDateTime.now(businessClock);
        LocalDate today = now.toLocalDate();
        LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();
        LocalDateTime nextMonthStart = monthStart.plusMonths(1);

        long pending = countOrZero(db.sql("""
                SELECT COUNT(*) FROM tasks t
                WHERE t.deleted = FALSE AND t.status <> 'DONE'
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                """).param("actor", user.getId()).query(Long.class).single());

        long doneThisMonth = countOrZero(db.sql("""
                SELECT COUNT(*) FROM tasks t
                WHERE t.deleted = FALSE AND t.status = 'DONE'
                  AND COALESCE(t.completed_at, t.due_at) >= :monthStart
                  AND COALESCE(t.completed_at, t.due_at) < :nextMonthStart
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                """).param("actor", user.getId()).param("monthStart", monthStart).param("nextMonthStart", nextMonthStart)
                .query(Long.class).single());

        long overdue = countOrZero(db.sql("""
                SELECT COUNT(*) FROM tasks t
                WHERE t.deleted = FALSE AND t.status <> 'DONE' AND t.due_at < :now
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                """).param("actor", user.getId()).param("now", now).query(Long.class).single());

        long totalVisible = countVisibleTasks(user);

        List<TaskProjection> boardRows = db.sql("""
                SELECT t.id, t.title, t.detail, t.priority, t.start_at, t.due_at, t.status,
                       t.creator_id, t.created_at, t.completed_at, t.revision, t.tag_id
                FROM tasks t
                WHERE t.deleted = FALSE AND t.status <> 'DONE'
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                ORDER BY t.due_at ASC, t.id ASC
                LIMIT 20
                """).param("actor", user.getId()).query(this::mapProjection).list();

        List<Map<String, Object>> boardItems = hydrateTaskMaps(boardRows, false);
        Map<String, Long> counts = new HashMap<>();
        counts.put("pending", pending);
        counts.put("doneThisMonth", doneThisMonth);
        counts.put("overdue", overdue);
        counts.put("totalVisible", totalVisible);

        Map<String, Object> summary = new HashMap<>();
        summary.put("boardItems", boardItems);
        summary.put("counts", counts);
        return summary;
    }

    /** 月视图按天聚合摘要：每日最多返回 3 条轻量摘要与当日总任务数。 */
    public Map<String, Object> getMonthSummary(User user, YearMonth month) {
        if (month == null) throw new IllegalArgumentException("月份格式无效");
        LocalDate monthStart = month.atDay(1);
        LocalDate monthEnd = month.atEndOfMonth();
        List<TaskProjection> rows = db.sql("""
                SELECT t.id, t.title, t.detail, t.priority, t.start_at, t.due_at, t.status,
                       t.creator_id, t.created_at, t.completed_at, t.revision, t.tag_id
                FROM tasks t
                WHERE t.deleted = FALSE
                  AND COALESCE(t.start_at, t.due_at) < :endExclusive
                  AND t.due_at >= :start
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                ORDER BY COALESCE(t.start_at, t.due_at) ASC, t.due_at ASC, t.id ASC
                """)
                .param("actor", user.getId())
                .param("start", monthStart.atStartOfDay())
                .param("endExclusive", monthEnd.plusDays(1).atStartOfDay())
                .query(this::mapProjection).list();

        Map<String, Integer> dayCounts = new LinkedHashMap<>();
        Map<String, List<TaskProjection>> dayTop = new LinkedHashMap<>();
        Set<String> visibleIds = new LinkedHashSet<>();

        for (TaskProjection row : rows) {
            LocalDate startDate = (row.startAt() != null ? row.startAt() : row.dueAt()).toLocalDate();
            LocalDate endDate = row.dueAt().toLocalDate();
            LocalDate first = startDate.isBefore(monthStart) ? monthStart : startDate;
            LocalDate last = endDate.isAfter(monthEnd) ? monthEnd : endDate;
            for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
                String key = day.toString();
                dayCounts.merge(key, 1, Integer::sum);
                List<TaskProjection> bucket = dayTop.computeIfAbsent(key, k -> new ArrayList<>(3));
                if (bucket.size() < 3) {
                    bucket.add(row);
                    visibleIds.add(row.id());
                }
            }
        }

        Map<String, List<String>> ownersByTask = loadOwnerIds(visibleIds);
        Map<String, Map<String, Object>> itemCache = new HashMap<>();
        for (TaskProjection row : rows) {
            if (visibleIds.contains(row.id())) {
                itemCache.putIfAbsent(row.id(), toCalendarProjectionMap(row, ownersByTask.getOrDefault(row.id(), List.of())));
            }
        }

        Map<String, Map<String, Object>> days = new LinkedHashMap<>();
        for (var entry : dayCounts.entrySet()) {
            String key = entry.getKey();
            List<Map<String, Object>> items = dayTop.getOrDefault(key, List.of()).stream()
                    .map(p -> itemCache.get(p.id())).toList();
            days.put(key, Map.of("count", entry.getValue(), "items", items));
        }
        return Map.of("month", month.toString(), "days", days, "totalTasks", rows.size());
    }

    /** 单日任务分页查询：供月历 +N 弹窗按页加载。 */
    public Map<String, Object> getDayTasksPage(User user, LocalDate date, int page, int size) {
        if (date == null) throw new IllegalArgumentException("日期无效");
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(100, size));
        LocalDateTime start = date.atStartOfDay();
        LocalDateTime endExclusive = date.plusDays(1).atStartOfDay();

        long total = countOrZero(db.sql("""
                SELECT COUNT(*) FROM tasks t
                WHERE t.deleted = FALSE
                  AND COALESCE(t.start_at, t.due_at) < :endExclusive
                  AND t.due_at >= :start
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                """).param("actor", user.getId()).param("start", start).param("endExclusive", endExclusive)
                .query(Long.class).single());

        List<TaskProjection> rows = db.sql("""
                SELECT t.id, t.title, t.detail, t.priority, t.start_at, t.due_at, t.status,
                       t.creator_id, t.created_at, t.completed_at, t.revision, t.tag_id
                FROM tasks t
                WHERE t.deleted = FALSE
                  AND COALESCE(t.start_at, t.due_at) < :endExclusive
                  AND t.due_at >= :start
                  AND EXISTS (SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor)
                ORDER BY COALESCE(t.start_at, t.due_at) ASC, t.due_at ASC, t.id ASC
                LIMIT :limit OFFSET :offset
                """)
                .param("actor", user.getId()).param("start", start).param("endExclusive", endExclusive)
                .param("limit", s).param("offset", (p - 1) * s)
                .query(this::mapProjection).list();

        List<Map<String, Object>> items = hydrateTaskMaps(rows, true);
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        return Map.of("items", items, "total", total, "page", p, "size", s, "totalPages", totalPages);
    }

    /** 任务列表服务端分页检索。 */
    public Map<String, Object> searchTasks(User user, String scope, String owner, String status, String priority, String q, int page, int size) {
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(100, size));
        LocalDateTime now = LocalDateTime.now(businessClock);
        StringBuilder where = new StringBuilder(" WHERE t.deleted = FALSE");
        appendVisibleTaskClause(where, user);

        String ownerId = "mine".equalsIgnoreCase(scope) ? user.getId() : owner;
        if (ownerId != null) {
            where.append(" AND EXISTS (SELECT 1 FROM task_owners om WHERE om.task_id = t.id AND om.user_id = :owner)");
        }
        String normalizedStatus = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
        boolean focus = "focus".equals(normalizedStatus);
        if (focus) {
            where.append(" AND EXISTS (SELECT 1 FROM pins p WHERE p.task_id = t.id AND p.user_id = :actor)");
        } else if ("overdue".equals(normalizedStatus)) {
            where.append(" AND t.status <> 'DONE' AND t.due_at < :now");
        } else if ("unfinished".equals(normalizedStatus)) {
            where.append(" AND t.status <> 'DONE'");
        } else if ("todo".equals(normalizedStatus) || "doing".equals(normalizedStatus) || "done".equals(normalizedStatus)) {
            where.append(" AND t.status = :status");
        }
        String normalizedPriority = priority == null ? "" : priority.trim().toLowerCase(Locale.ROOT);
        if ("high".equals(normalizedPriority) || "medium".equals(normalizedPriority) || "low".equals(normalizedPriority)) {
            where.append(" AND t.priority = :priority");
        }
        String kw = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        if (!kw.isEmpty()) {
            where.append(" AND (LOWER(t.title) LIKE :kw")
                    .append(" OR LOWER(COALESCE(t.detail, '')) LIKE :kw")
                    .append(" OR EXISTS (SELECT 1 FROM task_owners ok JOIN users uk ON uk.id = ok.user_id")
                    .append(" WHERE ok.task_id = t.id AND LOWER(uk.name) LIKE :kw))");
        }

        var countSpec = bindVisibleParams(db.sql("SELECT COUNT(*) FROM tasks t" + where), user);
        var listSpec = bindVisibleParams(db.sql("""
                SELECT t.id, t.title, t.detail, t.priority, t.start_at, t.due_at, t.status,
                       t.creator_id, t.created_at, t.completed_at, t.revision, t.tag_id
                FROM tasks t""" + where + " ORDER BY t.due_at ASC, t.id ASC LIMIT :limit OFFSET :offset"), user);

        if (ownerId != null) {
            countSpec = countSpec.param("owner", ownerId);
            listSpec = listSpec.param("owner", ownerId);
        }
        if (focus && user.isGlobal()) {
            countSpec = countSpec.param("actor", user.getId());
            listSpec = listSpec.param("actor", user.getId());
        }
        if ("overdue".equals(normalizedStatus)) {
            countSpec = countSpec.param("now", now);
            listSpec = listSpec.param("now", now);
        } else if ("todo".equals(normalizedStatus) || "doing".equals(normalizedStatus) || "done".equals(normalizedStatus)) {
            countSpec = countSpec.param("status", normalizedStatus.toUpperCase(Locale.ROOT));
            listSpec = listSpec.param("status", normalizedStatus.toUpperCase(Locale.ROOT));
        }
        if ("high".equals(normalizedPriority) || "medium".equals(normalizedPriority) || "low".equals(normalizedPriority)) {
            countSpec = countSpec.param("priority", normalizedPriority.toUpperCase(Locale.ROOT));
            listSpec = listSpec.param("priority", normalizedPriority.toUpperCase(Locale.ROOT));
        }
        if (!kw.isEmpty()) {
            String like = "%" + kw + "%";
            countSpec = countSpec.param("kw", like);
            listSpec = listSpec.param("kw", like);
        }

        long total = countOrZero(countSpec.query(Long.class).single());
        int totalPages = (int) Math.max(1, (total + s - 1) / s);
        p = Math.min(p, totalPages);
        List<TaskProjection> rows = listSpec.param("limit", s).param("offset", (long) (p - 1) * s)
                .query(this::mapProjection).list();
        List<Map<String, Object>> items = hydrateTaskMaps(rows, false);
        return Map.of("items", items, "total", total, "page", p, "size", s, "totalPages", totalPages);
    }

    private long countVisibleTasks(User user) {
        StringBuilder where = new StringBuilder(" WHERE t.deleted = FALSE");
        appendVisibleTaskClause(where, user);
        return countOrZero(bindVisibleParams(db.sql("SELECT COUNT(*) FROM tasks t" + where), user).query(Long.class).single());
    }

    private void appendVisibleTaskClause(StringBuilder where, User user) {
        if (user.isGlobal()) return;
        if (user.isManager()) {
            where.append(" AND (t.creator_id = :actor OR EXISTS (")
                    .append("SELECT 1 FROM task_owners o JOIN users u ON u.id = o.user_id ")
                    .append("WHERE o.task_id = t.id AND (o.user_id = :actor OR (u.department = :department ")
                    .append("AND ((:departmentManager = TRUE AND u.role IN ('DEPT_MANAGER', 'TEAM_LEAD', 'EMPLOYEE')) ")
                    .append("OR (:teamLead = TRUE AND u.role = 'EMPLOYEE'))))))");
        } else {
            where.append(" AND (t.creator_id = :actor OR EXISTS (")
                    .append("SELECT 1 FROM task_owners o WHERE o.task_id = t.id AND o.user_id = :actor))");
        }
    }

    private JdbcClient.StatementSpec bindVisibleParams(JdbcClient.StatementSpec spec, User user) {
        if (user.isGlobal()) return spec;
        spec = spec.param("actor", user.getId());
        if (user.isManager()) {
            spec = spec.param("department", user.getDepartment())
                    .param("departmentManager", user.getRole() == User.Role.DEPT_MANAGER)
                    .param("teamLead", user.getRole() == User.Role.TEAM_LEAD);
        }
        return spec;
    }

    private record TaskProjection(String id, String title, String detail, String priority,
                                  LocalDateTime startAt, LocalDateTime dueAt, String status,
                                  String creatorId, LocalDateTime createdAt, LocalDateTime completedAt,
                                  int revision, String tagId) {}

    private TaskProjection mapProjection(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new TaskProjection(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("detail"),
                rs.getString("priority"),
                toLocalDateTime(rs.getTimestamp("start_at")),
                toLocalDateTime(rs.getTimestamp("due_at")),
                rs.getString("status"),
                rs.getString("creator_id"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("completed_at")),
                rs.getInt("revision"),
                rs.getString("tag_id")
        );
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static long countOrZero(Long val) {
        return val == null ? 0L : val;
    }

    private Map<String, List<String>> loadOwnerIds(Collection<String> taskIds) {
        Map<String, List<String>> map = new HashMap<>();
        if (taskIds == null || taskIds.isEmpty()) return map;
        List<String> idList = new ArrayList<>(new LinkedHashSet<>(taskIds));
        for (int i = 0; i < idList.size(); i += 500) {
            List<String> slice = idList.subList(i, Math.min(i + 500, idList.size()));
            db.sql("SELECT o.task_id, o.user_id FROM task_owners o WHERE o.task_id IN (:ids) ORDER BY o.user_id")
                    .param("ids", slice)
                    .query((rs, row) -> {
                        map.computeIfAbsent(rs.getString("task_id"), k -> new ArrayList<>()).add(rs.getString("user_id"));
                        return null;
                    }).list();
        }
        return map;
    }

    private List<Map<String, Object>> hydrateTaskMaps(List<TaskProjection> rows, boolean calendarOnly) {
        if (rows.isEmpty()) return List.of();
        List<String> taskIds = rows.stream().map(TaskProjection::id).toList();
        Map<String, List<String>> ownerIdsByTask = loadOwnerIds(taskIds);
        Set<String> userIds = new LinkedHashSet<>();
        for (TaskProjection row : rows) {
            if (row.creatorId() != null) userIds.add(row.creatorId());
            userIds.addAll(ownerIdsByTask.getOrDefault(row.id(), List.of()));
        }
        Map<String, String> userNames = new HashMap<>();
        if (!userIds.isEmpty()) {
            userRepository.findAllById(userIds).forEach(u -> userNames.put(u.getId(), u.getName()));
        }
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (TaskProjection row : rows) {
            List<String> owners = ownerIdsByTask.getOrDefault(row.id(), List.of());
            if (calendarOnly) {
                result.add(toCalendarProjectionMap(row, owners));
            } else {
                Map<String, Object> m = new HashMap<>();
                m.put("id", row.id());
                m.put("title", row.title());
                m.put("detail", row.detail());
                m.put("priority", row.priority().toLowerCase(Locale.ROOT));
                LocalDateTime start = row.startAt() != null ? row.startAt() : row.dueAt();
                m.put("startAt", start.toString().substring(0, 16));
                m.put("dueAt", row.dueAt().toString().substring(0, 16));
                m.put("status", row.status().toLowerCase(Locale.ROOT));
                m.put("creator", row.creatorId());
                m.put("createdAt", row.createdAt() != null ? row.createdAt().toString() : null);
                m.put("completedAt", row.completedAt() != null ? row.completedAt().toString() : null);
                m.put("revision", row.revision());
                m.put("tagId", row.tagId());
                m.put("owners", owners);
                m.put("ownerNames", owners.stream().map(id -> userNames.getOrDefault(id, id)).toList());
                m.put("creatorName", userNames.getOrDefault(row.creatorId(), row.creatorId()));
                result.add(m);
            }
        }
        return result;
    }

    private Map<String, Object> toCalendarProjectionMap(TaskProjection row, List<String> owners) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", row.id());
        m.put("title", row.title());
        m.put("priority", row.priority().toLowerCase(Locale.ROOT));
        LocalDateTime start = row.startAt() != null ? row.startAt() : row.dueAt();
        m.put("startAt", start.toString().substring(0, 16));
        m.put("dueAt", row.dueAt().toString().substring(0, 16));
        m.put("status", row.status().toLowerCase(Locale.ROOT));
        m.put("creator", row.creatorId());
        m.put("completedAt", row.completedAt() != null ? row.completedAt().toString() : null);
        m.put("revision", row.revision());
        m.put("tagId", row.tagId());
        m.put("owners", owners);
        return m;
    }

    public Task getTask(String taskId) {
        return taskRepository.findById(taskId).filter(t -> !t.getDeleted()).orElse(null);
    }

    public boolean canSeeTask(User user, Task task) {
        if (task == null || task.getDeleted()) return false;
        if (user.isGlobal()) return true;
        if (task.getCreatorId().equals(user.getId())) return true;
        return task.getOwners().stream().anyMatch(o -> canSeeUser(user, o.getUser()));
    }

    public boolean canWorkOnTask(User user, Task task) {
        if (!canSeeTask(user, task)) return false;
        return task.getOwners().stream().anyMatch(o -> o.getUser().getId().equals(user.getId()));
    }

    public boolean canManageTask(User user, Task task) {
        if (!user.isManager() || !canSeeTask(user, task)) return false;
        return task.getOwners().stream().allMatch(o -> canSeeUser(user, o.getUser().getId()));
    }

    public boolean canDeleteTask(User user, Task task) {
        if (!canManageTask(user, task)) return false;
        return user.isGlobal() || task.getOwners().stream().anyMatch(o -> o.getUser().getId().equals(user.getId()));
    }

    public boolean canSeeUser(User user, String targetId) {
        return canSeeUser(user, userRepository.findById(targetId).orElse(null));
    }

    public boolean canViewMemberTasks(User user, String memberId) {
        return userRepository.findById(memberId).filter(User::isEnabled)
                .filter(member -> canSeeUser(user, member)).isPresent();
    }

    private boolean canSeeUser(User user, User target) {
        if (user == null || target == null) return false;
        if (user.isGlobal() || user.getId().equals(target.getId())) return true;
        return Objects.equals(user.getDepartment(), target.getDepartment()) &&
                ((user.getRole() == User.Role.DEPT_MANAGER && DEPT_MANAGEABLE_ROLES.contains(target.getRole())) ||
                        (user.getRole() == User.Role.TEAM_LEAD && target.getRole() == User.Role.EMPLOYEE));
    }

    public List<User> getAllowedAssignees(User user) {
        if (user.isManager()) return userRepository.findAll().stream()
                .filter(u -> u.isOrganizationMember() && canAssignTaskTo(user, u)).toList();
        return List.of(user);
    }

    /** 服务端按组织层级确定直属上级，客户端不能指定审核人。 */
    public List<User> getDirectReviewers(User proposer) {
        if (proposer == null || !proposer.isOrganizationMember()) return List.of();
        if (proposer.getDirectReviewerId() != null) {
            User reviewer = userRepository.findById(proposer.getDirectReviewerId()).orElse(null);
            if (UserService.eligibleDirectReviewer(proposer, reviewer)) return List.of(reviewer);
            // 兼容升级前留存的失效指定关系，仍由下方组织规则决定候选人。
        }
        List<User> members = userRepository.findAll().stream()
                .filter(User::isOrganizationMember)
                .filter(u -> !u.getId().equals(proposer.getId())).toList();
        List<User> candidates;
        if (proposer.getRole() == User.Role.EMPLOYEE) {
            candidates = members.stream().filter(u -> Objects.equals(u.getDepartment(), proposer.getDepartment()) && u.getRole() == User.Role.TEAM_LEAD).toList();
            if (candidates.isEmpty()) candidates = members.stream().filter(u -> Objects.equals(u.getDepartment(), proposer.getDepartment()) && u.getRole() == User.Role.DEPT_MANAGER).toList();
        } else if (proposer.getRole() == User.Role.TEAM_LEAD) {
            candidates = members.stream().filter(u -> Objects.equals(u.getDepartment(), proposer.getDepartment()) && u.getRole() == User.Role.DEPT_MANAGER).toList();
        } else if (proposer.getRole() == User.Role.DEPT_MANAGER) {
            candidates = members.stream().filter(User::isGlobal).toList();
        } else {
            candidates = members.stream().filter(User::isGlobal).toList();
        }
        return candidates;
    }

    public List<User> getDirectoryMembers(User user) {
        if (user == null || !user.isEnabled()) return List.of();
        return userRepository.findAll().stream().filter(User::isEnabled).toList();
    }

    private boolean canAssignTaskTo(User proposer, User owner) {
        return owner.getRole() != User.Role.ADMIN && canSeeUser(proposer, owner);
    }

    // ============ 任务变更申请 ============

    @Transactional
    public ChangeRequest requestTaskChange(User proposer, String kind, Map<String, Object> values, String taskId) {
        return requestTaskChange(proposer, kind, values, taskId, null);
    }

    public List<User> getAllowedReviewers(User proposer) {
        return userRepository.findAll().stream().filter(User::isOrganizationMember)
                .filter(u -> !u.getId().equals(proposer.getId())).toList();
    }

    private List<String> validateReviewers(User proposer, Object input) {
        // Older clients and pending requests retain their original independent-review flow.
        if (input == null) return List.of();
        if (!(input instanceof List<?> ids) || ids.isEmpty()) throw new IllegalArgumentException("请选择至少一位审核人");
        Set<String> allowed = getAllowedReviewers(proposer).stream().map(User::getId).collect(Collectors.toSet());
        Set<String> selected = new TreeSet<>();
        for (Object id : ids) {
            if (!(id instanceof String value) || !allowed.contains(value))
                throw new IllegalArgumentException("只能选择启用的成员，且不能选择申请人本人");
            selected.add((String) id);
        }
        return List.copyOf(selected);
    }

    public List<String> reviewers(ChangeRequest request) {
        try { return request.getReviewersJson() == null ? List.of() : new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(request.getReviewersJson(), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}); }
        catch (Exception e) { throw new IllegalStateException("审核人数据无效", e); }
    }

    public List<Map<String, Object>> reviews(ChangeRequest request) {
        try { return request.getReviewsJson() == null ? List.of() : new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(request.getReviewsJson(), new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {}); }
        catch (Exception e) { throw new IllegalStateException("审核记录无效", e); }
    }

    @Transactional
    public ChangeRequest requestTaskChange(User proposer, String kind, Map<String, Object> values, String taskId, Object reviewerIds) {
        return requestTaskChange(proposer, kind, values, taskId, reviewerIds, true);
    }

    @Transactional
    public ChangeRequest requestTaskChange(User proposer, String kind, Map<String, Object> values, String taskId,
                                           Object reviewerIds, boolean deduplicateLegacyCreates) {
        return requestTaskChange(proposer, kind, values, taskId, reviewerIds, null, deduplicateLegacyCreates);
    }

    @Transactional
    public ChangeRequest requestTaskChange(User proposer, String kind, Map<String, Object> values, String taskId,
                                           Object reviewerIds, String proposeReason, boolean deduplicateLegacyCreates) {
        if (!Set.of("create", "edit", "delete").contains(kind)) throw new IllegalArgumentException("未知变更类型");
        String trimmedProposeReason = proposeReason == null ? null : proposeReason.trim();
        if (trimmedProposeReason != null && trimmedProposeReason.isEmpty()) trimmedProposeReason = null;
        if (trimmedProposeReason != null && trimmedProposeReason.length() > 500) {
            throw new IllegalArgumentException("申请原因不能超过 500 字");
        }
        List<String> selectedReviewers;
        if ("create".equals(kind)) {
            User currentProposer = userRepository.findForUpdate(proposer.getId())
                    .orElseThrow(() -> new IllegalArgumentException("申请人不存在"));
            entityManager.refresh(currentProposer, LockModeType.PESSIMISTIC_WRITE);
            List<User> superiors = getDirectReviewers(currentProposer);
            if (superiors.size() != 1)
                throw new IllegalArgumentException(currentProposer.getDirectReviewerId() == null
                        ? "无法确定唯一直属上级，请联系管理员检查组织设置"
                        : "已指定的直属审核人不可用，请联系管理员重新配置");
            selectedReviewers = List.of(superiors.getFirst().getId());
        } else {
            selectedReviewers = validateReviewers(proposer, reviewerIds);
        }
        if (!"create".equals(kind) && !proposer.isManager())
            throw new IllegalArgumentException("当前身份不能编辑或删除任务");

        Task task = null;
        if (!"create".equals(kind)) {
            task = lockTask(taskId);
            if (task == null) throw new IllegalArgumentException("任务不存在");
            if (!canManageTask(proposer, task)) throw new IllegalArgumentException("没有修改这项任务的权限");
            if ("delete".equals(kind) && !canDeleteTask(proposer, task))
                throw new IllegalArgumentException("只有任务负责人或管理员、创始人可以申请删除任务");
            if (changeRequestRepository.existsByTaskIdAndStatus(taskId, ChangeRequest.Status.PENDING))
                throw new IllegalArgumentException("这项任务已有待审核变更");
        }

        Map<String, Object> after = null;
        if (!"delete".equals(kind)) {
            after = validateTaskValues(proposer, values, task);
        }

        if ("create".equals(kind) && deduplicateLegacyCreates) {
            for (ChangeRequest pending : changeRequestRepository.findByProposerId(proposer.getId())) {
                if (pending.getKind() == ChangeRequest.Kind.CREATE && pending.getStatus() == ChangeRequest.Status.PENDING
                        && Objects.equals(fromJson(pending.getAfterJson()), after)
                        && reviewers(pending).equals(selectedReviewers)) return pending;
            }
        }
        ChangeRequest req = new ChangeRequest();
        req.setId("request-" + UUID.randomUUID());
        req.setKind(ChangeRequest.Kind.valueOf(kind.toUpperCase()));
        req.setTaskId(task != null ? task.getId() : "task-" + UUID.randomUUID());
        req.setProposerId(proposer.getId());
        req.setStatus(ChangeRequest.Status.PENDING);
        req.setAfterJson(after != null ? toJson(after) : null);
        req.setBeforeJson(task != null ? toJson(taskToMap(task)) : null);
        req.setExpectedRevision(task != null ? task.getRevision() : 0);
        req.setProposeReason(trimmedProposeReason);
        req.setCreatedAt(LocalDateTime.now(businessClock));
        req.setReviewersJson(toJson(selectedReviewers));
        req.setReviewsJson("[]");
        return changeRequestRepository.save(req);
    }

    private Map<String, Object> validateTaskValues(User proposer, Map<String, Object> values, Task existing) {
        if (values == null) throw new IllegalArgumentException("请填写任务信息");
        List<String> owners = (List<String>) values.get("owners");
        if (owners == null || owners.isEmpty()) throw new IllegalArgumentException("请选择管理范围内的负责人");
        Set<String> allowedIds = getAllowedAssignees(proposer).stream().map(User::getId).collect(Collectors.toSet());
        for (String oid : owners) {
            if (!allowedIds.contains(oid)) throw new IllegalArgumentException("请选择管理范围内的负责人");
        }
        String title = ((String) values.get("title") == null ? "" : (String) values.get("title")).trim();
        if (title.isEmpty()) throw new IllegalArgumentException("请填写任务名称");
        if (title.length() > 80) throw new IllegalArgumentException("任务名称不能超过 80 个字");
        String dueAt = (String) values.get("dueAt");
        if (dueAt == null || !dueAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}")) 
            throw new IllegalArgumentException("截止时间需精确到分钟");
        try { LocalDateTime.parse(dueAt); }
        catch (java.time.DateTimeException e) { throw new IllegalArgumentException("请输入有效的截止时间"); }
        String startAt = values.containsKey("startAt") ? (String) values.get("startAt")
                : existing != null && existing.getStartAt() != null ? existing.getStartAt().toString().substring(0, 16) : dueAt;
        if (startAt == null || !startAt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}"))
            throw new IllegalArgumentException("开始时间需精确到分钟");
        try { LocalDateTime.parse(startAt); }
        catch (java.time.DateTimeException e) { throw new IllegalArgumentException("请输入有效的开始时间"); }
        if (startAt.compareTo(dueAt) > 0) throw new IllegalArgumentException("结束时间不能早于开始时间");
        String priority = (String) values.get("priority");
        if (priority == null || !Set.of("high", "medium", "low").contains(priority))
            throw new IllegalArgumentException("请选择优先级");
        String detail = (String) values.get("detail");
        if (detail != null && detail.trim().length() > 2000) throw new IllegalArgumentException("任务说明不能超过 2000 个字");
        detail = detail == null ? "" : detail.trim();
        String tagId = values.containsKey("tagId") ? (String) values.get("tagId")
                : existing != null ? existing.getTagId() : null;
        tagId = tagId == null || tagId.isBlank() ? null : tagId.trim();
        if (tagId != null && !tagRepository.existsById(tagId))
            throw new IllegalArgumentException("请选择有效的任务标签");

        Map<String, Object> result = new HashMap<>();
        result.put("title", title);
        result.put("owners", owners.stream().distinct().toList());
        result.put("startAt", startAt);
        result.put("dueAt", dueAt);
        result.put("priority", priority);
        result.put("detail", detail);
        result.put("tagId", tagId);
        return result;
    }

    // ============ 审核 ============

    public List<ChangeRequest> getVisibleRequests(User user) {
        if (user.isGlobal()) return changeRequestRepository.findAll();
        return changeRequestRepository.findAll().stream()
                .filter(r -> r.getProposerId().equals(user.getId()) || reviewers(r).contains(user.getId())).toList();
    }

    public boolean canReviewRequest(User user, ChangeRequest req) {
        return user.isOrganizationMember() && req != null
                && !req.getProposerId().equals(user.getId()) 
                && req.getStatus() == ChangeRequest.Status.PENDING
                && (reviewers(req).isEmpty() ? user.isGlobal() : reviewers(req).contains(user.getId()))
                && reviews(req).stream().noneMatch(r -> user.getId().equals(r.get("reviewer")));
    }

    @Transactional
    public ChangeRequest withdrawTaskChange(User actor, String requestId) {
        ChangeRequest req = changeRequestRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException("申请不存在"));
        if (req.getStatus() != ChangeRequest.Status.PENDING)
            throw new IllegalArgumentException("只能撤回待审核申请");
        boolean ownRequest = req.getProposerId().equals(actor.getId());
        if (!actor.isOrganizationMember() || (!ownRequest && !(actor.isGlobal() && hasUnavailableReviewer(req))))
            throw new IllegalArgumentException("只能撤回本人的申请，或由管理员、创始人撤回有审核人不可用的申请");

        req.setStatus(ChangeRequest.Status.WITHDRAWN);
        req.setReviewerId(actor.getId());
        req.setReviewedAt(LocalDateTime.now(businessClock));
        req.setReason(ownRequest ? "申请人主动撤回" : "有尚未提交意见的审核人已不可用");
        return changeRequestRepository.save(req);
    }

    private boolean hasUnavailableReviewer(ChangeRequest req) {
        Set<String> remaining = new HashSet<>(reviewers(req));
        reviews(req).forEach(record -> remaining.remove(record.get("reviewer")));
        return userRepository.findAllById(remaining).stream().filter(User::isOrganizationMember).count() < remaining.size();
    }

    @Transactional
    public ChangeRequest reviewTaskChange(User reviewer, String requestId, boolean approve, String reason) {
        ChangeRequest req = changeRequestRepository.findForUpdate(requestId)
                .orElseThrow(() -> new IllegalArgumentException("申请不存在"));
        if (!canReviewRequest(reviewer, req)) throw new IllegalArgumentException("仅指定且尚未审核的审核人可处理待审申请，申请人不能自审");
        String note = approve ? (reason == null ? "" : reason.trim()) : 
                (reason == null || reason.trim().isEmpty() ? "" : reason.trim());
        if (!approve && note.isEmpty()) throw new IllegalArgumentException("请填写驳回原因");
        if (note.length() > 500) throw new IllegalArgumentException("审核备注不能超过 500 个字");

        LocalDateTime at = LocalDateTime.now(businessClock);
        List<Map<String, Object>> records = new ArrayList<>(reviews(req));
        records.add(Map.of("reviewer", reviewer.getId(), "approve", approve, "reason", note, "at", at.toString()));
        req.setReviewsJson(toJson(records));
        Set<String> approved = records.stream().filter(r -> Boolean.TRUE.equals(r.get("approve")))
                .map(r -> (String) r.get("reviewer")).collect(Collectors.toSet());
        if (approve && !approved.containsAll(reviewers(req))) return changeRequestRepository.save(req);
        if (approve) {
            Map<String, Object> after = req.getKind() == ChangeRequest.Kind.DELETE ? null : fromJson(req.getAfterJson());
            // Tag deletion takes the same tag-before-task lock order.
            if (after != null && after.get("tagId") instanceof String tagId && tagRepository.findForUpdate(tagId).isEmpty()) {
                after.put("tagId", null);
            }
            if (req.getKind() == ChangeRequest.Kind.CREATE) {
                if (taskRepository.existsById(req.getTaskId())) throw new IllegalArgumentException("任务已存在，请勿重复审核");
                validateApprovedOwners(req, after);
                Task task = new Task();
                task.setId(req.getTaskId());
                task.setTitle((String) after.get("title"));
                task.setDetail((String) after.get("detail"));
                task.setPriority(Task.Priority.valueOf(((String) after.get("priority")).toUpperCase()));
                applyTaskDates(task, after);
                applyTaskTag(task, after);
                task.setStatus(Task.Status.TODO);
                task.setCreatorId(req.getProposerId());
                task.setRevision(1);
                task.setDeleted(false);
                task.setCreatedAt(req.getCreatedAt());
                taskRepository.save(task);
                for (String oid : (List<String>) after.get("owners")) {
                    task.getOwners().add(taskOwnerRepository.save(new TaskOwner(task, userRepository.findById(oid).orElseThrow())));
                }
                addHistory(task, reviewer.getId(), "审核通过，任务创建生效");
                Set<String> recipients = new HashSet<>((List<String>) after.get("owners"));
                recipients.add(req.getProposerId());
                recipients.addAll(taskAudience(task));
                notifications.publish(recipients, "tasks", task.getId(), task.getTitle(), "任务看板新增任务，创建申请已通过");
            } else {
                Task task = taskRepository.findForUpdate(req.getTaskId())
                        .orElseThrow(() -> new IllegalArgumentException("任务不存在"));
                if (task.getDeleted() || !task.getRevision().equals(req.getExpectedRevision()))
                    throw new IllegalArgumentException("任务已发生变化，请驳回并重新申请");
                Set<String> recipients = taskAudience(task);
                String previousTitle = task.getTitle();
                if (req.getKind() == ChangeRequest.Kind.EDIT) {
                    validateApprovedOwners(req, after);
                    task.setTitle((String) after.get("title"));
                    task.setDetail((String) after.get("detail"));
                    task.setPriority(Task.Priority.valueOf(((String) after.get("priority")).toUpperCase()));
                    applyTaskDates(task, after);
                    applyTaskTag(task, after);
                    task.setRevision(task.getRevision() + 1);
                    // 先保存 task 确保状态更新，再替换 owners
                    taskRepository.save(task);
                    // 删除旧 owners
                    taskOwnerRepository.deleteAll(task.getOwners());
                    task.getOwners().clear();
                    taskOwnerRepository.flush();
                    for (String oid : (List<String>) after.get("owners")) {
                        task.getOwners().add(taskOwnerRepository.save(new TaskOwner(task, userRepository.findById(oid).orElseThrow())));
                    }
                    addHistory(task, reviewer.getId(), "任务编辑审核通过");
                } else {
                    task.setDeleted(true);
                    pinRepository.deleteByTaskId(task.getId());
                    task.setRevision(task.getRevision() + 1);
                    addHistory(task, reviewer.getId(), "任务删除审核通过，记录归档");
                }
                taskRepository.save(task);
                if (req.getKind() == ChangeRequest.Kind.EDIT) {
                    Set<String> current = taskAudience(task);
                    recipients.removeAll(current);
                    notifications.publish(recipients, "tasks", task.getId(), previousTitle, "任务负责人或查看范围已调整，任务已从你的看板移除");
                    notifications.publish(current, "tasks", task.getId(), task.getTitle(), "任务看板已更新，任务修改申请已通过");
                } else {
                    notifications.publish(recipients, "tasks", task.getId(), task.getTitle(), "任务已从看板移除，删除申请已通过");
                }
            }
        }
        req.setStatus(approve ? ChangeRequest.Status.APPROVED : ChangeRequest.Status.REJECTED);
        req.setReviewerId(reviewer.getId());
        req.setReviewedAt(at);
        req.setReason(note);
        return changeRequestRepository.save(req);
    }

    // ============ 任务执行 ============

    @Transactional
    public Task updateTaskDetail(User user, String taskId, String note) {
        Task task = lockTask(taskId);
        if (!canWorkOnTask(user, task)) throw new IllegalArgumentException("只有任务负责人可以记录进展");
        if (task.getStatus() == Task.Status.DONE) throw new IllegalArgumentException("已完成任务不能继续记录进展");
        String text = note == null ? "" : note.trim();
        if (text.isEmpty()) throw new IllegalArgumentException("请填写进展内容");
        if (text.length() > 1000) throw new IllegalArgumentException("进展内容不能超过 1000 个字");
        task.setStatus(Task.Status.DOING);
        addHistory(task, user.getId(), "工作进展：" + text);
        notifications.publish(taskAudience(task), "tasks", task.getId(), task.getTitle(), "任务进展已更新");
        return taskRepository.save(task);
    }

    @Transactional
    public Task completeTask(User user, String taskId) {
        Task task = lockTask(taskId);
        if (!canWorkOnTask(user, task)) throw new IllegalArgumentException("只有任务负责人可以完成任务");
        if (task.getStatus() == Task.Status.DONE) throw new IllegalArgumentException("任务已经完成");
        task.setStatus(Task.Status.DONE);
        task.setCompletedAt(LocalDateTime.now(businessClock));
        addHistory(task, user.getId(), "标记任务完成，无需审核");
        notifications.publish(taskAudience(task), "tasks", task.getId(), task.getTitle(), "任务已完成，任务看板已更新");
        return taskRepository.save(task);
    }

    // ============ 收藏 ============

    @Transactional
    public List<String> togglePin(User user, String taskId) {
        // Match approval's task-before-user lock order and serialize pinning with archival.
        Task task = taskRepository.findForUpdate(taskId).orElse(null);
        userRepository.findForUpdate(user.getId()).orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        Optional<Pin> existing = pinRepository.findByUserIdAndTaskId(user.getId(), taskId);
        // A stale or hidden focus must still be removable by its owner.
        if (existing.isPresent()) {
            pinRepository.delete(existing.get());
        } else {
            if (!canSeeTask(user, task)) throw new IllegalArgumentException("不能关注无权查看的任务");
            List<Pin> valid = new ArrayList<>();
            for (Pin pin : pinRepository.findByUserId(user.getId())) {
                if (canSeeTask(user, getTask(pin.getTaskId()))) valid.add(pin);
                else pinRepository.delete(pin);
            }
            if (valid.size() >= 10) throw new IllegalArgumentException("个人重点最多保留 10 项");
            Pin pin = new Pin();
            pin.setUserId(user.getId()); pin.setTaskId(taskId);
            pinRepository.save(pin);
        }
        return getUserPins(user.getId());
    }

    public List<String> getUserPins(String userId) {
        User user = userRepository.findById(userId).orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        return pinRepository.findByUserId(userId).stream().map(Pin::getTaskId)
                .filter(id -> canSeeTask(user, getTask(id))).collect(Collectors.toList());
    }

    // ============ 辅助 ============

    private void validateApprovedOwners(ChangeRequest req, Map<String, Object> after) {
        List<String> owners = (List<String>) after.get("owners");
        if (owners == null || owners.isEmpty()) throw new IllegalArgumentException("任务缺少负责人，请驳回后重新申请");
        // Lock current account data in ID order so account edits cannot race approval.
        Map<String, User> accounts = new HashMap<>();
        Set<String> accountIds = new TreeSet<>(owners);
        accountIds.add(req.getProposerId());
        for (String id : accountIds) {
            User account = userRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("申请人或负责人不存在，请驳回后重新申请"));
            entityManager.refresh(account, LockModeType.PESSIMISTIC_WRITE);
            accounts.put(id, account);
        }
        User proposer = accounts.get(req.getProposerId());
        if (!proposer.isOrganizationMember() || (req.getKind() == ChangeRequest.Kind.EDIT && !proposer.isManager()))
            throw new IllegalArgumentException("申请人已停用或权限已变更，请驳回后重新申请");
        for (String id : owners) {
            User owner = accounts.get(id);
            if (!owner.isOrganizationMember() || !canAssignTaskTo(proposer, owner))
                throw new IllegalArgumentException("负责人已停用或不在申请人的分派范围内，请驳回后重新申请");
        }
    }

    private Task lockTask(String taskId) {
        return taskRepository.findForUpdate(taskId).filter(t -> !t.getDeleted()).orElse(null);
    }

    private Set<String> taskAudience(Task task) {
        return userRepository.findAll().stream().filter(User::isEnabled).filter(u -> canSeeTask(u, task))
                .map(User::getId).collect(Collectors.toCollection(HashSet::new));
    }

    private void applyTaskTag(Task task, Map<String, Object> after) {
        // Older pending requests omit tagId and must retain the existing tag.
        if (after.containsKey("tagId")) task.setTagId((String) after.get("tagId"));
    }

    private void applyTaskDates(Task task, Map<String, Object> after) {
        LocalDateTime due = LocalDateTime.parse((String) after.get("dueAt"));
        LocalDateTime start = after.get("startAt") != null ? LocalDateTime.parse((String) after.get("startAt"))
                : task.getStartAt() != null ? task.getStartAt() : due;
        if (start.isAfter(due)) throw new IllegalArgumentException("结束时间不能早于开始时间");
        task.setStartAt(start);
        task.setDueAt(due);
    }

    private void addHistory(Task task, String actorId, String text) {
        TaskHistory h = new TaskHistory();
        h.setTask(task);
        h.setAt(LocalDateTime.now(businessClock));
        h.setActorId(actorId);
        h.setText(text);
        taskHistoryRepository.save(h);
    }

    private Map<String, Object> taskToMap(Task task) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", task.getId());
        m.put("title", task.getTitle());
        m.put("detail", task.getDetail());
        m.put("priority", task.getPriority().name().toLowerCase());
        m.put("startAt", (task.getStartAt() != null ? task.getStartAt() : task.getDueAt()).toString().substring(0, 16));
        m.put("dueAt", task.getDueAt().toString().substring(0, 16));
        m.put("owners", task.getOwners().stream().map(o -> o.getUser().getId()).collect(Collectors.toList()));
        m.put("status", task.getStatus().name().toLowerCase());
        m.put("creator", task.getCreatorId());
        m.put("revision", task.getRevision());
        m.put("tagId", task.getTagId());
        return m;
    }

    private String toJson(Object obj) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(obj);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Map<String, Object> fromJson(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
