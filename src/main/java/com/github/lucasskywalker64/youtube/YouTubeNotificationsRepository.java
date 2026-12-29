package com.github.lucasskywalker64.youtube;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class YouTubeNotificationsRepository {

    private static final String ACTIVE_SOURCE = """
            FROM youtube_notification_source s JOIN guild_claim c USING (guild_id, enrollment)
            WHERE c.state = 'ACTIVE'
            """;
    private static final RowMapper<Source> SOURCE = (rs, _) -> new Source(
            rs.getObject("id", UUID.class), rs.getString("guild_id"), rs.getObject("enrollment", UUID.class),
            rs.getString("youtube_channel_id"), rs.getString("source_name"), rs.getString("destination_id"),
            rs.getString("message"), rs.getString("role_id"), rs.getInt("version"), rs.getString("callback_url"),
            rs.getString("signing_secret"), instant(rs.getTimestamp("verified_at")),
            instant(rs.getTimestamp("lease_expires_at")), rs.getString("subscription_error"));

    private final JdbcTemplate db;

    YouTubeNotificationsRepository(JdbcTemplate db) {
        this.db = db;
    }

    record Source(UUID id, String guildId, UUID enrollment, String channelId, String name, String destinationId,
                  String message, @Nullable String roleId, int version, @JsonIgnore String callbackUrl,
                  @JsonIgnore String secret, @Nullable Instant verifiedAt, @Nullable Instant expiresAt,
                  @Nullable String subscriptionError) {
        @Override
        public String toString() {
            return "YouTube source " + channelId + " in guild " + guildId;
        }

        String topic() {
            return "https://www.youtube.com/xml/feeds/videos.xml?channel_id=" + channelId;
        }

        boolean verified(Instant now) {
            return verifiedAt != null && expiresAt != null && expiresAt.isAfter(now);
        }
    }

    record NewSource(UUID id, String guildId, UUID enrollment, String channelId, String name, String destinationId,
                     String message, @Nullable String roleId, @JsonIgnore String callbackUrl, @JsonIgnore String secret) {
        @Override
        public String toString() {
            return "YouTube source " + channelId + " in guild " + guildId;
        }
    }

    List<Source> list(String guildId, UUID enrollment) {
        return db.query("SELECT s.* " + ACTIVE_SOURCE + " AND s.guild_id = ? AND s.enrollment = ?"
                + " ORDER BY lower(s.source_name), s.youtube_channel_id", SOURCE, guildId, enrollment);
    }

    Optional<Source> find(UUID id) {
        return db.query("SELECT s.* " + ACTIVE_SOURCE + " AND s.id = ?", SOURCE, id).stream().findFirst();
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
                    (id, guild_id, enrollment, youtube_channel_id, source_name, destination_id, message,
                     role_id, callback_url, signing_secret, next_request_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (guild_id, youtube_channel_id) DO NOTHING
                """, source.id(), source.guildId(), source.enrollment(), source.channelId(), source.name(),
                source.destinationId(), source.message(), source.roleId(), source.callbackUrl(), source.secret(),
                Timestamp.from(now)) == 1;
    }

    boolean edit(UUID id, int version, String destination, String message, @Nullable String role) {
        return db.update("""
                UPDATE youtube_notification_source
                SET destination_id = ?, message = ?, role_id = ?, version = nextval('youtube_source_version')
                WHERE id = ? AND version = ?
                """, destination, message, role, id, version) == 1;
    }

    void remove(UUID id) {
        db.update("DELETE FROM youtube_delivery WHERE source_id = ? AND phase IN ('CHECK', 'WATCH', 'WAIT_WEBHOOK', 'FAILED')", id);
        db.update("DELETE FROM youtube_notification_source WHERE id = ?", id);
    }

    Set<UUID> uncertainSources(UUID enrollment) {
        return Set.copyOf(db.queryForList("""
                SELECT s.id FROM youtube_notification_source s
                WHERE s.enrollment = ? AND EXISTS (
                    SELECT 1 FROM youtube_delivery d WHERE d.source_id = s.id AND d.phase = 'UNCERTAIN'
                )
                """, UUID.class, enrollment));
    }

    List<Source> claimPending(Instant now, Instant retryAt, int limit) {
        return db.query("""
                WITH pending AS (
                    SELECT s.id FROM youtube_notification_source s JOIN guild_claim c USING (guild_id, enrollment)
                    WHERE c.state = 'ACTIVE' AND s.verified_at IS NULL AND s.next_request_at <= ?
                    ORDER BY s.next_request_at, s.id LIMIT ? FOR UPDATE OF s SKIP LOCKED
                )
                UPDATE youtube_notification_source s
                SET requested_at = ?, next_request_at = ?, subscription_error = CASE
                    WHEN s.requested_at IS NOT NULL THEN 'YouTube has not verified the subscription. Retrying.'
                END
                FROM pending WHERE pending.id = s.id RETURNING s.*
                """, SOURCE, Timestamp.from(now), limit, Timestamp.from(now), Timestamp.from(retryAt));
    }

    boolean verify(UUID id, Instant now, Instant expiresAt) {
        return db.update("""
                UPDATE youtube_notification_source s
                SET verified_at = ?, lease_expires_at = ?, subscription_error = NULL
                FROM guild_claim c
                WHERE c.guild_id = s.guild_id AND c.enrollment = s.enrollment AND c.state = 'ACTIVE'
                  AND s.id = ? AND s.requested_at IS NOT NULL AND s.verified_at IS NULL
                """, Timestamp.from(now), Timestamp.from(expiresAt), id) == 1;
    }

    void subscriptionFailed(UUID id) {
        db.update("""
                UPDATE youtube_notification_source
                SET subscription_error = 'YouTube could not verify the subscription. Retrying.'
                WHERE id = ? AND requested_at IS NOT NULL AND verified_at IS NULL
                """, id);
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

    enum Phase { CHECK, WATCH, SENDING, SENT, WAIT_WEBHOOK, UNCERTAIN, FAILED }

    record Delivery(UUID sourceId, String videoId, Phase phase, UUID attemptId, @Nullable Instant watchUntil,
                    @Nullable Instant sendStartedAt, @Nullable String discordChannelId) {}

    Optional<Delivery> claimDelivery(Instant now, Instant retryAt) {
        return db.query("""
                WITH due AS (
                    SELECT d.enrollment, d.youtube_channel_id, d.video_id FROM youtube_delivery d
                    JOIN youtube_notification_source s ON s.id = d.source_id
                    JOIN guild_claim c ON c.enrollment = s.enrollment AND c.guild_id = s.guild_id
                    WHERE c.state = 'ACTIVE' AND s.lease_expires_at > ?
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
                Timestamp.from(now), Timestamp.from(now), UUID.randomUUID(), Timestamp.from(retryAt)).stream().findFirst();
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

    static @Nullable Instant instant(@Nullable Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
