package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record TicketRecord(
        UUID id,
        String guildId,
        int ticketNumber,
        String openerId,
        @Nullable String channelId,
        TicketStatus status,
        UUID correlationId,
        @Nullable Instant inFlightUntil,
        Instant createdAt,
        @Nullable Instant firstReplyDeadlineAt,
        @Nullable Instant openedAt,
        @Nullable Instant closedAt,
        @Nullable String claimerId,
        @Nullable Instant claimedAt,
        @Nullable String closerId,
        @Nullable String closeReason,
        @Nullable TicketStatus closePriorStatus,
        @Nullable Instant closeCutoffAt,
        boolean closeTranscriptRetained,
        boolean closeAttachmentsAttempted,
        boolean closeLogAttempted,
        boolean closeDmAttempted,
        @Nullable Instant closeChannelDeletedAt,
        boolean autoClosePaused
) {
    public TicketRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(openerId, "openerId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(correlationId, "correlationId");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    public boolean isActive() {
        return status == TicketStatus.PENDING || status == TicketStatus.OPEN;
    }
}
