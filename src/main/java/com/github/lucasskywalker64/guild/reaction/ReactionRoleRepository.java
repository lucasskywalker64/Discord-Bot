package com.github.lucasskywalker64.guild.reaction;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Repository
public class ReactionRoleRepository {

    private final JdbcTemplate db;

    public ReactionRoleRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<ReactionRoleMapping> findByGuild(String guildId) {
        return db.query("""
                SELECT guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                FROM reaction_role_mapping
                WHERE guild_id = ?
                ORDER BY LOWER(role_name) ASC, role_id ASC
                """, ReactionRoleRepository::mapRow, guildId);
    }

    public Optional<ReactionRoleMapping> findByGuildAndRole(String guildId, String roleId) {
        return db.query("""
                SELECT guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                FROM reaction_role_mapping
                WHERE guild_id = ? AND role_id = ?
                """, ReactionRoleRepository::mapRow, guildId, roleId).stream().findFirst();
    }

    public List<ReactionRoleMapping> findByMessage(String guildId, String channelId, String messageId) {
        return db.query("""
                SELECT guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                FROM reaction_role_mapping
                WHERE guild_id = ? AND channel_id = ? AND message_id = ?
                ORDER BY LOWER(role_name) ASC, role_id ASC
                """, ReactionRoleRepository::mapRow, guildId, channelId, messageId);
    }

    public Optional<ReactionRoleMapping> findActiveMatch(String guildId, String channelId, String messageId,
                                                         String formattedEmoji, @Nullable String customEmojiId) {
        List<ReactionRoleMapping> candidates = db.query("""
                SELECT m.guild_id, m.role_id, m.role_name, m.channel_id, m.message_id, m.emoji, m.created_at
                FROM reaction_role_mapping m
                JOIN guild_claim c ON c.guild_id = m.guild_id
                WHERE m.guild_id = ?
                  AND m.channel_id = ?
                  AND m.message_id = ?
                  AND c.state = 'ACTIVE'
                """, ReactionRoleRepository::mapRow, guildId, channelId, messageId);
        for (ReactionRoleMapping candidate : candidates) {
            if (candidate.emoji().equals(formattedEmoji)) {
                return Optional.of(candidate);
            }
        }
        if (customEmojiId != null) {
            for (ReactionRoleMapping candidate : candidates) {
                var storedCustomId = ReactionRoleEmoji.extractCustomId(candidate.emoji());
                if (storedCustomId.isPresent() && storedCustomId.get().equals(customEmojiId)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    public List<ReactionRoleMapping> findAutocompleteMappings(String guildId, String query, int limit) {
        String escaped = escapeLike(query.trim().toLowerCase(Locale.ROOT));
        String pattern = "%" + escaped + "%";
        return db.query("""
                SELECT guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                FROM reaction_role_mapping
                WHERE guild_id = ?
                  AND (LOWER(role_name) LIKE ? ESCAPE '\\' OR role_id LIKE ? ESCAPE '\\')
                ORDER BY LOWER(role_name) ASC, role_id ASC
                LIMIT ?
                """, ReactionRoleRepository::mapRow, guildId, pattern, pattern, limit);
    }

    public void insert(ReactionRoleMapping mapping) {
        db.update("""
                INSERT INTO reaction_role_mapping (
                    guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                mapping.guildId(),
                mapping.roleId(),
                mapping.roleName(),
                mapping.channelId(),
                mapping.messageId(),
                mapping.emoji(),
                Timestamp.from(mapping.createdAt()));
    }

    public Optional<ReactionRoleMapping> deleteByGuildAndRole(String guildId, String roleId) {
        return db.query("""
                DELETE FROM reaction_role_mapping
                WHERE guild_id = ? AND role_id = ?
                RETURNING guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                """, ReactionRoleRepository::mapRow, guildId, roleId).stream().findFirst();
    }

    public List<ReactionRoleMapping> deleteByMessage(String guildId, String channelId, String messageId) {
        return db.query("""
                DELETE FROM reaction_role_mapping
                WHERE guild_id = ? AND channel_id = ? AND message_id = ?
                RETURNING guild_id, role_id, role_name, channel_id, message_id, emoji, created_at
                """, ReactionRoleRepository::mapRow, guildId, channelId, messageId);
    }

    private static ReactionRoleMapping mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ReactionRoleMapping(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getTimestamp(7).toInstant());
    }

    private static String escapeLike(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
