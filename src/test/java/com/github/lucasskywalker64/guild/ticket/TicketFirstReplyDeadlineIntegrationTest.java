package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class TicketFirstReplyDeadlineIntegrationTest {

    private static final String GUILD_A = "100000000000000011";
    private static final String GUILD_B = "100000000000000012";
    private static final String GUILD_C = "100000000000000013";
    private static final String OWNER_A = "300000000000000011";
    private static final String OWNER_C = "300000000000000013";
    private static final String OPENER = "900000000000000011"; // No dashboard_account
    private static final String STAFF = "900000000000000012";
    private static final String PARTICIPANT = "900000000000000013";
    private static final String BOT_ID = "999000000000000011";
    private static final String CAT_A = "400000000000000011";
    private static final String ROLE_A = "500000000000000011";
    private static final String LOG_A = "600000000000000011";
    private static final String CAT_B = "400000000000000012";
    private static final String ROLE_B = "500000000000000012";
    private static final String LOG_B = "600000000000000012";
    private static final String CAT_C = "400000000000000013";
    private static final String ROLE_C = "500000000000000013";
    private static final String LOG_C = "600000000000000013";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private final MutableClock clock = new MutableClock();

    @BeforeEach
    void resetDatabase() throws SQLException {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        clock.reset();
    }

    @Test
    void unansweredTicketClosesAtDeadlineWhileStaffRepliesClaimsAndConfigUpdatesLeaveExistingDeadlineIntact() {
        try (var context = startApplication()) {
            seedGuildAndConfig(context, GUILD_A, OWNER_A, CAT_A, ROLE_A, LOG_A, 24, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8000);
            var staffGateway = new FakeStaffGateway(BOT_ID);

            Instant t0 = clock.instant();
            var ticket1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            assertEquals(TicketStatus.PENDING, ticket1.status());
            assertEquals(t0.plus(Duration.ofHours(24)), ticket1.firstReplyDeadlineAt());

            // Changing auto_close_after_hours later applies only to newly created tickets.
            clock.advance(Duration.ofHours(1));
            jdbc.update("UPDATE ticket_configuration SET auto_close_after_hours = 48 WHERE guild_id = ?", GUILD_A);
            var ticket2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            assertEquals(t0.plus(Duration.ofHours(49)), ticket2.firstReplyDeadlineAt());

            // Staff claim and staff/participant messages leave ticket1 PENDING with its original deadline.
            var staffActor = new TicketStaffActor(STAFF, false, false, Set.of(ROLE_A));
            assertInstanceOf(TicketService.ClaimOutcome.Claimed.class,
                    service.claimTicket(GUILD_A, ticket1.channelId(), staffActor, staffGateway));
            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, ticket1.channelId(), STAFF));
            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, ticket1.channelId(), PARTICIPANT));

            // 1 second before deadline: not due yet and direct system close rejects with DeadlineNotDue.
            clock.advance(Duration.ofHours(23).minusSeconds(1));
            assertTrue(service.findDuePendingTickets(10).isEmpty());
            assertInstanceOf(TicketService.CloseOutcome.DeadlineNotDue.class,
                    service.closeUnansweredTicket(ticket1.id(), new FakeCloseGateway(),
                            unansweredCapture(ticket1.ticketNumber(), t0.plusSeconds(10))));

            // At exact deadline: ticket1 is due (ticket2 is not).
            clock.advance(Duration.ofSeconds(1));
            var due = service.findDuePendingTickets(10);
            assertEquals(1, due.size());
            assertEquals(ticket1.id(), due.getFirst().id());

            // Auto-close routes through #67 with closerId=null, explicit first-reply reason, transcript + log + DM.
            var closeGateway = new FakeCloseGateway();
            var captureGateway = unansweredCapture(ticket1.ticketNumber(), t0.plusSeconds(10));
            var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(ticket1.id(), closeGateway, captureGateway));
            assertTrue(closed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, closed.ticket().status());
            assertNull(closed.ticket().closerId());
            assertEquals(TicketConstants.AUTO_CLOSE_REASON, closed.ticket().closeReason());
            assertEquals(List.of(ticket1.channelId()), closeGateway.deletedChannels);
            String expectedUrl = TranscriptUrls.canonicalUrl("https://bot.example.test", GUILD_A, ticket1.ticketNumber());
            assertEquals(1, closeGateway.logNotices.size());
            assertEquals(expectedUrl, closeGateway.logNotices.getFirst().transcriptUrl());
            assertEquals(1, closeGateway.dmNotices.size());
            assertEquals(expectedUrl, closeGateway.dmNotices.getFirst().transcriptUrl());

            // Opener replies to ticket2 -> permanently cancels its deadline.
            assertTrue(service.markOpenedByOpenerMessage(GUILD_A, ticket2.channelId(), OPENER));
            clock.advance(Duration.ofHours(30));
            assertTrue(service.findDuePendingTickets(10).isEmpty());
            assertInstanceOf(TicketService.CloseOutcome.TicketNotPending.class,
                    service.closeUnansweredTicket(ticket2.id(), new FakeCloseGateway(),
                            unansweredCapture(ticket2.ticketNumber(), t0.plus(Duration.ofHours(1)))));

            // Ticket 3: channel manually deleted on Discord before deadline -> closes cleanly without fake transcript.
            var ticket3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            clock.advance(Duration.ofHours(48));
            var missingCloseGateway = new FakeCloseGateway();
            var missingClosed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(ticket3.id(), missingCloseGateway,
                            new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.ChannelMissing())));
            assertFalse(missingClosed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, missingClosed.ticket().status());
            assertNull(missingClosed.ticket().closerId());
            assertEquals(TicketConstants.AUTO_CLOSE_REASON, missingClosed.ticket().closeReason());
            assertEquals(1, missingCloseGateway.logNotices.size());
            assertTrue(missingCloseGateway.logNotices.getFirst().channelAlreadyDeleted());
            assertNull(missingCloseGateway.logNotices.getFirst().transcriptUrl());
            assertEquals(1, missingCloseGateway.dmNotices.size());
            assertTrue(missingCloseGateway.dmNotices.getFirst().channelAlreadyDeleted());
        }
    }

    @Test
    void simultaneousOpenerReplyAndOfflineHistoryReconciliationPreventClosureWhileSystemMessagesDoNot() throws Exception {
        try (var context = startApplication()) {
            seedGuildAndConfig(context, GUILD_A, OWNER_A, CAT_A, ROLE_A, LOG_A, 12, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var transcriptRepo = context.getBean(TranscriptRepository.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8100);

            Instant t0 = clock.instant();
            // Ticket 1: offline/late opener message present in Discord history cancels auto-close and marks OPEN.
            var ticket1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            clock.advance(Duration.ofHours(12).plusSeconds(25));
            Instant lateOpenerReplyAt = t0.plus(Duration.ofHours(12)).plusSeconds(15);

            var closeGateway1 = new FakeCloseGateway();
            var historyWithLateOpener = new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                    "ticket-1", OWNER_A, BOT_ID,
                    List.of(
                            botIntroMessage("1001", t0.plusSeconds(1)),
                            humanMessage("1002", STAFF, "Staff", t0.plus(Duration.ofHours(2)), "Any details?"),
                            humanMessage("1003", OPENER, "Opener", lateOpenerReplyAt, "Sorry, here are my logs")),
                    Set.of(STAFF, BOT_ID)));

            assertInstanceOf(TicketService.CloseOutcome.TicketNotPending.class,
                    service.closeUnansweredTicket(ticket1.id(), closeGateway1, historyWithLateOpener));
            var reopened = ticketRepo.findById(ticket1.id()).orElseThrow();
            assertEquals(TicketStatus.OPEN, reopened.status());
            assertEquals(lateOpenerReplyAt, reopened.openedAt());
            assertNull(reopened.firstReplyDeadlineAt());
            assertNull(reopened.closerId());
            assertNull(reopened.closeReason());
            assertNull(reopened.closedAt());
            assertNull(reopened.inFlightUntil());
            assertTrue(transcriptRepo.findByTicketId(ticket1.id()).isEmpty());
            assertTrue(closeGateway1.deletedChannels.isEmpty());
            assertTrue(closeGateway1.logNotices.isEmpty());
            assertTrue(closeGateway1.dmNotices.isEmpty());

            // Ticket 2: system message (e.g. pin), webhook/bot message, and post-cutoff message do NOT cancel auto-close.
            var ticket2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            clock.advance(Duration.ofHours(12));
            var closeGateway2 = new FakeCloseGateway();
            var systemOnlyHistory = new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                    "ticket-2", OWNER_A, BOT_ID,
                    List.of(
                            botIntroMessage("2001", clock.instant().minus(Duration.ofHours(12))),
                            new TranscriptSnapshot.Message("2002", OPENER, "Opener", null, false,
                                    clock.instant().minus(Duration.ofHours(11)), null,
                                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(),
                                    "Pinned a message to this channel."),
                            new TranscriptSnapshot.Message("2003", OPENER, "Webhook", null, true,
                                    clock.instant().minus(Duration.ofHours(10)), null,
                                    TranscriptSnapshot.ContentFormat.MARKDOWN, "Webhook text",
                                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(), null),
                            humanMessage("2004", OPENER, "Opener", clock.instant().plusSeconds(1), "After cutoff")),
                    Set.of(STAFF, BOT_ID),
                    Map.of(),
                    Set.of("2002")));
            var closed2 = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(ticket2.id(), closeGateway2, systemOnlyHistory));
            assertEquals(TicketStatus.CLOSED, closed2.ticket().status());
            assertEquals(List.of(ticket2.channelId()), closeGateway2.deletedChannels);

            // Ticket 3: simultaneous live opener reply and deadline processing race.
            var ticket3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            clock.advance(Duration.ofHours(12));
            Instant raceReplyAt = clock.instant();
            var startGate = new CountDownLatch(1);
            var raceCloseGateway = new FakeCloseGateway();
            var raceCapture = new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                    "ticket-3", OWNER_A, BOT_ID,
                    List.of(
                            botIntroMessage("3001", raceReplyAt.minus(Duration.ofHours(12))),
                            humanMessage("3002", OPENER, "Opener", raceReplyAt, "Just in time!")),
                    Set.of(STAFF, BOT_ID)));

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var replyFuture = pool.submit(() -> {
                    awaitLatch(startGate);
                    return service.markOpenedByOpenerMessage(GUILD_A, ticket3.channelId(), OPENER);
                });
                var closeFuture = pool.submit(() -> {
                    awaitLatch(startGate);
                    return service.closeUnansweredTicket(ticket3.id(), raceCloseGateway, raceCapture);
                });
                startGate.countDown();

                replyFuture.get(5, TimeUnit.SECONDS);
                var raceOutcome = closeFuture.get(5, TimeUnit.SECONDS);
                assertInstanceOf(TicketService.CloseOutcome.TicketNotPending.class, raceOutcome);
            } finally {
                pool.shutdownNow();
            }

            // Regardless of which thread acquired the row lock first, opener reply wins and channel stays open.
            var afterRace = ticketRepo.findById(ticket3.id()).orElseThrow();
            assertEquals(TicketStatus.OPEN, afterRace.status());
            assertNull(afterRace.firstReplyDeadlineAt());
            assertTrue(raceCloseGateway.deletedChannels.isEmpty());
            assertTrue(transcriptRepo.findByTicketId(ticket3.id()).isEmpty());
        }
    }

    @Test
    void restartRecoveryPreRetentionFailureAndPostRetentionResumeAvoidRepeatingCleanup() {
        UUID ticket1Id;
        String ticket1Channel;
        UUID ticket2Id;
        String ticket2Channel;
        UUID ticket3Id;
        String ticket3Channel;
        UUID ticket4Id;
        String ticket4Channel;
        Instant t0 = clock.instant();

        // App instance 1: create four PENDING tickets and simulate in-flight failures before shutdown.
        try (var context1 = startApplication()) {
            seedGuildAndConfig(context1, GUILD_A, OWNER_A, CAT_A, ROLE_A, LOG_A, 6, "https://bot.example.test");
            var service = context1.getBean(TicketService.class);
            var jdbc = context1.getBean(JdbcTemplate.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8200);

            var t1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            var t2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            var t3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            var t4 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway)).ticket();
            ticket1Id = t1.id();
            ticket1Channel = t1.channelId();
            ticket2Id = t2.id();
            ticket2Channel = t2.channelId();
            ticket3Id = t3.id();
            ticket3Channel = t3.channelId();
            ticket4Id = t4.id();
            ticket4Channel = t4.channelId();

            clock.advance(Duration.ofHours(6));

            // Ticket 2: pre-retention transient capture failure rolls back to PENDING with deadline intact.
            var failingCapture = new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Failed("Discord 503"));
            assertInstanceOf(TicketService.CloseOutcome.CaptureFailed.class,
                    service.closeUnansweredTicket(ticket2Id, new FakeCloseGateway(), failingCapture));
            var afterCaptureFail = context1.getBean(TicketRepository.class).findById(ticket2Id).orElseThrow();
            assertEquals(TicketStatus.PENDING, afterCaptureFail.status());
            assertEquals(t0.plus(Duration.ofHours(6)), afterCaptureFail.firstReplyDeadlineAt());
            // Opener replies before retry -> permanently cancels closure.
            assertTrue(service.markOpenedByOpenerMessage(GUILD_A, ticket2Channel, OPENER));

            // Ticket 3: post-retention channel delete failure -> stays CLOSING with transcript + log + DM already done.
            var deleteFailGateway = new FakeCloseGateway();
            deleteFailGateway.nextDeleteResult.set(new TicketCloseGateway.ChannelDeleteResult.Unavailable());
            assertInstanceOf(TicketService.CloseOutcome.DeleteFailed.class,
                    service.closeUnansweredTicket(ticket3Id, deleteFailGateway, unansweredCapture(3, t0.plusSeconds(1))));
            assertEquals(1, deleteFailGateway.logNotices.size());
            assertEquals(1, deleteFailGateway.dmNotices.size());

            // Ticket 4: simulate hard JVM crash mid-capture (pre-retention CLOSING with closer_id=null and active lease).
            jdbc.update("""
                    UPDATE ticket
                    SET status = 'CLOSING', close_prior_status = 'PENDING',
                        in_flight_until = ?, close_cutoff_at = ?, closer_id = NULL,
                        close_reason = ?, closed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(clock.instant().plusSeconds(60)), Timestamp.from(clock.instant()),
                    TicketConstants.AUTO_CLOSE_REASON, Timestamp.from(clock.instant()), ticket4Id);
        }

        // Advance past crash lease and boot fresh App instance 2 against the same PostgreSQL DB.
        clock.advance(Duration.ofSeconds(90));
        Instant replyWhileCrashedAt = clock.instant().minusSeconds(10);

        try (var context2 = startApplication()) {
            var configured = context2.getBean(ConfiguredGuilds.class);
            configured.membership(GUILD_A, true);
            var service = context2.getBean(TicketService.class);
            var ticketRepo = context2.getBean(TicketRepository.class);

            // Ticket 1 survived restart as due PENDING -> auto-closes cleanly.
            var due = service.findDuePendingTickets(List.of(GUILD_A), List.of(), 10);
            assertEquals(List.of(ticket1Id), due.stream().map(TicketRecord::id).toList());
            var close1 = new FakeCloseGateway();
            var closed1 = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(ticket1Id, close1, unansweredCapture(1, t0.plusSeconds(1))));
            assertEquals(TicketStatus.CLOSED, closed1.ticket().status());
            assertEquals(List.of(ticket1Channel), close1.deletedChannels);

            // Ticket 2 was opened after rollback -> stays OPEN.
            assertEquals(TicketStatus.OPEN, ticketRepo.findById(ticket2Id).orElseThrow().status());

            // Ticket 3 and Ticket 4 both appear in resumable CLOSING sweep after restart.
            var resumableIds = service.findResumableClosingTickets(List.of(GUILD_A), List.of(), 10)
                    .stream().map(TicketRecord::id).toList();
            assertTrue(resumableIds.contains(ticket3Id));
            assertTrue(resumableIds.contains(ticket4Id));

            // Resuming Ticket 3 does NOT recapture or duplicate log/DM and finishes deleting the channel.
            var resume3Close = new FakeCloseGateway();
            var resume3Capture = unansweredCapture(3, t0.plusSeconds(1));
            var resumed3 = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.resumeClosingTicket(ticket3Id, resume3Close, resume3Capture));
            assertEquals(TicketStatus.CLOSED, resumed3.ticket().status());
            assertNull(resumed3.ticket().closerId());
            assertEquals(TicketConstants.AUTO_CLOSE_REASON, resumed3.ticket().closeReason());
            assertEquals(0, resume3Capture.captureCalls.get());
            assertTrue(resume3Close.logNotices.isEmpty());
            assertTrue(resume3Close.dmNotices.isEmpty());
            assertEquals(List.of(ticket3Channel), resume3Close.deletedChannels);

            // Resuming crashed pre-retention auto-close Ticket 4 refreshes close_cutoff_at, detects opener reply
            // sent during the crash, and transitions CLOSING -> OPEN without deleting or retaining a transcript.
            var resume4Close = new FakeCloseGateway();
            var resume4Capture = new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                    "ticket-4", OWNER_A, BOT_ID,
                    List.of(
                            botIntroMessage("4001", t0.plusSeconds(1)),
                            humanMessage("4002", OPENER, "Opener", replyWhileCrashedAt, "Replied during crash")),
                    Set.of(STAFF, BOT_ID)));
            assertInstanceOf(TicketService.CloseOutcome.TicketNotPending.class,
                    service.resumeClosingTicket(ticket4Id, resume4Close, resume4Capture));
            assertEquals(clock.instant(), resume4Capture.lastCutoffAt.get());
            var reopened4 = ticketRepo.findById(ticket4Id).orElseThrow();
            assertEquals(TicketStatus.OPEN, reopened4.status());
            assertEquals(replyWhileCrashedAt, reopened4.openedAt());
            assertNull(reopened4.firstReplyDeadlineAt());
            assertTrue(resume4Close.deletedChannels.isEmpty());
            assertTrue(context2.getBean(TranscriptRepository.class).findByTicketId(ticket4Id).isEmpty());

            // Manual close on an expired pre-retention auto-close takes over with human closer/reason even if opener replied.
            var jdbc2 = context2.getBean(JdbcTemplate.class);
            jdbc2.update("""
                    UPDATE ticket
                    SET status = 'CLOSING', close_prior_status = 'PENDING',
                        in_flight_until = ?, close_cutoff_at = ?, closer_id = NULL,
                        close_reason = ?, closed_at = ?, close_transcript_retained = FALSE
                    WHERE id = ?
                    """, Timestamp.from(clock.instant().minusSeconds(10)), Timestamp.from(clock.instant().minusSeconds(70)),
                    TicketConstants.AUTO_CLOSE_REASON, Timestamp.from(clock.instant().minusSeconds(70)), ticket4Id);
            var staffCloseActor = new TicketCloseActor(STAFF, false, false, Set.of(ROLE_A), true);
            assertInstanceOf(TicketService.CloseButtonCheck.ShowModal.class,
                    service.prepareCloseButton(GUILD_A, ticket4Channel, staffCloseActor));
            var manualTakeoverClose = new FakeCloseGateway();
            var manualClosed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, ticket4Channel, "Resolved by staff", staffCloseActor,
                            manualTakeoverClose, resume4Capture));
            assertTrue(manualClosed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, manualClosed.ticket().status());
            assertEquals(STAFF, manualClosed.ticket().closerId());
            assertEquals("Resolved by staff", manualClosed.ticket().closeReason());
            assertEquals(List.of(ticket4Channel), manualTakeoverClose.deletedChannels);
        }
    }

    @Test
    void guildSwitchPausesOldDeadlinesAcrossReenrollmentWhileImportedAndBotAbsenceTicketsResume() {
        try (var context = startApplication()) {
            UUID accountA = seedGuildAndConfig(context, GUILD_A, OWNER_A, CAT_A, ROLE_A, LOG_A, 12, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var configured = context.getBean(ConfiguredGuilds.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var gatewayA = new FakeTicketGateway(CAT_A, ROLE_A, 8300);

            Instant t0 = clock.instant();
            var oldPending = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA)).ticket();
            var oldPreRetentionClosing = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA)).ticket();
            jdbc.update("""
                    UPDATE ticket
                    SET status = 'CLOSING', close_prior_status = 'PENDING',
                        in_flight_until = ?, close_cutoff_at = ?, closer_id = NULL,
                        close_reason = ?, closed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(t0.plusSeconds(60)), Timestamp.from(t0),
                    TicketConstants.AUTO_CLOSE_REASON, Timestamp.from(t0), oldPreRetentionClosing.id());

            // Switch accountA from GUILD_A -> GUILD_B (following GuildEnrollments#leave + activate).
            jdbc.update("UPDATE guild_claim SET state = 'LEAVING' WHERE guild_id = ?", GUILD_A);
            jdbc.update("DELETE FROM guild_configuration WHERE guild_id = ?", GUILD_A);
            ticketRepo.detachGuildTickets(GUILD_A);
            // Even before configuredGuilds.refresh() runs, an opener message must NOT mutate the detached guild's paused ticket.
            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, oldPending.channelId(), OPENER));
            jdbc.update("DELETE FROM guild_claim WHERE guild_id = ?", GUILD_A);
            jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", GUILD_B);
            jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", GUILD_B, accountA);
            jdbc.update("""
                    INSERT INTO ticket_configuration(guild_id, category_id, support_role_id, log_channel_id,
                                                     max_open_tickets_per_user, auto_close_after_hours)
                    VALUES (?, ?, ?, ?, 3, 12)
                    """, GUILD_B, CAT_B, ROLE_B, LOG_B);
            configured.refresh();
            configured.membership(GUILD_B, true);

            // Both old GUILD_A tickets retain status=PENDING and their original deadline, but are marked auto_close_paused.
            var storedOld1 = ticketRepo.findById(oldPending.id()).orElseThrow();
            var storedOld2 = ticketRepo.findById(oldPreRetentionClosing.id()).orElseThrow();
            assertEquals(TicketStatus.PENDING, storedOld1.status());
            assertEquals(t0.plus(Duration.ofHours(12)), storedOld1.firstReplyDeadlineAt());
            assertTrue(storedOld1.autoClosePaused());
            assertEquals(TicketStatus.PENDING, storedOld2.status());
            assertEquals(t0.plus(Duration.ofHours(12)), storedOld2.firstReplyDeadlineAt());
            assertTrue(storedOld2.autoClosePaused());

            // Advance past GUILD_A deadline: old guild work does not run and replacement GUILD_B is unaffected.
            clock.advance(Duration.ofHours(13));
            assertTrue(service.findDuePendingTickets(List.of(GUILD_A, GUILD_B), List.of(), 10).isEmpty());
            assertInstanceOf(TicketService.CloseOutcome.NotConfigured.class,
                    service.closeUnansweredTicket(oldPending.id(), new FakeCloseGateway(),
                            unansweredCapture(1, t0.plusSeconds(1))));

            // Re-enroll GUILD_A with fresh ticket configuration: pre-detach tickets stay paused, new tickets auto-close.
            UUID reEnrollAccount = UUID.randomUUID();
            jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0)",
                    reEnrollAccount, "300000000000000099", "OwnerA2");
            jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", GUILD_A);
            jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", GUILD_A, reEnrollAccount);
            jdbc.update("""
                    INSERT INTO ticket_configuration(guild_id, category_id, support_role_id, log_channel_id,
                                                     max_open_tickets_per_user, auto_close_after_hours)
                    VALUES (?, ?, ?, ?, 5, 12)
                    """, GUILD_A, CAT_A, ROLE_A, LOG_A);
            configured.refresh();
            configured.membership(GUILD_A, true);

            assertTrue(service.findDuePendingTickets(List.of(GUILD_A), List.of(), 10).isEmpty());
            assertInstanceOf(TicketService.CloseOutcome.DeadlineNotDue.class,
                    service.closeUnansweredTicket(oldPending.id(), new FakeCloseGateway(),
                            unansweredCapture(1, t0.plusSeconds(1))));

            var newTicketA = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA)).ticket();
            assertFalse(newTicketA.autoClosePaused());

            // #74 imported active PENDING ticket for unenrolled GUILD_C runs once GUILD_C enrolls for the first time.
            UUID importedId = UUID.randomUUID();
            Instant importedDeadline = clock.instant().plus(Duration.ofHours(4));
            jdbc.update("""
                    INSERT INTO ticket(id, guild_id, ticket_number, opener_id, channel_id, status, correlation_id,
                                       created_at, first_reply_deadline_at)
                    VALUES (?, ?, 1, ?, '8999', 'PENDING', ?, ?, ?)
                    """, importedId, GUILD_C, OPENER, UUID.randomUUID(),
                    Timestamp.from(clock.instant()), Timestamp.from(importedDeadline));

            // Temporary bot absence on GUILD_B pauses sweeps without marking tickets paused; reinvite resumes automatically.
            var gatewayB = new FakeTicketGateway(CAT_B, ROLE_B, 8400);
            var ticketB = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_B, OPENER, gatewayB)).ticket();
            configured.membership(GUILD_B, false);

            clock.advance(Duration.ofHours(12));
            // GUILD_C is unenrolled, GUILD_B bot is absent -> only newTicketA is due among connected guilds.
            var dueWhileAbsent = service.findDuePendingTickets(List.of(GUILD_A, GUILD_C), List.of(), 10);
            assertEquals(List.of(newTicketA.id()), dueWhileAbsent.stream().map(TicketRecord::id).toList());
            assertFalse(ticketRepo.findById(ticketB.id()).orElseThrow().autoClosePaused());

            // Reinvite bot to GUILD_B and enroll GUILD_C -> both ticketB and importedId become due and auto-close.
            configured.membership(GUILD_B, true);
            seedGuildAndConfig(context, GUILD_C, OWNER_C, CAT_C, ROLE_C, LOG_C, 12, null);

            var dueAfterResume = service.findDuePendingTickets(List.of(GUILD_A, GUILD_B, GUILD_C), List.of(), 10)
                    .stream().map(TicketRecord::id).toList();
            assertEquals(Set.of(newTicketA.id(), ticketB.id(), importedId), Set.copyOf(dueAfterResume));

            var closeB = new FakeCloseGateway();
            assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(ticketB.id(), closeB, unansweredCapture(ticketB.ticketNumber(), t0)));
            var closeC = new FakeCloseGateway();
            assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(importedId, closeC, unansweredCapture(1, t0)));
            assertEquals(List.of("8999"), closeC.deletedChannels);
        }
    }

    @Test
    void concurrentDetachAndUnconfiguredReenrollmentBlockMarkOpenedByOpenerMessage() throws Exception {
        try (var context = startApplication()) {
            UUID accountA = seedGuildAndConfig(context, GUILD_A, OWNER_A, CAT_A, ROLE_A, LOG_A, 12, null);
            var service = context.getBean(TicketService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var configured = context.getBean(ConfiguredGuilds.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var txTemplate = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            var gatewayA = new FakeTicketGateway(CAT_A, ROLE_A, 8500);

            var pending = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA)).ticket();
            Instant originalDeadline = pending.firstReplyDeadlineAt();

            var detachLocked = new CountDownLatch(1);
            var releaseDetach = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var detachFuture = pool.submit(() -> txTemplate.executeWithoutResult(_ -> {
                    jdbc.update("UPDATE guild_claim SET state = 'LEAVING' WHERE guild_id = ?", GUILD_A);
                    jdbc.update("DELETE FROM guild_configuration WHERE guild_id = ?", GUILD_A);
                    ticketRepo.detachGuildTickets(GUILD_A);
                    detachLocked.countDown();
                    awaitLatch(releaseDetach);
                }));
                assertTrue(detachLocked.await(5, TimeUnit.SECONDS));

                // Opener message arrives while detach holds guild_claim/ticket locks and before configuredGuilds.refresh().
                var replyFuture = pool.submit(() ->
                        service.markOpenedByOpenerMessage(GUILD_A, pending.channelId(), OPENER));
                long waitDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                boolean blockedOnLock = false;
                while (System.nanoTime() < waitDeadlineNanos) {
                    Integer waiting = jdbc.queryForObject("""
                            SELECT COUNT(*)
                            FROM pg_stat_activity
                            WHERE datname = current_database()
                              AND pid <> pg_backend_pid()
                              AND state = 'active'
                              AND wait_event_type = 'Lock'
                            """, Integer.class);
                    if (waiting != null && waiting > 0) {
                        blockedOnLock = true;
                        break;
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                assertTrue(blockedOnLock, "Expected markOpenedByOpenerMessage to block on the active detach lock");
                releaseDetach.countDown();

                detachFuture.get(5, TimeUnit.SECONDS);
                assertFalse(replyFuture.get(5, TimeUnit.SECONDS));
            } finally {
                releaseDetach.countDown();
                pool.shutdownNow();
            }

            var afterDetach = ticketRepo.findById(pending.id()).orElseThrow();
            assertEquals(TicketStatus.PENDING, afterDetach.status());
            assertTrue(afterDetach.autoClosePaused());
            assertEquals(originalDeadline, afterDetach.firstReplyDeadlineAt());

            // Re-enroll GUILD_A WITHOUT ticket_configuration -> markOpenedByOpenerMessage must still reject.
            jdbc.update("DELETE FROM guild_claim WHERE guild_id = ?", GUILD_A);
            jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", GUILD_A);
            jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", GUILD_A, accountA);
            configured.refresh();
            configured.membership(GUILD_A, true);

            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, pending.channelId(), OPENER));
            var afterReenrollWithoutSetup = ticketRepo.findById(pending.id()).orElseThrow();
            assertEquals(TicketStatus.PENDING, afterReenrollWithoutSetup.status());
            assertTrue(afterReenrollWithoutSetup.autoClosePaused());
            assertEquals(originalDeadline, afterReenrollWithoutSetup.firstReplyDeadlineAt());
        }
    }

    @Test
    void v21MigrationBackfillsPauseStateForPreV21DetachedTicketsOnly() throws SQLException {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target("20")
                .load()
                .migrate();

        Instant t0 = clock.instant();
        UUID accountA = UUID.randomUUID();
        UUID detachedTicketId = UUID.randomUUID();
        UUID postDetachTicketId = UUID.randomUUID();
        UUID importedTicketId = UUID.randomUUID();
        UUID botRemovedTicketId = UUID.randomUUID();

        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            try (var ps = connection.prepareStatement(
                    "INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0)")) {
                ps.setObject(1, accountA);
                ps.setString(2, OWNER_A);
                ps.setString(3, "OwnerA");
                ps.executeUpdate();
            }
            // Guild A detached at t0 - 4h (after detachedTicketId at t0 - 5h, before postDetachTicketId at t0 - 1h).
            try (var ps = connection.prepareStatement("""
                    INSERT INTO guild_audit(occurred_at, account_id, discord_id, guild_id, destination, action, outcome)
                    VALUES (?, ?, ?, ?, NULL, ?, ?)
                    """)) {
                ps.setTimestamp(1, Timestamp.from(t0.minus(Duration.ofHours(4))));
                ps.setObject(2, accountA);
                ps.setString(3, OWNER_A);
                ps.setString(4, GUILD_A);
                ps.setString(5, "DETACH");
                ps.setString(6, "LEAVING");
                ps.executeUpdate();

                // Guild B had temporary bot removal only (SUSPEND/REMOVED), never detached.
                ps.setTimestamp(1, Timestamp.from(t0.minus(Duration.ofHours(2))));
                ps.setObject(2, accountA);
                ps.setString(3, OWNER_A);
                ps.setString(4, GUILD_B);
                ps.setString(5, "SUSPEND");
                ps.setString(6, "REMOVED");
                ps.executeUpdate();
            }
            try (var ps = connection.prepareStatement("""
                    INSERT INTO ticket(id, guild_id, ticket_number, opener_id, channel_id, status, correlation_id,
                                       created_at, first_reply_deadline_at)
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)
                    """)) {
                insertPreV21Pending(ps, detachedTicketId, GUILD_A, 1, "9101", t0.minus(Duration.ofHours(5)), t0.minus(Duration.ofHours(1)));
                insertPreV21Pending(ps, postDetachTicketId, GUILD_A, 2, "9102", t0.minus(Duration.ofHours(1)), t0.minus(Duration.ofMinutes(5)));
                insertPreV21Pending(ps, importedTicketId, GUILD_C, 1, "9103", t0.minus(Duration.ofHours(10)), t0.minus(Duration.ofHours(2)));
                insertPreV21Pending(ps, botRemovedTicketId, GUILD_B, 1, "9104", t0.minus(Duration.ofHours(3)), t0.minus(Duration.ofMinutes(10)));
            }
        }

        // Booting the app runs V21 migration and verifies backfilled pause states after re-enrollment.
        try (var context = startApplication()) {
            var ticketRepo = context.getBean(TicketRepository.class);
            var service = context.getBean(TicketService.class);

            assertTrue(ticketRepo.findById(detachedTicketId).orElseThrow().autoClosePaused());
            assertFalse(ticketRepo.findById(postDetachTicketId).orElseThrow().autoClosePaused());
            assertFalse(ticketRepo.findById(importedTicketId).orElseThrow().autoClosePaused());
            assertFalse(ticketRepo.findById(botRemovedTicketId).orElseThrow().autoClosePaused());

            // Re-enroll GUILD_A, enroll GUILD_B and GUILD_C with ticket configuration: only non-detached tickets are due.
            seedGuildAndConfig(context, GUILD_A, "300000000000000088", CAT_A, ROLE_A, LOG_A, 12, null);
            seedGuildAndConfig(context, GUILD_B, "300000000000000089", CAT_B, ROLE_B, LOG_B, 12, null);
            seedGuildAndConfig(context, GUILD_C, OWNER_C, CAT_C, ROLE_C, LOG_C, 12, null);

            var dueIds = service.findDuePendingTickets(List.of(GUILD_A, GUILD_B, GUILD_C), List.of(), 10)
                    .stream().map(TicketRecord::id).toList();
            assertEquals(Set.of(postDetachTicketId, importedTicketId, botRemovedTicketId), Set.copyOf(dueIds));
            assertInstanceOf(TicketService.CloseOutcome.DeadlineNotDue.class,
                    service.closeUnansweredTicket(detachedTicketId, new FakeCloseGateway(), unansweredCapture(1, t0)));
        }
    }

    private static void insertPreV21Pending(java.sql.PreparedStatement ps, UUID id, String guildId, int ticketNumber,
                                            String channelId, Instant createdAt, Instant deadlineAt) throws SQLException {
        ps.setObject(1, id);
        ps.setString(2, guildId);
        ps.setInt(3, ticketNumber);
        ps.setString(4, OPENER);
        ps.setString(5, channelId);
        ps.setObject(6, UUID.randomUUID());
        ps.setTimestamp(7, Timestamp.from(createdAt));
        ps.setTimestamp(8, Timestamp.from(deadlineAt));
        ps.executeUpdate();
    }

    private UUID seedGuildAndConfig(ConfigurableApplicationContext context, String guildId, String ownerId,
                                    String categoryId, String supportRoleId, String logChannelId,
                                    int autoCloseAfterHours, @Nullable String publicUrl) {
        var jdbc = context.getBean(JdbcTemplate.class);
        UUID accountId = UUID.randomUUID();
        if (publicUrl != null) {
            jdbc.update("UPDATE installation_configuration SET public_url = ? WHERE id = 1", publicUrl);
        }
        jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0)",
                accountId, ownerId, "Owner-" + guildId);
        jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", guildId);
        jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", guildId, accountId);
        jdbc.update("""
                INSERT INTO ticket_configuration(guild_id, category_id, support_role_id, log_channel_id,
                                                 max_open_tickets_per_user, auto_close_after_hours)
                VALUES (?, ?, ?, ?, 5, ?)
                """, guildId, categoryId, supportRoleId, logChannelId, autoCloseAfterHours);
        var configured = context.getBean(ConfiguredGuilds.class);
        configured.refresh();
        configured.membership(guildId, true);
        return accountId;
    }

    private ConfigurableApplicationContext startApplication() {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
        });
        var context = application.run(
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--discord.ticket.close-sweep-initial-delay-ms=3600000",
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
        var completed = new CompletableFuture<Void>();
        context.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        return context;
    }

    private static FakeCaptureGateway unansweredCapture(int ticketNumber, Instant introAt) {
        return new FakeCaptureGateway(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                "ticket-" + ticketNumber, OWNER_A, BOT_ID,
                List.of(
                        botIntroMessage("1000", introAt),
                        humanMessage("1001", STAFF, "Staff", introAt.plusSeconds(30), "How can I help?")),
                Set.of(STAFF, BOT_ID)));
    }

    private static TranscriptSnapshot.Message botIntroMessage(String id, Instant at) {
        return new TranscriptSnapshot.Message(
                id, BOT_ID, "Bot", null, true, at, null,
                TranscriptSnapshot.ContentFormat.MARKDOWN, "Welcome to support",
                TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(), null);
    }

    private static TranscriptSnapshot.Message humanMessage(String id, String authorId, String name,
                                                           Instant at, String content) {
        return new TranscriptSnapshot.Message(
                id, authorId, name, null, false, at, null,
                TranscriptSnapshot.ContentFormat.MARKDOWN, content,
                TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(), null);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }

    private record Notice(String target, TicketRecord ticket,
                          @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {}

    private static final class FakeCloseGateway implements TicketCloseGateway {
        final List<Notice> logNotices = Collections.synchronizedList(new ArrayList<>());
        final List<Notice> dmNotices = Collections.synchronizedList(new ArrayList<>());
        final List<String> deletedChannels = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<ChannelDeleteResult> nextDeleteResult =
                new AtomicReference<>(new ChannelDeleteResult.Deleted());

        @Override
        public void logTicketClosed(String logChannelId, TicketRecord ticket,
                                    @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {
            logNotices.add(new Notice(logChannelId, ticket, transcriptUrl, channelAlreadyDeleted));
        }

        @Override
        public void sendOpenerCloseDm(TicketRecord ticket, @Nullable String transcriptUrl,
                                      boolean channelAlreadyDeleted) {
            dmNotices.add(new Notice(ticket.openerId(), ticket, transcriptUrl, channelAlreadyDeleted));
        }

        @Override
        public ChannelDeleteResult deleteTicketChannel(String channelId) {
            ChannelDeleteResult result = nextDeleteResult.get();
            if (result instanceof ChannelDeleteResult.Deleted) {
                deletedChannels.add(channelId);
            }
            return result;
        }
    }

    private static final class FakeCaptureGateway implements TranscriptCaptureGateway {
        final AtomicInteger captureCalls = new AtomicInteger();
        final AtomicReference<@Nullable Instant> lastCutoffAt = new AtomicReference<>();
        private final CaptureOutcome outcome;

        FakeCaptureGateway(CaptureOutcome outcome) {
            this.outcome = outcome;
        }

        @Override
        public CaptureOutcome capture(String guildId, String channelId, int ticketNumber, @Nullable Instant cutoffAt) {
            return capture(guildId, channelId, ticketNumber, cutoffAt, () -> true);
        }

        @Override
        public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                      @Nullable Instant cutoffAt, java.util.function.BooleanSupplier keepAlive) {
            captureCalls.incrementAndGet();
            lastCutoffAt.set(cutoffAt);
            return outcome;
        }
    }

    private static final class FakeTicketGateway implements TicketDiscordGateway {
        private final String existingCategoryId;
        private final String existingSupportRoleId;
        private final AtomicInteger channelSeq;
        final Map<String, String> channels = new ConcurrentHashMap<>();

        FakeTicketGateway(String existingCategoryId, String existingSupportRoleId, int startChannelId) {
            this.existingCategoryId = existingCategoryId;
            this.existingSupportRoleId = existingSupportRoleId;
            this.channelSeq = new AtomicInteger(startChannelId);
        }

        @Override public boolean hasCategory(String categoryId) { return existingCategoryId.equals(categoryId); }
        @Override public boolean hasSupportRole(String supportRoleId) { return existingSupportRoleId.equals(supportRoleId); }
        @Override public boolean hasTextChannel(String channelId) { return channels.containsKey(channelId); }
        @Override public Optional<String> findCorrelatedChannel(String categoryId, String channelName,
                                                                UUID correlationId, String openerId) {
            return Optional.empty();
        }

        @Override
        public ChannelCreateResult createTicketChannel(String categoryId, String channelName,
                                                       UUID correlationId, String openerId, String supportRoleId) {
            String id = String.valueOf(channelSeq.incrementAndGet());
            channels.put(id, channelName);
            return new ChannelCreateResult.Created(id);
        }

        @Override
        public IntroPostResult ensureIntroPosted(String channelId, String openerId,
                                                 String supportRoleId, String introDescription) {
            return new IntroPostResult.Posted(false);
        }

        @Override public void deleteChannelBestEffort(String channelId) { channels.remove(channelId); }
        @Override public void logTicketCreated(String logChannelId, int ticketNumber, String openerId) {}
    }

    private static final class FakeStaffGateway implements TicketStaffGateway {
        private final String botUserId;

        FakeStaffGateway(String botUserId) {
            this.botUserId = botUserId;
        }

        @Override public String botUserId() { return botUserId; }
        @Override public boolean removeClaimButton() { return true; }
        @Override public void postClaimNotice(String channelId, String claimerId) {}
        @Override public MemberResolution resolveAddTargets(List<String> userIds) { return new MemberResolution.AllValid(); }
        @Override public RemoveTargetCheck checkRemoveTargets(String channelId, List<String> userIds) { return new RemoveTargetCheck.Valid(); }
        @Override public PermissionUpdateResult addParticipantOverrides(String channelId, List<String> userIds) { return new PermissionUpdateResult.Updated(); }
        @Override public PermissionUpdateResult removeParticipantOverrides(String channelId, List<String> userIds) { return new PermissionUpdateResult.Updated(); }
    }

    private static final class MutableClock extends Clock {
        private static final Instant INITIAL = Instant.parse("2026-12-21T12:00:00Z");
        private Instant now = INITIAL;

        void reset() { now = INITIAL; }
        void advance(Duration delta) { now = now.plus(delta); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
