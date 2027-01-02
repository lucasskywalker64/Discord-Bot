package com.github.lucasskywalker64.twitch.checkin;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;

/**
 * Permanent Twitch redemption event deduplication and atomic per-user redemption counter.
 * Designed for reuse by both check-in rewards (#71) and leaderboard/FIRST rewards (#72).
 */
@Repository
public class TwitchRedemptionRepository {

    private final JdbcTemplate db;

    public TwitchRedemptionRepository(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * Permanently records {@code event.redemptionId()} and atomically increments the user's count
     * for {@code (broadcasterUserId, rewardId, twitchUserId)}. Must be called within a write transaction.
     *
     * @return the new redemption count if this redemption ID had not been processed before, or empty if duplicate
     */
    public OptionalInt recordAndIncrement(RedemptionEvent event, Instant processedAt) {
        Timestamp redeemedTs = Timestamp.from(event.redeemedAt());
        Timestamp processedTs = Timestamp.from(processedAt);
        int inserted = db.update("""
                INSERT INTO twitch_redemption_event (
                    redemption_id, broadcaster_user_id, reward_id, twitch_user_id,
                    twitch_user_login, twitch_user_name, reward_title, redeemed_at, processed_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (redemption_id) DO NOTHING
                """,
                event.redemptionId(),
                event.broadcasterUserId(),
                event.rewardId(),
                event.twitchUserId(),
                event.twitchUserLogin(),
                truncate(event.twitchUserName(), 128),
                truncate(event.rewardTitle(), CheckInConstants.MAX_REWARD_TITLE_LENGTH),
                redeemedTs,
                processedTs);
        if (inserted != 1) {
            return OptionalInt.empty();
        }
        Integer count = db.queryForObject("""
                INSERT INTO twitch_redemption_count (
                    broadcaster_user_id, reward_id, twitch_user_id, redemption_count,
                    last_user_login, last_user_name, updated_at
                ) VALUES (?, ?, ?, 1, ?, ?, ?)
                ON CONFLICT (broadcaster_user_id, reward_id, twitch_user_id) DO UPDATE SET
                    redemption_count = twitch_redemption_count.redemption_count + 1,
                    last_user_login = COALESCE(EXCLUDED.last_user_login, twitch_redemption_count.last_user_login),
                    last_user_name = EXCLUDED.last_user_name,
                    updated_at = EXCLUDED.updated_at
                RETURNING redemption_count
                """,
                Integer.class,
                event.broadcasterUserId(),
                event.rewardId(),
                event.twitchUserId(),
                event.twitchUserLogin(),
                truncate(event.twitchUserName(), 128),
                processedTs);
        return OptionalInt.of(Objects.requireNonNull(count));
    }

    public int findCount(String broadcasterUserId, String rewardId, String twitchUserId) {
        return db.query("""
                SELECT redemption_count
                FROM twitch_redemption_count
                WHERE broadcaster_user_id = ? AND reward_id = ? AND twitch_user_id = ?
                """, (rs, _) -> rs.getInt(1), broadcasterUserId, rewardId, twitchUserId)
                .stream().findFirst().orElse(0);
    }

    public List<RankedCount> findRanking(String broadcasterUserId, String rewardId, int limit) {
        return db.query("""
                SELECT twitch_user_id, redemption_count
                FROM twitch_redemption_count
                WHERE broadcaster_user_id = ? AND reward_id = ?
                ORDER BY redemption_count DESC
                LIMIT ?
                """, (rs, _) -> new RankedCount(rs.getString(1), rs.getInt(2)), broadcasterUserId, rewardId, limit);
    }

    public record RankedCount(String twitchUserId, int count) {}

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    public record RedemptionEvent(
            String redemptionId,
            String broadcasterUserId,
            String rewardId,
            String rewardTitle,
            String twitchUserId,
            @Nullable String twitchUserLogin,
            String twitchUserName,
            Instant redeemedAt
    ) {}
}
