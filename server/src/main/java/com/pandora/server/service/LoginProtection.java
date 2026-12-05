package com.pandora.server.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Supplier;

@Service
public class LoginProtection {
    private final JdbcClient db;
    private final TransactionTemplate transactions;
    private final int limit;
    private final int window;

    public LoginProtection(JdbcClient db, TransactionTemplate transactions,
                           @Value("${pandora.login.max-failures:8}") int limit,
                           @Value("${pandora.login.window-seconds:300}") int window) {
        if (limit < 1 || window < 1) throw new IllegalArgumentException("登录限速配置无效");
        this.db = db;
        this.transactions = transactions;
        this.limit = limit;
        this.window = window;
    }

    public AuthService.LoginResult verify(String source, String identifier, Supplier<AuthService.LoginResult> login) {
        String normalized = AuthService.normalizeIdentifier(identifier).toLowerCase(Locale.ROOT);
        String key = WriteReceiptService.hash(source + "\n" + normalized);
        var result = transactions.execute(status -> {
            Instant now = Instant.now();
            Timestamp expires = Timestamp.from(now.plusSeconds(window));
            db.sql("""
                    INSERT INTO login_attempts (attempt_key, failures, expires_at) VALUES (?, 0, ?)
                    ON DUPLICATE KEY UPDATE attempt_key=attempt_key
                    """).params(key, expires).update();
            var attempt = db.sql("SELECT failures, expires_at FROM login_attempts WHERE attempt_key=? FOR UPDATE")
                    .param(key).query((rs, row) -> new Attempt(rs.getInt(1), rs.getTimestamp(2).toInstant())).single();
            boolean active = now.isBefore(attempt.expires());
            int failures = active ? attempt.failures() : 0;
            if (failures >= limit) {
                return new Decision(null, null, Math.max(1, Duration.between(now, attempt.expires()).toSeconds() + 1));
            }
            try {
                var signedIn = login.get();
                db.sql("DELETE FROM login_attempts WHERE attempt_key=?").param(key).update();
                return new Decision(signedIn, null, 0);
            } catch (IllegalArgumentException error) {
                db.sql("UPDATE login_attempts SET failures=?, expires_at=? WHERE attempt_key=?")
                        .params(failures + 1, active ? Timestamp.from(attempt.expires()) : expires, key).update();
                return new Decision(null, error, 0);
            }
        });
        if (result.retryAfter() > 0) throw new RateLimited(result.retryAfter());
        if (result.error() != null) throw result.error();
        return result.login();
    }

    @Scheduled(fixedDelay = 3600000)
    void removeExpired() {
        Timestamp now = Timestamp.from(Instant.now());
        db.sql("DELETE FROM login_attempts WHERE expires_at <= ?").param(now).update();
        db.sql("DELETE FROM revoked_sessions WHERE expires_at <= ?").param(now).update();
    }

    private record Attempt(int failures, Instant expires) {}
    private record Decision(AuthService.LoginResult login, IllegalArgumentException error, long retryAfter) {}
    public static class RateLimited extends RuntimeException {
        private final long retryAfter;
        RateLimited(long retryAfter) { this.retryAfter = retryAfter; }
        public long retryAfter() { return retryAfter; }
    }
}
