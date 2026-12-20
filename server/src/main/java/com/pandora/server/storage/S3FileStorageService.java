package com.pandora.server.storage;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** 基于标准 JDK HttpClient 与 AWS SigV4 签名的 S3/阿里云 OSS 兼容对象存储实现。 */
public class S3FileStorageService implements FileStorageService {
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final DateTimeFormatter DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final StorageProperties.S3 config;
    private final HttpClient http;

    public S3FileStorageService(StorageProperties.S3 config) {
        this(config, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    S3FileStorageService(StorageProperties.S3 config, HttpClient http) {
        if (config.getEndpoint().isBlank() || config.getBucket().isBlank()
                || config.getAccessKey().isBlank() || config.getSecretKey().isBlank()) {
            throw new IllegalStateException("启用 s3 对象存储时必须配置 endpoint、bucket、accessKey 与 secretKey");
        }
        this.config = config;
        this.http = http;
    }

    @Override
    public StoredObject put(String category, String originalName, String contentType, InputStream in, long size) throws IOException {
        byte[] bytes = in.readAllBytes();
        String hash = sha256Hex(bytes);
        String safeCategory = (category == null ? "files" : category.replaceAll("[^a-zA-Z0-9_-]", "")).toLowerCase(Locale.ROOT);
        if (safeCategory.isEmpty()) safeCategory = "files";
        LocalDate now = LocalDate.now(ZoneOffset.UTC);
        String storageKey = String.format("%s/%04d/%02d/%s%s",
                safeCategory, now.getYear(), now.getMonthValue(), UUID.randomUUID().toString().replace("-", ""), safeExtension(originalName));
        String mime = (contentType == null || contentType.isBlank()) ? "application/octet-stream" : contentType;
        HttpRequest req = signedRequest("PUT", storageKey, hash, Map.of("Content-Type", mime),
                HttpRequest.BodyPublishers.ofByteArray(bytes), ZonedDateTime.now(ZoneOffset.UTC));
        HttpResponse<byte[]> resp = send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("对象存储上传失败，状态码：" + resp.statusCode());
        }
        return new StoredObject(storageKey, hash, bytes.length, mime);
    }

    @Override
    public InputStream openStream(String storageKey) throws IOException {
        validateKey(storageKey);
        HttpRequest req = signedRequest("GET", storageKey, sha256Hex(new byte[0]), Map.of(),
                HttpRequest.BodyPublishers.noBody(), ZonedDateTime.now(ZoneOffset.UTC));
        HttpResponse<InputStream> resp = send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            resp.body().close();
            throw new IOException("对象存储读取失败，状态码：" + resp.statusCode());
        }
        return resp.body();
    }

    @Override
    public void delete(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) return;
        try {
            validateKey(storageKey);
            HttpRequest req = signedRequest("DELETE", storageKey, sha256Hex(new byte[0]), Map.of(),
                    HttpRequest.BodyPublishers.noBody(), ZonedDateTime.now(ZoneOffset.UTC));
            send(req, HttpResponse.BodyHandlers.discarding());
        } catch (IOException | IllegalArgumentException ignored) {
        }
    }

    HttpRequest signedRequest(String method, String storageKey, String payloadSha256,
                              Map<String, String> extraHeaders, HttpRequest.BodyPublisher body, ZonedDateTime now) {
        validateKey(storageKey);
        URI base = URI.create(config.getEndpoint().strip());
        String host = base.getAuthority();
        String basePath = base.getPath() == null ? "" : base.getPath().replaceAll("/+$", "");
        String encodedKey = encodePath(storageKey);
        String canonicalUri;
        URI targetUri;
        if (config.isPathStyle()) {
            canonicalUri = basePath + "/" + encodeSegment(config.getBucket()) + "/" + encodedKey;
            targetUri = URI.create(base.getScheme() + "://" + host + canonicalUri);
        } else {
            host = config.getBucket() + "." + host;
            canonicalUri = basePath + "/" + encodedKey;
            targetUri = URI.create(base.getScheme() + "://" + host + canonicalUri);
        }

        String amzDate = AMZ_DATE.format(now);
        String dateStamp = DATE_STAMP.format(now);
        String region = config.getRegion() == null || config.getRegion().isBlank() ? "us-east-1" : config.getRegion();

        TreeMap<String, String> canonicalHeaders = new TreeMap<>();
        canonicalHeaders.put("host", host.toLowerCase(Locale.ROOT));
        canonicalHeaders.put("x-amz-content-sha256", payloadSha256);
        canonicalHeaders.put("x-amz-date", amzDate);
        for (var e : extraHeaders.entrySet()) {
            canonicalHeaders.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().trim());
        }

        StringBuilder headersStr = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        for (var e : canonicalHeaders.entrySet()) {
            headersStr.append(e.getKey()).append(':').append(e.getValue()).append('\n');
            if (!signedHeaders.isEmpty()) signedHeaders.append(';');
            signedHeaders.append(e.getKey());
        }
        String canonicalRequest = method + "\n" + canonicalUri + "\n\n"
                + headersStr + "\n" + signedHeaders + "\n" + payloadSha256;

        String scope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
        byte[] signingKey = signatureKey(config.getSecretKey(), dateStamp, region, "s3");
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + config.getAccessKey() + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        HttpRequest.Builder builder = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofSeconds(30))
                .header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", payloadSha256)
                .header("Authorization", authorization)
                .method(method, body);
        extraHeaders.forEach(builder::header);
        return builder.build();
    }

    private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http.send(req, handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("对象存储请求被中断", e);
        }
    }

    private static void validateKey(String storageKey) {
        if (storageKey == null || storageKey.isBlank() || storageKey.contains("..") || storageKey.startsWith("/")) {
            throw new IllegalArgumentException("非法的对象存储键");
        }
    }

    private static String encodePath(String key) {
        String[] parts = key.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(encodeSegment(parts[i]));
        }
        return sb.toString();
    }

    private static String encodeSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    private static String safeExtension(String originalName) {
        if (originalName == null) return "";
        int dot = originalName.lastIndexOf('.');
        if (dot < 0 || dot == originalName.length() - 1) return "";
        String ext = originalName.substring(dot).toLowerCase(Locale.ROOT).replaceAll("[^.a-z0-9]", "");
        return ext.length() > 10 ? "" : ext;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmacSha256(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] signatureKey(String secret, String dateStamp, String region, String service) {
        byte[] kDate = hmacSha256(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }
}
