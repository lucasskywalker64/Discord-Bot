package com.github.lucasskywalker64.guild.ticket.transcript;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class TranscriptRepository {

    private static final RowMapper<StoredTranscript> TRANSCRIPT_MAPPER = (rs, _) -> new StoredTranscript(
            rs.getObject("ticket_id", UUID.class),
            rs.getString("guild_id"),
            rs.getInt("ticket_number"),
            rs.getInt("format_version"),
            rs.getString("channel_name"),
            rs.getInt("message_count"),
            rs.getString("snapshot_json"),
            rs.getTimestamp("captured_at").toInstant()
    );

    private final JdbcTemplate db;

    public TranscriptRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean saveSnapshotAndReadersIfAbsent(UUID ticketId, int formatVersion, String channelName,
                                                  int messageCount, String snapshotJson, Instant capturedAt,
                                                  Set<String> authorizedReaderIds) {
        int inserted = db.update("""
                INSERT INTO ticket_transcript (
                    ticket_id, format_version, channel_name, message_count, snapshot_json, captured_at
                ) VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?)
                ON CONFLICT (ticket_id) DO NOTHING
                """, ticketId, formatVersion, channelName, messageCount, snapshotJson, Timestamp.from(capturedAt));
        if (inserted == 0) {
            return false;
        }
        List<String> sortedReaders = authorizedReaderIds.stream().sorted().toList();
        if (!sortedReaders.isEmpty()) {
            db.batchUpdate("""
                    INSERT INTO ticket_transcript_reader (ticket_id, user_id)
                    VALUES (?, ?)
                    ON CONFLICT (ticket_id, user_id) DO NOTHING
                    """, sortedReaders, sortedReaders.size(), (ps, userId) -> {
                ps.setObject(1, ticketId);
                ps.setString(2, userId);
            });
        }
        return true;
    }

    public Optional<StoredTranscript> findByTicketId(UUID ticketId) {
        return db.query("""
                SELECT tt.ticket_id, t.guild_id, t.ticket_number, tt.format_version,
                       tt.channel_name, tt.message_count, tt.snapshot_json, tt.captured_at
                FROM ticket_transcript tt
                JOIN ticket t ON t.id = tt.ticket_id
                WHERE tt.ticket_id = ?
                """, TRANSCRIPT_MAPPER, ticketId).stream().findFirst();
    }

    public Optional<StoredTranscript> findAuthorizedTranscript(String guildId, int ticketNumber, String discordUserId) {
        return db.query("""
                SELECT tt.ticket_id, t.guild_id, t.ticket_number, tt.format_version,
                       tt.channel_name, tt.message_count, tt.snapshot_json, tt.captured_at
                FROM ticket t
                JOIN ticket_transcript tt ON tt.ticket_id = t.id
                JOIN ticket_transcript_reader r ON r.ticket_id = t.id
                WHERE t.guild_id = ? AND t.ticket_number = ? AND r.user_id = ?
                """, TRANSCRIPT_MAPPER, guildId, ticketNumber, discordUserId).stream().findFirst();
    }

    public boolean isAuthorizedReader(String guildId, int ticketNumber, String discordUserId) {
        return !db.queryForList("""
                SELECT 1
                FROM ticket t
                JOIN ticket_transcript tt ON tt.ticket_id = t.id
                JOIN ticket_transcript_reader r ON r.ticket_id = t.id
                WHERE t.guild_id = ? AND t.ticket_number = ? AND r.user_id = ?
                """, Integer.class, guildId, ticketNumber, discordUserId).isEmpty();
    }

    public Set<String> listAuthorizedReaderIds(UUID ticketId) {
        return Set.copyOf(db.queryForList(
                "SELECT user_id FROM ticket_transcript_reader WHERE ticket_id = ? ORDER BY user_id",
                String.class, ticketId));
    }

    public record StoredTranscript(
            UUID ticketId,
            String guildId,
            int ticketNumber,
            int formatVersion,
            String channelName,
            int messageCount,
            String snapshotJson,
            Instant capturedAt
    ) {
    }
}
