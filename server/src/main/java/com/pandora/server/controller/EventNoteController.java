package com.pandora.server.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/events/{id}/my-note")
public class EventNoteController {
    private final JdbcClient db;

    public EventNoteController(JdbcClient db) { this.db = db; }

    public record Note(@NotNull @Size(max=1000) String content) {}

    private void checkEvent(String id, boolean lock) {
        db.sql("SELECT id FROM highlights WHERE id=? AND enabled=TRUE AND kind='company'" + (lock ? " FOR UPDATE" : ""))
                .param(id).query(String.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping
    public Note get(@PathVariable String id, @AuthenticationPrincipal UserDetails user) {
        checkEvent(id,false);
        return new Note(db.sql("SELECT content FROM private_event_notes WHERE event_id=? AND user_id=?")
                .params(id,user.getUsername()).query(String.class).optional().orElse(""));
    }

    @PutMapping
    @Transactional
    public Note save(@PathVariable String id, @AuthenticationPrincipal UserDetails user, @Valid @RequestBody Note note) {
        checkEvent(id,true);
        db.sql("DELETE FROM private_event_notes WHERE event_id=? AND user_id=?").params(id,user.getUsername()).update();
        String content = note.content().strip();
        if (!content.isEmpty()) db.sql("INSERT INTO private_event_notes(event_id,user_id,content) VALUES (?,?,?)")
                .params(id,user.getUsername(),content).update();
        return new Note(content);
    }
}
