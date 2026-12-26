package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record TicketAttachmentRecord(
        UUID ticketId,
        String attachmentId,
        @Nullable String messageId,
        String originalFileName,
        @Nullable String contentType,
        long advertisedSize,
        @Nullable Long storedSize,
        TicketAttachmentStatus status,
        @Nullable String objectKey,
        @Nullable String failureReason,
        Instant recordedAt
) {
    public TicketAttachmentRecord {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(attachmentId, "attachmentId");
        if (attachmentId.isBlank()) {
            throw new IllegalArgumentException("attachmentId must not be blank");
        }
        originalFileName = (originalFileName == null || originalFileName.isBlank()) ? "attachment" : originalFileName;
        if (advertisedSize < 0) {
            throw new IllegalArgumentException("advertisedSize must be >= 0");
        }
        if (storedSize != null && storedSize < 0) {
            throw new IllegalArgumentException("storedSize must be >= 0");
        }
        Objects.requireNonNull(status, "status");
        if (status == TicketAttachmentStatus.ARCHIVED) {
            if (objectKey == null || objectKey.isBlank()) {
                throw new IllegalArgumentException("ARCHIVED attachment requires a non-blank objectKey");
            }
        } else if (objectKey != null) {
            throw new IllegalArgumentException("Non-ARCHIVED attachment must not have an objectKey");
        }
        Objects.requireNonNull(recordedAt, "recordedAt");
    }
}
