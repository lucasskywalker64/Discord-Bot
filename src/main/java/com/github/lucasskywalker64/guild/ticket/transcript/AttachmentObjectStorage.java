package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Duration;

public interface AttachmentObjectStorage {

    boolean isEnabled();

    default boolean isEnabledOrThrow() {
        return isEnabled();
    }

    @Nullable String configuredEndpointOrigin();

    default void uploadFile(String objectKey, Path file, long contentLength, String contentType) {
        uploadFile(objectKey, file, contentLength, contentType, Duration.ofSeconds(30));
    }

    void uploadFile(String objectKey, Path file, long contentLength, String contentType, Duration timeout);

    String presignDownload(String objectKey, String originalFileName, Duration duration);

    final class StorageUnavailableException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StorageUnavailableException(String message) {
            super(message);
        }

        public StorageUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
