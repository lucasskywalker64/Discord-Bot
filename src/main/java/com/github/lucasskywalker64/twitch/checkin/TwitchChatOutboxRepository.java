package com.github.lucasskywalker64.twitch.checkin;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public class TwitchChatOutboxRepository {

    public static final String STATE_PENDING = "PENDING";
    public static final String STATE_SENT = "SENT";
    public static final String STATE_CANCELLED = "CANCELLED";
    public static final String STATE_EXPIRED = "EXPIRED";
    public static final String STATE_FAILED = "FAILED";

    private final JdbcTemplate db;

    public TwitchChatOutboxRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean enqueue(String redemptionId,
                           UUID accountId,
                           UUID streamerBindingId,
                           UUID chatAssignmentId,
                           String broadcasterUserId,
                           String message,
                           Instant now,
                           Instant expiresAt) {
        Timestamp ts = Timestamp.from(now);
        String bounded = message.length() <= CheckInConstants.MAX_CHAT_MESSAGE_LENGTH
                ? message
                : message.substring(0, CheckInConstants.MAX_CHAT_MESSAGE_LENGTH);
        int inserted = db.update("""
                INSERT INTO twitch_chat_outbox (
                    id, redemption_id, account_id, streamer_binding_id, chat_assignment_id,
                    broadcaster_user_id, message, state, attempts, next_attempt_at,
                    expires_at, lease_until, last_error, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, NULL, NULL, ?, ?)
                ON CONFLICT (redemption_id) DO NOTHING
                """,
                UUID.randomUUID(),
                redemptionId,
                accountId,
                streamerBindingId,
                chatAssignmentId,
                broadcasterUserId,
                bounded,
                ts,
                Timestamp.from(expiresAt),
                ts,
                ts);
        return inserted == 1;
    }

    public List<OutboxEntry> claimDue(Instant now, Instant leaseUntil, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseTs = Timestamp.from(leaseUntil);
        return db.query("""
                WITH due AS (
                    SELECT id
                    FROM twitch_chat_outbox
                    WHERE state = 'PENDING'
                      AND next_attempt_at <= ?
                      AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY next_attempt_at ASC, created_at ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE twitch_chat_outbox o
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE o.id = due.id
                RETURNING o.id, o.redemption_id, o.account_id, o.streamer_binding_id,
                          o.chat_assignment_id, o.broadcaster_user_id, o.message,
                          o.attempts, o.expires_at
                """, (rs, _) -> new OutboxEntry(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class),
                rs.getObject(5, UUID.class),
                rs.getString(6),
                rs.getString(7),
                rs.getInt(8),
                rs.getTimestamp(9).toInstant()),
                nowTs, nowTs, limit, leaseTs, nowTs);
    }

    public void markSent(UUID id, Instant now) {
        db.update("""
                UPDATE twitch_chat_outbox
                SET state = 'SENT', lease_until = NULL, last_error = NULL, updated_at = ?
                WHERE id = ? AND state = 'PENDING'
                """, Timestamp.from(now), id);
    }

    public void scheduleRetry(UUID id, int nextAttempts, Instant nextAttemptAt, String reason, Instant now) {
        db.update("""
                UPDATE twitch_chat_outbox
                SET attempts = ?, next_attempt_at = ?, lease_until = NULL, last_error = ?, updated_at = ?
                WHERE id = ? AND state = 'PENDING'
                """, nextAttempts, Timestamp.from(nextAttemptAt), truncateError(reason), Timestamp.from(now), id);
    }

    public void markTerminal(UUID id, String state, @Nullable String reason, Instant now) {
        db.update("""
                UPDATE twitch_chat_outbox
                SET state = ?, lease_until = NULL, last_error = ?, updated_at = ?
                WHERE id = ? AND state = 'PENDING'
                """, state, reason == null ? null : truncateError(reason), Timestamp.from(now), id);
    }

    public int cancelForStreamerBinding(UUID streamerBindingId, String reason, Instant now) {
        return db.update("""
                UPDATE twitch_chat_outbox
                SET state = 'CANCELLED', lease_until = NULL, last_error = ?, updated_at = ?
                WHERE streamer_binding_id = ? AND state = 'PENDING'
                """, truncateError(reason), Timestamp.from(now), streamerBindingId);
    }

    public int cancelForChatAssignment(UUID chatAssignmentId, String reason, Instant now) {
        return db.update("""
                UPDATE twitch_chat_outbox
                SET state = 'CANCELLED', lease_until = NULL, last_error = ?, updated_at = ?
                WHERE chat_assignment_id = ? AND state = 'PENDING'
                """, truncateError(reason), Timestamp.from(now), chatAssignmentId);
    }

    public void pruneTerminalBefore(Instant cutoff) {
        db.update("""
                DELETE FROM twitch_chat_outbox
                WHERE state <> 'PENDING' AND updated_at < ?
                """, Timestamp.from(cutoff));
    }

    private static String truncateError(String reason) {
        String trimmed = reason.strip();
        return trimmed.length() <= 250 ? trimmed : trimmed.substring(0, 250);
    }

    public record OutboxEntry(
            UUID id,
            String redemptionId,
            UUID accountId,
            UUID streamerBindingId,
            UUID chatAssignmentId,
            String broadcasterUserId,
            String message,
            int attempts,
            Instant expiresAt
    ) {}
}
