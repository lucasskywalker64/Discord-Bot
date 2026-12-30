package com.github.lucasskywalker64.youtube;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;

@Repository
public class YouTubeNotificationsRepository {

    static final Duration UNVERIFIED_CLEANUP_TTL = Duration.ofHours(24);
    private static final String TOPIC_PREFIX = "https://www.youtube.com/xml/feeds/videos.xml?channel_id=";
    private static final String PENDING_CALLBACK_PREFIX = "pending:";
    private static final String WEBSUB_CALLBACK_PATH_PREFIX = OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH + "/";

    private static final String ACTIVE_SOURCE = """
            FROM youtube_notification_source s JOIN guild_claim c USING (guild_id, enrollment)
            WHERE c.state = 'ACTIVE'
            """;

    private static final RowMapper<Source> SOURCE = (rs, _) -> new Source(
            rs.getObject("id", UUID.class),
            rs.getObject("callback_id", UUID.class),
            rs.getString("guild_id"),
            rs.getObject("enrollment", UUID.class),
            rs.getString("youtube_channel_id"),
            rs.getString("source_name"),
            rs.getString("destination_id"),
            rs.getString("message"),
            rs.getString("role_id"),
            rs.getInt("version"),
            rs.getString("callback_url"),
            rs.getString("signing_secret"),
            instant(rs.getTimestamp("verified_at")),
            instant(rs.getTimestamp("lease_expires_at")),
            instant(rs.getTimestamp("renew_at")),
            PendingAction.valueOf(rs.getString("pending_action")),
            instant(rs.getTimestamp("requested_at")),
            rs.getInt("failure_count"),
            rs.getString("subscription_error"));

    private static final RowMapper<Cleanup> CLEANUP = (rs, _) -> new Cleanup(
            rs.getObject("callback_id", UUID.class),
            rs.getString("youtube_channel_id"),
            rs.getString("callback_url"),
            rs.getTimestamp("expires_at").toInstant(),
            instant(rs.getTimestamp("requested_at")),
            rs.getTimestamp("next_request_at").toInstant(),
            rs.getInt("failure_count"),
            rs.getString("last_error"));

    private final JdbcTemplate db;

