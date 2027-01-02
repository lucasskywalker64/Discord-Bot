package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class CheckInRewardRepository {

    public static final int MAX_REWARDS_PER_BROADCASTER = 100;

    private static final String SELECT_REWARD = """
            SELECT broadcaster_user_id, reward_id, reward_title, mode, vip_enabled, required_count, duration_days,
                   version, created_at, mode_changed_at
            FROM twitch_checkin_reward
            """;

    private final JdbcTemplate db;

    public CheckInRewardRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<CheckInRewardRecord> findByBroadcaster(String broadcasterUserId) {
        return db.query(SELECT_REWARD + """
                WHERE broadcaster_user_id = ?
                ORDER BY LOWER(reward_title) ASC, reward_id ASC
                LIMIT ?
                """, (rs, _) -> readReward(rs), broadcasterUserId, MAX_REWARDS_PER_BROADCASTER);
    }

    public Optional<CheckInRewardRecord> lockReward(String broadcasterUserId, String rewardId) {
        return db.query(SELECT_REWARD + """
                WHERE broadcaster_user_id = ? AND reward_id = ?
                FOR UPDATE
                """, (rs, _) -> readReward(rs), broadcasterUserId, rewardId).stream().findFirst();
    }

    private static CheckInRewardRecord readReward(ResultSet rs) throws SQLException {
        TrackingMode mode = TrackingMode.valueOf(rs.getString(4));
        return new CheckInRewardRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                mode,
                mode == TrackingMode.CHECK_IN && rs.getBoolean(5),
                rs.getObject(6, Integer.class),
                rs.getObject(7, Integer.class),
                rs.getInt(8),
                rs.getTimestamp(9).toInstant(),
                rs.getTimestamp(10).toInstant());
    }

    public int countByBroadcaster(String broadcasterUserId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM twitch_checkin_reward
                WHERE broadcaster_user_id = ?
                """, Integer.class, broadcasterUserId);
        return count == null ? 0 : count;
    }

    public boolean insertIfAbsent(String broadcasterUserId, String rewardId, String rewardTitle,
                                  TrackingMode mode, boolean vipEnabled, @Nullable Integer requiredCount,
                                  @Nullable Integer durationDays, Instant now) {
        Timestamp ts = Timestamp.from(now);
        boolean storedVipEnabled = mode == TrackingMode.CHECK_IN && vipEnabled;
        int inserted = db.update("""
                INSERT INTO twitch_checkin_reward (
                    broadcaster_user_id, reward_id, reward_title, mode, vip_enabled, required_count, duration_days,
                    created_at, updated_at, mode_changed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (broadcaster_user_id, reward_id) DO NOTHING
                """, broadcasterUserId, rewardId, truncateTitle(rewardTitle), mode.name(), storedVipEnabled,
                requiredCount, durationDays, ts, ts, ts);
        return inserted == 1;
    }

    public void update(CheckInRewardRecord reward, TrackingMode mode, boolean vipEnabled,
                       @Nullable Integer requiredCount, @Nullable Integer durationDays, Instant now) {
        boolean storedVipEnabled = mode == TrackingMode.CHECK_IN && vipEnabled;
        boolean advanceCutoff = reward.mode() != mode
                || (mode == TrackingMode.CHECK_IN && !reward.vipEnabled() && storedVipEnabled);
        db.update("""
                UPDATE twitch_checkin_reward
                SET mode = ?, vip_enabled = ?, required_count = ?, duration_days = ?, version = DEFAULT,
                    updated_at = ?, mode_changed_at = ?
                WHERE broadcaster_user_id = ? AND reward_id = ?
                """, mode.name(), storedVipEnabled, requiredCount, durationDays, Timestamp.from(now),
                Timestamp.from(advanceCutoff ? now : reward.modeChangedAt()),
                reward.broadcasterUserId(), reward.rewardId());
    }

    public void updateTitleIfChanged(String broadcasterUserId, String rewardId, String title, Instant now) {
        String truncated = truncateTitle(title);
        db.update("""
                UPDATE twitch_checkin_reward
                SET reward_title = ?, updated_at = ?
                WHERE broadcaster_user_id = ? AND reward_id = ? AND reward_title <> ?
                """, truncated, Timestamp.from(now), broadcasterUserId, rewardId, truncated);
    }

    public void delete(String broadcasterUserId, String rewardId) {
        db.update("""
                DELETE FROM twitch_checkin_reward
                WHERE broadcaster_user_id = ? AND reward_id = ?
                """, broadcasterUserId, rewardId);
    }

    public Optional<GuildOwnerAccount> findActiveGuildOwner(String guildId, UUID enrollment) {
        return db.query("""
                SELECT c.account_id, a.discord_id
                FROM guild_claim c
                JOIN dashboard_account a ON a.id = c.account_id
                WHERE c.guild_id = ? AND c.enrollment = ? AND c.state = 'ACTIVE'
                """, (rs, _) -> new GuildOwnerAccount(
                rs.getObject(1, UUID.class),
                rs.getString(2)), guildId, enrollment).stream().findFirst();
    }

    private static final String SELECT_STREAMER_FOR_ACCOUNT = """
            SELECT l.binding_id, l.account_id, l.twitch_user_id, i.login, l.grant_id, l.state,
                   g.twitch_client_id, g.scopes, g.status, g.status_reason
            FROM streamer_link l
            JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
            JOIN twitch_grant g ON g.id = l.grant_id
            WHERE l.account_id = ?
            ORDER BY CASE l.state
                WHEN 'ACTIVE' THEN 0
                WHEN 'DEACTIVATING' THEN 1
                WHEN 'ACTIVATING' THEN 2
                ELSE 3
            END
            LIMIT 1
            """;

    private static final String SELECT_STREAMER_FOR_ACCOUNT_LOCKED = """
            SELECT l.binding_id, l.account_id, l.twitch_user_id, i.login, l.grant_id, l.state,
                   g.twitch_client_id, g.scopes, g.status, g.status_reason
            FROM streamer_link l
            JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
            JOIN twitch_grant g ON g.id = l.grant_id
            WHERE l.account_id = ?
            ORDER BY CASE l.state
                WHEN 'ACTIVE' THEN 0
                WHEN 'DEACTIVATING' THEN 1
                WHEN 'ACTIVATING' THEN 2
                ELSE 3
            END
            LIMIT 1
            FOR SHARE OF l
            """;

    public Optional<ActiveStreamerContext> findStreamerForAccount(UUID accountId, boolean lockForShare) {
        String sql = lockForShare ? SELECT_STREAMER_FOR_ACCOUNT_LOCKED : SELECT_STREAMER_FOR_ACCOUNT;
        return db.query(sql, (rs, _) -> new ActiveStreamerContext(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getString(4),
                rs.getObject(5, UUID.class),
                rs.getString(6),
                rs.getString(7),
                TwitchCapability.parseScopes(rs.getString(8)),
                TwitchGrants.Status.valueOf(rs.getString(9)),
                rs.getString(10)), accountId).stream().findFirst();
    }

    public boolean hasTransitioningStreamer(UUID accountId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM streamer_link
                    WHERE account_id = ? AND state IN ('DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')
                )
                """, Boolean.class, accountId));
    }

    /**
     * Locks {@code dashboard_account} (FOR KEY SHARE) before {@code streamer_link} (FOR SHARE)
     * to match {@code StreamerLinks}/{@code StreamerProgress} lock order and prevent deadlocks
     * when inserting into {@code twitch_chat_outbox} (which references {@code dashboard_account}).
     */
    public Optional<ActiveBroadcasterBinding> lockActiveStreamerByBroadcaster(String broadcasterUserId) {
        UUID accountId = db.query("""
                SELECT account_id
                FROM streamer_link
                WHERE twitch_user_id = ? AND state = 'ACTIVE'
                """, (rs, _) -> rs.getObject(1, UUID.class), broadcasterUserId).stream().findFirst().orElse(null);
        if (accountId == null) {
            return Optional.empty();
        }
        db.query("SELECT id FROM dashboard_account WHERE id = ? FOR KEY SHARE",
                (rs, _) -> rs.getObject(1, UUID.class), accountId);
        return db.query("""
                SELECT l.binding_id, l.account_id, l.grant_id, l.updated_at,
                       g.twitch_client_id, g.scopes, g.status
                FROM streamer_link l
                JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.twitch_user_id = ? AND l.account_id = ? AND l.state = 'ACTIVE'
                FOR SHARE OF l
                """, (rs, _) -> new ActiveBroadcasterBinding(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getTimestamp(4).toInstant(),
                rs.getString(5),
                TwitchCapability.parseScopes(rs.getString(6)),
                TwitchGrants.Status.valueOf(rs.getString(7))), broadcasterUserId, accountId).stream().findFirst();
    }

    public Optional<RedemptionSubscriptionRow> findRedemptionSubscription(String broadcasterUserId) {
        return db.query("""
                SELECT desired, remote_subscription_id, twitch_client_id
                FROM twitch_eventsub_subscription
                WHERE subscription_type = ? AND broadcaster_user_id = ?
                LIMIT 1
                """, (rs, _) -> new RedemptionSubscriptionRow(
                rs.getBoolean(1),
                rs.getString(2),
                rs.getString(3)), CheckInConstants.EVENT_REDEMPTION_ADD, broadcasterUserId).stream().findFirst();
    }

    public Optional<UUID> findChatAssignmentId(UUID accountId, UUID streamerBindingId) {
        return db.query("""
                SELECT assignment_id
                FROM chat_assignment
                WHERE account_id = ? AND streamer_binding_id = ?
                """, (rs, _) -> rs.getObject(1, UUID.class), accountId, streamerBindingId).stream().findFirst();
    }

    public Optional<ChatStateRow> findChatState(UUID accountId, UUID streamerBindingId) {
        return db.query("""
                SELECT c.assignment_id, c.mode, g.twitch_client_id, g.scopes, g.status, g.status_reason, sca.enabled
                FROM chat_assignment c
                JOIN twitch_grant g ON g.id = c.grant_id
                LEFT JOIN shared_chat_account sca ON sca.id = 1
                WHERE c.account_id = ? AND c.streamer_binding_id = ?
                """, (rs, _) -> new ChatStateRow(
                rs.getObject(1, UUID.class),
                ChatAssignments.ChatMode.valueOf(rs.getString(2)),
                rs.getString(3),
                TwitchCapability.parseScopes(rs.getString(4)),
                TwitchGrants.Status.valueOf(rs.getString(5)),
                rs.getString(6),
                rs.getObject(7, Boolean.class)), accountId, streamerBindingId).stream().findFirst();
    }

    public List<GrantHealthRow> findMissingRedemptionSubCandidates(String activeClientId,
                                                                   String afterBroadcasterId,
                                                                   int limit) {
        return db.query("""
                SELECT l.twitch_user_id, g.twitch_client_id, g.scopes, g.status
                FROM streamer_link l
                JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.state = 'ACTIVE'
                  AND g.status = 'ACTIVE'
                  AND g.twitch_client_id = ?
                  AND NOT EXISTS (
                      SELECT 1 FROM twitch_eventsub_subscription s
                      WHERE s.subscription_type = ?
                        AND s.broadcaster_user_id = l.twitch_user_id
                        AND s.desired = TRUE
                  )
                  AND l.twitch_user_id > ?
                ORDER BY l.twitch_user_id ASC
                LIMIT ?
                """, (rs, _) -> new GrantHealthRow(
                rs.getString(1),
                rs.getString(2),
                TwitchCapability.parseScopes(rs.getString(3)),
                TwitchGrants.Status.valueOf(rs.getString(4))),
                activeClientId, CheckInConstants.EVENT_REDEMPTION_ADD, afterBroadcasterId, limit);
    }

    public Optional<GrantHealthRow> findGrantHealth(UUID grantId) {
        return db.query("""
                SELECT twitch_user_id, twitch_client_id, scopes, status
                FROM twitch_grant
                WHERE id = ?
                """, (rs, _) -> new GrantHealthRow(
                rs.getString(1),
                rs.getString(2),
                TwitchCapability.parseScopes(rs.getString(3)),
                TwitchGrants.Status.valueOf(rs.getString(4))), grantId).stream().findFirst();
    }

    public List<GrantHealthRow> findDesiredRedemptionSubCandidates(String afterBroadcasterId, int limit) {
        return db.query("""
                SELECT s.broadcaster_user_id, g.twitch_client_id, g.scopes, g.status
                FROM twitch_eventsub_subscription s
                LEFT JOIN streamer_link l
                  ON l.twitch_user_id = s.broadcaster_user_id AND l.state = 'ACTIVE'
                LEFT JOIN twitch_grant g ON g.id = l.grant_id
                WHERE s.subscription_type = ?
                  AND s.desired = TRUE
                  AND s.broadcaster_user_id > ?
                ORDER BY s.broadcaster_user_id ASC
                LIMIT ?
                """, (rs, _) -> {
            String rawStatus = rs.getString(4);
            return new GrantHealthRow(
                    rs.getString(1),
                    rs.getString(2),
                    TwitchCapability.parseScopes(rs.getString(3)),
                    rawStatus == null ? null : TwitchGrants.Status.valueOf(rawStatus));
        }, CheckInConstants.EVENT_REDEMPTION_ADD, afterBroadcasterId, limit);
    }

    private static String truncateTitle(String title) {
        String trimmed = title.strip();
        return trimmed.length() <= CheckInConstants.MAX_REWARD_TITLE_LENGTH
                ? trimmed
                : trimmed.substring(0, CheckInConstants.MAX_REWARD_TITLE_LENGTH);
    }

    public record CheckInRewardRecord(
            String broadcasterUserId,
            String rewardId,
            String rewardTitle,
            TrackingMode mode,
            boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays,
            int version,
            Instant createdAt,
            Instant modeChangedAt
    ) {}

    public record ActiveStreamerContext(
            UUID bindingId,
            UUID accountId,
            String twitchUserId,
            String login,
            UUID grantId,
            String state,
            String grantClientId,
            Set<String> scopes,
            TwitchGrants.Status grantStatus,
            @Nullable String grantStatusReason
    ) {}

    public record ActiveBroadcasterBinding(
            UUID bindingId,
            UUID accountId,
            UUID grantId,
            Instant activatedAt,
            String grantClientId,
            Set<String> scopes,
            TwitchGrants.Status grantStatus
    ) {}

    public record RedemptionSubscriptionRow(
            boolean desired,
            @Nullable String remoteSubscriptionId,
            @Nullable String twitchClientId
    ) {}

    public record ChatStateRow(
            UUID assignmentId,
            ChatAssignments.ChatMode mode,
            String grantClientId,
            Set<String> scopes,
            TwitchGrants.Status grantStatus,
            @Nullable String grantStatusReason,
            @Nullable Boolean sharedEnabled
    ) {}

    public record GrantHealthRow(
            String twitchUserId,
            @Nullable String grantClientId,
            Set<String> scopes,
            TwitchGrants.@Nullable Status grantStatus
    ) {}

    public record GuildOwnerAccount(UUID accountId, String discordId) {}
}
