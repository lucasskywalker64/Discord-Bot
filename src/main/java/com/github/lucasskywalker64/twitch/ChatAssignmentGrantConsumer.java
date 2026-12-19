package com.github.lucasskywalker64.twitch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
class ChatAssignmentGrantConsumer implements TwitchGrantConsumer {
    private final JdbcTemplate db;

    ChatAssignmentGrantConsumer(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public boolean isGrantInUse(UUID grantId) {
        Boolean inUse = db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM chat_assignment WHERE grant_id = ?)",
                Boolean.class, grantId);
        return Boolean.TRUE.equals(inUse);
    }
}
