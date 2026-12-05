package com.pandora.server.crm;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

public final class CrmAppRequestFilter extends OncePerRequestFilter {
    static final int MAX_BODY = 20 * 1024 * 1024;
    private static final Set<String> SESSION_PATHS = Set.of("/api/app/crm/session/challenge",
            "/api/app/crm/session/enroll", "/api/app/crm/session/revoke");
    private final CrmAppSessions sessions;
    private final ObjectMapper json;

    public CrmAppRequestFilter(CrmAppSessions sessions, ObjectMapper json) {
        this.sessions = sessions;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        return "OPTIONS".equals(request.getMethod()) || !path.startsWith("/api/app/crm/") || SESSION_PATHS.contains(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Cache-Control", "no-store");
        String session = request.getHeader("X-Pandora-App-Session");
        var proof = sessions.requestKey(request.getHeader("Authorization"), session);
        String nonce = request.getHeader("X-Pandora-App-Nonce");
        String sign = request.getHeader("X-Pandora-App-Signature");
        String writeKey = request.getHeader("X-Pandora-Write-Key");
        if (proof == null || !sessions.freshNonce(nonce) || sign == null || sign.length() > 150 ||
                (writeKey != null && !writeKey.matches("[a-f0-9]{32}")) || request.getQueryString() != null ||
                !request.getContextPath().isEmpty()) {
            fail(response, 403, "App 授权已失效，请重新打开客户与业务");
            return;
        }
        int limit = "/api/app/crm/store/import".equals(path(request)) ? MAX_BODY : 64 * 1024;
        if (request.getContentLengthLong() > limit) {
            fail(response, 413, "提交内容超过大小限制");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(limit + 1);
        if (body.length > limit) {
            fail(response, 413, "提交内容超过大小限制");
            return;
        }
        String message = String.join("\n", "PANDORA-CRM", session, nonce, request.getMethod(),
                request.getRequestURI(), digest(body), writeKey == null ? "" : writeKey);
        if (!CrmAppSessions.verify(proof.publicKey(), message, sign) || !sessions.consume(session, proof, nonce)) {
            fail(response, 403, "App 请求验证失败，请重新打开客户与业务");
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    static String digest(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void fail(HttpServletResponse response, int code, String error) throws IOException {
        response.setStatus(code);
        response.setContentType("application/json;charset=UTF-8");
        json.writeValue(response.getOutputStream(), Map.of("error", error, "code", code == 403 ? "APP_AUTH" : "BODY_LIMIT"));
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        BufferedRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override public ServletInputStream getInputStream() {
            var data = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return data.read(); }
                @Override public int read(byte[] dest, int off, int len) { return data.read(dest, off, len); }
                @Override public boolean isFinished() { return data.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
            };
        }

        @Override public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
