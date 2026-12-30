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
                    + "claimer_id, claimed_at, closer_id, close_reason, close_prior_status, "
                    + "close_cutoff_at, close_transcript_retained, close_attachments_attempted, "
                    + "close_log_attempted, close_dm_attempted, close_channel_deleted_at, auto_close_paused";

    private static final String ALIASED_TICKET_COLUMNS =
            "t.id, t.guild_id, t.ticket_number, t.opener_id, t.channel_id, t.status, t.correlation_id, "
                    + "t.in_flight_until, t.created_at, t.first_reply_deadline_at, t.opened_at, t.closed_at, "
                    + "t.claimer_id, t.claimed_at, t.closer_id, t.close_reason, t.close_prior_status, "
                    + "t.close_cutoff_at, t.close_transcript_retained, t.close_attachments_attempted, "
                    + "t.close_log_attempted, t.close_dm_attempted, t.close_channel_deleted_at, t.auto_close_paused";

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
            toInstant(rs.getTimestamp("claimed_at")),
            rs.getString("closer_id"),
            rs.getString("close_reason"),
            toTicketStatus(rs.getString("close_prior_status")),
            toInstant(rs.getTimestamp("close_cutoff_at")),
            rs.getBoolean("close_transcript_retained"),
            rs.getBoolean("close_attachments_attempted"),
            rs.getBoolean("close_log_attempted"),
            rs.getBoolean("close_dm_attempted"),
            toInstant(rs.getTimestamp("close_channel_deleted_at")),
            rs.getBoolean("auto_close_paused")
    );

    private static final RowMapper<TicketListRow> TICKET_LIST_MAPPER = (rs, rowNum) -> new TicketListRow(
            TICKET_MAPPER.mapRow(rs, rowNum),
            rs.getBoolean("has_transcript")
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

    public Optional<TicketConfiguration> findActiveConfigurationForShare(String guildId) {
        return db.query("""
                SELECT tc.guild_id, tc.category_id, tc.support_role_id, tc.log_channel_id,
                       tc.max_open_tickets_per_user, tc.auto_close_after_hours,
                       tc.intro_message, tc.panel_title, tc.panel_description, tc.version
                FROM ticket_configuration tc
                JOIN guild_claim gc ON gc.guild_id = tc.guild_id
                WHERE tc.guild_id = ? AND gc.state = 'ACTIVE'
                FOR SHARE OF gc, tc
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
                WHERE guild_id = ? AND opener_id = ? AND status IN ('CREATING', 'PENDING', 'OPEN', 'CLOSING')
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
                correlationId, inFlightUntil, createdAt, null, null, null, null, null,
                null, null, null, null, false, false, false, false, null, false);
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
            // Parameterized PreparedStatement placeholder; false positive in Semgrep spring-sqli rule.
            // nosemgrep: java.spring.security.audit.spring-sqli.spring-sqli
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

    public boolean isParticipant(UUID ticketId, String userId) {
        return !db.queryForList("""
                SELECT 1
                FROM ticket_participant
                WHERE ticket_id = ? AND user_id = ?
                """, Integer.class, ticketId, userId).isEmpty();
    }

    public Optional<TicketRecord> findByGuildAndChannelForUpdate(String guildId, String channelId) {
        return db.query("SELECT " + TICKET_COLUMNS + " FROM ticket WHERE guild_id = ? AND channel_id = ? FOR UPDATE",
                TICKET_MAPPER, guildId, channelId).stream().findFirst();
    }

    public Optional<TicketRecord> findByIdForUpdate(UUID ticketId) {
        return db.query("SELECT " + TICKET_COLUMNS + " FROM ticket WHERE id = ? FOR UPDATE",
                TICKET_MAPPER, ticketId).stream().findFirst();
    }

    public Optional<String> findGuildIdById(UUID ticketId) {
        return db.queryForList("SELECT guild_id FROM ticket WHERE id = ?", String.class, ticketId)
                .stream().findFirst();
    }

    public Optional<String> findChannelIdById(UUID ticketId) {
        return db.queryForList("SELECT channel_id FROM ticket WHERE id = ? AND channel_id IS NOT NULL",
                String.class, ticketId).stream().findFirst();
    }

    public Optional<TicketRecord> startClosing(CloseStartRequest request) {
        return db.query("""
                UPDATE ticket
                SET status = 'CLOSING',
                    in_flight_until = ?,
                    close_prior_status = ?,
                    close_cutoff_at = ?,
                    closer_id = ?,
                    close_reason = ?,
                    closed_at = ?
                WHERE id = ? AND status = ?
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(request.leaseUntil()), request.priorStatus().name(),
                Timestamp.from(request.closeCutoffAt()), request.closerId(),
                request.closeReason(), Timestamp.from(request.closedAt()),
                request.ticketId(), request.priorStatus().name()).stream().findFirst();
    }

    public Optional<TicketRecord> renewCloseLease(UUID ticketId, Instant now, Instant leaseUntil) {
        return db.query("""
                UPDATE ticket
                SET in_flight_until = ?,
                    close_cutoff_at = CASE
                        WHEN close_transcript_retained = FALSE AND closer_id IS NULL THEN ?
                        ELSE close_cutoff_at
                    END,
                    closed_at = CASE
                        WHEN close_transcript_retained = FALSE AND closer_id IS NULL THEN ?
                        ELSE closed_at
                    END
                WHERE id = ? AND status = 'CLOSING' AND (in_flight_until IS NULL OR in_flight_until <= ?)
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(leaseUntil), Timestamp.from(now), Timestamp.from(now),
                ticketId, Timestamp.from(now)).stream().findFirst();
    }

    public Optional<TicketRecord> takeOverExpiredPreRetentionAutoClose(UUID ticketId, Instant now, Instant leaseUntil,
                                                                       String closerId, @Nullable String closeReason) {
        return db.query("""
                UPDATE ticket
                SET in_flight_until = ?,
                    closer_id = ?,
                    close_reason = ?,
                    close_cutoff_at = ?,
                    closed_at = ?
                WHERE id = ?
                  AND status = 'CLOSING'
                  AND close_transcript_retained = FALSE
                  AND closer_id IS NULL
                  AND (in_flight_until IS NULL OR in_flight_until <= ?)
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(leaseUntil), closerId, closeReason, Timestamp.from(now), Timestamp.from(now),
                ticketId, Timestamp.from(now)).stream().findFirst();
    }

    public boolean extendHeldCloseLease(UUID ticketId, Instant expectedLease, Instant newLeaseUntil) {
        return db.update("""
                UPDATE ticket
                SET in_flight_until = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ?
                """, Timestamp.from(newLeaseUntil), ticketId, Timestamp.from(expectedLease)) == 1;
    }

    public Optional<TicketRecord> reopenPreRetentionAutoClose(UUID ticketId, Instant expectedLease, Instant openedAt) {
        return db.query("""
                UPDATE ticket
                SET status = 'OPEN',
                    opened_at = ?,
                    first_reply_deadline_at = NULL,
                    auto_close_paused = FALSE,
                    in_flight_until = NULL,
                    close_prior_status = NULL,
                    close_cutoff_at = NULL,
                    closer_id = NULL,
                    close_reason = NULL,
                    closed_at = NULL
                WHERE id = ?
                  AND status = 'CLOSING'
                  AND in_flight_until = ?
                  AND close_transcript_retained = FALSE
                  AND closer_id IS NULL
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(openedAt), ticketId, Timestamp.from(expectedLease)).stream().findFirst();
    }

    public boolean rollbackPreRetentionClose(UUID ticketId, Instant expectedLease) {
        return db.update("""
                UPDATE ticket
                SET status = COALESCE(close_prior_status, 'OPEN'),
                    in_flight_until = NULL,
                    close_prior_status = NULL,
                    close_cutoff_at = NULL,
                    closer_id = NULL,
                    close_reason = NULL,
                    closed_at = NULL
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ? AND close_transcript_retained = FALSE
                """, ticketId, Timestamp.from(expectedLease)) == 1;
    }

    public Optional<TicketRecord> completePreCaptureChannelMissing(UUID ticketId, Instant expectedLease,
                                                                   Instant deletedAt) {
        return db.query("""
                UPDATE ticket
                SET status = 'CLOSED',
                    in_flight_until = NULL,
                    close_prior_status = NULL,
                    close_log_attempted = TRUE,
                    close_dm_attempted = TRUE,
                    close_channel_deleted_at = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ? AND close_transcript_retained = FALSE
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(deletedAt), ticketId, Timestamp.from(expectedLease)).stream().findFirst();
    }

    public Optional<TicketRecord> markTranscriptRetainedIfLeaseHeld(UUID ticketId, Instant expectedLease,
                                                                    Instant renewedLeaseUntil) {
        return db.query("""
                UPDATE ticket
                SET close_transcript_retained = TRUE,
                    in_flight_until = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ?
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(renewedLeaseUntil), ticketId, Timestamp.from(expectedLease)).stream().findFirst();
    }

    public boolean markCloseAttachmentsAttempted(UUID ticketId, Instant expectedLease, Instant newLeaseUntil) {
        return db.update("""
                UPDATE ticket
                SET close_attachments_attempted = TRUE,
                    in_flight_until = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ?
                """, Timestamp.from(newLeaseUntil), ticketId, Timestamp.from(expectedLease)) == 1;
    }

    public boolean claimCloseLogAttempt(UUID ticketId, Instant expectedLease, Instant newLeaseUntil) {
        return db.update("""
                UPDATE ticket
                SET close_log_attempted = TRUE,
                    in_flight_until = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ? AND close_log_attempted = FALSE
                """, Timestamp.from(newLeaseUntil), ticketId, Timestamp.from(expectedLease)) == 1;
    }

    public boolean claimCloseDmAttempt(UUID ticketId, Instant expectedLease, Instant newLeaseUntil) {
        return db.update("""
                UPDATE ticket
                SET close_dm_attempted = TRUE,
                    in_flight_until = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ? AND close_dm_attempted = FALSE
                """, Timestamp.from(newLeaseUntil), ticketId, Timestamp.from(expectedLease)) == 1;
    }

    public Optional<TicketRecord> completeRetainedClose(UUID ticketId, Instant expectedLease, Instant deletedAt) {
        return db.query("""
                UPDATE ticket
                SET status = 'CLOSED',
                    in_flight_until = NULL,
                    close_prior_status = NULL,
                    close_channel_deleted_at = ?
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ? AND close_transcript_retained = TRUE
                RETURNING\s""" + TICKET_COLUMNS, TICKET_MAPPER,
                Timestamp.from(deletedAt), ticketId, Timestamp.from(expectedLease)).stream().findFirst();
    }

    public void clearCloseLease(UUID ticketId, Instant expectedLease) {
        db.update("""
                UPDATE ticket
                SET in_flight_until = NULL
                WHERE id = ? AND status = 'CLOSING' AND in_flight_until = ?
                """, ticketId, Timestamp.from(expectedLease));
    }

    public void detachGuildTickets(String guildId) {
        db.update("DELETE FROM ticket WHERE guild_id = ? AND status = 'CREATING'", guildId);
        db.update("""
                UPDATE ticket
                SET status = COALESCE(close_prior_status, 'OPEN'),
                    in_flight_until = NULL,
                    close_prior_status = NULL,
                    close_cutoff_at = NULL,
                    closer_id = NULL,
                    close_reason = NULL,
                    closed_at = NULL
                WHERE guild_id = ? AND status = 'CLOSING' AND close_transcript_retained = FALSE
                """, guildId);
        db.update("""
                UPDATE ticket
                SET status = 'CLOSED',
                    in_flight_until = NULL,
                    close_prior_status = NULL
                WHERE guild_id = ? AND status = 'CLOSING' AND close_transcript_retained = TRUE
                """, guildId);
        db.update("""
                UPDATE ticket
                SET auto_close_paused = TRUE
                WHERE guild_id = ? AND status = 'PENDING'
                """, guildId);
    }

    public List<TicketRecord> findDuePendingTickets(Instant now, @Nullable List<String> availableGuildIds,
                                                    @Nullable List<UUID> excludedTicketIds, int limit) {
        if (availableGuildIds != null && availableGuildIds.isEmpty()) {
            return List.of();
        }
        var sql = new StringBuilder("SELECT ").append(ALIASED_TICKET_COLUMNS).append("""
                 FROM ticket t
                JOIN guild_claim gc ON gc.guild_id = t.guild_id
                JOIN ticket_configuration tc ON tc.guild_id = t.guild_id
                WHERE t.status = 'PENDING'
                  AND t.auto_close_paused = FALSE
                  AND t.first_reply_deadline_at IS NOT NULL
                  AND t.first_reply_deadline_at <= ?
                  AND gc.state = 'ACTIVE'
                """);
        var params = new java.util.ArrayList<Object>();
        params.add(Timestamp.from(now));
        appendGuildAndExclusionFilters(sql, params, availableGuildIds, excludedTicketIds);
        sql.append(" ORDER BY t.first_reply_deadline_at, t.created_at, t.id LIMIT ?");
        params.add(limit);
        return db.query(sql.toString(), TICKET_MAPPER, params.toArray());
    }

    public List<TicketRecord> findResumableClosingTickets(Instant now, @Nullable List<String> availableGuildIds,
                                                          @Nullable List<UUID> excludedTicketIds, int limit) {
        if (availableGuildIds != null && availableGuildIds.isEmpty()) {
            return List.of();
        }
        var sql = new StringBuilder("SELECT ").append(ALIASED_TICKET_COLUMNS).append("""
                 FROM ticket t
                JOIN guild_claim gc ON gc.guild_id = t.guild_id
                WHERE t.status = 'CLOSING'
                  AND gc.state = 'ACTIVE'
                  AND (t.in_flight_until IS NULL OR t.in_flight_until <= ?)
                """);
        var params = new java.util.ArrayList<Object>();
        params.add(Timestamp.from(now));
        appendGuildAndExclusionFilters(sql, params, availableGuildIds, excludedTicketIds);
        sql.append(" ORDER BY t.closed_at NULLS LAST, t.created_at, t.id LIMIT ?");
        params.add(limit);
        return db.query(sql.toString(), TICKET_MAPPER, params.toArray());
    }

    private static void appendGuildAndExclusionFilters(StringBuilder sql, List<Object> params,
                                                       @Nullable List<String> availableGuildIds,
                                                       @Nullable List<UUID> excludedTicketIds) {
        if (availableGuildIds != null) {
            sql.append(" AND t.guild_id = ANY(?)");
            params.add(availableGuildIds.toArray(String[]::new));
        }
        if (excludedTicketIds != null && !excludedTicketIds.isEmpty()) {
            sql.append(" AND NOT (t.id = ANY(?))");
            params.add(excludedTicketIds.toArray(UUID[]::new));
        }
    }

    public boolean markOpenedIfPending(String guildId, String channelId, String openerId, Instant openedAt) {
        return db.update("""
                UPDATE ticket
                SET status = 'OPEN', opened_at = ?, first_reply_deadline_at = NULL, auto_close_paused = FALSE
                WHERE guild_id = ?
                  AND channel_id = ?
                  AND opener_id = ?
                  AND status = 'PENDING'
                  AND EXISTS (
                      SELECT 1
                      FROM guild_claim gc
                      WHERE gc.guild_id = ticket.guild_id
                        AND gc.state = 'ACTIVE'
                  )
                """, Timestamp.from(openedAt), guildId, channelId, openerId) == 1;
    }

    public int countVisibleOpenerTickets(String guildId, String openerId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM ticket
                WHERE guild_id = ? AND opener_id = ? AND status IN ('PENDING', 'OPEN', 'CLOSING', 'CLOSED')
                """, Integer.class, guildId, openerId);
        return count == null ? 0 : count;
    }

    public List<TicketListRow> listVisibleOpenerTickets(String guildId, String openerId, int limit, int offset) {
        return db.query("SELECT " + ALIASED_TICKET_COLUMNS
                + ", EXISTS (SELECT 1 FROM ticket_transcript tt WHERE tt.ticket_id = t.id) AS has_transcript" + """
                 FROM ticket t
                WHERE t.guild_id = ? AND t.opener_id = ? AND t.status IN ('PENDING', 'OPEN', 'CLOSING', 'CLOSED')
                ORDER BY CASE WHEN t.status IN ('PENDING', 'OPEN', 'CLOSING') THEN 0 ELSE 1 END, t.ticket_number DESC
                LIMIT ? OFFSET ?
                """, TICKET_LIST_MAPPER, guildId, openerId, limit, offset);
    }

    private static @Nullable Instant toInstant(@Nullable Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static @Nullable TicketStatus toTicketStatus(@Nullable String raw) {
        return raw == null ? null : TicketStatus.valueOf(raw);
    }

    public record TicketListRow(TicketRecord ticket, boolean hasTranscript) {}

    public record CloseStartRequest(
            UUID ticketId,
            TicketStatus priorStatus,
            Instant leaseUntil,
            Instant closeCutoffAt,
            @Nullable String closerId,
            @Nullable String closeReason,
            Instant closedAt
    ) {}
}
