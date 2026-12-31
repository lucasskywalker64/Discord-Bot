package com.github.lucasskywalker64.twitch.eventsub;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

@Repository
public class EventSubSubscriptionRepository {

    public static final String STATE_PENDING = "PENDING";
    public static final String STATE_ENABLED = "ENABLED";
    public static final String STATE_FAILED = "FAILED";
    public static final String STATE_REVOKED = "REVOKED";
    public static final String STATE_DELETING = "DELETING";

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};
    private static final int DUE_WORK_LIMIT = 100;
    private static final Duration VERIFICATION_TIMEOUT = Duration.ofSeconds(30);

    private final JdbcTemplate db;
    private final JsonMapper json;

    public EventSubSubscriptionRepository(JdbcTemplate db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    public boolean recordMessageIfNew(String messageId, Instant now, Duration ttl) {
        int inserted = db.update("""
                INSERT INTO twitch_eventsub_message (message_id, received_at, expires_at)
                VALUES (?, ?, ?)
                ON CONFLICT (message_id) DO NOTHING
                """, messageId, Timestamp.from(now), Timestamp.from(now.plus(ttl)));
        return inserted == 1;
    }

    public void pruneExpiredMessages(Instant now) {
        db.update("DELETE FROM twitch_eventsub_message WHERE expires_at <= ?", Timestamp.from(now));
    }

    public void ensureDesired(String subscriptionType,
                              String subscriptionVersion,
                              String broadcasterUserId,
                              Map<String, String> condition,
                              Instant now) {
        String key = conditionKey(condition);
        String condJson = json.writeValueAsString(new TreeMap<>(condition));
        db.update("""
                INSERT INTO twitch_eventsub_subscription (
                    id, subscription_type, subscription_version, condition_key, condition_json,
                    broadcaster_user_id, state, desired, failures, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, 'PENDING', TRUE, 0, ?)
                ON CONFLICT (subscription_type, condition_key) DO UPDATE SET
                    desired = TRUE,
                    subscription_version = excluded.subscription_version,
                    condition_json = excluded.condition_json,
                    state = CASE
                        WHEN twitch_eventsub_subscription.state = 'DELETING'
                            AND twitch_eventsub_subscription.remote_subscription_id IS NOT NULL
                        THEN 'REVOKED'
                        WHEN twitch_eventsub_subscription.state IN ('DELETING', 'REVOKED', 'FAILED')
                        THEN 'PENDING'
                        ELSE twitch_eventsub_subscription.state
                    END,
                    retry_at = CASE
                        WHEN twitch_eventsub_subscription.state IN ('DELETING', 'REVOKED', 'FAILED')
                        THEN NULL
                        ELSE twitch_eventsub_subscription.retry_at
                    END,
                    failures = CASE
                        WHEN twitch_eventsub_subscription.state IN ('DELETING', 'REVOKED', 'FAILED')
                        THEN 0
                        ELSE twitch_eventsub_subscription.failures
                    END,
                    last_error = CASE
                        WHEN twitch_eventsub_subscription.state IN ('DELETING', 'REVOKED', 'FAILED')
                        THEN NULL
                        ELSE twitch_eventsub_subscription.last_error
                    END,
                    updated_at = excluded.updated_at
                """, UUID.randomUUID(), subscriptionType, subscriptionVersion, key, condJson,
                broadcasterUserId, Timestamp.from(now));
    }

    /** Both follow changes and streamer-link changes hold the identity row while reconciling these consumers. */
    public void reconcileStreamSubscriptions(String broadcasterId, Instant now) {
        db.query("SELECT twitch_user_id FROM twitch_identity WHERE twitch_user_id = ? FOR UPDATE",
                (rs, _) -> rs.getString(1), broadcasterId);
        boolean desired = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM twitch_notification_source WHERE twitch_user_id = ?)
                    OR EXISTS (SELECT 1 FROM streamer_link WHERE twitch_user_id = ? AND state = 'ACTIVE')
                """, Boolean.class, broadcasterId, broadcasterId));
        var condition = Map.of("broadcaster_user_id", broadcasterId);
        reconcileDesired("stream.online", broadcasterId, condition, desired, now);
        reconcileDesired("stream.offline", broadcasterId, condition, desired, now);
    }

    public void reconcileDesired(String type, String broadcasterId, Map<String, String> condition,
                                 boolean desired, Instant now) {
        boolean currentlyDesired = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND condition_key = ? AND desired)
                """, Boolean.class, type, conditionKey(condition)));
        if (desired && !currentlyDesired) {
            ensureDesired(type, "1", broadcasterId, condition, now);
        } else if (!desired && currentlyDesired) {
            markUndesired(type, condition, now);
        }
    }

    public boolean acceptsNotification(EventSubNotification notification, String clientId, String callbackUrl) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND subscription_version = ? AND condition_key = ?
                      AND desired AND state = 'ENABLED' AND remote_subscription_id = ?
                      AND twitch_client_id = ? AND callback_url = ?)
                """, Boolean.class, notification.subscriptionType(), notification.subscriptionVersion(),
                conditionKey(notification.condition()), notification.subscriptionId(), clientId, callbackUrl));
    }

    public void markUndesired(String subscriptionType, Map<String, String> condition, Instant now) {
        String key = conditionKey(condition);
        db.update("""
                UPDATE twitch_eventsub_subscription
                SET desired = FALSE,
                    state = 'DELETING',
                    retry_at = NULL,
                    failures = 0,
                    last_error = NULL,
                    updated_at = ?
                WHERE subscription_type = ? AND condition_key = ?
                """, Timestamp.from(now), subscriptionType, key);
    }

    public boolean markVerified(String remoteSubscriptionId,
                                String subscriptionType,
                                Map<String, String> condition,
                                @Nullable String clientId,
                                @Nullable String callbackUrl,
                                Instant now) {
        String key = conditionKey(condition);
        int updated = db.update("""
                UPDATE twitch_eventsub_subscription
                SET state = 'ENABLED',
                    remote_subscription_id = ?,
                    twitch_client_id = COALESCE(CAST(? AS TEXT), twitch_client_id),
                    callback_url = COALESCE(CAST(? AS TEXT), callback_url),
                    failures = 0,
                    last_error = NULL,
                    retry_at = NULL,
                    updated_at = ?
                WHERE desired = TRUE
                  AND (remote_subscription_id = ?
                       OR (remote_subscription_id IS NULL AND subscription_type = ? AND condition_key = ?))
                """, remoteSubscriptionId, clientId, callbackUrl, Timestamp.from(now),
                remoteSubscriptionId, subscriptionType, key);
        return updated > 0;
    }

    public void markRevoked(String remoteSubscriptionId,
                            String subscriptionType,
                            Map<String, String> condition,
                            @Nullable String reason,
                            Instant now) {
        String key = conditionKey(condition);
        String sanitized = truncateError(reason == null || reason.isBlank() ? "Subscription revoked by Twitch." : reason);
        db.update("""
                UPDATE twitch_eventsub_subscription
                SET state = CASE WHEN desired THEN 'REVOKED' ELSE 'DELETING' END,
                    remote_subscription_id = CASE
                        WHEN remote_subscription_id = ? THEN NULL
                        ELSE remote_subscription_id
                    END,
                    last_error = ?,
                    retry_at = NULL,
                    updated_at = ?
                WHERE remote_subscription_id = ?
                   OR (remote_subscription_id IS NULL AND subscription_type = ? AND condition_key = ?)
                """, remoteSubscriptionId, sanitized, Timestamp.from(now),
                remoteSubscriptionId, subscriptionType, key);
    }

    public List<SubscriptionRecord> findDueWork(Instant now,
                                                @Nullable String currentClientId,
                                                @Nullable String currentCallbackUrl) {
        Timestamp ts = Timestamp.from(now);
        return db.query("""
                SELECT id, subscription_type, subscription_version, condition_key, condition_json,
                       broadcaster_user_id, remote_subscription_id, twitch_client_id, callback_url,
                       state, desired, last_error, failures, retry_at
                FROM twitch_eventsub_subscription
                WHERE (retry_at IS NULL OR retry_at <= ?)
                  AND (
                      NOT desired
                      OR state IN ('PENDING', 'REVOKED', 'FAILED')
                      OR (state = 'ENABLED' AND (
                          twitch_client_id IS DISTINCT FROM ?
                          OR callback_url IS DISTINCT FROM ?
                      ))
                  )
                ORDER BY updated_at ASC
                LIMIT ?
                """, this::mapRow, ts, currentClientId, currentCallbackUrl, DUE_WORK_LIMIT);
    }

    public List<SubscriptionRecord> findByBroadcasterIds(Collection<String> broadcasterIds) {
        if (broadcasterIds.isEmpty()) {
            return List.of();
        }
        String placeholders = broadcasterIds.stream().map(_ -> "?").collect(Collectors.joining(","));
        return db.query("""
                SELECT id, subscription_type, subscription_version, condition_key, condition_json,
                       broadcaster_user_id, remote_subscription_id, twitch_client_id, callback_url,
                       state, desired, last_error, failures, retry_at
                FROM twitch_eventsub_subscription
                WHERE broadcaster_user_id IN (%s)
                """.formatted(placeholders),
                this::mapRow,
                broadcasterIds.toArray());
    }

    public boolean recordCreated(UUID id,
                                 String remoteSubscriptionId,
                                 String clientId,
                                 String callbackUrl,
                                 boolean alreadyEnabled,
                                 Instant now) {
        String targetState = alreadyEnabled ? STATE_ENABLED : STATE_PENDING;
        Timestamp verifyTimeout = alreadyEnabled ? null : Timestamp.from(now.plus(VERIFICATION_TIMEOUT));
        int updated = db.update("""
                UPDATE twitch_eventsub_subscription
                SET remote_subscription_id = ?,
                    twitch_client_id = ?,
                    callback_url = ?,
                    state = CASE
                        WHEN state = 'ENABLED' AND twitch_client_id = ? AND callback_url = ?
                        THEN 'ENABLED'
                        ELSE CAST(? AS VARCHAR)
                    END,
                    retry_at = CASE
                        WHEN state = 'ENABLED' AND twitch_client_id = ? AND callback_url = ?
                        THEN NULL
                        ELSE CAST(? AS TIMESTAMPTZ)
                    END,
                    failures = 0,
                    last_error = NULL,
                    updated_at = ?
                WHERE id = ? AND desired = TRUE
                """, remoteSubscriptionId, clientId, callbackUrl,
                clientId, callbackUrl, targetState,
                clientId, callbackUrl, verifyTimeout,
                Timestamp.from(now), id);
        return updated == 1;
    }

    public void clearRemoteSubscription(UUID id, Instant now) {
        db.update("""
                UPDATE twitch_eventsub_subscription
                SET remote_subscription_id = NULL,
                    twitch_client_id = NULL,
                    callback_url = NULL,
                    state = CASE WHEN desired THEN 'PENDING' ELSE 'DELETING' END,
                    retry_at = NULL,
                    updated_at = ?
                WHERE id = ?
                """, Timestamp.from(now), id);
    }

    public void recordFailure(UUID id,
                              boolean expectedDesired,
                              String state,
                              String error,
                              int nextFailures,
                              Instant retryAt,
                              Instant now) {
        db.update("""
                UPDATE twitch_eventsub_subscription
                SET state = ?,
                    last_error = ?,
                    failures = ?,
                    retry_at = ?,
                    updated_at = ?
                WHERE id = ? AND desired = ?
                """, state, truncateError(error), nextFailures, Timestamp.from(retryAt), Timestamp.from(now),
                id, expectedDesired);
    }

    public void deleteLocalIfUndesired(UUID id) {
        db.update("DELETE FROM twitch_eventsub_subscription WHERE id = ? AND desired = FALSE", id);
    }

    public void resetBackoffForConfigChange(Instant now) {
        db.update("""
                UPDATE twitch_eventsub_subscription
                SET retry_at = NULL,
                    failures = 0,
                    updated_at = ?
                WHERE desired = TRUE OR state = 'DELETING'
                """, Timestamp.from(now));
    }

    public static String conditionKey(Map<String, String> condition) {
        var sorted = new TreeMap<>(condition);
        return sorted.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("&"));
    }

    private SubscriptionRecord mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new SubscriptionRecord(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                parseCondition(rs.getString(5)),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getString(10),
                rs.getBoolean(11),
                rs.getString(12),
                rs.getInt(13),
                rs.getTimestamp(14) == null ? null : rs.getTimestamp(14).toInstant()
        );
    }

    private Map<String, String> parseCondition(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        Map<String, String> parsed = json.readValue(raw, STRING_MAP);
        return parsed == null ? Map.of() : new LinkedHashMap<>(parsed);
    }

    private static String truncateError(String error) {
        String trimmed = error.strip();
        return trimmed.length() <= 250 ? trimmed : trimmed.substring(0, 250);
    }

    public record SubscriptionRecord(
            UUID id,
            String subscriptionType,
            String subscriptionVersion,
            String conditionKey,
            Map<String, String> condition,
            String broadcasterUserId,
            @Nullable String remoteSubscriptionId,
            @Nullable String twitchClientId,
            @Nullable String callbackUrl,
            String state,
            boolean desired,
            @Nullable String lastError,
            int failures,
            @Nullable Instant retryAt
    ) {}
}
