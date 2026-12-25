package com.pandora.server.service;

import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AuthService {

    public record LoginResult(String token, String logoutToken, User user) {}

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final SecretKey secretKey;
    private final long expiration;
    private JdbcClient sessions;

    @Autowired
    void configureSessions(JdbcClient sessions) { this.sessions = sessions; }

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
                       @Value("${jwt.secret}") String secret,
                       @Value("${jwt.expiration}") long expiration) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalStateException("请设置至少 32 字节的随机 PANDORA_JWT_SECRET");
        this.secretKey = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        this.expiration = expiration;
    }

    public String authenticate(String identifier, String rawPassword) {
        return login(identifier, rawPassword).token();
    }

    public LoginResult login(String identifier, String rawPassword) {
        if (identifier == null || identifier.isBlank() || rawPassword == null)
            throw new IllegalArgumentException("手机号/姓名或密码错误");
        String value = normalizeIdentifier(identifier);
        List<User> candidates;
        if (isPhone(identifier.trim())) {
            candidates = userRepository.findByPhone(value);
        } else {
            candidates = userRepository.findByName(value);
        }
        User matched = null;
        for (User candidate : candidates) {
            if (candidate.isOrganizationMember() && passwordEncoder.matches(rawPassword, candidate.getPasswordHash())) {
                if (matched != null) throw new IllegalArgumentException("手机号/姓名或密码错误");
                matched = candidate;
            }
        }
        if (matched == null) throw new IllegalArgumentException("手机号/姓名或密码错误");
        String session = UUID.randomUUID().toString();
        Date expiry = new Date(System.currentTimeMillis() + expiration);
        String logoutToken = Jwts.builder().id(session).claim("purpose", "logout").expiration(expiry)
                .signWith(secretKey, Jwts.SIG.HS256).compact();
        return new LoginResult(generateToken(matched, session, expiry), logoutToken, matched);
    }

    static String normalizeIdentifier(String identifier) {
        String value = identifier.trim();
        return isPhone(value) ? value.replaceAll("[\\s()-]", "") : value;
    }

    private static boolean isPhone(String value) {
        return value.matches("^\\+?[0-9\\s()-]{7,24}$");
    }

    private String generateToken(User user, String session, Date expiry) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("role", user.getRole().name());
        claims.put("name", user.getName());
        claims.put("dept", user.getDepartment());
        claims.put("credentials", credentialStamp(user));
        Date now = new Date();
        return Jwts.builder()
                .id(session)
                .subject(user.getId())
                .claims(claims)
                .issuedAt(now)
                .expiration(expiry)
                .signWith(secretKey, Jwts.SIG.HS256)
                .compact();
    }

    public String validateToken(String token) {
        try {
            var claims = Jwts.parser().verifyWith(secretKey).build()
                    .parseSignedClaims(token).getPayload();
            if (claims.get("purpose") != null) return null;
            if (claims.getId() != null && sessions != null && sessions.sql("SELECT COUNT(*) FROM revoked_sessions WHERE session_id=?")
                    .param(claims.getId()).query(Long.class).single() != 0) return null;
            User user = userRepository.findById(claims.getSubject()).orElse(null);
            return user != null && user.isOrganizationMember() && credentialStamp(user).equals(claims.get("credentials", String.class))
                    ? user.getId() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public String extractSessionId(String token) {
        if (token == null || token.isBlank()) return null;
        try {
            var claims = Jwts.parser().verifyWith(secretKey).build()
                    .parseSignedClaims(token).getPayload();
            if (claims.get("purpose") != null) return null;
            return claims.getId();
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isSessionRevoked(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessions == null) return false;
        return sessions.sql("SELECT COUNT(*) FROM revoked_sessions WHERE session_id=?")
                .param(sessionId).query(Long.class).single() != 0;
    }

    public String revoke(String logoutToken) {
        io.jsonwebtoken.Claims claims;
        try {
            claims = Jwts.parser().verifyWith(secretKey).build().parseSignedClaims(logoutToken).getPayload();
        } catch (io.jsonwebtoken.ExpiredJwtException expired) {
            return null;
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("退出凭据无效");
        }
        if (!"logout".equals(claims.get("purpose")) || claims.getId() == null)
            throw new IllegalArgumentException("退出凭据无效");
        sessions.sql("""
                INSERT INTO revoked_sessions (session_id, expires_at) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE session_id=session_id
                """).params(claims.getId(), new java.sql.Timestamp(claims.getExpiration().getTime())).update();
        return claims.getId();
    }

    private String credentialStamp(User user) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((user.getPasswordHash() + ":" + user.getAuthVersion()).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
