package com.pandora.server.storage;

import java.io.IOException;
import java.io.InputStream;

/** 可插拔文件存储抽象，支持本地持久化目录与 S3/OSS 兼容对象存储。 */
public interface FileStorageService {
    record StoredObject(String storageKey, String sha256, long size, String contentType) {}

    StoredObject put(String category, String originalName, String contentType, InputStream in, long size) throws IOException;

    InputStream openStream(String storageKey) throws IOException;

    void delete(String storageKey);
}
