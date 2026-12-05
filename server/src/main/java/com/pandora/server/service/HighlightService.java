package com.pandora.server.service;

import com.pandora.server.model.Highlight;
import com.pandora.server.model.Task;
import com.pandora.server.model.User;
import com.pandora.server.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class HighlightService {
    private final HighlightRepository highlights;
    private final UserRepository users;
    private final TaskRepository tasks;
    private final TaskService taskService;
    private final NotificationService notifications;

    public HighlightService(HighlightRepository highlights, UserRepository users, TaskRepository tasks,
                            TaskService taskService, NotificationService notifications) {
        this.highlights = highlights; this.users = users; this.tasks = tasks;
        this.taskService = taskService; this.notifications = notifications;
    }

    /** 个人事项不再对外提供，历史数据保留在库中但不返回。 */
    public List<Highlight> getAll() {
        return highlights.findAllByOrderByPositionAscIdAsc().stream()
                .filter(h -> !"personal".equals(h.getKind())).toList();
    }

    public List<Highlight> visibleTo(User user, List<Task> visibleTasks) {
        List<Highlight> enabled = getAll().stream().filter(Highlight::isEnabled).toList();
        Set<String> taskIds;
        if (visibleTasks == null) {
            var linkedIds = enabled.stream().filter(h -> "dispatch".equals(h.getKind())).map(Highlight::getTaskId)
                    .filter(Objects::nonNull).distinct().toList();
            taskIds = tasks.findAllById(linkedIds).stream().filter(task -> taskService.canSeeTask(user, task))
                    .map(Task::getId).collect(Collectors.toSet());
        } else {
            taskIds = visibleTasks.stream().map(Task::getId).collect(Collectors.toSet());
        }
        return enabled.stream()
                .filter(h -> !h.getKind().equals("dispatch") || taskIds.contains(h.getTaskId())).toList();
    }

    public record Input(String kind, Integer position, String title, String content, String taskId, Boolean enabled) {}

    @Transactional
    public Highlight save(String id, Input input) {
        if (input.kind() == null || !Set.of("company", "dispatch").contains(input.kind()))
            throw new IllegalArgumentException("请选择有效的十大内容板块");
        String audience = "";
        if (input.position() == null || input.position() < 1 || input.position() > 10)
            throw new IllegalArgumentException("展示位置需为 1～10，每个板块最多十项");
        if (input.title() == null || input.title().isBlank() || input.title().trim().length() > 120)
            throw new IllegalArgumentException("标题需为 1～120 个字");
        if (input.content() == null || input.content().isBlank() || input.content().trim().length() > 20000)
            throw new IllegalArgumentException("详细内容需为 1～20000 个字");
        String taskId = null;
        if (input.kind().equals("dispatch")) {
            Task task = tasks.findById(input.taskId() == null ? "" : input.taskId())
                    .orElseThrow(() -> new IllegalArgumentException("请选择已审核生效的派发任务"));
            if (Boolean.TRUE.equals(task.getDeleted())) throw new IllegalArgumentException("关联任务已归档，请重新选择");
            taskId = task.getId();
        }
        Highlight h = id == null ? new Highlight() : highlights.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("内容不存在，请刷新后重试"));
        if (id == null) h.setId("hl-" + UUID.randomUUID());
        if (highlights.existsByKindAndAudienceAndPositionAndIdNot(input.kind(), audience, input.position(), h.getId()))
            throw new IllegalArgumentException("该展示位置已被占用，请编辑原内容或选择其他位置");
        Set<String> recipients = id == null ? new HashSet<>() : audienceOf(h);
        String previousTitle = h.getTitle();
        String previousKind = h.getKind();
        h.setKind(input.kind()); h.setAudience(audience); h.setPosition(input.position());
        h.setTitle(input.title().trim()); h.setContent(input.content().trim()); h.setTaskId(taskId);
        h.setEnabled(!Boolean.FALSE.equals(input.enabled()));
        Highlight saved = highlights.saveAndFlush(h);
        // Notify former audiences without exposing content newly assigned to another audience.
        Set<String> current = audienceOf(saved);
        Set<String> removed = new HashSet<>(recipients);
        removed.removeAll(current);
        if (!removed.isEmpty()) notifications.publish(removed, "dispatch".equals(previousKind) ? "tasks" : "events", h.getId(), previousTitle, "首页事项已撤下或调整展示范围");
        if (!current.isEmpty()) notifications.publish(current, h.getKind().equals("dispatch") ? "tasks" : "events",
                h.getId(), h.getTitle(), h.getKind().equals("dispatch") ? "首页派发任务已更新" : id == null ? "首页事件纪新增事项" : "首页事件纪已更新");
        return saved;
    }

    @Transactional
    public void delete(String id) {
        Highlight h = highlights.findById(id).orElseThrow(() -> new IllegalArgumentException("内容不存在"));
        notifications.publish(audienceOf(h), h.getKind().equals("dispatch") ? "tasks" : "events", h.getId(), h.getTitle(), "首页事项已删除");
        highlights.delete(h);
    }

    private Set<String> audienceOf(Highlight h) {
        if (!h.isEnabled()) return new HashSet<>();
        Task task = h.getKind().equals("dispatch") ? tasks.findById(h.getTaskId()).orElse(null) : null;
        return users.findAll().stream().filter(User::isEnabled)
                .filter(u -> !h.getKind().equals("dispatch") || taskService.canSeeTask(u, task))
                .map(User::getId).collect(Collectors.toCollection(HashSet::new));
    }
}
