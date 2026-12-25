package com.pandora.server.service;

import com.pandora.server.model.*;
import com.pandora.server.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class LogService {

    private final WorkLogRepository workLogRepository;
    private final TaskService taskService;
    private final UserRepository userRepository;
    private final Clock businessClock;

    public LogService(WorkLogRepository workLogRepository, TaskService taskService, UserRepository userRepository,
                      Clock businessClock) {
        this.workLogRepository = workLogRepository;
        this.taskService = taskService;
        this.userRepository = userRepository;
        this.businessClock = businessClock;
    }

    public List<WorkLog> getVisibleLogs(User user) {
        if (user.isGlobal()) return workLogRepository.findAll();
        if (!user.isManager()) return workLogRepository.findByAuthorId(user.getId());
        Set<String> allowedAuthorIds = visibleAuthorIds(user);
        return workLogRepository.findAll().stream()
                .filter(l -> allowedAuthorIds.contains(l.getAuthorId()))
                .collect(Collectors.toList());
    }

    public List<WorkLog> getRecentLogs(User user, int days) {
        return getRecentLogs(user, LocalDate.now(businessClock), days);
    }

    public List<WorkLog> getWorkspaceLogs(User user) {
        LocalDate today = LocalDate.now(businessClock);
        // 同时覆盖本月日志统计和月初跨月的最近七天。
        return getRecentLogs(user, today, Math.max(7, today.getDayOfMonth()));
    }

    private List<WorkLog> getRecentLogs(User user, LocalDate end, int days) {
        LocalDate start = end.minusDays(days - 1);
        if (user.isGlobal()) return workLogRepository.findByDateBetween(start, end);
        if (!user.isManager()) return workLogRepository.findByAuthorIdAndDateBetween(user.getId(), start, end);
        Set<String> allowedAuthorIds = visibleAuthorIds(user);
        return workLogRepository.findByDateBetween(start, end).stream()
                .filter(l -> allowedAuthorIds.contains(l.getAuthorId()))
                .collect(Collectors.toList());
    }

    public List<WorkLog> getHistoryLogs(User user, LocalDate before) {
        List<WorkLog> all = getVisibleLogs(user);
        return all.stream().filter(l -> l.getDate().isBefore(before)).collect(Collectors.toList());
    }

    private static final Set<User.Role> DEPT_VISIBLE_ROLES = Set.of(
            User.Role.DEPT_MANAGER, User.Role.TEAM_LEAD, User.Role.EMPLOYEE);

    // 创始人/管理员可查看所有人日志；部门负责人只看本部门管理线及员工；团队长只看本部门员工；员工/股东只看自己
    public boolean canViewLog(User user, String authorId) {
        if (user == null || authorId == null) return false;
        if (user.isGlobal() || user.getId().equals(authorId)) return true;
        if (!user.isManager()) return false;
        return userRepository.findById(authorId)
                .map(author -> Objects.equals(user.getDepartment(), author.getDepartment())
                        && (user.getRole() == User.Role.DEPT_MANAGER
                            ? DEPT_VISIBLE_ROLES.contains(author.getRole())
                            : author.getRole() == User.Role.EMPLOYEE))
                .orElse(false);
    }

    // 部门负责人仅纳入本部门主管/团队长/员工；团队长只纳入本部门员工
    private Set<String> visibleAuthorIds(User user) {
        Set<String> ids = new HashSet<>();
        ids.add(user.getId());
        boolean isDeptManager = user.getRole() == User.Role.DEPT_MANAGER;
        userRepository.findAll().stream()
                .filter(member -> Objects.equals(user.getDepartment(), member.getDepartment()))
                .filter(member -> isDeptManager ? DEPT_VISIBLE_ROLES.contains(member.getRole()) : member.getRole() == User.Role.EMPLOYEE)
                .map(User::getId)
                .forEach(ids::add);
        return ids;
    }

    @Transactional
    public WorkLog saveLog(User author, Map<String, Object> values, String logId) {
        // The author lock also serializes first writes when no log row exists yet.
        userRepository.findForUpdate(author.getId()).orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        LocalDate today = LocalDate.now(businessClock);
        LocalDate earliest = today.minusDays(2);
        String requestedDate = (String) values.get("date");
        LocalDate logDate;
        try {
            logDate = requestedDate == null || requestedDate.isBlank() ? today : LocalDate.parse(requestedDate);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("日志日期格式不正确");
        }
        if (logDate.isBefore(earliest) || logDate.isAfter(today))
            throw new IllegalArgumentException("只能补写或编辑最近三天的日志");

        WorkLog existing = null;
        if (logId != null) {
            existing = workLogRepository.findForUpdate(logId).orElse(null);
            if (existing == null || !existing.getAuthorId().equals(author.getId())
                    || existing.getDate().isBefore(earliest) || existing.getDate().isAfter(today))
                throw new IllegalArgumentException("只能编辑本人最近三天的日志");
            if (!existing.getDate().equals(logDate))
                throw new IllegalArgumentException("不能修改日志日期");
        } else {
            existing = workLogRepository.findForUpdateByAuthorAndDate(author.getId(), logDate).orElse(null);
        }

        String content = (String) values.get("content");
        if (content == null || content.trim().isEmpty()) throw new IllegalArgumentException("请填写工作内容");
        if (content.trim().length() > 3000) throw new IllegalArgumentException("工作内容不能超过 3000 个字");
        content = content.trim();

        String title = (String) values.get("title");
        if (title == null || title.trim().isEmpty()) title = logDate + " 工作日志";
        title = title.trim();
        if (title.length() > 80) throw new IllegalArgumentException("日志标题不能超过 80 个字");

        String taskId = values.containsKey("taskId") ? (String) values.get("taskId")
                : existing != null ? existing.getTaskId() : "";
        if (taskId == null) taskId = "";
        if (!taskId.isEmpty() && (existing == null || !taskId.equals(existing.getTaskId()))) {
            Task task = taskService.getTask(taskId);
            if (task == null || !taskService.canSeeTask(author, task))
                throw new IllegalArgumentException("不能关联无权查看的任务");
        }
        String tagId = values.containsKey("tagId") ? (String) values.get("tagId")
                : existing != null ? existing.getTagId() : null;
        if (tagId != null && tagId.length() > 40) throw new IllegalArgumentException("日志标签格式不正确");
        if (tagId != null && tagId.isBlank()) tagId = null;

        LocalDateTime at = LocalDateTime.now(businessClock);
        if (existing != null) {
            LogVersion v = new LogVersion();
            v.setLog(existing);
            v.setTitle(existing.getTitle());
            v.setContent(existing.getContent());
            v.setTaskId(existing.getTaskId());
            v.setTagId(existing.getTagId());
            v.setAt(existing.getUpdatedAt() != null ? existing.getUpdatedAt() : at);
            v.setActorId(existing.getAuthorId());
            existing.getVersions().add(v);
            existing.setTitle(title);
            existing.setDemo(false);
            existing.setContent(content);
            existing.setTaskId(taskId);
            existing.setTagId(tagId);
            existing.setUpdatedAt(at);
            return workLogRepository.save(existing);
        }

        WorkLog log = new WorkLog();
        log.setId("log-" + UUID.randomUUID());
        log.setAuthorId(author.getId());
        log.setDate(logDate);
        log.setTitle(title);
        log.setContent(content);
        log.setTaskId(taskId);
        log.setTagId(tagId);
        return workLogRepository.save(log);
    }
}
