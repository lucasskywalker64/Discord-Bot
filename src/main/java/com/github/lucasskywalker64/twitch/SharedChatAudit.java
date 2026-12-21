package com.github.lucasskywalker64.twitch;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

final class SharedChatAudit {
    private SharedChatAudit() {
    }

    static void record(JdbcTemplate db, Instant occurredAt, Entry entry) {
        db.update("""
                INSERT INTO shared_chat_audit
                    (occurred_at, actor_type, actor_username, twitch_user_id, previous_twitch_user_id,
                     grant_id, affected_consumers, action, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, Timestamp.from(occurredAt), entry.actorType().name(), entry.actorUsername(),
                entry.twitchUserId(), entry.previousTwitchUserId(), entry.grantId(),
                entry.affectedConsumers(), entry.action(), entry.outcome());
    }

    enum ActorType { ADMIN, SYSTEM }

    record Entry(ActorType actorType, @Nullable String actorUsername, @Nullable String twitchUserId,
                 @Nullable String previousTwitchUserId, @Nullable UUID grantId, int affectedConsumers,
                 String action, String outcome) {
    }
}