    YouTubeNotificationsRepository(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional(timeout = 5)
    public void detachGuild(String guildId, Instant now) {
        var existing = db.query("""
                SELECT * FROM youtube_notification_source
                WHERE guild_id = ?
                ORDER BY id
                FOR UPDATE
                """, SOURCE, guildId);
        for (var source : existing) {
            scheduleCleanup(source, now);
        }
        db.update("""
                DELETE FROM youtube_delivery d
                USING youtube_notification_source s
                WHERE d.source_id = s.id
                  AND s.guild_id = ?
                  AND d.phase IN ('CHECK', 'WATCH', 'WAIT_WEBHOOK', 'FAILED')
                """, guildId);
        db.update("DELETE FROM youtube_notification_source WHERE guild_id = ?", guildId);
    }

    enum PendingAction { NONE, SUBSCRIBE, RENEW, REBIND }

    enum Phase { CHECK, WATCH, SENDING, SENT, WAIT_WEBHOOK, UNCERTAIN, FAILED }

    record Source(UUID id, UUID callbackId, String guildId, UUID enrollment, String channelId, String name,
                  String destinationId, String message, @Nullable String roleId, int version,
                  @JsonIgnore String callbackUrl, @JsonIgnore String secret, @Nullable Instant verifiedAt,
                  @Nullable Instant expiresAt, @Nullable Instant renewAt, PendingAction pendingAction,
                  @Nullable Instant requestedAt, int failureCount, @Nullable String subscriptionError) {
        @Override
        public String toString() {
            return "YouTube source " + channelId + " in guild " + guildId;
        }

        String topic() {
            return topicFor(channelId);
        }

        boolean verified(Instant now) {
            return verifiedAt != null && expiresAt != null && expiresAt.isAfter(now);
        }

        boolean expired(Instant now) {
            return expiresAt != null && !expiresAt.isAfter(now);
        }
    }

    record NewSource(UUID id, UUID callbackId, String guildId, UUID enrollment, String channelId, String name,
                     String destinationId, String message, @Nullable String roleId,
                     @JsonIgnore String callbackUrl, @JsonIgnore String secret) {
        @Override
        public String toString() {
            return "YouTube source " + channelId + " in guild " + guildId;
        }
    }

    record Cleanup(UUID callbackId, String channelId, @JsonIgnore String callbackUrl, Instant expiresAt,
                   @Nullable Instant requestedAt, Instant nextRequestAt, int failureCount,
                   @Nullable String lastError) {
        @Override
        public String toString() {
            return "YouTube cleanup " + callbackId + " for channel " + channelId;
        }

        String topic() {
            return topicFor(channelId);
        }
    }

    record HealthCounts(int activeSubscriptions, int syncingSubscriptions, int failingSubscriptions,
                        int waitingRetrySubscriptions, int pendingCleanups, int failingCleanups,
                        int waitingRetryCleanups) {}

    record RebindResult(boolean ready, int rebound) {}

    record Delivery(UUID sourceId, String videoId, Phase phase, UUID attemptId, @Nullable Instant watchUntil,
                    @Nullable Instant sendStartedAt, @Nullable String discordChannelId) {}

    static String topicFor(String channelId) {
        return TOPIC_PREFIX + channelId;
    }

    static @Nullable String channelIdFromTopic(String topic) {
        if (!topic.startsWith(TOPIC_PREFIX)) return null;
        String channelId = topic.substring(TOPIC_PREFIX.length());
        return channelId.isEmpty() ? null : channelId;
    }

    static @Nullable Instant instant(@Nullable Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    List<Source> list(String guildId, UUID enrollment) {
        return db.query("SELECT s.* " + ACTIVE_SOURCE + " AND s.guild_id = ? AND s.enrollment = ?"
                + " ORDER BY lower(s.source_name), s.youtube_channel_id", SOURCE, guildId, enrollment);
    }

    Optional<Source> find(UUID id) {
        return db.query("SELECT s.* " + ACTIVE_SOURCE + " AND s.id = ?", SOURCE, id).stream().findFirst();
    }

    Optional<Source> findByCallbackId(UUID callbackId) {
        return db.query("SELECT s.* " + ACTIVE_SOURCE + " AND s.callback_id = ?", SOURCE, callbackId)
                .stream().findFirst();
    }

    Optional<Source> findTarget(String guildId, UUID enrollment, String target) {
        var matches = db.query("""
                SELECT * FROM youtube_notification_source
                WHERE guild_id = ? AND enrollment = ?
                  AND (youtube_channel_id = ? OR lower(source_name) = lower(?)
                       OR (ltrim(?, '@') <> '' AND lower(ltrim(source_name, '@')) = lower(ltrim(?, '@'))))
                ORDER BY (youtube_channel_id = ?) DESC, (lower(source_name) = lower(?)) DESC LIMIT 2
                """, SOURCE, guildId, enrollment, target, target, target, target, target, target);
        if (matches.size() == 1 || (!matches.isEmpty() && (matches.getFirst().channelId().equals(target)
                || matches.getFirst().name().equalsIgnoreCase(target)))) {
            return Optional.of(matches.getFirst());
        }
        return Optional.empty();
    }

    boolean add(NewSource source, Instant now) {
        return db.update("""
                INSERT INTO youtube_notification_source
                    (id, callback_id, guild_id, enrollment, youtube_channel_id, source_name, destination_id, message,
                     role_id, callback_url, signing_secret, pending_action, next_request_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SUBSCRIBE', ?)
                ON CONFLICT (guild_id, youtube_channel_id) DO NOTHING
                """, source.id(), source.callbackId(), source.guildId(), source.enrollment(), source.channelId(),
                source.name(), source.destinationId(), source.message(), source.roleId(), source.callbackUrl(),
                source.secret(), Timestamp.from(now)) == 1;
    }

    boolean edit(UUID id, int version, String destination, String message, @Nullable String role) {
        return db.update("""
                UPDATE youtube_notification_source
                SET destination_id = ?, message = ?, role_id = ?, version = nextval('youtube_source_version')
                WHERE id = ? AND version = ?
                """, destination, message, role, id, version) == 1;
    }

    @Transactional(timeout = 5)
    void remove(UUID id, Instant now) {
        var existing = db.query("SELECT * FROM youtube_notification_source WHERE id = ? FOR UPDATE", SOURCE, id);
        for (var source : existing) {
            scheduleCleanup(source, now);
        }
        db.update("DELETE FROM youtube_delivery WHERE source_id = ? AND phase IN ('CHECK', 'WATCH', 'WAIT_WEBHOOK', 'FAILED')", id);
        db.update("DELETE FROM youtube_notification_source WHERE id = ?", id);
    }

    @Transactional(timeout = 5)
    RebindResult rebindOriginToCurrentConfiguration(Instant now, Supplier<UUID> callbackIds, Supplier<String> secrets) {
        var config = db.queryForObject("""
                SELECT public_url, youtube_api_key
                FROM installation_configuration
                WHERE id = 1
                FOR SHARE
                """, (rs, _) -> new String[] { rs.getString("public_url"), rs.getString("youtube_api_key") });
        String publicUrl = config[0];
        String apiKey = config[1];
        if (publicUrl == null || publicUrl.isBlank() || apiKey == null || apiKey.isBlank()) {
            return new RebindResult(false, 0);
        }
        int rebound = rebindOrigin(publicUrl + OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH, now, callbackIds, secrets);
        return new RebindResult(true, rebound);
    }

    @Transactional(timeout = 5)
    int rebindOrigin(String webhookBaseUrl, Instant now, Supplier<UUID> callbackIds, Supplier<String> secrets) {
        String prefix = webhookBaseUrl + "/";
        if (!Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM youtube_notification_source WHERE left(callback_url, ?) <> ?)",
                Boolean.class, prefix.length(), prefix))) {
            return 0;
        }
        var mismatched = db.query("""
                SELECT * FROM youtube_notification_source
                WHERE left(callback_url, ?) <> ?
                ORDER BY id
                FOR UPDATE
                """, SOURCE, prefix.length(), prefix);
        for (var source : mismatched) {
            scheduleCleanup(source, now);
            UUID nextCallbackId = callbackIds.get();
            String nextCallbackUrl = prefix + nextCallbackId;
            String nextSecret = secrets.get();
            db.update("""
                    UPDATE youtube_notification_source
                    SET callback_id = ?,
                        callback_url = ?,
                        signing_secret = ?,
                        pending_action = 'REBIND',
                        lease_expires_at = NULL,
                        renew_at = NULL,
                        requested_at = NULL,
                        challenge_pending = FALSE,
                        next_request_at = ?,
                        failure_count = 0,
                        subscription_error = NULL
                    WHERE id = ?
                    """, nextCallbackId, nextCallbackUrl, nextSecret, Timestamp.from(now), source.id());
        }
        return mismatched.size();
    }

    @Transactional(timeout = 5)
    int clearOriginCallbacks(Instant now, Supplier<UUID> callbackIds, Supplier<String> secrets) {
        var sources = db.query("""
                SELECT * FROM youtube_notification_source
                WHERE left(callback_url, ?) <> ?
                ORDER BY id
                FOR UPDATE
                """, SOURCE, PENDING_CALLBACK_PREFIX.length(), PENDING_CALLBACK_PREFIX);
        for (var source : sources) {
            scheduleCleanup(source, now);
            UUID nextCallbackId = callbackIds.get();
            String nextSecret = secrets.get();
            db.update("""
                    UPDATE youtube_notification_source
                    SET callback_id = ?,
                        callback_url = ?,
                        signing_secret = ?,
                        pending_action = 'REBIND',
                        lease_expires_at = NULL,
                        renew_at = NULL,
                        requested_at = NULL,
                        challenge_pending = FALSE,
                        next_request_at = ?,
                        failure_count = 0,
                        subscription_error = NULL
                    WHERE id = ?
                    """, nextCallbackId, PENDING_CALLBACK_PREFIX + nextCallbackId, nextSecret,
                    Timestamp.from(now), source.id());
        }
        return sources.size();
    }

    Set<UUID> uncertainSources(UUID enrollment) {
        return Set.copyOf(db.queryForList("""
                SELECT s.id FROM youtube_notification_source s
                WHERE s.enrollment = ? AND EXISTS (
                    SELECT 1 FROM youtube_delivery d WHERE d.source_id = s.id AND d.phase = 'UNCERTAIN'
                )
                """, UUID.class, enrollment));
    }

    List<Source> claimDueSubscriptions(Instant now, Duration verifyWait, int maxBackoffSeconds, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp waitTs = Timestamp.from(now.plus(verifyWait));
        int waitSeconds = Math.toIntExact(verifyWait.toSeconds());
        return db.query("""
                WITH due AS (
                    SELECT s.id FROM youtube_notification_source s
                    JOIN guild_claim c USING (guild_id, enrollment)
                    JOIN installation_configuration ic ON ic.id = 1
                    WHERE c.state = 'ACTIVE'
                      AND ic.youtube_api_key IS NOT NULL AND btrim(ic.youtube_api_key) <> ''
                      AND ic.public_url IS NOT NULL AND btrim(ic.public_url) <> ''
                      AND left(s.callback_url, length(ic.public_url) + length(?)) = ic.public_url || ?
                      AND (
                          (s.pending_action <> 'NONE' AND s.next_request_at <= ?)
                          OR (s.pending_action = 'NONE' AND (
                              s.renew_at IS NULL OR s.renew_at <= ?
                              OR s.lease_expires_at IS NULL OR s.lease_expires_at <= ?
                          ))
                      )
                    ORDER BY COALESCE(s.next_request_at, s.renew_at, ?), s.id
                    LIMIT ?
                    FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE youtube_notification_source s
                SET pending_action = CASE
                        WHEN s.pending_action = 'NONE' THEN 'RENEW'
                        ELSE s.pending_action
                    END,
                    failure_count = CASE
                        WHEN s.pending_action <> 'NONE' AND s.challenge_pending THEN s.failure_count + 1
                        ELSE s.failure_count
                    END,
                    subscription_error = CASE
                        WHEN s.pending_action <> 'NONE' AND s.challenge_pending THEN 'YouTube has not verified the subscription. Retrying.'
                        ELSE s.subscription_error
                    END,
                    requested_at = ?,
                    challenge_pending = TRUE,
                    next_request_at = CASE
                        WHEN s.pending_action <> 'NONE' AND s.challenge_pending THEN
                            CAST(? AS timestamptz) + make_interval(secs => LEAST(?, GREATEST(?, (2 * POWER(2, LEAST(s.failure_count + 1, 8)))::int)))
                        ELSE CAST(? AS timestamptz)
                    END
                FROM due
                WHERE due.id = s.id
                RETURNING s.*
                """, SOURCE, WEBSUB_CALLBACK_PATH_PREFIX, WEBSUB_CALLBACK_PATH_PREFIX,
                nowTs, nowTs, nowTs, nowTs, limit, nowTs, nowTs, maxBackoffSeconds, waitSeconds, waitTs);
    }

    boolean verify(UUID callbackId, String channelId, Instant now, Instant expiresAt, Instant renewAt) {
        return db.update("""
                UPDATE youtube_notification_source s
                SET verified_at = COALESCE(s.verified_at, ?),
                    lease_expires_at = ?,
                    renew_at = ?,
                    pending_action = 'NONE',
                    requested_at = NULL,
                    challenge_pending = FALSE,
                    failure_count = 0,
                    subscription_error = NULL
                FROM guild_claim c
                WHERE c.guild_id = s.guild_id AND c.enrollment = s.enrollment AND c.state = 'ACTIVE'
                  AND s.callback_id = ? AND s.youtube_channel_id = ?
                  AND s.pending_action <> 'NONE' AND s.requested_at IS NOT NULL
                """, Timestamp.from(now), Timestamp.from(expiresAt), Timestamp.from(renewAt),
                callbackId, channelId) == 1;
    }

    boolean recordSubscribeFailure(UUID id, Instant expectedRequestedAt, Instant retryAt, String error) {
        return db.update("""
                UPDATE youtube_notification_source
                SET failure_count = failure_count + 1,
                    subscription_error = ?,
                    next_request_at = ?,
                    challenge_pending = FALSE
                WHERE id = ? AND requested_at = ? AND pending_action <> 'NONE'
                """, error, Timestamp.from(retryAt), id, Timestamp.from(expectedRequestedAt)) == 1;
    }

    @Transactional(timeout = 5)
    boolean recordDenied(UUID callbackId, String channelId, IntFunction<Instant> retryAt) {
        var rows = db.query("""
                SELECT s.id, s.failure_count
                FROM youtube_notification_source s
                JOIN guild_claim c USING (guild_id, enrollment)
                WHERE c.state = 'ACTIVE'
                  AND s.callback_id = ? AND s.youtube_channel_id = ?
                  AND s.pending_action <> 'NONE' AND s.requested_at IS NOT NULL
                FOR UPDATE OF s
                """, (rs, _) -> new FailureRow(rs.getObject("id", UUID.class), rs.getInt("failure_count")),
                callbackId, channelId);
        if (rows.isEmpty()) return false;
        var row = rows.getFirst();
        int nextFailures = row.failureCount() + 1;
        Instant nextRetry = retryAt.apply(nextFailures);
        return db.update("""
                UPDATE youtube_notification_source
                SET failure_count = ?,
                    subscription_error = 'YouTube denied the subscription request. Retrying.',
                    next_request_at = ?,
                    requested_at = NULL,
                    challenge_pending = FALSE
                WHERE id = ?
                """, nextFailures, Timestamp.from(nextRetry), row.id()) == 1;
    }

    int pruneExpiredCleanups(Instant now) {
        return db.update("DELETE FROM youtube_subscription_cleanup WHERE expires_at <= ?", Timestamp.from(now));
    }

    List<Cleanup> claimDueCleanups(Instant now, Duration verifyWait, int maxBackoffSeconds, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp waitTs = Timestamp.from(now.plus(verifyWait));
        int waitSeconds = Math.toIntExact(verifyWait.toSeconds());
        return db.query("""
                WITH due AS (
                    SELECT callback_id FROM youtube_subscription_cleanup
                    WHERE expires_at > ? AND next_request_at <= ?
                    ORDER BY next_request_at, callback_id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE youtube_subscription_cleanup c
                SET failure_count = CASE
                        WHEN c.challenge_pending THEN c.failure_count + 1
                        ELSE c.failure_count
                    END,
                    last_error = CASE
                        WHEN c.challenge_pending THEN 'YouTube has not confirmed unsubscribe. Retrying.'
                        ELSE c.last_error
                    END,
                    requested_at = ?,
                    challenge_pending = TRUE,
                    next_request_at = CASE
                        WHEN c.challenge_pending THEN
                            CAST(? AS timestamptz) + make_interval(secs => LEAST(?, GREATEST(?, (2 * POWER(2, LEAST(c.failure_count + 1, 8)))::int)))
                        ELSE CAST(? AS timestamptz)
                    END
                FROM due
                WHERE due.callback_id = c.callback_id
                RETURNING c.*
                """, CLEANUP, nowTs, nowTs, limit, nowTs, nowTs, maxBackoffSeconds, waitSeconds, waitTs);
    }

    boolean recordCleanupFailure(UUID callbackId, Instant expectedRequestedAt, Instant retryAt, String error) {
        return db.update("""
                UPDATE youtube_subscription_cleanup
                SET failure_count = failure_count + 1,
                    last_error = ?,
                    next_request_at = ?,
                    challenge_pending = FALSE
                WHERE callback_id = ? AND requested_at = ?
                """, error, Timestamp.from(retryAt), callbackId, Timestamp.from(expectedRequestedAt)) == 1;
    }

    boolean completeCleanup(UUID callbackId, String channelId, Instant now) {
        return db.update("""
                DELETE FROM youtube_subscription_cleanup
                WHERE callback_id = ? AND youtube_channel_id = ?
                  AND requested_at IS NOT NULL AND expires_at > ?
                """, callbackId, channelId, Timestamp.from(now)) == 1;
    }

    @Transactional(timeout = 5)
    boolean recordCleanupDenied(UUID callbackId, String channelId, IntFunction<Instant> retryAt) {
        var rows = db.query("""
                SELECT callback_id, failure_count
                FROM youtube_subscription_cleanup
                WHERE callback_id = ? AND youtube_channel_id = ? AND requested_at IS NOT NULL
                FOR UPDATE
                """, (rs, _) -> new FailureRow(rs.getObject("callback_id", UUID.class), rs.getInt("failure_count")),
                callbackId, channelId);
        if (rows.isEmpty()) return false;
        var row = rows.getFirst();
        int nextFailures = row.failureCount() + 1;
        Instant nextRetry = retryAt.apply(nextFailures);
        return db.update("""
                UPDATE youtube_subscription_cleanup
                SET failure_count = ?,
                    last_error = 'YouTube denied the unsubscribe request. Retrying.',
                    next_request_at = ?,
                    requested_at = NULL,
                    challenge_pending = FALSE
                WHERE callback_id = ?
                """, nextFailures, Timestamp.from(nextRetry), row.id()) == 1;
    }

    @Transactional(timeout = 5)
    void resetBackoffForConfigChange(Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                WITH locked AS (
                    SELECT id FROM youtube_notification_source
                    WHERE pending_action <> 'NONE' AND failure_count > 0
                    ORDER BY id
                    FOR UPDATE
                )
                UPDATE youtube_notification_source s
                SET next_request_at = ?,
                    challenge_pending = FALSE,
                    failure_count = 0,
                    subscription_error = NULL
                FROM locked
                WHERE locked.id = s.id
                """, ts);
    }

    @Transactional(timeout = 5)
    void resetRetriesNow(Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                WITH locked AS (
                    SELECT id FROM youtube_notification_source
                    WHERE failure_count > 0
                       OR (lease_expires_at IS NOT NULL AND lease_expires_at <= ?)
                    ORDER BY id
                    FOR UPDATE
                )
                UPDATE youtube_notification_source s
                SET next_request_at = ?,
                    challenge_pending = FALSE
                FROM locked
                WHERE locked.id = s.id
                """, ts, ts);
        db.update("""
                WITH locked AS (
                    SELECT callback_id FROM youtube_subscription_cleanup
                    WHERE expires_at > ? AND failure_count > 0
                    ORDER BY callback_id
                    FOR UPDATE
                )
                UPDATE youtube_subscription_cleanup c
                SET next_request_at = ?,
                    challenge_pending = FALSE
                FROM locked
                WHERE locked.callback_id = c.callback_id
                """, ts, ts);
    }

    HealthCounts healthCounts(Instant now) {
        Timestamp ts = Timestamp.from(now);
        var sourceCounts = db.queryForObject("""
                SELECT
                    COUNT(*) FILTER (
                        WHERE s.failure_count = 0
                          AND s.lease_expires_at IS NOT NULL AND s.lease_expires_at > ?
                          AND s.pending_action = 'NONE'
                    ) AS active_count,
                    COUNT(*) FILTER (
                        WHERE s.failure_count = 0
                          AND (s.lease_expires_at IS NULL OR s.lease_expires_at > ?)
                          AND s.pending_action <> 'NONE'
                    ) AS syncing_count,
                    COUNT(*) FILTER (
                        WHERE s.failure_count > 0
                           OR (s.lease_expires_at IS NOT NULL AND s.lease_expires_at <= ?)
                    ) AS failing_count
                FROM youtube_notification_source s
                JOIN guild_claim c USING (guild_id, enrollment)
                WHERE c.state = 'ACTIVE'
                """, (rs, _) -> new int[] {
                rs.getInt("active_count"),
                rs.getInt("syncing_count"),
                rs.getInt("failing_count")
        }, ts, ts, ts);
        var cleanupCounts = db.queryForObject("""
                SELECT
                    COUNT(*) FILTER (WHERE failure_count = 0) AS pending_count,
                    COUNT(*) FILTER (WHERE failure_count > 0) AS failing_count
                FROM youtube_subscription_cleanup
                WHERE expires_at > ?
                """, (rs, _) -> new int[] {
                rs.getInt("pending_count"),
                rs.getInt("failing_count")
        }, ts);
        return new HealthCounts(
                sourceCounts[0], sourceCounts[1], sourceCounts[2], sourceCounts[2],
                cleanupCounts[0], cleanupCounts[1], cleanupCounts[1]);
    }

    @Transactional(timeout = 5)
    void receive(UUID id, Set<String> videoIds, Instant now) {
        if (videoIds.isEmpty()) return;
        var active = db.queryForList("""
                SELECT s.id FROM youtube_notification_source s JOIN guild_claim c USING (guild_id, enrollment)
                WHERE s.id = ? AND c.state = 'ACTIVE' AND s.lease_expires_at > ? FOR UPDATE OF c
                """, UUID.class, id, Timestamp.from(now));
        if (active.isEmpty()) return;
        for (String videoId : videoIds) receiveVideo(id, videoId, now);
    }

    Optional<Delivery> claimDelivery(Instant now, Instant retryAt) {
        return db.query("""
                WITH due AS (
                    SELECT d.enrollment, d.youtube_channel_id, d.video_id FROM youtube_delivery d
                    JOIN youtube_notification_source s ON s.id = d.source_id
                    JOIN guild_claim c ON c.enrollment = s.enrollment AND c.guild_id = s.guild_id
                    WHERE c.state = 'ACTIVE' AND s.verified_at IS NOT NULL
                      AND d.phase IN ('CHECK', 'WATCH', 'SENDING') AND d.next_at <= ?
                    ORDER BY d.next_at, d.enrollment, d.youtube_channel_id, d.video_id
                    LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE youtube_delivery d SET attempt_id = ?, next_at = ?
                FROM due WHERE (d.enrollment, d.youtube_channel_id, d.video_id)
                             = (due.enrollment, due.youtube_channel_id, due.video_id)
                RETURNING d.source_id, d.video_id, d.phase, d.attempt_id, d.watch_until,
                          d.send_started_at, d.discord_channel_id
                """, (rs, _) -> new Delivery(rs.getObject("source_id", UUID.class), rs.getString("video_id"),
                Phase.valueOf(rs.getString("phase")), rs.getObject("attempt_id", UUID.class),
                instant(rs.getTimestamp("watch_until")), instant(rs.getTimestamp("send_started_at")),
                rs.getString("discord_channel_id")),
                Timestamp.from(now), UUID.randomUUID(), Timestamp.from(retryAt)).stream().findFirst();
    }

    boolean startSend(Delivery delivery, String channelId, Instant now, Instant recoverAt) {
        return db.update("""
                UPDATE youtube_delivery SET phase = 'SENDING', send_started_at = ?, discord_channel_id = ?, next_at = ?
                WHERE source_id = ? AND video_id = ? AND attempt_id = ? AND phase IN ('CHECK', 'WATCH')
                """, Timestamp.from(now), channelId, Timestamp.from(recoverAt), delivery.sourceId(),
                delivery.videoId(), delivery.attemptId()) == 1;
    }

    void watch(Delivery delivery, Instant next, Instant deadline) {
        db.update("""
                UPDATE youtube_delivery SET phase = 'WATCH', next_at = ?, watch_until = ?, attempt_id = NULL
                WHERE source_id = ? AND video_id = ? AND attempt_id = ?
                """, Timestamp.from(next), Timestamp.from(deadline), delivery.sourceId(),
                delivery.videoId(), delivery.attemptId());
    }

    boolean stillSending(Delivery delivery) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM youtube_delivery
                WHERE source_id = ? AND video_id = ? AND attempt_id = ? AND phase = 'SENDING')
                """, Boolean.class, delivery.sourceId(), delivery.videoId(), delivery.attemptId()));
    }

    void finish(Delivery delivery, Phase phase, Instant next, @Nullable String messageId) {
        db.update("""
                UPDATE youtube_delivery SET phase = ?, next_at = ?, discord_message_id = ?, attempt_id = NULL
                WHERE source_id = ? AND video_id = ? AND attempt_id = ?
                """, phase.name(), Timestamp.from(next), messageId, delivery.sourceId(), delivery.videoId(), delivery.attemptId());
    }

    void retrySend(Delivery delivery, Instant next, int maxAttempts) {
        db.update("""
                UPDATE youtube_delivery SET send_failures = send_failures + 1, next_at = ?, attempt_id = NULL,
                    phase = CASE WHEN send_failures + 1 < ? THEN 'CHECK' ELSE 'FAILED' END
                WHERE source_id = ? AND video_id = ? AND attempt_id = ? AND phase = 'SENDING'
                """, Timestamp.from(next), maxAttempts, delivery.sourceId(), delivery.videoId(), delivery.attemptId());
    }

    private void scheduleCleanup(Source source, Instant now) {
        if (source.callbackUrl().startsWith(PENDING_CALLBACK_PREFIX)) {
            return;
        }
        Instant cleanupExpiry;
        if (source.expiresAt() != null) {
            if (!source.expiresAt().isAfter(now)) {
                return;
            }
            cleanupExpiry = source.expiresAt();
        } else if (source.requestedAt() != null) {
            cleanupExpiry = now.plus(UNVERIFIED_CLEANUP_TTL);
        } else {
            return;
        }
        db.update("""
                INSERT INTO youtube_subscription_cleanup
                    (callback_id, youtube_channel_id, callback_url, expires_at, next_request_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (callback_id) DO NOTHING
                """, source.callbackId(), source.channelId(), source.callbackUrl(),
                Timestamp.from(cleanupExpiry), Timestamp.from(now));
    }

    private void receiveVideo(UUID id, String videoId, Instant now) {
        db.update("""
                INSERT INTO youtube_delivery (enrollment, youtube_channel_id, video_id, source_id, phase, next_at)
                SELECT s.enrollment, s.youtube_channel_id, ?, s.id, 'CHECK', ?
                FROM youtube_notification_source s JOIN guild_claim c USING (guild_id, enrollment)
                WHERE s.id = ? AND c.state = 'ACTIVE' AND s.lease_expires_at > ?
                ON CONFLICT (enrollment, youtube_channel_id, video_id) DO UPDATE
                SET source_id = EXCLUDED.source_id, phase = 'CHECK', next_at = EXCLUDED.next_at, send_failures = 0,
                    attempt_id = NULL, watch_until = NULL
                WHERE youtube_delivery.phase IN ('WAIT_WEBHOOK', 'FAILED')
                   OR youtube_delivery.phase = 'WATCH'
                   OR (youtube_delivery.phase = 'CHECK' AND youtube_delivery.attempt_id IS NOT NULL)
                   OR (youtube_delivery.source_id <> EXCLUDED.source_id AND youtube_delivery.phase = 'CHECK')
                """, videoId, Timestamp.from(now), id, Timestamp.from(now));
    }

    private record FailureRow(UUID id, int failureCount) {}
}
