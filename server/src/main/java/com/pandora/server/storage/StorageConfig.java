package com.pandora.server.storage;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

@Configuration
@EnableConfigurationProperties(StorageProperties.class)
public class StorageConfig {
    @Bean
    public FileStorageService fileStorageService(StorageProperties props) throws IOException {
        String provider = props.getProvider() == null ? "local" : props.getProvider().trim().toLowerCase(Locale.ROOT);
        if ("s3".equals(provider)) {
            return new S3FileStorageService(props.getS3());
        }
        return new LocalFileStorageService(Path.of(props.getLocalDir()));
    }
}
