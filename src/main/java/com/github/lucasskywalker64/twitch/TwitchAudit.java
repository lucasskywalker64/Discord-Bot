package com.github.lucasskywalker64.twitch;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

final class TwitchAudit {
    private TwitchAudit() {
    }

    static void record(JdbcTemplate db, Instant occurredAt, Entry entry) {
        db.update("""
                INSERT INTO twitch_audit
                    (occurred_at, account_id, discord_id, twitch_user_id, previous_twitch_user_id,
                     binding_id, action, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, Timestamp.from(occurredAt), entry.accountId(), entry.discordId(), entry.twitchUserId(),
                entry.previousTwitchUserId(), entry.bindingId(), entry.action(), entry.outcome());
    }

    record Entry(UUID accountId, String discordId, @Nullable String twitchUserId,
                 @Nullable String previousTwitchUserId, @Nullable UUID bindingId,
                 String action, String outcome) {
    }
}
