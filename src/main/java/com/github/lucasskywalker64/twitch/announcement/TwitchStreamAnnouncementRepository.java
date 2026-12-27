package com.github.lucasskywalker64.twitch.announcement;

import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public class TwitchStreamAnnouncementRepository {

    public static final String STATE_PENDING_SEND = "PENDING_SEND";
    public static final String STATE_LIVE = "LIVE";
    public static final String STATE_OFFLINE_PENDING = "OFFLINE_PENDING";
    public static final String STATE_COMPLETED = "COMPLETED";
    public static final String STATE_CANCELLED = "CANCELLED";
    public static final String STATE_EXPIRED = "EXPIRED";
    public static final String STATE_UNVERIFIED = "UNVERIFIED";
    public static final String STATE_FAILED = "FAILED";

    private static final Duration WORKER_LEASE = Duration.ofSeconds(30);

    private static final String SELECT_COLUMNS = """
            SELECT id, guild_id, twitch_user_id, stream_id, channel_id, message_text, role_id,
                   broadcaster_login, broadcaster_name, stream_started_at, stream_title, game_name,
                   game_box_art_url, profile_image_url, thumbnail_url_template, enrichment_attempts,
                   state, discord_message_id, send_attempt_started_at, send_ambiguous,
                   thumbnail_refresh_at, thumbnail_refreshed, offline_at, vod_check_attempts,
                   vod_next_check_at, retry_at, failures, last_error, superseded
            FROM twitch_stream_announcement
            """;

    private final JdbcTemplate db;

    public TwitchStreamAnnouncementRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean enqueueLive(String guildId,
                               String twitchUserId,
                               String streamId,
                               String channelId,
                               String messageText,
                               @Nullable String roleId,
                               String broadcasterLogin,
                               String broadcasterName,
                               Instant streamStartedAt,
                               Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp startedTs = Timestamp.from(streamStartedAt);
        int inserted = db.update("""
                INSERT INTO twitch_stream_announcement (
                    id, guild_id, twitch_user_id, stream_id, channel_id, message_text, role_id,
                    broadcaster_login, broadcaster_name, stream_started_at, state, created_at, updated_at
                )
                SELECT CAST(? AS UUID), CAST(? AS VARCHAR), CAST(? AS VARCHAR), CAST(? AS VARCHAR),
                       CAST(? AS VARCHAR), CAST(? AS VARCHAR), CAST(? AS VARCHAR),
                       CAST(? AS VARCHAR), CAST(? AS VARCHAR), CAST(? AS TIMESTAMPTZ),
                       'PENDING_SEND', CAST(? AS TIMESTAMPTZ), CAST(? AS TIMESTAMPTZ)
                WHERE NOT EXISTS (
                    SELECT 1 FROM twitch_stream_announcement
                    WHERE guild_id = ? AND twitch_user_id = ? AND stream_started_at > ?
                )
                ON CONFLICT (guild_id, twitch_user_id, stream_id) DO NOTHING
                """, UUID.randomUUID(), guildId, twitchUserId, streamId, channelId, messageText, roleId,
                broadcasterLogin, broadcasterName, startedTs, ts, ts,
                guildId, twitchUserId, startedTs);
        if (inserted == 1) {
            db.update("""
                    UPDATE twitch_stream_announcement
                    SET superseded = TRUE,
                        state = CASE WHEN state = 'PENDING_SEND' THEN 'CANCELLED' ELSE state END,
                        thumbnail_refresh_at = NULL,
                        updated_at = ?
                    WHERE guild_id = ? AND twitch_user_id = ? AND stream_id <> ?
                      AND stream_started_at <= ?
                      AND NOT superseded
                    """, ts, guildId, twitchUserId, streamId, startedTs);
            return true;
        }
        return false;
    }

    public void recordOfflineForBroadcaster(String twitchUserId, Instant offlineAt, Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp offlineTs = Timestamp.from(offlineAt);
        Timestamp firstVodCheck = Timestamp.from(offlineAt.plus(TwitchNotificationConstants.VOD_RECHECK_OFFSETS.getFirst()));
        Timestamp upperBound = Timestamp.from(offlineAt.plusSeconds(1));

        List<AnnouncementRecord> candidates = db.query("""
                SELECT DISTINCT ON (guild_id)
                       id, guild_id, twitch_user_id, stream_id, channel_id, message_text, role_id,
                       broadcaster_login, broadcaster_name, stream_started_at, stream_title, game_name,
                       game_box_art_url, profile_image_url, thumbnail_url_template, enrichment_attempts,
                       state, discord_message_id, send_attempt_started_at, send_ambiguous,
                       thumbnail_refresh_at, thumbnail_refreshed, offline_at, vod_check_attempts,
                       vod_next_check_at, retry_at, failures, last_error, superseded
                FROM twitch_stream_announcement
                WHERE twitch_user_id = ? AND NOT superseded
                ORDER BY guild_id, stream_started_at DESC, created_at DESC
                """, TwitchStreamAnnouncementRepository::mapRow, twitchUserId);

        for (var latest : candidates) {
            if (latest.streamStartedAt().isAfter(upperBound.toInstant())) {
                // This offline event belongs to an older stream; leave the newer stream untouched.
                continue;
            }
            if (STATE_PENDING_SEND.equals(latest.state())) {
                db.update("""
                        UPDATE twitch_stream_announcement
                        SET state = CASE
                                WHEN send_ambiguous OR send_attempt_started_at IS NOT NULL THEN 'PENDING_SEND'
                                ELSE 'CANCELLED'
                            END,
                            offline_at = COALESCE(offline_at, CAST(? AS TIMESTAMPTZ)),
                            retry_at = CASE
                                WHEN send_ambiguous OR send_attempt_started_at IS NOT NULL THEN retry_at
                                ELSE NULL
                            END,
                            thumbnail_refresh_at = NULL,
                            updated_at = ?
                        WHERE id = ? AND state = 'PENDING_SEND'
                        """, offlineTs, ts, latest.id());
            } else if (STATE_LIVE.equals(latest.state()) && latest.offlineAt() == null) {
                db.update("""
                        UPDATE twitch_stream_announcement
                        SET state = 'OFFLINE_PENDING',
                            offline_at = ?,
                            thumbnail_refresh_at = NULL,
                            vod_check_attempts = 0,
                            vod_next_check_at = ?,
                            failures = 0,
                            updated_at = ?
                        WHERE id = ? AND state = 'LIVE' AND offline_at IS NULL
                        """, offlineTs, firstVodCheck, ts, latest.id());
            }
        }
    }

    public List<AnnouncementRecord> claimDuePendingSends(Instant now, int limit) {
        Timestamp ts = Timestamp.from(now);
        Timestamp lease = Timestamp.from(now.plus(WORKER_LEASE));
        return db.query("""
                WITH due AS (
                    SELECT id FROM twitch_stream_announcement
                    WHERE state = 'PENDING_SEND'
                      AND NOT superseded
                      AND (retry_at IS NULL OR retry_at <= ?)
                      AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY created_at ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE twitch_stream_announcement a
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE a.id = due.id
                RETURNING a.id, a.guild_id, a.twitch_user_id, a.stream_id, a.channel_id, a.message_text, a.role_id,
                          a.broadcaster_login, a.broadcaster_name, a.stream_started_at, a.stream_title, a.game_name,
                          a.game_box_art_url, a.profile_image_url, a.thumbnail_url_template, a.enrichment_attempts,
                          a.state, a.discord_message_id, a.send_attempt_started_at, a.send_ambiguous,
                          a.thumbnail_refresh_at, a.thumbnail_refreshed, a.offline_at, a.vod_check_attempts,
                          a.vod_next_check_at, a.retry_at, a.failures, a.last_error, a.superseded
                """, TwitchStreamAnnouncementRepository::mapRow, ts, ts, limit, lease, ts);
    }

    public List<AnnouncementRecord> claimDueThumbnailRefreshes(Instant now, int limit) {
        Timestamp ts = Timestamp.from(now);
        Timestamp lease = Timestamp.from(now.plus(WORKER_LEASE));
        return db.query("""
                WITH due AS (
                    SELECT id FROM twitch_stream_announcement
                    WHERE state = 'LIVE'
                      AND NOT thumbnail_refreshed
                      AND NOT superseded
                      AND discord_message_id IS NOT NULL
                      AND thumbnail_refresh_at IS NOT NULL
                      AND thumbnail_refresh_at <= ?
                      AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY thumbnail_refresh_at ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE twitch_stream_announcement a
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE a.id = due.id
                RETURNING a.id, a.guild_id, a.twitch_user_id, a.stream_id, a.channel_id, a.message_text, a.role_id,
                          a.broadcaster_login, a.broadcaster_name, a.stream_started_at, a.stream_title, a.game_name,
                          a.game_box_art_url, a.profile_image_url, a.thumbnail_url_template, a.enrichment_attempts,
                          a.state, a.discord_message_id, a.send_attempt_started_at, a.send_ambiguous,
                          a.thumbnail_refresh_at, a.thumbnail_refreshed, a.offline_at, a.vod_check_attempts,
                          a.vod_next_check_at, a.retry_at, a.failures, a.last_error, a.superseded
                """, TwitchStreamAnnouncementRepository::mapRow, ts, ts, limit, lease, ts);
    }

    public List<AnnouncementRecord> claimDueOfflineVodChecks(Instant now, int limit) {
        Timestamp ts = Timestamp.from(now);
        Timestamp lease = Timestamp.from(now.plus(WORKER_LEASE));
        return db.query("""
                WITH due AS (
                    SELECT id FROM twitch_stream_announcement
                    WHERE state = 'OFFLINE_PENDING'
                      AND discord_message_id IS NOT NULL
                      AND vod_next_check_at IS NOT NULL
                      AND vod_next_check_at <= ?
                      AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY vod_next_check_at ASC
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE twitch_stream_announcement a
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE a.id = due.id
                RETURNING a.id, a.guild_id, a.twitch_user_id, a.stream_id, a.channel_id, a.message_text, a.role_id,
                          a.broadcaster_login, a.broadcaster_name, a.stream_started_at, a.stream_title, a.game_name,
                          a.game_box_art_url, a.profile_image_url, a.thumbnail_url_template, a.enrichment_attempts,
                          a.state, a.discord_message_id, a.send_attempt_started_at, a.send_ambiguous,
                          a.thumbnail_refresh_at, a.thumbnail_refreshed, a.offline_at, a.vod_check_attempts,
                          a.vod_next_check_at, a.retry_at, a.failures, a.last_error, a.superseded
                """, TwitchStreamAnnouncementRepository::mapRow, ts, ts, limit, lease, ts);
    }

    public void saveEnrichment(UUID id,
                               String streamTitle,
                               @Nullable String gameName,
                               @Nullable String boxArtUrl,
                               @Nullable String profileImageUrl,
                               @Nullable String thumbnailTemplate,
                               int attempts,
                               Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET stream_title = ?,
                    game_name = ?,
                    game_box_art_url = ?,
                    profile_image_url = COALESCE(CAST(? AS TEXT), profile_image_url),
                    thumbnail_url_template = ?,
                    enrichment_attempts = ?,
                    updated_at = ?
                WHERE id = ? AND state = 'PENDING_SEND'
                """, streamTitle, gameName, boxArtUrl, profileImageUrl, thumbnailTemplate,
                attempts, Timestamp.from(now), id);
    }

    public void deferEnrichment(UUID id, int nextAttempts, Instant retryAt, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET enrichment_attempts = ?,
                    retry_at = ?,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'PENDING_SEND'
                """, nextAttempts, Timestamp.from(retryAt), Timestamp.from(now), id);
    }

    public boolean markSendAttemptStarted(UUID id, Instant startedAt) {
        return db.update("""
                UPDATE twitch_stream_announcement
                SET send_attempt_started_at = COALESCE(send_attempt_started_at, CAST(? AS TIMESTAMPTZ)),
                    updated_at = ?
                WHERE id = ?
                  AND state = 'PENDING_SEND'
                  AND NOT superseded
                  AND offline_at IS NULL
                  AND EXISTS(
                      SELECT 1 FROM twitch_notification_source s
                      WHERE s.guild_id = twitch_stream_announcement.guild_id
                        AND s.twitch_user_id = twitch_stream_announcement.twitch_user_id
                  )
                """, Timestamp.from(startedAt), Timestamp.from(startedAt), id) == 1;
    }

    public void markLiveSent(UUID id, String messageId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp refreshAt = Timestamp.from(now.plus(TwitchNotificationConstants.THUMBNAIL_REFRESH_DELAY));
        db.update("""
                UPDATE twitch_stream_announcement
                SET discord_message_id = ?,
                    send_ambiguous = FALSE,
                    state = CASE
                        WHEN offline_at IS NOT NULL AND state IN ('PENDING_SEND', 'CANCELLED') THEN
                            CASE
                                WHEN EXISTS(SELECT 1 FROM twitch_notification_source s
                                            WHERE s.guild_id = twitch_stream_announcement.guild_id
                                              AND s.twitch_user_id = twitch_stream_announcement.twitch_user_id)
                                THEN 'OFFLINE_PENDING'
                                ELSE 'CANCELLED'
                            END
                        WHEN state = 'PENDING_SEND' THEN 'LIVE'
                        ELSE state
                    END,
                    thumbnail_refresh_at = CASE
                        WHEN state = 'PENDING_SEND' AND offline_at IS NULL AND NOT superseded
                        THEN CAST(? AS TIMESTAMPTZ)
                        ELSE NULL
                    END,
                    vod_next_check_at = CASE
                        WHEN offline_at IS NOT NULL AND state IN ('PENDING_SEND', 'CANCELLED')
                             AND EXISTS(SELECT 1 FROM twitch_notification_source s
                                        WHERE s.guild_id = twitch_stream_announcement.guild_id
                                          AND s.twitch_user_id = twitch_stream_announcement.twitch_user_id)
                        THEN offline_at + INTERVAL '2 minutes'
                        ELSE vod_next_check_at
                    END,
                    retry_at = NULL,
                    failures = 0,
                    last_error = NULL,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ?
                """, messageId, refreshAt, ts, id);
    }

    public void markSendAmbiguous(UUID id, String error, int failures, Instant retryAt, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET send_ambiguous = TRUE,
                    failures = ?,
                    last_error = ?,
                    retry_at = ?,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'PENDING_SEND'
                """, failures, truncate(error), Timestamp.from(retryAt), Timestamp.from(now), id);
    }

    public boolean clearAmbiguousAndProceed(UUID id, Instant now) {
        return db.update("""
                UPDATE twitch_stream_announcement
                SET send_ambiguous = FALSE,
                    send_attempt_started_at = ?,
                    updated_at = ?
                WHERE id = ?
                  AND state = 'PENDING_SEND'
                  AND NOT superseded
                  AND offline_at IS NULL
                  AND EXISTS(
                      SELECT 1 FROM twitch_notification_source s
                      WHERE s.guild_id = twitch_stream_announcement.guild_id
                        AND s.twitch_user_id = twitch_stream_announcement.twitch_user_id
                  )
                """, Timestamp.from(now), Timestamp.from(now), id) == 1;
    }

    public void recordPendingSendRetry(UUID id, String error, int nextFailures, Instant retryAt, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET failures = ?,
                    last_error = ?,
                    retry_at = ?,
                    send_attempt_started_at = NULL,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'PENDING_SEND'
                """, nextFailures, truncate(error), Timestamp.from(retryAt), Timestamp.from(now), id);
    }

    public void markTerminal(UUID id, String targetState, @Nullable String error, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET state = ?,
                    last_error = ?,
                    thumbnail_refresh_at = NULL,
                    vod_next_check_at = NULL,
                    retry_at = NULL,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ?
                """, targetState, error == null ? null : truncate(error), Timestamp.from(now), id);
    }

    public void markThumbnailRefreshed(UUID id, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET thumbnail_refreshed = TRUE,
                    thumbnail_refresh_at = NULL,
                    failures = 0,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ?
                """, Timestamp.from(now), id);
    }

    public void retryThumbnailRefresh(UUID id, String error, int nextFailures, Instant nextAt, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET failures = ?,
                    last_error = ?,
                    thumbnail_refresh_at = ?,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'LIVE' AND NOT thumbnail_refreshed
                """, nextFailures, truncate(error), Timestamp.from(nextAt), Timestamp.from(now), id);
    }

    public void scheduleNextVodCheck(UUID id, int nextAttempts, Instant nextAt, @Nullable String error, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET vod_check_attempts = ?,
                    vod_next_check_at = ?,
                    last_error = ?,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'OFFLINE_PENDING'
                """, nextAttempts, Timestamp.from(nextAt), error == null ? null : truncate(error),
                Timestamp.from(now), id);
    }

    public void retryVodTransientFailure(UUID id, int nextFailures, Instant nextAt, String error, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET failures = ?,
                    vod_next_check_at = ?,
                    last_error = ?,
                    lease_until = NULL,
                    updated_at = ?
                WHERE id = ? AND state = 'OFFLINE_PENDING'
                """, nextFailures, Timestamp.from(nextAt), truncate(error), Timestamp.from(now), id);
    }

    public void updateProfileImageIfMissing(UUID id, String profileImageUrl, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET profile_image_url = COALESCE(profile_image_url, CAST(? AS TEXT)),
                    updated_at = ?
                WHERE id = ?
                """, profileImageUrl, Timestamp.from(now), id);
    }

    public List<AnnouncementRecord> findByGuild(String guildId) {
        return db.query(SELECT_COLUMNS + " WHERE guild_id = ? ORDER BY created_at ASC",
                TwitchStreamAnnouncementRepository::mapRow, guildId);
    }

    private static AnnouncementRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new AnnouncementRecord(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getTimestamp(10).toInstant(),
                rs.getString(11),
                rs.getString(12),
                rs.getString(13),
                rs.getString(14),
                rs.getString(15),
                rs.getInt(16),
                rs.getString(17),
                rs.getString(18),
                rs.getTimestamp(19) == null ? null : rs.getTimestamp(19).toInstant(),
                rs.getBoolean(20),
                rs.getTimestamp(21) == null ? null : rs.getTimestamp(21).toInstant(),
                rs.getBoolean(22),
                rs.getTimestamp(23) == null ? null : rs.getTimestamp(23).toInstant(),
                rs.getInt(24),
                rs.getTimestamp(25) == null ? null : rs.getTimestamp(25).toInstant(),
                rs.getTimestamp(26) == null ? null : rs.getTimestamp(26).toInstant(),
                rs.getInt(27),
                rs.getString(28),
                rs.getBoolean(29)
        );
    }

    private static String truncate(String value) {
        String trimmed = value.strip();
        return trimmed.length() <= 250 ? trimmed : trimmed.substring(0, 250);
    }

    public record AnnouncementRecord(
            UUID id,
            String guildId,
            String twitchUserId,
            String streamId,
            String channelId,
            String messageText,
            @Nullable String roleId,
            String broadcasterLogin,
            String broadcasterName,
            Instant streamStartedAt,
            @Nullable String streamTitle,
            @Nullable String gameName,
            @Nullable String gameBoxArtUrl,
            @Nullable String profileImageUrl,
            @Nullable String thumbnailUrlTemplate,
            int enrichmentAttempts,
            String state,
            @Nullable String discordMessageId,
            @Nullable Instant sendAttemptStartedAt,
            boolean sendAmbiguous,
            @Nullable Instant thumbnailRefreshAt,
            boolean thumbnailRefreshed,
            @Nullable Instant offlineAt,
            int vodCheckAttempts,
            @Nullable Instant vodNextCheckAt,
            @Nullable Instant retryAt,
            int failures,
            @Nullable String lastError,
            boolean superseded
    ) {}
}
