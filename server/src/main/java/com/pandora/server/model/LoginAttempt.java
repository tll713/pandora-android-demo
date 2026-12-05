package com.pandora.server.model;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "login_attempts")
public class LoginAttempt {
    @Id
    @Column(name = "attempt_key", length = 64)
    private String attemptKey;
    @Column(nullable = false)
    private int failures;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
}
