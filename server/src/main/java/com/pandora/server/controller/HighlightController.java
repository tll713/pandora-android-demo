package com.pandora.server.controller;

import com.pandora.server.model.Highlight;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.HighlightService;
import com.pandora.server.service.OperationLogService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

// /api/admin/** is restricted to administrators and founders by SecurityConfig.
@RestController
@RequestMapping("/api/admin/highlights")
public class HighlightController {
    private final HighlightService service;
    private final OperationLogService operationLogService;
    private final UserRepository users;

    public HighlightController(HighlightService service, OperationLogService operationLogService, UserRepository users) {
        this.service = service;
        this.operationLogService = operationLogService;
        this.users = users;
    }

    @GetMapping public Object list() { return service.getAll(); }

    @PostMapping
    public Object create(@AuthenticationPrincipal UserDetails ud, @RequestBody HighlightService.Input input) {
        Highlight saved = service.save(null, input);
        audit(ud, "新增十大内容", saved.getTitle(), saved.getKind() + " · 第 " + saved.getPosition() + " 项");
        return saved;
    }

    @PutMapping("/{id}")
    public Object update(@AuthenticationPrincipal UserDetails ud, @PathVariable String id, @RequestBody HighlightService.Input input) {
        Highlight saved = service.save(id, input);
        audit(ud, "编辑十大内容", saved.getTitle(), saved.getKind() + " · 第 " + saved.getPosition() + " 项"
                + (saved.isEnabled() ? " · 已发布" : " · 已停用"));
        return saved;
    }

    @DeleteMapping("/{id}")
    public Object delete(@AuthenticationPrincipal UserDetails ud, @PathVariable String id) {
        service.delete(id);
        audit(ud, "删除十大内容", id, "删除首页十大内容项");
        return Map.of("ok", true);
    }

    private void audit(UserDetails ud, String action, String target, String summary) {
        if (ud == null) return;
        try {
            String name = users.findById(ud.getUsername()).map(com.pandora.server.model.User::getName).orElse(ud.getUsername());
            operationLogService.record(ud.getUsername(), name, action, target, summary);
        } catch (RuntimeException ignored) { }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> invalid(IllegalArgumentException error) { return ResponseEntity.badRequest().body(Map.of("error", error.getMessage())); }
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict() { return ResponseEntity.badRequest().body(Map.of("error", "该展示位置已被占用，请刷新后选择其他位置")); }
}
