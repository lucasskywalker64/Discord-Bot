package com.github.lucasskywalker64.guild.ticket.transcript;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class TicketAttachmentRepository {

    private static final String COLUMNS = """
            ticket_id, attachment_id, message_id, original_file_name, content_type,
            advertised_size, stored_size, status, object_key, failure_reason, recorded_at
            """;

    private static final RowMapper<TicketAttachmentRecord> ROW_MAPPER = (rs, _) -> {
        long rawStored = rs.getLong("stored_size");
        Long storedSize = rs.wasNull() ? null : rawStored;
        return new TicketAttachmentRecord(
                rs.getObject("ticket_id", UUID.class),
                rs.getString("attachment_id"),
                rs.getString("message_id"),
                rs.getString("original_file_name"),
                rs.getString("content_type"),
                rs.getLong("advertised_size"),
                storedSize,
                TicketAttachmentStatus.valueOf(rs.getString("status")),
                rs.getString("object_key"),
                rs.getString("failure_reason"),
                rs.getTimestamp("recorded_at").toInstant()
        );
    };

    private final JdbcTemplate db;

    public TicketAttachmentRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean insertIfAbsent(TicketAttachmentRecord record) {
        int inserted = db.update("""
                INSERT INTO ticket_attachment (
                    ticket_id, attachment_id, message_id, original_file_name, content_type,
                    advertised_size, stored_size, status, object_key, failure_reason, recorded_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (ticket_id, attachment_id) DO NOTHING
                """, ps -> {
            ps.setObject(1, record.ticketId());
            ps.setString(2, record.attachmentId());
            ps.setString(3, record.messageId());
            ps.setString(4, record.originalFileName());
            ps.setString(5, record.contentType());
            ps.setLong(6, record.advertisedSize());
            if (record.storedSize() == null) {
                ps.setNull(7, Types.BIGINT);
            } else {
                ps.setLong(7, record.storedSize());
            }
            ps.setString(8, record.status().name());
            ps.setString(9, record.objectKey());
            ps.setString(10, record.failureReason());
            ps.setTimestamp(11, Timestamp.from(record.recordedAt()));
        });
        return inserted == 1;
    }

    public boolean insertIfAbsentHoldingLease(TicketAttachmentRecord record, Instant expectedLease) {
        List<Integer> locked = db.queryForList("""
                SELECT 1
                FROM ticket
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ?
                FOR SHARE
                """, Integer.class, record.ticketId(), Timestamp.from(expectedLease));
        if (locked.isEmpty()) {
            return false;
        }
        insertIfAbsent(record);
        return true;
    }

    public Set<String> findRecordedAttachmentIds(UUID ticketId) {
        List<String> ids = db.queryForList("""
                SELECT attachment_id
                FROM ticket_attachment
                WHERE ticket_id = ?
                """, String.class, ticketId);
        return Set.copyOf(new LinkedHashSet<>(ids));
    }

    public List<TicketAttachmentRecord> findByTicketId(UUID ticketId) {
        return db.query("SELECT " + COLUMNS + """
                FROM ticket_attachment
                WHERE ticket_id = ?
                ORDER BY recorded_at ASC, attachment_id ASC
                """, ROW_MAPPER, ticketId);
    }

    public Map<String, TicketAttachmentRecord> findByTicketIdMap(UUID ticketId) {
        Map<String, TicketAttachmentRecord> byId = new LinkedHashMap<>();
        for (TicketAttachmentRecord record : findByTicketId(ticketId)) {
            byId.put(record.attachmentId(), record);
        }
        return Map.copyOf(byId);
    }

    public List<TicketAttachmentRecord> findArchivedByTicketId(UUID ticketId) {
        return db.query("SELECT " + COLUMNS + """
                FROM ticket_attachment
                WHERE ticket_id = ? AND status = 'ARCHIVED'
                ORDER BY recorded_at ASC, attachment_id ASC
                """, ROW_MAPPER, ticketId);
    }

    public Optional<TicketAttachmentRecord> findArchivedByTicketAndAttachmentId(UUID ticketId, String attachmentId) {
        return db.query("SELECT " + COLUMNS + """
                FROM ticket_attachment
                WHERE ticket_id = ? AND attachment_id = ? AND status = 'ARCHIVED'
                """, ROW_MAPPER, ticketId, attachmentId).stream().findFirst();
    }
}
