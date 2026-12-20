package com.pandora.server.controller;

import com.pandora.server.model.User;
import com.pandora.server.repository.UserRepository;
import com.pandora.server.service.WriteReceiptService;
import com.pandora.server.storage.FileStorageService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/files")
public class FileController {
    private final UserRepository userRepository;
    private final FileStorageService storage;

    public FileController(UserRepository userRepository, FileStorageService storage) {
        this.userRepository = userRepository;
        this.storage = storage;
    }

    @GetMapping("/avatars/{userId}")
    public ResponseEntity<StreamingResponseBody> avatar(@AuthenticationPrincipal UserDetails ud,
                                                        @PathVariable String userId,
                                                        @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        if (ud == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        User target = userRepository.findById(userId).orElse(null);
        if (target == null) {
            return ResponseEntity.notFound().build();
        }
        if (target.getAvatarStorageKey() != null && !target.getAvatarStorageKey().isBlank()) {
            String etag = target.getAvatarSha256() != null ? "\"" + target.getAvatarSha256() + "\"" : null;
            if (etag != null && etag.equals(ifNoneMatch)) {
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                        .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate())
                        .eTag(etag)
                        .build();
            }
            MediaType mediaType = MediaType.IMAGE_JPEG;
            if (target.getAvatarMime() != null && !target.getAvatarMime().isBlank()) {
                try { mediaType = MediaType.parseMediaType(target.getAvatarMime()); } catch (Exception ignored) { }
            }
            String key = target.getAvatarStorageKey();
            var builder = ResponseEntity.ok()
                    .contentType(mediaType)
                    .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate());
            if (etag != null) builder.eTag(etag);
            return builder.body(out -> {
                try (InputStream in = storage.openStream(key)) {
                    in.transferTo(out);
                }
            });
        }
        // 兼容历史仅存储在 users.avatar_data 中的 Base64 头像
        String legacy = target.getAvatarData();
        if (legacy != null && legacy.startsWith("data:image/jpeg;base64,")) {
            byte[] bytes = Base64.getDecoder().decode(legacy.substring("data:image/jpeg;base64,".length()));
            String etag = "\"" + WriteReceiptService.hash(legacy) + "\"";
            if (etag.equals(ifNoneMatch)) {
                return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                        .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate())
                        .eTag(etag)
                        .build();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePrivate())
                    .eTag(etag)
                    .body(out -> out.write(bytes));
        }
        return ResponseEntity.notFound().build();
    }
}
