package com.pandora.server.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/** 基于本地持久化目录的零依赖文件存储实现，强制校验存储键防止路径穿越。 */
public class LocalFileStorageService implements FileStorageService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final Path root;

    public LocalFileStorageService(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
    }

    @Override
    public StoredObject put(String category, String originalName, String contentType, InputStream in, long size) throws IOException {
        String safeCategory = sanitizeCategory(category);
        String ext = safeExtension(originalName);
        LocalDate now = LocalDate.now(ZONE);
        String storageKey = String.format("%s/%04d/%02d/%s%s",
                safeCategory, now.getYear(), now.getMonthValue(), UUID.randomUUID().toString().replace("-", ""), ext);
        Path target = resolveSafe(storageKey);
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
        try {
            MessageDigest digest = sha256();
            long written = 0;
            try (DigestInputStream dis = new DigestInputStream(in, digest);
                 OutputStream out = Files.newOutputStream(temp)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = dis.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                }
            }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            String hash = HexFormat.of().formatHex(digest.digest());
            return new StoredObject(storageKey, hash, written, contentType == null ? "application/octet-stream" : contentType);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    @Override
    public InputStream openStream(String storageKey) throws IOException {
        Path target = resolveSafe(storageKey);
        if (!Files.isRegularFile(target)) {
            throw new IOException("存储对象不存在");
        }
        return Files.newInputStream(target);
    }

    @Override
    public void delete(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) return;
        try {
            Path target = resolveSafe(storageKey);
            Files.deleteIfExists(target);
        } catch (IOException | IllegalArgumentException ignored) {
        }
    }

    Path resolveSafe(String storageKey) {
        if (storageKey == null || storageKey.isBlank() || storageKey.contains("..") || storageKey.startsWith("/") || storageKey.startsWith("\\")) {
            throw new IllegalArgumentException("非法的存储路径键");
        }
        Path resolved = root.resolve(storageKey).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IllegalArgumentException("非法的存储路径键");
        }
        return resolved;
    }

    private static String sanitizeCategory(String category) {
        String clean = category == null ? "files" : category.replaceAll("[^a-zA-Z0-9_-]", "");
        return clean.isEmpty() ? "files" : clean.toLowerCase(Locale.ROOT);
    }

    private static String safeExtension(String originalName) {
        if (originalName == null) return "";
        int dot = originalName.lastIndexOf('.');
        if (dot < 0 || dot == originalName.length() - 1) return "";
        String ext = originalName.substring(dot).toLowerCase(Locale.ROOT).replaceAll("[^.a-z0-9]", "");
        return ext.length() > 10 ? "" : ext;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
