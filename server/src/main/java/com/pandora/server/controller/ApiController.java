package com.pandora.server.controller;

import com.pandora.server.model.*;
import com.pandora.server.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final AuthService authService;
    private final UserService userService;
    private final TaskService taskService;
    private final LogService logService;
    private final AnnouncementService announcementService;
    private final HighlightService highlightService;
    private final com.pandora.server.repository.UserRepository userRepository;
    private final com.pandora.server.repository.TaskRepository taskRepository;
    private final com.pandora.server.repository.TaskOwnerRepository taskOwnerRepository;
    private final com.pandora.server.repository.TaskHistoryRepository taskHistoryRepository;
    private final com.pandora.server.repository.ChangeRequestRepository changeRequestRepository;
    private final com.pandora.server.repository.WorkLogRepository workLogRepository;
    private final com.pandora.server.repository.TagRepository tagRepository;
    private final com.pandora.server.repository.LogCommentRepository logCommentRepository;
    private final TodoService todoService;
    private final OperationLogService operationLogService;
    private final NotificationService notificationService;
    private final WriteReceiptService writeReceipts;
    private final LoginProtection loginProtection;
    private final NotificationStreamRegistry streamRegistry;

    public ApiController(AuthService authService, UserService userService, TaskService taskService,
                         LogService logService, AnnouncementService announcementService, HighlightService highlightService,
                         com.pandora.server.repository.UserRepository userRepository,
                         com.pandora.server.repository.TaskRepository taskRepository,
                         com.pandora.server.repository.TaskOwnerRepository taskOwnerRepository,
                         com.pandora.server.repository.TaskHistoryRepository taskHistoryRepository,
                         com.pandora.server.repository.ChangeRequestRepository changeRequestRepository,
                         com.pandora.server.repository.WorkLogRepository workLogRepository,
                         com.pandora.server.repository.TagRepository tagRepository,
                         com.pandora.server.repository.LogCommentRepository logCommentRepository,
                         TodoService todoService, OperationLogService operationLogService, NotificationService notificationService,
                         WriteReceiptService writeReceipts, LoginProtection loginProtection) {
        this(authService, userService, taskService, logService, announcementService, highlightService,
                userRepository, taskRepository, taskOwnerRepository, taskHistoryRepository, changeRequestRepository,
                workLogRepository, tagRepository, logCommentRepository, todoService, operationLogService,
                notificationService, writeReceipts, loginProtection, null);
    }

    @Autowired
    public ApiController(AuthService authService, UserService userService, TaskService taskService,
                         LogService logService, AnnouncementService announcementService, HighlightService highlightService,
                         com.pandora.server.repository.UserRepository userRepository,
                         com.pandora.server.repository.TaskRepository taskRepository,
                         com.pandora.server.repository.TaskOwnerRepository taskOwnerRepository,
                         com.pandora.server.repository.TaskHistoryRepository taskHistoryRepository,
                         com.pandora.server.repository.ChangeRequestRepository changeRequestRepository,
                         com.pandora.server.repository.WorkLogRepository workLogRepository,
                         com.pandora.server.repository.TagRepository tagRepository,
                         com.pandora.server.repository.LogCommentRepository logCommentRepository,
                         TodoService todoService, OperationLogService operationLogService, NotificationService notificationService,
                         WriteReceiptService writeReceipts, LoginProtection loginProtection,
                         @Autowired(required = false) NotificationStreamRegistry streamRegistry) {
        this.authService = authService;
        this.userService = userService;
        this.taskService = taskService;
        this.logService = logService;
        this.announcementService = announcementService;
        this.highlightService = highlightService;
        this.userRepository = userRepository;
        this.taskRepository = taskRepository;
        this.taskOwnerRepository = taskOwnerRepository;
        this.taskHistoryRepository = taskHistoryRepository;
        this.changeRequestRepository = changeRequestRepository;
        this.workLogRepository = workLogRepository;
        this.tagRepository = tagRepository;
        this.logCommentRepository = logCommentRepository;
        this.todoService = todoService;
        this.operationLogService = operationLogService;
        this.notificationService = notificationService;
        this.writeReceipts = writeReceipts;
        this.loginProtection = loginProtection;
        this.streamRegistry = streamRegistry;
    }

    /** 记录操作流水，失败不影响主流程。 */
    private void audit(User actor, String action, String target, String summary) {
        if (actor == null) return;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { recordAudit(actor, action, target, summary); }
            });
            return;
        }
        recordAudit(actor, action, target, summary);
    }

    private void recordAudit(User actor, String action, String target, String summary) {
        try {
            operationLogService.record(actor.getId(), actor.getName(), action, target, summary);
        } catch (RuntimeException ignored) {
            // 审计失败不应阻断业务操作
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    // ============ 认证 ============

    @PostMapping("/auth/login")
    public ResponseEntity<?> login(@RequestBody Map<String, String> body, jakarta.servlet.http.HttpServletRequest request) {
        String identifier = body.get("identifier");
        String password = body.get("password");
        if (identifier == null || password == null || identifier.length() > 100 || password.length() > 128) {
            return ResponseEntity.badRequest().body(Map.of("error", "请填写手机号或姓名及密码"));
        }
        try {
            AuthService.LoginResult result = loginProtection.verify(request.getRemoteAddr(), identifier,
                    () -> authService.login(identifier, password));
            audit(result.user(), "登录", "工作台", "登录潘多拉工作台");
            return ResponseEntity.ok(Map.of(
                "token", result.token(),
                "logoutToken", result.logoutToken(),
                "user", profileToMap(result.user())
            ));
        } catch (LoginProtection.RateLimited limited) {
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(limited.retryAfter()))
                    .body(Map.of("error", "登录失败次数过多，请在 " + limited.retryAfter() + " 秒后重试"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<?> logout(@RequestBody Map<String, String> body) {
        try {
            String sessionId = authService.revoke(body.get("logoutToken"));
            if (streamRegistry != null && sessionId != null) {
                streamRegistry.disconnectSession(sessionId);
            }
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error", invalid.getMessage()));
        }
    }

    @PostMapping("/auth/register")
    public ResponseEntity<?> register(@RequestBody Map<String, String> body) {
        return ResponseEntity.status(403).body(Map.of("error", "账号由公司管理员创建，请联系管理员"));
    }

    /** 个人资料补充不改变组织归属，也不代表身份已核验。 */
    @PutMapping("/auth/profile")
    public ResponseEntity<?> updateProfile(@AuthenticationPrincipal UserDetails ud,
                                           @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!Set.of("name", "gender", "idNumber").containsAll(body.keySet()))
            return ResponseEntity.status(403).body(Map.of("error", "部门、手机号、角色与账号状态由管理员维护"));
        try {
            User updated = userService.updateProfile(user, body.get("name"), body.get("gender"), body.get("idNumber"));
            return ResponseEntity.ok(profileToMap(updated));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "身份证号已被使用，一个身份证号只能创建一个账号"));
        }
    }

    @GetMapping("/auth/me")
    public ResponseEntity<?> me(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        return ResponseEntity.ok(profileToMap(user));
    }

    // ============ 工作区数据（App） ============

    @PostMapping("/auth/password")
    public ResponseEntity<?> changePassword(@AuthenticationPrincipal UserDetails ud,
                                           @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            userService.changePassword(user, body.get("currentPassword"), body.get("newPassword"));
            audit(user, "修改密码", "账号", "修改了自己的登录密码");
            return ResponseEntity.ok(Map.of("message", "密码已修改，请重新登录"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/auth/profile/avatar")
    public ResponseEntity<?> updateAvatar(@AuthenticationPrincipal UserDetails ud,
                                          @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            return ResponseEntity.ok(profileToMap(userService.updateAvatar(user, body.get("avatarData"))));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/workspace")
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public ResponseEntity<?> workspace(@AuthenticationPrincipal UserDetails ud,
                                       @RequestParam(defaultValue = "true") boolean includeTasks,
                                       @RequestHeader(value = "X-Pandora-Workspace", required = false) String workspaceFormat,
                                       @RequestHeader(value = "X-Pandora-Tasks-Version", required = false) String taskVersion) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        boolean compact = "compact".equals(workspaceFormat);
        String currentVersion = compact && includeTasks && taskVersion != null ? taskService.visibleTaskVersion(user) : null;
        List<Task> tasks = includeTasks && (currentVersion == null || !currentVersion.equals(taskVersion))
                ? taskService.getVisibleTasks(user) : null;
        if (compact && tasks != null && currentVersion == null) currentVersion = taskService.loadedTaskVersion(tasks);
        List<WorkLog> logs = logService.getWorkspaceLogs(user);
        List<ChangeRequest> requests = taskService.getVisibleRequests(user);
        List<String> pins = taskService.getUserPins(user.getId());
        List<User> allowedAssignees = taskService.getAllowedAssignees(user);
        List<User> visibleUsers = taskService.getDirectoryMembers(user);

        Map<String, String> userNames = userRepository.findAll().stream()
                .collect(Collectors.toMap(User::getId, User::getName));
        Map<String, Object> db = new HashMap<>();
        db.put("calendarRangeApi", true);
        db.put("calendarMonthSummaryApi", true);
        db.put("taskSearchApi", true);
        db.put("notificationReadApi", true);
        db.put("notificationStreamApi", streamRegistry != null);
        if (currentVersion != null) db.put("taskVersion", currentVersion);
        if (tasks != null) {
            db.put("tasks", tasks.stream().map(task -> taskToMap(task, userNames, false)).collect(Collectors.toList()));
        } else if (!includeTasks) {
            db.put("taskSummary", taskService.getWorkspaceTaskSummary(user));
        }
        if (compact) db.put("logSearchApi", true);
        db.put("logs", logs.stream().map(log -> compact ? logSummary(log) : logToMap(log, userNames)).toList());
        db.put("requests", requests.stream().map(req -> requestToMap(req, userNames)).collect(Collectors.toList()));
        db.put("announcements", List.of());
        db.put("highlights", highlightService.visibleTo(user, tasks));
        db.put("notifications", notificationService.listOwn(user.getId()).stream().map(notificationService::toMap).toList());
        db.put("pins", Map.of(user.getId(), pins));
        db.put("members", visibleUsers.stream().map(this::userToMap).collect(Collectors.toList()));
        db.put("allowedAssignees", allowedAssignees.stream().map(this::userToMap).collect(Collectors.toList()));
        db.put("allowedReviewers", taskService.getAllowedReviewers(user).stream().map(this::userToMap).collect(Collectors.toList()));
        db.put("directReviewers", taskService.getDirectReviewers(user).stream().map(this::userToMap).collect(Collectors.toList()));
        db.put("tags", tagRepository.findAll().stream().map(this::tagToMap).collect(Collectors.toList()));
        db.put("todos", todoService.listOwn(user.getId()).stream().map(this::todoToMap).collect(Collectors.toList()));

        return ResponseEntity.ok(Map.of(
            "user", profileToMap(user),
            "db", db
        ));
    }

    @GetMapping("/directory")
    public ResponseEntity<?> directory(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User viewer = userRepository.findById(ud.getUsername()).orElseThrow();
        boolean hidePhone = viewer.isShareholder();
        return ResponseEntity.ok(taskService.getDirectoryMembers(viewer).stream().map(member -> {
            Map<String, Object> contact = userToMap(member);
            contact.put("phone", hidePhone ? null : member.getPhone());
            return contact;
        }).collect(Collectors.toList()));
    }

    @PostMapping("/notifications/read")
    public ResponseEntity<?> markNotificationsRead(@AuthenticationPrincipal UserDetails ud,
                                                 @RequestBody(required = false) Map<String, Object> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        boolean all = body != null && Boolean.TRUE.equals(body.get("all"));
        List<String> ids = List.of();
        if (body != null && body.get("ids") instanceof List<?> raw) {
            ids = raw.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        int updated = notificationService.markRead(ud.getUsername(), ids, all);
        return ResponseEntity.ok(Map.of("updated", updated));
    }

    @PostMapping("/notifications/stream-ticket")
    public ResponseEntity<?> notificationStreamTicket(@AuthenticationPrincipal UserDetails ud,
                                                        jakarta.servlet.http.HttpServletRequest request) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        if (streamRegistry == null) return ResponseEntity.status(503).body(Map.of("error", "实时通知流未启用"));
        String authHeader = request.getHeader("Authorization");
        String rawToken = (authHeader != null && authHeader.startsWith("Bearer ")) ? authHeader.substring(7) : null;
        String sessionId = authService.extractSessionId(rawToken);
        return ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store")
                .body(Map.of("ticket", streamRegistry.issueTicket(ud.getUsername(), sessionId)));
    }

    @GetMapping(value = "/notifications/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter notificationStream(
            jakarta.servlet.http.HttpServletResponse response,
            @RequestParam(required = false) String ticket) {
        if (streamRegistry == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "实时通知流未启用");
        }
        NotificationStreamRegistry.ConsumedTicket consumed = streamRegistry.consumeTicketDetails(ticket);
        if (consumed == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNAUTHORIZED, "通知流票据无效或已过期");
        }
        if (authService.isSessionRevoked(consumed.sessionId())
                || userRepository.findById(consumed.userId()).filter(User::isOrganizationMember).isEmpty()) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.UNAUTHORIZED, "登录状态已失效");
        }
        response.setHeader(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store");
        return streamRegistry.subscribe(consumed.userId(), consumed.sessionId());
    }

    // ============ 每日事项 ============

    @PostMapping("/todos")
    public ResponseEntity<?> createTodo(@AuthenticationPrincipal UserDetails ud, @RequestBody Map<String, Object> body,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            return ResponseEntity.ok(writeReceipts.execute(ud.getUsername(), "todo", key, body, () -> {
                DailyTodo todo = todoService.save(ud.getUsername(), body);
                audit(userRepository.findById(ud.getUsername()).orElse(null), "新增每日事项", "每日事项", "日期 " + todo.getDate());
                return key == null ? todoToMap(todo) : Map.of("id", todo.getId());
            }));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/todos/{id}/color")
    public ResponseEntity<?> updateTodoColor(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                              @RequestBody Map<String, Object> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            DailyTodo todo = todoService.updateColor(ud.getUsername(), id, body.get("color"));
            audit(userRepository.findById(ud.getUsername()).orElse(null), "修改事项颜色", "每日事项", "日期 " + todo.getDate());
            return ResponseEntity.ok(todoToMap(todo));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/todos/{id}/toggle")
    public ResponseEntity<?> toggleTodo(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            DailyTodo todo = todoService.toggle(ud.getUsername(), id);
            audit(userRepository.findById(ud.getUsername()).orElse(null), todo.isDone() ? "完成每日事项" : "恢复每日事项", "每日事项", "日期 " + todo.getDate());
            return ResponseEntity.ok(todoToMap(todo));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/todos/{id}/date")
    public ResponseEntity<?> moveTodo(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                     @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            DailyTodo todo = todoService.move(ud.getUsername(), id, body.get("date"));
            audit(userRepository.findById(ud.getUsername()).orElse(null), "移动每日事项", "每日事项", "日期 " + todo.getDate());
            return ResponseEntity.ok(todoToMap(todo));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/todos/{id}/date/undo")
    public ResponseEntity<?> undoTodoMove(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                         @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            DailyTodo todo = todoService.undoMove(ud.getUsername(), id, body.get("token"));
            audit(userRepository.findById(ud.getUsername()).orElse(null), "撤销事项改期", "每日事项", "日期 " + todo.getDate());
            return ResponseEntity.ok(todoToMap(todo));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/todos/{id}")
    public ResponseEntity<?> deleteTodo(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        try {
            todoService.delete(ud.getUsername(), id);
            audit(userRepository.findById(ud.getUsername()).orElse(null), "删除每日事项", "每日事项", "删除了一条每日事项");
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    private Map<String, Object> todoToMap(DailyTodo todo) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", todo.getId());
        map.put("date", todo.getDate().toString());
        map.put("title", todo.getTitle());
        map.put("done", todo.isDone());
        map.put("color", todo.getColor() == null ? "#567c73" : todo.getColor());
        map.put("moveToken", todo.getMoveToken());
        return map;
    }

    // ============ 任务 ============

    @PostMapping("/tasks/requests")
    public ResponseEntity<?> submitTaskRequest(@AuthenticationPrincipal UserDetails ud,
                                               @RequestBody Map<String, Object> body,
                                               @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        String kind = (String) body.get("kind");
        String taskId = (String) body.get("taskId");
        Map<String, Object> values = (Map<String, Object>) body.get("values");
        String proposeReason = body.get("proposeReason") instanceof String s ? s : null;
        try {
            return ResponseEntity.ok(writeReceipts.execute(user.getId(), "task-request", key, body, () -> {
                ChangeRequest req = taskService.requestTaskChange(user, kind, values, taskId, body.get("reviewers"), proposeReason, key == null);
                audit(user, "提交任务申请", requestTitle(req),
                        Map.of("create", "申请创建任务", "edit", "申请编辑任务", "delete", "申请删除任务").getOrDefault(kind, "提交任务变更"));
                return requestToMap(req);
            }));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/tasks/requests/{id}/review")
    public ResponseEntity<?> reviewRequest(@AuthenticationPrincipal UserDetails ud,
                                           @PathVariable String id,
                                           @RequestBody Map<String, Object> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        boolean approve = Boolean.TRUE.equals(body.get("approve"));
        String reason = (String) body.get("reason");
        try {
            ChangeRequest req = taskService.reviewTaskChange(user, id, approve, reason);
            audit(user, approve ? "通过任务申请" : "驳回任务申请", requestTitle(req),
                    approve ? (req.getStatus() == ChangeRequest.Status.PENDING ? "本次通过，等待其他审核人" : "审核通过") : "审核驳回" + (reason == null || reason.isBlank() ? "" : "：" + reason));
            return ResponseEntity.ok(requestToMap(req));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/tasks/requests/{id}/withdraw")
    public ResponseEntity<?> withdrawRequest(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            ChangeRequest req = taskService.withdrawTaskChange(user, id);
            audit(user, "撤回任务申请", requestTitle(req), req.getReason());
            return ResponseEntity.ok(requestToMap(req));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/calendar/tasks")
    public ResponseEntity<?> calendarTasks(@AuthenticationPrincipal UserDetails ud,
                                           @RequestParam String from, @RequestParam String to,
                                           @RequestParam(required = false) String owner) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (owner != null && !taskService.canViewMemberTasks(user, owner))
            return ResponseEntity.status(403).body(Map.of("error", "该成员任务不在你的查看范围内"));
        try {
            List<Task> tasks = taskService.getCalendarTasks(owner == null ? user.getId() : owner, LocalDate.parse(from), LocalDate.parse(to));
            return ResponseEntity.ok(tasks.stream().map(this::calendarTaskToMap).collect(Collectors.toList()));
        } catch (java.time.DateTimeException | IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "日期范围无效"));
        }
    }

    @GetMapping("/calendar/month-summary")
    public ResponseEntity<?> calendarMonthSummary(@AuthenticationPrincipal UserDetails ud, @RequestParam String month) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            return ResponseEntity.ok(taskService.getMonthSummary(user, YearMonth.parse(month)));
        } catch (java.time.DateTimeException | IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "月份格式无效"));
        }
    }

    @GetMapping("/calendar/day-tasks")
    public ResponseEntity<?> calendarDayTasks(@AuthenticationPrincipal UserDetails ud,
                                              @RequestParam String date,
                                              @RequestParam(defaultValue = "1") int page,
                                              @RequestParam(defaultValue = "20") int size) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            return ResponseEntity.ok(taskService.getDayTasksPage(user, LocalDate.parse(date), page, size));
        } catch (java.time.DateTimeException | IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "日期无效"));
        }
    }

    @GetMapping("/tasks/search")
    public ResponseEntity<?> searchTasks(@AuthenticationPrincipal UserDetails ud,
                                         @RequestParam(required = false) String scope,
                                         @RequestParam(required = false) String owner,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String priority,
                                         @RequestParam(required = false) String q,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "20") int size) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (owner != null && !taskService.canViewMemberTasks(user, owner))
            return ResponseEntity.status(403).body(Map.of("error", "该成员任务不在你的查看范围内"));
        return ResponseEntity.ok(taskService.searchTasks(user, scope, owner, status, priority, q, page, size));
    }

    @GetMapping("/tasks/{id}")
    public ResponseEntity<?> taskDetail(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        Task task = taskService.getTask(id);
        if (!taskService.canSeeTask(user, task)) return ResponseEntity.status(403).body(Map.of("error", "没有查看这项任务的权限"));
        return ResponseEntity.ok(taskToMap(task));
    }

    @PostMapping("/tasks/{id}/progress")
    public ResponseEntity<?> updateProgress(@AuthenticationPrincipal UserDetails ud,
                                            @PathVariable String id,
                                            @RequestBody Map<String, String> body,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        String text = body.get("text");
        try {
            return ResponseEntity.ok(writeReceipts.execute(user.getId(), "progress:" + id, key, body, () -> {
                Task task = taskService.updateTaskDetail(user, id, text);
                audit(user, "记录任务进展", task.getTitle(), text == null ? "更新进展" : text);
                return key == null ? taskToMap(task) : Map.of("id", task.getId());
            }));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/tasks/{id}/complete")
    public ResponseEntity<?> completeTask(@AuthenticationPrincipal UserDetails ud,
                                          @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            Task task = taskService.completeTask(user, id);
            audit(user, "完成任务", task.getTitle(), "任务已标记为已完成");
            return ResponseEntity.ok(taskToMap(task));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/tasks/{id}/pin")
    public ResponseEntity<?> togglePin(@AuthenticationPrincipal UserDetails ud,
                                       @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            List<String> pins = taskService.togglePin(user, id);
            return ResponseEntity.ok(Map.of("pins", pins));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // ============ 日志 ============

    @PostMapping("/logs")
    public ResponseEntity<?> saveLog(@AuthenticationPrincipal UserDetails ud,
                                     @RequestBody Map<String, Object> body,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        String logId = (String) body.get("logId");
        Map<String, Object> values = (Map<String, Object>) body.get("values");
        try {
            return ResponseEntity.ok(writeReceipts.execute(user.getId(), "log", key, body, () -> {
                WorkLog log = logService.saveLog(user, values, logId);
                audit(user, logId == null || logId.isBlank() ? "写工作日志" : "编辑工作日志", log.getTitle(), log.getDate() + " 的工作日志");
                return key == null ? logToMap(log) : Map.of("id", log.getId());
            }));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/logs/history")
    public ResponseEntity<?> historyLogs(@AuthenticationPrincipal UserDetails ud,
                                         @RequestParam String before, @RequestParam(defaultValue = "false") boolean compact) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        LocalDate date = LocalDate.parse(before);
        List<WorkLog> logs = logService.getHistoryLogs(user, date);
        if (compact) return ResponseEntity.ok(logs.stream().map(this::logSummary).toList());
        Map<String, String> names = userNamesOf(logs.stream().map(WorkLog::getAuthorId).toList());
        return ResponseEntity.ok(logs.stream().map(log -> logToMap(log, names)).toList());
    }

    @GetMapping("/logs/search")
    public ResponseEntity<?> searchLogs(@AuthenticationPrincipal UserDetails ud, @RequestParam String author,
            @RequestParam(required = false) LocalDate from, @RequestParam LocalDate to,
            @RequestParam(defaultValue = "") String keyword, @RequestParam(defaultValue = "0") int page) {
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!logService.canViewLog(user, author)) return ResponseEntity.status(403).body(Map.of("error", "无权查看日志"));
        if (page < 0 || page > 100000 || keyword.length() > 160 || (from != null && from.isAfter(to))) {
            return ResponseEntity.badRequest().body(Map.of("error", "请检查日志筛选条件"));
        }
        var results = workLogRepository.search(author, from, to, keyword.strip().toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_"),
                org.springframework.data.domain.PageRequest.of(page, 20));
        return ResponseEntity.ok(Map.of("items", results.stream().map(this::logSummary).toList(),
                "hasNext", results.hasNext()));
    }

    @GetMapping("/logs/{id}")
    public ResponseEntity<?> logDetail(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        WorkLog log = workLogRepository.findById(id).orElse(null);
        if (log == null || !logService.canViewLog(user, log.getAuthorId()))
            return ResponseEntity.status(404).body(Map.of("error", "无权查看日志或日志不存在"));
        return ResponseEntity.ok(logToMap(log));
    }

    // ============ 公告 ============

    @GetMapping("/announcements")
    public ResponseEntity<?> announcements(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        return ResponseEntity.ok(announcementService.getAll().stream().map(this::announcementToMap).collect(Collectors.toList()));
    }

    // ============ 管理端 ============

    @GetMapping("/admin/users")
    public ResponseEntity<?> adminUsers(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        return ResponseEntity.ok(userRepository.findAll().stream().map(this::adminUserToMap).collect(Collectors.toList()));
    }

    @PostMapping("/admin/users")
    public ResponseEntity<?> adminCreateUser(@AuthenticationPrincipal UserDetails ud,
                                             @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        try {
            UserService.CreatedAccount created = userService.createUser(user, body.get("name"), body.get("phone"),
                    body.get("gender"), body.get("idNumber"), body.get("department"), body.get("role"));
            Map<String, Object> result = new HashMap<>(adminUserToMap(created.user()));
            result.put("temporaryPassword", created.temporaryPassword());
            audit(user, "创建成员", created.user().getName(), created.user().getDepartment() + " · " + created.user().getRole());
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "身份证号或手机号已被使用，一个身份证号只能创建一个账号"));
        }
    }

    @PutMapping("/admin/users/{id}")
    public ResponseEntity<?> adminUpdateUser(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                             @RequestBody Map<String, Object> body) {
        User actor = userRepository.findById(ud.getUsername()).orElseThrow();
        if (actor.getRole() != User.Role.ADMIN) return ResponseEntity.status(403).body(Map.of("error", "只有管理员可以维护账号"));
        try {
            User updated = userService.updateUser(actor, id, (String) body.get("name"),
                    (String) body.get("phone"), (String) body.get("gender"), (String) body.get("idNumber"),
                    (String) body.get("department"), (String) body.get("role"), Boolean.TRUE.equals(body.get("enabled")),
                    (String) body.get("directReviewerId"), Boolean.TRUE.equals(body.get("forceDisable")));
            audit(actor, "编辑成员", updated.getName(),
                    updated.getDepartment() + " · " + updated.getRole() + (updated.isEnabled() ? " · 启用" : " · 停用"));
            return ResponseEntity.ok(adminUserToMap(updated));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (DataIntegrityViolationException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "身份证号或手机号已被使用，一个身份证号只能创建一个账号"));
        }
    }

    @PostMapping("/admin/users/{id}/password")
    public ResponseEntity<?> adminResetPassword(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                                @RequestBody Map<String, String> body) {
        User actor = userRepository.findById(ud.getUsername()).orElseThrow();
        if (actor.getRole() != User.Role.ADMIN) return ResponseEntity.status(403).body(Map.of("error", "只有管理员可以维护账号"));
        try {
            userService.resetPassword(actor, id, body.get("password"));
            audit(actor, "重置密码", userRepository.findById(id).map(User::getName).orElse(id), "管理员重置了该成员的登录密码");
            return ResponseEntity.ok(Map.of("message", "密码已重置，原登录状态已失效"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/admin/announcements/{id}")
    public ResponseEntity<?> adminUpdateAnnouncement(@PathVariable String id, @RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.ok(announcementToMap(announcementService.update(id, (String) body.get("title"),
                    (String) body.get("content"), (String) body.get("category"), Boolean.TRUE.equals(body.get("pinned")))));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/admin/tasks")
    public ResponseEntity<?> adminTasks(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        return ResponseEntity.ok(taskRepository.findByDeletedFalse().stream().map(this::taskToMap).collect(Collectors.toList()));
    }

    @GetMapping("/admin/requests")
    public ResponseEntity<?> adminRequests(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        List<ChangeRequest> all = changeRequestRepository.findAll();
        Set<String> ids = new HashSet<>();
        for (ChangeRequest r : all) {
            if (r.getProposerId() != null) ids.add(r.getProposerId());
            if (r.getReviewerId() != null) ids.add(r.getReviewerId());
        }
        Map<String, String> names = userNamesOf(ids);
        return ResponseEntity.ok(all.stream().map(r -> requestToMap(r, names)).collect(Collectors.toList()));
    }

    @GetMapping("/admin/logs")
    public ResponseEntity<?> adminLogs(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        List<WorkLog> all = workLogRepository.findAll();
        Map<String, String> names = userNamesOf(all.stream().map(WorkLog::getAuthorId).toList());
        return ResponseEntity.ok(all.stream().map(l -> logToMap(l, names)).collect(Collectors.toList()));
    }

    /** 系统日志：全体成员的操作流水（登录、写日志、评价日志、任务处理、审核等）。 */
    @GetMapping("/admin/operations")
    public ResponseEntity<?> adminOperations(@AuthenticationPrincipal UserDetails ud,
                                             @RequestParam(required = false) String actorId) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        return ResponseEntity.ok(operationLogService.recentOf(actorId).stream().map(this::operationToMap).collect(Collectors.toList()));
    }

    @GetMapping("/admin/operations/search")
    public ResponseEntity<?> searchOperations(@AuthenticationPrincipal UserDetails ud,
            @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) String actor, @RequestParam(required = false) List<String> actions,
            @RequestParam(required = false) String keyword, @RequestParam(defaultValue = "1") int page) {
        if (!userRepository.findById(ud.getUsername()).orElseThrow().isGlobal()) {
            return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        }
        try {
            var report = operationLogService.search(from, to, actor, actions, keyword, page);
            return ResponseEntity.ok(Map.of("items", report.items().stream().map(this::operationToMap).toList(),
                    "total", report.total(), "page", report.page(), "today", report.today(),
                    "week", report.week(), "actors", report.actors()));
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            return ResponseEntity.badRequest().body(Map.of("error", "请检查查询日期和筛选条件"));
        }
    }

    private Map<String, Object> operationToMap(OperationLog log) {
        Map<String, Object> map = new HashMap<>();
        map.put("id", log.getId());
        map.put("at", log.getAt() == null ? null : log.getAt().toString());
        map.put("actor", log.getActorId());
        map.put("actorName", log.getActorName());
        map.put("action", log.getAction());
        map.put("target", log.getTarget());
        map.put("summary", log.getSummary());
        return map;
    }

    @PostMapping("/admin/announcements")
    public ResponseEntity<?> adminCreateAnnouncement(@AuthenticationPrincipal UserDetails ud,
                                                     @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        try {
            LocalDate date = body.get("date") != null ? LocalDate.parse(body.get("date")) : null;
            Announcement a = announcementService.create(body.get("title"), body.get("content"), body.get("category"), date, "true".equals(body.get("pinned")));
            return ResponseEntity.ok(announcementToMap(a));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/admin/announcements/{id}")
    public ResponseEntity<?> adminDeleteAnnouncement(@AuthenticationPrincipal UserDetails ud,
                                                     @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        announcementService.delete(id);
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @GetMapping("/admin/stats")
    public ResponseEntity<?> adminStats(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "无权限"));
        long totalTasks = taskRepository.findByDeletedFalse().size();
        long doneTasks = taskRepository.findByDeletedFalse().stream().filter(t -> t.getStatus() == Task.Status.DONE).count();
        long pendingRequests = changeRequestRepository.findByStatus(ChangeRequest.Status.PENDING).size();
        long totalLogs = workLogRepository.count();
        long totalUsers = userRepository.count();
        return ResponseEntity.ok(Map.of(
            "totalTasks", totalTasks,
            "doneTasks", doneTasks,
            "pendingRequests", pendingRequests,
            "totalLogs", totalLogs,
            "totalUsers", totalUsers
        ));
    }

    // ============ 映射辅助 ============

    private Map<String, Object> userToMap(User u) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", u.getId());
        m.put("enabled", u.isEnabled());
        m.put("name", u.getName());
        m.put("department", u.getDepartment());
        m.put("role", u.getRole().name());
        m.put("roleName", switch (u.getRole()) {
            case ADMIN -> "管理员";
            case FOUNDER -> "创始人";
            case SHAREHOLDER -> "股东";
            case PARTNER, OPERATIONS_PARTNER, RESOURCE_PARTNER -> "合伙人";
            case DEPT_MANAGER -> "部门主管";
            case TEAM_LEAD -> "团队长";
            case EMPLOYEE -> "员工";
        });
        m.put("avatar", u.getAvatar());
        boolean hasStored = u.getAvatarStorageKey() != null && !u.getAvatarStorageKey().isBlank();
        boolean hasLegacy = u.getAvatarData() != null && !u.getAvatarData().isBlank();
        boolean hasAvatar = hasStored || hasLegacy;
        m.put("hasAvatar", hasAvatar);
        if (hasAvatar) {
            String ver = u.getAvatarSha256() != null && u.getAvatarSha256().length() >= 12
                    ? u.getAvatarSha256().substring(0, 12)
                    : WriteReceiptService.hash(String.valueOf(u.getAvatarData())).substring(0, 12);
            m.put("avatarUrl", "/api/files/avatars/" + u.getId() + "?v=" + ver);
        } else {
            m.put("avatarUrl", null);
        }
        m.put("color", u.getColor());
        return m;
    }

    private Map<String, Object> profileToMap(User u) {
        Map<String, Object> m = userToMap(u);
        m.put("phone", u.getPhone());
        m.put("gender", u.getGender());
        m.put("idNumber", u.getIdNumber());
        m.put("profileComplete", u.isProfileComplete());
        return m;
    }

    private Map<String, Object> adminUserToMap(User u) {
        Map<String, Object> data = profileToMap(u);
        data.put("directReviewerId", u.getDirectReviewerId());
        return data;
    }

    private Map<String, Object> taskToMap(Task t) {
        return taskToMap(t, Map.of(), true);
    }

    private Map<String, Object> calendarTaskToMap(Task t) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", t.getId());
        m.put("title", t.getTitle());
        m.put("priority", t.getPriority().name().toLowerCase());
        m.put("startAt", (t.getStartAt() != null ? t.getStartAt() : t.getDueAt()).toString().substring(0, 16));
        m.put("dueAt", t.getDueAt().toString().substring(0, 16));
        m.put("status", t.getStatus().name().toLowerCase());
        m.put("creator", t.getCreatorId());
        m.put("completedAt", t.getCompletedAt() != null ? t.getCompletedAt().toString() : null);
        m.put("revision", t.getRevision());
        m.put("tagId", t.getTagId());
        m.put("owners", t.getOwners().stream().map(o -> o.getUser().getId()).collect(Collectors.toList()));
        return m;
    }

    private Map<String, Object> taskToMap(Task t, Map<String, String> creatorNames, boolean includeHistory) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", t.getId());
        m.put("title", t.getTitle());
        m.put("detail", t.getDetail());
        m.put("priority", t.getPriority().name().toLowerCase());
        m.put("startAt", (t.getStartAt() != null ? t.getStartAt() : t.getDueAt()).toString().substring(0, 16));
        m.put("dueAt", t.getDueAt().toString().substring(0, 16));
        m.put("status", t.getStatus().name().toLowerCase());
        m.put("creator", t.getCreatorId());
        m.put("createdAt", t.getCreatedAt().toString());
        m.put("completedAt", t.getCompletedAt() != null ? t.getCompletedAt().toString() : null);
        m.put("revision", t.getRevision());
        m.put("tagId", t.getTagId());
        m.put("owners", t.getOwners().stream().map(o -> o.getUser().getId()).collect(Collectors.toList()));
        m.put("ownerNames", t.getOwners().stream().map(o -> o.getUser().getName()).collect(Collectors.toList()));
        m.put("creatorName", creatorNames.getOrDefault(t.getCreatorId(),
                userRepository.findById(t.getCreatorId()).map(User::getName).orElse(t.getCreatorId())));
        if (includeHistory) m.put("history", t.getHistory().stream().map(h -> {
            Map<String, Object> hm = new HashMap<>();
            hm.put("at", h.getAt().toString());
            hm.put("actor", h.getActorId());
            hm.put("text", h.getText());
            return hm;
        }).collect(Collectors.toList()));
        return m;
    }

    private Map<String, String> userNamesOf(Collection<String> ids) {
        Set<String> unique = ids.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (unique.isEmpty()) return Map.of();
        Map<String, String> names = new HashMap<>();
        for (User u : userRepository.findAllById(unique)) names.put(u.getId(), u.getName());
        return names;
    }

    private String requestTitle(ChangeRequest r) {
        if (r == null) return "";
        if (r.getAfterJson() != null) {
            String title = text(fromJson(r.getAfterJson()).get("title"));
            if (!title.isEmpty()) return title;
        }
        if (r.getBeforeJson() != null) {
            String title = text(fromJson(r.getBeforeJson()).get("title"));
            if (!title.isEmpty()) return title;
        }
        if (r.getTaskId() != null) {
            String dbTitle = taskRepository.findById(r.getTaskId()).map(Task::getTitle).orElse("");
            if (!dbTitle.isBlank()) return dbTitle;
        }
        return text(r.getTaskId());
    }

    private Map<String, Object> requestToMap(ChangeRequest r) {
        return requestToMap(r, null);
    }

    private Map<String, Object> requestToMap(ChangeRequest r, Map<String, String> names) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", r.getId());
        m.put("kind", r.getKind().name().toLowerCase());
        m.put("taskId", r.getTaskId());
        m.put("proposer", r.getProposerId());
        m.put("proposerName", names != null ? names.getOrDefault(r.getProposerId(), r.getProposerId())
                : userRepository.findById(r.getProposerId()).map(User::getName).orElse(r.getProposerId()));
        m.put("taskTitle", requestTitle(r));
        m.put("status", r.getStatus().name().toLowerCase());
        m.put("after", r.getAfterJson() != null ? fromJson(r.getAfterJson()) : null);
        m.put("before", r.getBeforeJson() != null ? fromJson(r.getBeforeJson()) : null);
        m.put("expectedRevision", r.getExpectedRevision());
        m.put("proposeReason", r.getProposeReason());
        m.put("reason", r.getReason());
        m.put("reviewer", r.getReviewerId());
        m.put("reviewers", taskService.reviewers(r));
        m.put("reviews", taskService.reviews(r));
        m.put("reviewerName", r.getReviewerId() == null ? null : (names != null
                ? names.getOrDefault(r.getReviewerId(), r.getReviewerId())
                : userRepository.findById(r.getReviewerId()).map(User::getName).orElse(r.getReviewerId())));
        m.put("createdAt", r.getCreatedAt().toString());
        m.put("reviewedAt", r.getReviewedAt() != null ? r.getReviewedAt().toString() : null);
        return m;
    }

    private Map<String, Object> logSummary(WorkLog l) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", l.getId());
        m.put("author", l.getAuthorId());
        m.put("title", l.getTitle());
        m.put("date", l.getDate().toString());
        m.put("updatedAt", l.getUpdatedAt().toString());
        m.put("demo", l.isDemo());
        m.put("taskId", l.getTaskId());
        m.put("tagId", l.getTagId());
        String content = l.getContent();
        m.put("excerpt", content.length() > 160 ? content.substring(0, content.offsetByCodePoints(0, Math.min(160, content.codePointCount(0, content.length())))) + "…" : content);
        return m;
    }

    private Map<String, Object> logToMap(WorkLog l) {
        return logToMap(l, null);
    }

    private Map<String, Object> logToMap(WorkLog l, Map<String, String> names) {
        Map<String, Object> m = new HashMap<>();
        m.put("demo", l.isDemo());
        m.put("id", l.getId());
        m.put("author", l.getAuthorId());
        m.put("authorName", names != null ? names.getOrDefault(l.getAuthorId(), l.getAuthorId())
                : userRepository.findById(l.getAuthorId()).map(User::getName).orElse(l.getAuthorId()));
        m.put("date", l.getDate().toString());
        m.put("title", l.getTitle());
        m.put("content", l.getContent());
        m.put("taskId", l.getTaskId() != null ? l.getTaskId() : "");
        m.put("tagId", l.getTagId());
        m.put("createdAt", l.getCreatedAt().toString());
        m.put("updatedAt", l.getUpdatedAt().toString());
        m.put("versions", l.getVersions() != null ? l.getVersions().stream().map(v -> {
            Map<String, Object> vm = new HashMap<>();
            vm.put("title", v.getTitle());
            vm.put("content", v.getContent());
            vm.put("taskId", v.getTaskId() != null ? v.getTaskId() : "");
            vm.put("tagId", v.getTagId());
            vm.put("at", v.getAt().toString());
            vm.put("actor", v.getActorId());
            return vm;
        }).collect(Collectors.toList()) : List.of());
        return m;
    }

    private Map<String, Object> announcementToMap(Announcement a) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", a.getId());
        m.put("title", a.getTitle());
        m.put("content", a.getContent());
        m.put("category", a.getCategory());
        m.put("date", a.getDate().toString());
        m.put("pinned", a.isPinned());
        return m;
    }

    // ============ 日志评论 ============

    @GetMapping("/logs/{id}/comments")
    public ResponseEntity<?> logComments(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        WorkLog log = workLogRepository.findById(id).orElse(null);
        if (log == null) return ResponseEntity.badRequest().body(Map.of("error", "日志不存在"));
        // 创始人/管理员可看所有人，部门负责人只看本部门，员工只能看自己的
        if (!logService.canViewLog(user, log.getAuthorId()))
            return ResponseEntity.status(403).body(Map.of("error", "无权查看"));
        var rawComments = logCommentRepository.findByLogIdOrderByCreatedAtDesc(id);
        Map<String, String> commentAuthors = userNamesOf(rawComments.stream().map(com.pandora.server.model.LogComment::getAuthorId).toList());
        List<Map<String, Object>> comments = rawComments.stream().map(c -> {
            Map<String, Object> cm = new HashMap<>();
            cm.put("id", c.getId());
            cm.put("authorId", c.getAuthorId());
            cm.put("authorName", commentAuthors.getOrDefault(c.getAuthorId(), c.getAuthorId()));
            cm.put("content", c.getContent());
            cm.put("createdAt", c.getCreatedAt());
            return cm;
        }).collect(Collectors.toList());
        return ResponseEntity.ok(comments);
    }

    @PostMapping("/logs/{id}/comments")
    public ResponseEntity<?> addLogComment(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                            @RequestBody Map<String, String> body,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        WorkLog log = workLogRepository.findById(id).orElse(null);
        if (log == null) return ResponseEntity.badRequest().body(Map.of("error", "日志不存在"));
        // 创始人/管理员可评论所有人，部门负责人可评论本部门，团队长可评论本部门员工
        if (!logService.canViewLog(user, log.getAuthorId()))
            return ResponseEntity.status(403).body(Map.of("error", "只能评论权限范围内的日志"));
        // 任何人都不能评论自己的日志
        if (log.getAuthorId().equals(user.getId()))
            return ResponseEntity.status(403).body(Map.of("error", "不能评论自己的日志"));
        try {
            String content = body.get("content");
            if (content == null || content.trim().isEmpty()) throw new IllegalArgumentException("评论内容不能为空");
            if (content.trim().length() > 1000) throw new IllegalArgumentException("评论不能超过 1000 字");
            String trimmed = content.trim();
            return ResponseEntity.ok(writeReceipts.execute(user.getId(), "log-comment:" + id, key, body, () -> {
                com.pandora.server.model.LogComment c = new com.pandora.server.model.LogComment();
                c.setId("lcomment-" + UUID.randomUUID());
                c.setLogId(id);
                c.setAuthorId(user.getId());
                c.setContent(trimmed);
                logCommentRepository.save(c);
                audit(user, "评价日志", log.getTitle() + " · " + log.getDate(), trimmed);
                return Map.of("ok", true, "id", c.getId());
            }));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // ============ Tags ============

    @GetMapping("/tags")
    public ResponseEntity<?> tags() {
        return ResponseEntity.ok(tagRepository.findAll().stream().map(this::tagToMap).collect(Collectors.toList()));
    }

    /** 管理端标签列表：附带每个标签被多少任务使用。 */
    @GetMapping("/admin/tags")
    public ResponseEntity<?> adminTags(@AuthenticationPrincipal UserDetails ud) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "只有系统管理员或创始人可以维护标签"));
        return ResponseEntity.ok(tagRepository.findAll().stream().map(this::adminTagToMap).collect(Collectors.toList()));
    }

    @PostMapping("/admin/tags")
    public ResponseEntity<?> adminCreateTag(@AuthenticationPrincipal UserDetails ud,
                                             @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "只有系统管理员或创始人可以新建标签"));
        try {
            String name = body.get("name");
            String color = body.get("color");
            String description = body.get("description");
            if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("标签名称不能为空");
            if (name.length() > 40) throw new IllegalArgumentException("标签名称不能超过 40 字");
            if (color == null || !color.trim().matches("^#[0-9a-fA-F]{6}$")) throw new IllegalArgumentException("请选择有效的标签颜色");
            String id = body.get("id");
            if (id == null || id.trim().isEmpty()) {
                id = "tag-" + UUID.randomUUID().toString().replace("-", "");
            }
            if (tagRepository.existsById(id)) throw new IllegalArgumentException("标签 ID 已存在");
            Tag tag = new Tag();
            tag.setId(id);
            tag.setName(name.trim());
            tag.setColor(color.trim().toLowerCase());
            tag.setUrgency(body.get("urgency") == null ? "NORMAL" : body.get("urgency").trim().toUpperCase());
            tag.setDescription(description != null ? description.trim() : "");
            Tag saved = tagRepository.save(tag);
            audit(user, "新建任务标签", saved.getName(), saved.getColor() + " · " + (saved.getDescription() == null ? "" : saved.getDescription()));
            return ResponseEntity.ok(adminTagToMap(saved));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @PutMapping("/admin/tags/{id}")
    public ResponseEntity<?> adminUpdateTag(@AuthenticationPrincipal UserDetails ud, @PathVariable String id,
                                             @RequestBody Map<String, String> body) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "只有系统管理员或创始人可以编辑标签"));
        try {
            Tag tag = tagRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("标签不存在"));
            String name = body.get("name");
            String color = body.get("color");
            String description = body.get("description");
            if (color != null && !color.trim().isEmpty()) {
                if (!color.trim().matches("^#[0-9a-fA-F]{6}$")) throw new IllegalArgumentException("请选择有效的标签颜色");
                tag.setColor(color.trim().toLowerCase());
            }
            if (name != null && !name.trim().isEmpty()) {
                if (name.length() > 40) throw new IllegalArgumentException("标签名称不能超过 40 字");
                tag.setName(name.trim());
            }
            if (description != null) tag.setDescription(description.trim());
            Tag saved = tagRepository.save(tag);
            audit(user, "编辑任务标签", saved.getName(), saved.getColor() + " · " + (saved.getDescription() == null ? "" : saved.getDescription()));
            return ResponseEntity.ok(adminTagToMap(saved));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/admin/tags/{id}")
    @Transactional
    public ResponseEntity<?> adminDeleteTag(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        if (ud == null) return ResponseEntity.status(401).body(Map.of("error", "未登录"));
        User user = userRepository.findById(ud.getUsername()).orElseThrow();
        if (!user.isGlobal()) return ResponseEntity.status(403).body(Map.of("error", "只有系统管理员或创始人可以删除标签"));
        Tag tag = tagRepository.findForUpdate(id).orElse(null);
        if (tag == null) return ResponseEntity.badRequest().body(Map.of("error", "标签不存在"));
        int cleared = taskRepository.clearTag(id);
        tagRepository.deleteById(id);
        audit(user, "删除任务标签", tag.getName(), cleared > 0 ? "已解除 " + cleared + " 个任务的标签" : "该标签未被任务使用");
        return ResponseEntity.ok(Map.of("ok", true, "cleared", cleared));
    }

    private Map<String, Object> adminTagToMap(Tag t) {
        Map<String, Object> m = new HashMap<>(tagToMap(t));
        m.put("usage", taskRepository.countByTagId(t.getId()));
        return m;
    }

    private Map<String, Object> tagToMap(Tag t) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", t.getId());
        m.put("name", t.getName());
        m.put("color", t.getColor());
        m.put("description", t.getDescription());
        m.put("createdAt", t.getCreatedAt());
        return m;
    }

    private Map<String, Object> fromJson(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
