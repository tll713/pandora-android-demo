package com.pandora.server.model;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "revoked_sessions")
public class RevokedSession {
    @Id
    @Column(name = "session_id", length = 36)
    private String sessionId;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
}
