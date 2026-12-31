package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class CheckInRewardRepository {

    private final JdbcTemplate db;

    public CheckInRewardRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<CheckInRewardRecord> findByBroadcaster(String broadcasterUserId) {
        return db.query("""
                SELECT broadcaster_user_id, reward_id, reward_title, required_count, duration_days, version
                FROM twitch_checkin_reward
                WHERE broadcaster_user_id = ?
                ORDER BY LOWER(reward_title) ASC, reward_id ASC
                """, (rs, _) -> new CheckInRewardRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getInt(4),
                rs.getInt(5),
                rs.getInt(6)), broadcasterUserId);
    }

    public Optional<CheckInRewardRecord> findByBroadcasterAndReward(String broadcasterUserId, String rewardId) {
        return db.query("""
                SELECT broadcaster_user_id, reward_id, reward_title, required_count, duration_days, version
                FROM twitch_checkin_reward
                WHERE broadcaster_user_id = ? AND reward_id = ?
                """, (rs, _) -> new CheckInRewardRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getInt(4),
                rs.getInt(5),
                rs.getInt(6)), broadcasterUserId, rewardId).stream().findFirst();
    }

    public boolean insertIfAbsent(String broadcasterUserId, String rewardId, String rewardTitle,
                                  int requiredCount, int durationDays, Instant now) {
        Timestamp ts = Timestamp.from(now);
        int inserted = db.update("""
                INSERT INTO twitch_checkin_reward (
                    broadcaster_user_id, reward_id, reward_title, required_count, duration_days,
                    version, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, 1, ?, ?)
                ON CONFLICT (broadcaster_user_id, reward_id) DO NOTHING
                """, broadcasterUserId, rewardId, truncateTitle(rewardTitle), requiredCount, durationDays, ts, ts);
        return inserted == 1;
    }

    public boolean update(String broadcasterUserId, String rewardId, @Nullable String refreshedTitle,
                          int requiredCount, int durationDays, @Nullable Integer expectedVersion, Instant now) {
        Timestamp ts = Timestamp.from(now);
        String titleUpdate = refreshedTitle == null ? null : truncateTitle(refreshedTitle);
        if (expectedVersion != null) {
            return db.update("""
                    UPDATE twitch_checkin_reward
                    SET reward_title = COALESCE(CAST(? AS VARCHAR), reward_title),
                        required_count = ?,
                        duration_days = ?,
                        version = version + 1,
                        updated_at = ?
                    WHERE broadcaster_user_id = ? AND reward_id = ? AND version = ?
                    """, titleUpdate, requiredCount, durationDays, ts,
                    broadcasterUserId, rewardId, expectedVersion) == 1;
        }
        return db.update("""
                UPDATE twitch_checkin_reward
                SET reward_title = COALESCE(CAST(? AS VARCHAR), reward_title),
                    required_count = ?,
                    duration_days = ?,
                    version = version + 1,
                    updated_at = ?
                WHERE broadcaster_user_id = ? AND reward_id = ?
                """, titleUpdate, requiredCount, durationDays, ts, broadcasterUserId, rewardId) == 1;
    }

    public void updateTitleIfChanged(String broadcasterUserId, String rewardId, String title, Instant now) {
        String truncated = truncateTitle(title);
        db.update("""
                UPDATE twitch_checkin_reward
                SET reward_title = ?, updated_at = ?
                WHERE broadcaster_user_id = ? AND reward_id = ? AND reward_title <> ?
                """, truncated, Timestamp.from(now), broadcasterUserId, rewardId, truncated);
    }

    public boolean delete(String broadcasterUserId, String rewardId) {
        return db.update("""
                DELETE FROM twitch_checkin_reward
                WHERE broadcaster_user_id = ? AND reward_id = ?
                """, broadcasterUserId, rewardId) == 1;
    }

    public Optional<UUID> findActiveGuildOwnerAccountId(String guildId, UUID enrollment) {
        return db.query("""
                SELECT account_id
                FROM guild_claim
                WHERE guild_id = ? AND enrollment = ? AND state = 'ACTIVE'
                """, (rs, _) -> rs.getObject(1, UUID.class), guildId, enrollment).stream().findFirst();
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

    public Optional<ActiveBroadcasterBinding> lockActiveStreamerByBroadcaster(String broadcasterUserId) {
        return db.query("""
                SELECT binding_id, account_id, grant_id
                FROM streamer_link
                WHERE twitch_user_id = ? AND state = 'ACTIVE'
                FOR SHARE
                """, (rs, _) -> new ActiveBroadcasterBinding(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class)), broadcasterUserId).stream().findFirst();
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

    public List<GrantHealthRow> findActiveStreamersForRedemptionSubSync() {
        return db.query("""
                SELECT l.twitch_user_id, g.twitch_client_id, g.scopes, g.status
                FROM streamer_link l
                JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.state = 'ACTIVE'
                """, (rs, _) -> new GrantHealthRow(
                rs.getString(1),
                rs.getString(2),
                TwitchCapability.parseScopes(rs.getString(3)),
                TwitchGrants.Status.valueOf(rs.getString(4))));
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

    public List<String> findDesiredRedemptionSubscriptionBroadcasters() {
        return db.query("""
                SELECT broadcaster_user_id
                FROM twitch_eventsub_subscription
                WHERE subscription_type = ? AND desired = TRUE
                """, (rs, _) -> rs.getString(1), CheckInConstants.EVENT_REDEMPTION_ADD);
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
            int requiredCount,
            int durationDays,
            int version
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

    public record ActiveBroadcasterBinding(UUID bindingId, UUID accountId, UUID grantId) {}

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
            String grantClientId,
            Set<String> scopes,
            TwitchGrants.Status grantStatus
    ) {}
}
