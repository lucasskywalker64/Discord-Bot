package com.github.lucasskywalker64.guild.twitch;

import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TwitchNotificationRepository {

    private final JdbcTemplate db;
    private final EventSubSubscriptionRepository subscriptions;

    public TwitchNotificationRepository(JdbcTemplate db, EventSubSubscriptionRepository subscriptions) {
        this.db = db;
        this.subscriptions = subscriptions;
    }

    public boolean lockActiveGuildEnrollment(String guildId, UUID enrollment) {
        var found = db.query("""
                SELECT 1 FROM guild_claim c
                JOIN guild_configuration g ON g.guild_id = c.guild_id
                WHERE c.guild_id = ? AND c.enrollment = ? AND c.state = 'ACTIVE'
                FOR UPDATE OF c, g
                """, (rs, _) -> rs.getInt(1), guildId, enrollment);
        return !found.isEmpty();
    }

    public List<SourceRecord> findByGuild(String guildId) {
        return db.query("""
                SELECT s.guild_id, s.twitch_user_id, i.login, s.channel_id, s.message, s.role_id, s.version
                FROM twitch_notification_source s
                JOIN twitch_identity i ON i.twitch_user_id = s.twitch_user_id
                WHERE s.guild_id = ?
                ORDER BY LOWER(i.login) ASC, s.twitch_user_id ASC
                """, (rs, _) -> new SourceRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getInt(7)
        ), guildId);
    }

    public List<String> findLoginsByGuildPrefix(String guildId, String prefix, int limit) {
        String escaped = escapeLikePrefix(prefix.trim().toLowerCase(Locale.ROOT));
        return db.query("""
                SELECT i.login
                FROM twitch_notification_source s
                JOIN twitch_identity i ON i.twitch_user_id = s.twitch_user_id
                WHERE s.guild_id = ? AND LOWER(i.login) LIKE ? ESCAPE '\\'
                ORDER BY LOWER(i.login) ASC
                LIMIT ?
                """, (rs, _) -> rs.getString(1), guildId, escaped + "%", limit);
    }

    public Optional<SourceRecord> findInGuildByTarget(String guildId, String target) {
        String trimmed = target.trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return db.query("""
                SELECT s.guild_id, s.twitch_user_id, i.login, s.channel_id, s.message, s.role_id, s.version
                FROM twitch_notification_source s
                JOIN twitch_identity i ON i.twitch_user_id = s.twitch_user_id
                WHERE s.guild_id = ?
                  AND (s.twitch_user_id = ? OR LOWER(i.login) = ?)
                LIMIT 1
                """, (rs, _) -> new SourceRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getInt(7)
        ), guildId, trimmed, lower).stream().findFirst();
    }

    public int countByGuild(String guildId) {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM twitch_notification_source WHERE guild_id = ?",
                Integer.class, guildId);
        return count == null ? 0 : count;
    }

    public boolean exists(String guildId, String twitchUserId) {
        return Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM twitch_notification_source WHERE guild_id = ? AND twitch_user_id = ?)",
                Boolean.class, guildId, twitchUserId));
    }

    public void upsertIdentityAndLock(String twitchUserId, String login, Instant now) {
        db.update("""
                INSERT INTO twitch_identity (twitch_user_id, login, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (twitch_user_id) DO UPDATE SET
                    login = excluded.login,
                    updated_at = excluded.updated_at
                """, twitchUserId, login.toLowerCase(Locale.ROOT), Timestamp.from(now));
        db.query("SELECT twitch_user_id FROM twitch_identity WHERE twitch_user_id = ? FOR UPDATE",
                (rs, _) -> rs.getString(1), twitchUserId);
    }

    public boolean insertSourceIfAbsent(String guildId, String twitchUserId, String channelId,
                                        String message, @Nullable String roleId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        int inserted = db.update("""
                INSERT INTO twitch_notification_source (
                    guild_id, twitch_user_id, channel_id, message, role_id, version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 1, ?, ?)
                ON CONFLICT (guild_id, twitch_user_id) DO NOTHING
                """, guildId, twitchUserId, channelId, message, roleId, ts, ts);
        if (inserted == 1) {
            ensureBroadcasterSubscriptionsDesired(twitchUserId, now);
            return true;
        }
        return false;
    }

    public boolean updateSource(String guildId, String twitchUserId, String channelId,
                                String message, @Nullable String roleId,
                                @Nullable Integer expectedVersion, Instant now) {
        if (expectedVersion != null) {
            return db.update("""
                    UPDATE twitch_notification_source
                    SET channel_id = ?, message = ?, role_id = ?, version = version + 1, updated_at = ?
                    WHERE guild_id = ? AND twitch_user_id = ? AND version = ?
                    """, channelId, message, roleId, Timestamp.from(now),
                    guildId, twitchUserId, expectedVersion) == 1;
        }
        return db.update("""
                UPDATE twitch_notification_source
                SET channel_id = ?, message = ?, role_id = ?, version = version + 1, updated_at = ?
                WHERE guild_id = ? AND twitch_user_id = ?
                """, channelId, message, roleId, Timestamp.from(now),
                guildId, twitchUserId) == 1;
    }

    public boolean removeSource(String guildId, String twitchUserId, Instant now) {
        db.query("SELECT twitch_user_id FROM twitch_identity WHERE twitch_user_id = ? FOR UPDATE",
                (rs, _) -> rs.getString(1), twitchUserId);
        int deleted = db.update(
                "DELETE FROM twitch_notification_source WHERE guild_id = ? AND twitch_user_id = ?",
                guildId, twitchUserId);
        if (deleted == 0) {
            return false;
        }
        cancelAnnouncementsForSource(guildId, twitchUserId, now);
        syncBroadcasterSubscriptionsAfterRemoval(twitchUserId, now);
        return true;
    }

    public void detachGuild(String guildId, Instant now) {
        List<String> broadcasters = db.query("""
                SELECT twitch_user_id FROM twitch_notification_source
                WHERE guild_id = ?
                ORDER BY twitch_user_id ASC
                """, (rs, _) -> rs.getString(1), guildId);
        for (String broadcasterId : broadcasters) {
            db.query("SELECT twitch_user_id FROM twitch_identity WHERE twitch_user_id = ? FOR UPDATE",
                    (rs, _) -> rs.getString(1), broadcasterId);
        }
        db.update("DELETE FROM twitch_notification_source WHERE guild_id = ?", guildId);
        cancelAnnouncementsForGuild(guildId, now);
        for (String broadcasterId : broadcasters) {
            syncBroadcasterSubscriptionsAfterRemoval(broadcasterId, now);
        }
    }

    public List<ActiveFollower> findActiveFollowersForBroadcaster(String broadcasterUserId) {
        return db.query("""
                SELECT s.guild_id, s.channel_id, s.message, s.role_id
                FROM twitch_notification_source s
                JOIN guild_claim c ON c.guild_id = s.guild_id
                WHERE s.twitch_user_id = ? AND c.state = 'ACTIVE'
                ORDER BY s.guild_id ASC
                FOR SHARE OF s
                """, (rs, _) -> new ActiveFollower(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4)
        ), broadcasterUserId);
    }

    public Optional<LockedIdentity> lockIdentityForWebhook(String twitchUserId,
                                                           @Nullable String login,
                                                           Instant now) {
        List<LockedIdentity> rows = db.query("""
                SELECT twitch_user_id, login, last_offline_at
                FROM twitch_identity
                WHERE twitch_user_id = ?
                FOR UPDATE
                """, (rs, _) -> new LockedIdentity(
                rs.getString(1),
                rs.getString(2),
                rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant()
        ), twitchUserId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        var locked = rows.getFirst();
        if (login != null && !login.isBlank()) {
            String normalized = login.toLowerCase(Locale.ROOT);
            if (!normalized.equals(locked.login())) {
                db.update("""
                        UPDATE twitch_identity
                        SET login = ?, updated_at = ?
                        WHERE twitch_user_id = ?
                        """, normalized, Timestamp.from(now), twitchUserId);
            }
        }
        return Optional.of(locked);
    }

    public void recordIdentityOfflineAt(String twitchUserId, Instant offlineAt, Instant now) {
        Timestamp offlineTs = Timestamp.from(offlineAt);
        db.update("""
                UPDATE twitch_identity
                SET last_offline_at = GREATEST(COALESCE(last_offline_at, CAST(? AS TIMESTAMPTZ)), CAST(? AS TIMESTAMPTZ)),
                    updated_at = ?
                WHERE twitch_user_id = ?
                """, offlineTs, offlineTs, Timestamp.from(now), twitchUserId);
    }

    private static String escapeLikePrefix(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private void ensureBroadcasterSubscriptionsDesired(String broadcasterUserId, Instant now) {
        Map<String, String> condition = Map.of("broadcaster_user_id", broadcasterUserId);
        subscriptions.ensureDesired(
                TwitchNotificationConstants.EVENT_STREAM_ONLINE,
                TwitchNotificationConstants.EVENT_VERSION_1,
                broadcasterUserId, condition, now);
        subscriptions.ensureDesired(
                TwitchNotificationConstants.EVENT_STREAM_OFFLINE,
                TwitchNotificationConstants.EVENT_VERSION_1,
                broadcasterUserId, condition, now);
    }

    private void syncBroadcasterSubscriptionsAfterRemoval(String broadcasterUserId, Instant now) {
        boolean stillFollowed = Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM twitch_notification_source WHERE twitch_user_id = ?)",
                Boolean.class, broadcasterUserId));
        if (!stillFollowed) {
            Map<String, String> condition = Map.of("broadcaster_user_id", broadcasterUserId);
            subscriptions.markUndesired(TwitchNotificationConstants.EVENT_STREAM_ONLINE, condition, now);
            subscriptions.markUndesired(TwitchNotificationConstants.EVENT_STREAM_OFFLINE, condition, now);
        }
    }

    private void cancelAnnouncementsForSource(String guildId, String twitchUserId, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET state = 'CANCELLED',
                    thumbnail_refresh_at = NULL,
                    vod_next_check_at = NULL,
                    retry_at = NULL,
                    lease_until = NULL,
                    updated_at = ?
                WHERE guild_id = ? AND twitch_user_id = ?
                  AND state IN ('PENDING_SEND', 'LIVE', 'OFFLINE_PENDING')
                """, Timestamp.from(now), guildId, twitchUserId);
    }

    private void cancelAnnouncementsForGuild(String guildId, Instant now) {
        db.update("""
                UPDATE twitch_stream_announcement
                SET state = 'CANCELLED',
                    thumbnail_refresh_at = NULL,
                    vod_next_check_at = NULL,
                    retry_at = NULL,
                    lease_until = NULL,
                    updated_at = ?
                WHERE guild_id = ?
                  AND state IN ('PENDING_SEND', 'LIVE', 'OFFLINE_PENDING')
                """, Timestamp.from(now), guildId);
    }

    public record SourceRecord(
            String guildId,
            String twitchUserId,
            String login,
            String channelId,
            String message,
            @Nullable String roleId,
            int version
    ) {}

    public record ActiveFollower(
            String guildId,
            String channelId,
            String message,
            @Nullable String roleId
    ) {}

    public record LockedIdentity(
            String twitchUserId,
            String login,
            @Nullable Instant lastOfflineAt
    ) {}
}
