package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TicketRepository {

    private static final RowMapper<TicketConfiguration> CONFIG_MAPPER = (rs, _) -> new TicketConfiguration(
            rs.getString("guild_id"),
            rs.getString("category_id"),
            rs.getString("support_role_id"),
            rs.getString("log_channel_id"),
            rs.getInt("max_open_tickets_per_user"),
            rs.getInt("auto_close_after_hours"),
            rs.getString("intro_message"),
            rs.getString("panel_title"),
            rs.getString("panel_description"),
            rs.getInt("version")
    );

    private static final String TICKET_COLUMNS =
            "id, guild_id, ticket_number, opener_id, channel_id, status, correlation_id, "
                    + "in_flight_until, created_at, first_reply_deadline_at, opened_at, closed_at, "
                    + "claimer_id, claimed_at";

    private static final RowMapper<TicketRecord> TICKET_MAPPER = (rs, _) -> new TicketRecord(
            rs.getObject("id", UUID.class),
            rs.getString("guild_id"),
            rs.getInt("ticket_number"),
            rs.getString("opener_id"),
            rs.getString("channel_id"),
            TicketStatus.valueOf(rs.getString("status")),
            rs.getObject("correlation_id", UUID.class),
            toInstant(rs.getTimestamp("in_flight_until")),
            rs.getTimestamp("created_at").toInstant(),
            toInstant(rs.getTimestamp("first_reply_deadline_at")),
            toInstant(rs.getTimestamp("opened_at")),
            toInstant(rs.getTimestamp("closed_at")),
            rs.getString("claimer_id"),
            toInstant(rs.getTimestamp("claimed_at"))
    );

    private final JdbcTemplate db;

    public TicketRepository(JdbcTemplate db) {
        this.db = db;
    }

    public Optional<TicketConfiguration> findConfiguration(String guildId) {
        return db.query("""
                SELECT guild_id, category_id, support_role_id, log_channel_id,
                       max_open_tickets_per_user, auto_close_after_hours,
                       intro_message, panel_title, panel_description, version
                FROM ticket_configuration
                WHERE guild_id = ?
                """, CONFIG_MAPPER, guildId).stream().findFirst();
    }

    public Optional<TicketConfiguration> findConfigurationForAdmission(String guildId) {
        return db.query("""
                SELECT guild_id, category_id, support_role_id, log_channel_id,
                       max_open_tickets_per_user, auto_close_after_hours,
                       intro_message, panel_title, panel_description, version
                FROM ticket_configuration
                WHERE guild_id = ?
                FOR SHARE
                """, CONFIG_MAPPER, guildId).stream().findFirst();
    }

    public Optional<TicketConfiguration> findActiveConfiguration(String guildId) {
        return db.query("""
                SELECT tc.guild_id, tc.category_id, tc.support_role_id, tc.log_channel_id,
                       tc.max_open_tickets_per_user, tc.auto_close_after_hours,
                       tc.intro_message, tc.panel_title, tc.panel_description, tc.version
                FROM ticket_configuration tc
                JOIN guild_claim gc ON gc.guild_id = tc.guild_id
                WHERE tc.guild_id = ? AND gc.state = 'ACTIVE'
                """, CONFIG_MAPPER, guildId).stream().findFirst();
    }

    public boolean lockActiveGuildEnrollment(String guildId, UUID enrollment) {
        return !db.queryForList("""
                SELECT g.guild_id
                FROM guild_configuration g
                JOIN guild_claim c USING (guild_id)
                WHERE g.guild_id = ? AND c.state = 'ACTIVE' AND c.enrollment = ?
                FOR UPDATE OF c, g
                """, String.class, guildId, enrollment).isEmpty();
    }

    public boolean insertConfigurationIfAbsent(TicketConfiguration config) {
        int inserted = db.update("""
                INSERT INTO ticket_configuration (
                    guild_id, category_id, support_role_id, log_channel_id,
                    max_open_tickets_per_user, auto_close_after_hours,
                    intro_message, panel_title, panel_description
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (guild_id) DO NOTHING
                """,
                config.guildId(), config.categoryId(), config.supportRoleId(), config.logChannelId(),
                config.maxOpenTicketsPerUser(), config.autoCloseAfterHours(),
                config.introMessage(), config.panelTitle(), config.panelDescription());
        return inserted == 1;
    }

    public Optional<TicketConfiguration> updateConfiguration(TicketConfiguration config,
                                                             @Nullable Integer expectedVersion) {
        if (expectedVersion != null) {
            return db.query("""
                    UPDATE ticket_configuration
                    SET category_id = ?, support_role_id = ?, log_channel_id = ?,
                        max_open_tickets_per_user = ?, auto_close_after_hours = ?,
                        intro_message = ?, panel_title = ?, panel_description = ?,
                        version = version + 1
                    WHERE guild_id = ? AND version = ?
                    RETURNING guild_id, category_id, support_role_id, log_channel_id,
                              max_open_tickets_per_user, auto_close_after_hours,
                              intro_message, panel_title, panel_description, version
                    """, CONFIG_MAPPER,
                    config.categoryId(), config.supportRoleId(), config.logChannelId(),
                    config.maxOpenTicketsPerUser(), config.autoCloseAfterHours(),
                    config.introMessage(), config.panelTitle(), config.panelDescription(),
                    config.guildId(), expectedVersion).stream().findFirst();
        }
        return db.query("""
                UPDATE ticket_configuration
                SET category_id = ?, support_role_id = ?, log_channel_id = ?,
                    max_open_tickets_per_user = ?, auto_close_after_hours = ?,
                    intro_message = ?, panel_title = ?, panel_description = ?,
                    version = version + 1
                WHERE guild_id = ?
                RETURNING guild_id, category_id, support_role_id, log_channel_id,
                          max_open_tickets_per_user, auto_close_after_hours,
                          intro_message, panel_title, panel_description, version
                """, CONFIG_MAPPER,
                config.categoryId(), config.supportRoleId(), config.logChannelId(),
                config.maxOpenTicketsPerUser(), config.autoCloseAfterHours(),
                config.introMessage(), config.panelTitle(), config.panelDescription(),
                config.guildId()).stream().findFirst();
    }

    public int lockGuildCounter(String guildId) {
        db.update("""
                INSERT INTO ticket_counter (guild_id, next_ticket_number)
                VALUES (?, 1)
                ON CONFLICT (guild_id) DO NOTHING
                """, guildId);
        Integer current = db.queryForObject(
                "SELECT next_ticket_number FROM ticket_counter WHERE guild_id = ? FOR UPDATE",
                Integer.class, guildId);
        return current == null ? 1 : current;
    }

    public int allocateNextTicketNumber(String guildId, int lockedCounter) {
        Integer maxExisting = db.queryForObject(
                "SELECT COALESCE(MAX(ticket_number), 0) FROM ticket WHERE guild_id = ?",
                Integer.class, guildId);
        int next = Math.max(lockedCounter, (maxExisting == null ? 0 : maxExisting) + 1);
        db.update("UPDATE ticket_counter SET next_ticket_number = ? WHERE guild_id = ?", next + 1, guildId);
        return next;
    }

    public Optional<TicketRecord> findCreatingReservation(String guildId, String openerId) {
        return db.query("SELECT " + TICKET_COLUMNS + """
                 FROM ticket
                WHERE guild_id = ? AND opener_id = ? AND status = 'CREATING'
                FOR UPDATE
                """, TICKET_MAPPER, guildId, openerId).stream().findFirst();
    }

    public int countActiveTickets(String guildId, String openerId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM ticket
                WHERE guild_id = ? AND opener_id = ? AND status IN ('CREATING', 'PENDING', 'OPEN')
                """, Integer.class, guildId, openerId);
        return count == null ? 0 : count;
    }

    public TicketRecord insertCreatingReservation(UUID id, String guildId, int ticketNumber, String openerId,
                                                  UUID correlationId, Instant inFlightUntil, Instant createdAt) {
        db.update("""
                INSERT INTO ticket (
                    id, guild_id, ticket_number, opener_id, status, correlation_id, in_flight_until, created_at
                ) VALUES (?, ?, ?, ?, 'CREATING', ?, ?, ?)
                """, id, guildId, ticketNumber, openerId, correlationId,
                Timestamp.from(inFlightUntil), Timestamp.from(createdAt));
        return new TicketRecord(id, guildId, ticketNumber, openerId, null, TicketStatus.CREATING,
                correlationId, inFlightUntil, createdAt, null, null, null, null, null);
    }

    public void renewReservationLease(UUID ticketId, Instant inFlightUntil) {
        db.update("UPDATE ticket SET in_flight_until = ? WHERE id = ? AND status = 'CREATING'",
                Timestamp.from(inFlightUntil), ticketId);
    }

    public void clearReservationLease(UUID ticketId, Instant expectedInFlightUntil) {
        db.update("""
                UPDATE ticket
                SET in_flight_until = NULL
                WHERE id = ? AND status = 'CREATING' AND in_flight_until = ?
                """, ticketId, Timestamp.from(expectedInFlightUntil));
    }

    public boolean deleteCreatingReservation(UUID ticketId, Instant expectedInFlightUntil) {
        return db.update("""
                DELETE FROM ticket
                WHERE id = ? AND status = 'CREATING' AND in_flight_until = ?
                """, ticketId, Timestamp.from(expectedInFlightUntil)) == 1;
    }

    public Optional<TicketRecord> findById(UUID ticketId) {
        return db.query("SELECT " + TICKET_COLUMNS + " FROM ticket WHERE id = ?",
                TICKET_MAPPER, ticketId).stream().findFirst();
    }

    public Optional<TicketRecord> findByGuildAndChannel(String guildId, String channelId) {
        return db.query("SELECT " + TICKET_COLUMNS + " FROM ticket WHERE guild_id = ? AND channel_id = ?",
                TICKET_MAPPER, guildId, channelId).stream().findFirst();
    }

    public Optional<TicketRecord> completeReservationToPending(UUID ticketId, Instant expectedInFlightUntil,
                                                               String channelId, Instant firstReplyDeadlineAt) {
        return db.query("""
                UPDATE ticket
                SET channel_id = ?, status = 'PENDING', in_flight_until = NULL, first_reply_deadline_at = ?
                WHERE id = ? AND status = 'CREATING' AND in_flight_until = ?
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER, channelId, Timestamp.from(firstReplyDeadlineAt),
                ticketId, Timestamp.from(expectedInFlightUntil)).stream().findFirst();
    }

    public Optional<TicketRecord> completeReservationToOpen(UUID ticketId, Instant expectedInFlightUntil,
                                                            String channelId, Instant openedAt) {
        return db.query("""
                UPDATE ticket
                SET channel_id = ?, status = 'OPEN', in_flight_until = NULL,
                    first_reply_deadline_at = NULL, opened_at = ?
                WHERE id = ? AND status = 'CREATING' AND in_flight_until = ?
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER, channelId, Timestamp.from(openedAt),
                ticketId, Timestamp.from(expectedInFlightUntil)).stream().findFirst();
    }

    public Optional<TicketRecord> claimTicketIfUnclaimed(String guildId, String channelId,
                                                         String claimerId, Instant claimedAt) {
        return db.query("""
                UPDATE ticket
                SET claimer_id = ?, claimed_at = ?
                WHERE guild_id = ? AND channel_id = ? AND status IN ('PENDING', 'OPEN') AND claimer_id IS NULL
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER, claimerId, Timestamp.from(claimedAt),
                guildId, channelId).stream().findFirst();
    }

    public void addParticipants(UUID ticketId, List<String> userIds, String addedById, Instant addedAt) {
        if (userIds.isEmpty()) {
            return;
        }
        db.batchUpdate("""
                INSERT INTO ticket_participant (ticket_id, user_id, added_by_id, added_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (ticket_id, user_id) DO NOTHING
                """, userIds, userIds.size(), (ps, userId) -> {
            ps.setObject(1, ticketId);
            ps.setString(2, userId);
            ps.setString(3, addedById);
            ps.setTimestamp(4, Timestamp.from(addedAt));
        });
    }

    public void removeParticipants(UUID ticketId, List<String> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        db.batchUpdate("DELETE FROM ticket_participant WHERE ticket_id = ? AND user_id = ?",
                userIds, userIds.size(), (ps, userId) -> {
            ps.setObject(1, ticketId);
            ps.setString(2, userId);
        });
    }

    public List<String> listParticipantIds(UUID ticketId) {
        return db.queryForList("""
                SELECT user_id
                FROM ticket_participant
                WHERE ticket_id = ?
                ORDER BY added_at, user_id
                """, String.class, ticketId);
    }

    public boolean markOpenedIfPending(String guildId, String channelId, String openerId, Instant openedAt) {
        return db.update("""
                UPDATE ticket
                SET status = 'OPEN', opened_at = ?, first_reply_deadline_at = NULL
                WHERE guild_id = ? AND channel_id = ? AND opener_id = ? AND status = 'PENDING'
                """, Timestamp.from(openedAt), guildId, channelId, openerId) == 1;
    }

    public int countVisibleOpenerTickets(String guildId, String openerId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM ticket
                WHERE guild_id = ? AND opener_id = ? AND status IN ('PENDING', 'OPEN', 'CLOSED')
                """, Integer.class, guildId, openerId);
        return count == null ? 0 : count;
    }

    public List<TicketRecord> listVisibleOpenerTickets(String guildId, String openerId, int limit, int offset) {
        return db.query("SELECT " + TICKET_COLUMNS + """
                 FROM ticket
                WHERE guild_id = ? AND opener_id = ? AND status IN ('PENDING', 'OPEN', 'CLOSED')
                ORDER BY CASE WHEN status IN ('PENDING', 'OPEN') THEN 0 ELSE 1 END, ticket_number DESC
                LIMIT ? OFFSET ?
                """, TICKET_MAPPER, guildId, openerId, limit, offset);
    }

    private static @Nullable Instant toInstant(@Nullable Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
