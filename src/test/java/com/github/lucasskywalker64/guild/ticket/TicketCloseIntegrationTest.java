package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class TicketCloseIntegrationTest {

    private static final String GUILD_A = "100000000000000001";
    private static final String GUILD_B = "100000000000000002";
    private static final String OWNER_A = "300000000000000001";
    private static final String OWNER_A_NEW = "300000000000000099";
    private static final String OPENER = "900000000000000001"; // Never registered in dashboard_account
    private static final String PARTICIPANT = "900000000000000002"; // Never registered in dashboard_account
    private static final String STAFF = "900000000000000003";
    private static final String ADMIN = "900000000000000004";
    private static final String OUTSIDER = "900000000000000005";
    private static final String BOT_ID = "999000000000000001";
    private static final String CAT_A = "400000000000000001";
    private static final String ROLE_A = "500000000000000001";
    private static final String LOG_A = "600000000000000001";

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
    }

    @Test
    void authorizedParticipantClosesWithoutDashboardAccountAndRetainsHistoricalAccessAfterPrimaryLinkSwitch() {
        var hookCalls = new AtomicInteger();
        TicketCloseAttachmentHook failingHook = (_, _, _, _, _) -> {
            hookCalls.incrementAndGet();
            throw new IllegalStateException("S3 unavailable");
        };

        try (var context = startApplication(failingHook)) {
            UUID accountA = seedGuildAndConfig(context, 3, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8000);
            var staffGateway = new FakeStaffGateway(BOT_ID);
            staffGateway.guildMembers.add(PARTICIPANT);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            String channelId = created.ticket().channelId();
            assertNotNull(channelId);

            // Add participant via staff command (neither opener nor participant has a dashboard account).
            var staffActor = new TicketStaffActor(STAFF, false, false, Set.of(ROLE_A));
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.addMembers(GUILD_A, channelId, false, PARTICIPANT, staffActor, staffGateway));
            assertInstanceOf(TicketService.ClaimOutcome.Claimed.class,
                    service.claimTicket(GUILD_A, channelId, staffActor, staffGateway));

            // Unauthorized manual-UI viewer (canViewChannel=true, not opener/participant/staff) is rejected.
            var outsiderWithView = new TicketCloseActor(OUTSIDER, false, false, Set.of(), true);
            assertInstanceOf(TicketService.CloseButtonCheck.Forbidden.class,
                    service.prepareCloseButton(GUILD_A, channelId, outsiderWithView));
            var closeGateway = new FakeCloseGateway();
            var captureGateway = new FakeCaptureGateway();
            assertInstanceOf(TicketService.CloseOutcome.Forbidden.class,
                    service.closeTicket(GUILD_A, channelId, "nope", outsiderWithView, closeGateway, captureGateway));

            // Participant who lost live VIEW_CHANNEL access is also rejected.
            var participantWithoutView = new TicketCloseActor(PARTICIPANT, false, false, Set.of(), false);
            assertInstanceOf(TicketService.CloseOutcome.Forbidden.class,
                    service.closeTicket(GUILD_A, channelId, "nope", participantWithoutView, closeGateway, captureGateway));

            // Reason longer than max length is rejected cleanly before state transition.
            var participantActor = new TicketCloseActor(PARTICIPANT, false, false, Set.of(), true);
            assertInstanceOf(TicketService.CloseOutcome.InvalidReason.class,
                    service.closeTicket(GUILD_A, channelId, "x".repeat(TicketConstants.MAX_CLOSE_REASON_LENGTH + 1),
                            participantActor, closeGateway, captureGateway));

            // Eligible participant prepares modal and closes with reason; attachment hook failure does not block cleanup.
            var showModal = assertInstanceOf(TicketService.CloseButtonCheck.ShowModal.class,
                    service.prepareCloseButton(GUILD_A, channelId, participantActor));
            assertEquals(1, showModal.ticketNumber());

            Instant expectedCutoff = clock.instant();
            var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, channelId, "  Resolved by participant  ",
                            participantActor, closeGateway, captureGateway));
            assertTrue(closed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, closed.ticket().status());
            assertEquals(PARTICIPANT, closed.ticket().closerId());
            assertEquals("Resolved by participant", closed.ticket().closeReason());
            assertEquals(expectedCutoff, closed.ticket().closedAt());
            assertEquals(expectedCutoff, captureGateway.lastCutoffAt.get());
            assertEquals(1, hookCalls.get());
            assertEquals(List.of(channelId), closeGateway.deletedChannels);

            String expectedUrl = TranscriptUrls.canonicalUrl("https://bot.example.test", GUILD_A, 1);
            assertEquals(1, closeGateway.logNotices.size());
            assertEquals(expectedUrl, closeGateway.logNotices.getFirst().transcriptUrl());
            assertFalse(closeGateway.logNotices.getFirst().channelAlreadyDeleted());
            assertEquals(1, closeGateway.dmNotices.size());
            assertEquals(expectedUrl, closeGateway.dmNotices.getFirst().transcriptUrl());

            // /ticket list includes clickable transcript URL for closed tickets with retained transcript.
            var listed = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 1, gateway));
            assertEquals(1, listed.entries().size());
            assertEquals(TicketStatus.CLOSED, listed.entries().getFirst().status());
            assertEquals(expectedUrl, listed.entries().getFirst().transcriptUrl());

            // Historical access snapshot uses raw IDs and survives primary Discord identity replacement on dashboard_account.
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, OPENER));
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, PARTICIPANT));
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, OWNER_A));
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, STAFF));
            assertFalse(transcriptService.isAuthorizedReader(GUILD_A, 1, BOT_ID));

            jdbc.update("UPDATE dashboard_account SET discord_id = ?, discord_login_version = discord_login_version + 1 WHERE id = ?",
                    OWNER_A_NEW, accountA);
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, OWNER_A));
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, 1, PARTICIPANT));
            assertFalse(transcriptService.isAuthorizedReader(GUILD_A, 1, OWNER_A_NEW));
        }
    }

    @Test
    void captureFailureRollsBackAndKeepsChannelWhileDepartedOpenerAndFailedNoticesStillCompleteCleanup() {
        try (var context = startApplication(null)) {
            seedGuildAndConfig(context, 3, null); // Unset public_url -> links omitted gracefully
            var service = context.getBean(TicketService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8100);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            String channelId = created.ticket().channelId();
            Instant originalDeadline = created.ticket().firstReplyDeadlineAt();
            assertNotNull(originalDeadline);

            var openerActor = new TicketCloseActor(OPENER, false, false, Set.of(), true);
            var closeGateway = new FakeCloseGateway();
            var captureGateway = new FakeCaptureGateway();
            captureGateway.nextOutcome.set(new TranscriptCaptureGateway.CaptureOutcome.Failed("Discord 503"));

            // Capture failure rolls back CLOSING -> PENDING with original deadline intact and channel untouched.
            assertInstanceOf(TicketService.CloseOutcome.CaptureFailed.class,
                    service.closeTicket(GUILD_A, channelId, "Try 1", openerActor, closeGateway, captureGateway));
            assertTrue(closeGateway.deletedChannels.isEmpty());
            assertTrue(closeGateway.logNotices.isEmpty());
            var afterFail = context.getBean(TicketRepository.class).findById(created.ticket().id()).orElseThrow();
            assertEquals(TicketStatus.PENDING, afterFail.status());
            assertEquals(originalDeadline, afterFail.firstReplyDeadlineAt());
            assertNull(afterFail.closerId());
            assertNull(afterFail.closeReason());
            assertNull(afterFail.inFlightUntil());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ticket_transcript WHERE ticket_id = ?",
                    Integer.class, created.ticket().id()));

            // Retry succeeds even when log channel throws and opener DM fails (departed opener / closed DMs).
            captureGateway.nextOutcome.set(null);
            closeGateway.failLog = true;
            closeGateway.failDm = true;
            var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, channelId, "   ", openerActor, closeGateway, captureGateway));
            assertTrue(closed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, closed.ticket().status());
            assertNull(closed.ticket().closeReason());
            assertEquals(List.of(channelId), closeGateway.deletedChannels);

            // public_url unset -> transcriptUrl omitted in /ticket list too.
            var listed = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 1, gateway));
            assertNull(listed.entries().getFirst().transcriptUrl());
        }
    }

    @Test
    void concurrentCloseIsBlockedAndDeleteFailureResumesWithoutRecapturingOrExpandingAccess() throws Exception {
        try (var context = startApplication(null)) {
            seedGuildAndConfig(context, 1, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8200);
            var staffGateway = new FakeStaffGateway(BOT_ID);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            String channelId = created.ticket().channelId();

            var captureEntered = new CountDownLatch(1);
            var releaseCapture = new CountDownLatch(1);
            var closeGateway = new FakeCloseGateway();
            closeGateway.nextDeleteResult.set(new TicketCloseGateway.ChannelDeleteResult.Unavailable());

            var captureGateway = new FakeCaptureGateway();
            captureGateway.onCapture = () -> {
                captureEntered.countDown();
                try {
                    assertTrue(releaseCapture.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                }
            };

            var openerActor = new TicketCloseActor(OPENER, false, false, Set.of(), true);
            var adminActor = new TicketCloseActor(ADMIN, false, true, Set.of(), true);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var firstClose = pool.submit(() ->
                        service.closeTicket(GUILD_A, channelId, "First reason", openerActor, closeGateway, captureGateway));
                assertTrue(captureEntered.await(5, TimeUnit.SECONDS));

                // While CLOSING is in-flight: second close, button check, claim, participant edits, opener reply, and new ticket cap all see CLOSING.
                assertInstanceOf(TicketService.CloseOutcome.InProgress.class,
                        service.closeTicket(GUILD_A, channelId, "Second reason", adminActor, closeGateway, captureGateway));
                assertInstanceOf(TicketService.CloseButtonCheck.InProgress.class,
                        service.prepareCloseButton(GUILD_A, channelId, adminActor));
                var staffActor = new TicketStaffActor(STAFF, false, false, Set.of(ROLE_A));
                assertInstanceOf(TicketService.ClaimOutcome.TicketInactive.class,
                        service.claimTicket(GUILD_A, channelId, staffActor, staffGateway));
                assertInstanceOf(TicketService.ParticipantOutcome.TicketInactive.class,
                        service.addMembers(GUILD_A, channelId, false, PARTICIPANT, staffActor, staffGateway));
                assertInstanceOf(TicketService.ParticipantOutcome.TicketInactive.class,
                        service.removeMembers(GUILD_A, channelId, false, PARTICIPANT, staffActor, staffGateway));
                assertFalse(service.markOpenedByOpenerMessage(GUILD_A, channelId, OPENER));
                assertInstanceOf(TicketService.CreationOutcome.LimitReached.class,
                        service.createTicket(GUILD_A, OPENER, gateway));

                releaseCapture.countDown();
                // Retention + log + DM succeeded, channel deletion failed transiently -> DeleteFailed.
                assertInstanceOf(TicketService.CloseOutcome.DeleteFailed.class, firstClose.get(5, TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }

            // Ticket remains CLOSING with transcript retained, notices attempted, and lease cleared.
            var stuck = ticketRepo.findById(created.ticket().id()).orElseThrow();
            assertEquals(TicketStatus.CLOSING, stuck.status());
            assertTrue(stuck.closeTranscriptRetained());
            assertTrue(stuck.closeLogAttempted());
            assertTrue(stuck.closeDmAttempted());
            assertNull(stuck.inFlightUntil());
            assertEquals(1, captureGateway.captureCalls.get());
            assertEquals(1, closeGateway.logNotices.size());
            assertEquals(1, closeGateway.dmNotices.size());

            // Clicking Close button on stuck post-retention CLOSING ticket skips modal and requests ResumeCleanup.
            assertInstanceOf(TicketService.CloseButtonCheck.ResumeCleanup.class,
                    service.prepareCloseButton(GUILD_A, channelId, adminActor));

            // Background sweep also sees this resumable CLOSING ticket.
            var resumable = service.findResumableClosingTickets(10);
            assertEquals(1, resumable.size());
            assertEquals(created.ticket().id(), resumable.getFirst().id());

            // Manual retry by ADMIN with a different reason resumes cleanup when Discord reports AlreadyAbsent (404):
            // must NOT recapture, must NOT duplicate log/DM, must NOT expand access to ADMIN, and must keep original closer/reason.
            closeGateway.nextDeleteResult.set(new TicketCloseGateway.ChannelDeleteResult.AlreadyAbsent());
            var retried = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, channelId, "Different retry reason", adminActor, closeGateway, captureGateway));
            assertTrue(retried.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, retried.ticket().status());
            assertEquals(OPENER, retried.ticket().closerId());
            assertEquals("First reason", retried.ticket().closeReason());
            assertEquals(1, captureGateway.captureCalls.get());
            assertEquals(1, closeGateway.logNotices.size());
            assertEquals(1, closeGateway.dmNotices.size());
            assertFalse(transcriptService.isAuthorizedReader(GUILD_A, 1, ADMIN));
        }
    }

    @Test
    void preCaptureChannelMissingClosesWithoutFakeTranscriptAndSystemAutoCloseRespectsPendingRace() {
        try (var context = startApplication(null)) {
            seedGuildAndConfig(context, 3, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var transcriptRepo = context.getBean(TranscriptRepository.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8300);

            // Ticket 1: pre-capture 404 ChannelMissing closes cleanly with no transcript row.
            var t1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            var closeGateway = new FakeCloseGateway();
            var missingCapture = new FakeCaptureGateway();
            missingCapture.nextOutcome.set(new TranscriptCaptureGateway.CaptureOutcome.ChannelMissing());

            var missingClosed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, t1.ticket().channelId(), "Gone",
                            new TicketCloseActor(OPENER, false, false, Set.of(), true),
                            closeGateway, missingCapture));
            assertFalse(missingClosed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, missingClosed.ticket().status());
            assertTrue(transcriptRepo.findByTicketId(t1.ticket().id()).isEmpty());
            assertEquals(1, closeGateway.logNotices.size());
            assertTrue(closeGateway.logNotices.getFirst().channelAlreadyDeleted());
            assertNull(closeGateway.logNotices.getFirst().transcriptUrl());

            // Ticket 2: opener replies first -> OPEN -> closeUnansweredTicket (#69) returns TicketNotPending.
            var t2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            assertTrue(service.markOpenedByOpenerMessage(GUILD_A, t2.ticket().channelId(), OPENER));
            assertInstanceOf(TicketService.CloseOutcome.TicketNotPending.class,
                    service.closeUnansweredTicket(t2.ticket().id(), "Autoclose due to inactivity",
                            closeGateway, new FakeCaptureGateway()));

            // Ticket 3: stays PENDING past deadline with no opener message -> closeUnansweredTicket closes with closerId=null and sends opener DM.
            var t3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            clock.advance(Duration.ofHours(72));
            var autoCloseGateway = new FakeCloseGateway();
            var unansweredCapture = new FakeCaptureGateway();
            unansweredCapture.nextOutcome.set(new TranscriptCaptureGateway.CaptureOutcome.Captured(
                    "ticket-3", OWNER_A, BOT_ID,
                    List.of(new TranscriptSnapshot.Message(
                            "1002", BOT_ID, "Bot", null, true,
                            Instant.parse("2026-12-21T12:00:01Z"), null,
                            TranscriptSnapshot.ContentFormat.MARKDOWN, "Welcome",
                            TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(), null)),
                    Set.of(STAFF, BOT_ID)));
            var autoClosed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeUnansweredTicket(t3.ticket().id(), TicketConstants.AUTO_CLOSE_REASON,
                            autoCloseGateway, unansweredCapture));
            assertTrue(autoClosed.transcriptRetained());
            assertEquals(TicketStatus.CLOSED, autoClosed.ticket().status());
            assertNull(autoClosed.ticket().closerId());
            assertEquals(TicketConstants.AUTO_CLOSE_REASON, autoClosed.ticket().closeReason());
            assertEquals(1, autoCloseGateway.dmNotices.size());

            // Support-role member with live VIEW_CHANNEL can also close directly.
            var t4 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            var supportCloseGateway = new FakeCloseGateway();
            var supportActor = new TicketCloseActor(STAFF, false, false, Set.of(ROLE_A), true);
            var supportClosed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.closeTicket(GUILD_A, t4.ticket().channelId(), "Handled by support",
                            supportActor, supportCloseGateway, new FakeCaptureGateway()));
            assertTrue(supportClosed.transcriptRetained());
            assertEquals(STAFF, supportClosed.ticket().closerId());
            assertEquals("Handled by support", supportClosed.ticket().closeReason());
            assertEquals(List.of(t4.ticket().channelId()), supportCloseGateway.deletedChannels);
        }
    }

    @Test
    void restartResumesExpiredClosingLeaseAndGuildDetachmentStopsOutboundCleanupWhilePreservingTranscripts() {
        try (var context = startApplication(null)) {
            seedGuildAndConfig(context, 3, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8400);

            // Ticket 1: simulate crash mid-close with expired lease after retention -> sweep resumes cleanly.
            var t1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            var failDelete = new FakeCloseGateway();
            failDelete.nextDeleteResult.set(new TicketCloseGateway.ChannelDeleteResult.Unavailable());
            assertInstanceOf(TicketService.CloseOutcome.DeleteFailed.class,
                    service.closeTicket(GUILD_A, t1.ticket().channelId(), "Crash test",
                            new TicketCloseActor(OPENER, false, false, Set.of(), true),
                            failDelete, new FakeCaptureGateway()));
            // Set an active lease to simulate JVM crash before lease cleared, then advance clock past lease.
            jdbc.update("UPDATE ticket SET in_flight_until = ? WHERE id = ?",
                    Timestamp.from(clock.instant().plusSeconds(30)), t1.ticket().id());
            assertTrue(service.findResumableClosingTickets(10).isEmpty());
            clock.advance(Duration.ofSeconds(31));
            assertEquals(1, service.findResumableClosingTickets(10).size());
            // Filtering by connected guilds excludes disconnected guilds cleanly.
            assertTrue(service.findResumableClosingTickets(List.of(GUILD_B), 10).isEmpty());
            assertEquals(1, service.findResumableClosingTickets(List.of(GUILD_A), 10).size());
            // Excluding a backed-off ticket ID filters it out before LIMIT in PostgreSQL.
            assertTrue(service.findResumableClosingTickets(List.of(GUILD_A), List.of(t1.ticket().id()), 1).isEmpty());

            var resumeGateway = new FakeCloseGateway();
            var resumed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    service.resumeClosingTicket(t1.ticket().id(), resumeGateway, new FakeCaptureGateway()));
            assertEquals(TicketStatus.CLOSED, resumed.ticket().status());
            assertEquals(List.of(t1.ticket().channelId()), resumeGateway.deletedChannels);

            // Ticket 2 (pre-retention CLOSING) and Ticket 3 (post-retention CLOSING) when guild detaches.
            var t2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            var t3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));

            // Put t2 into pre-retention CLOSING manually (simulating crash mid-capture).
            jdbc.update("""
                    UPDATE ticket
                    SET status = 'CLOSING', close_prior_status = 'PENDING',
                        in_flight_until = ?, close_cutoff_at = ?, closer_id = ?, closed_at = ?
                    WHERE id = ?
                    """, Timestamp.from(clock.instant().plusSeconds(60)),
                    Timestamp.from(clock.instant()), OPENER, Timestamp.from(clock.instant()), t2.ticket().id());

            // Put t3 into post-retention CLOSING (transcript saved, delete failed).
            assertInstanceOf(TicketService.CloseOutcome.DeleteFailed.class,
                    service.closeTicket(GUILD_A, t3.ticket().channelId(), "Retained before detach",
                            new TicketCloseActor(OPENER, false, false, Set.of(), true),
                            failDelete, new FakeCaptureGateway()));

            // Detach guild via the same TicketRepository.detachGuildTickets called by GuildEnrollments#leave.
            jdbc.update("UPDATE guild_claim SET state = 'LEAVING' WHERE guild_id = ?", GUILD_A);
            jdbc.update("DELETE FROM guild_configuration WHERE guild_id = ?", GUILD_A);
            ticketRepo.detachGuildTickets(GUILD_A);
            context.getBean(ConfiguredGuilds.class).refresh();

            assertEquals(TicketStatus.PENDING, ticketRepo.findById(t2.ticket().id()).orElseThrow().status());
            assertEquals(TicketStatus.CLOSED, ticketRepo.findById(t3.ticket().id()).orElseThrow().status());
            assertTrue(service.findResumableClosingTickets(10).isEmpty());
            assertTrue(transcriptService.isAuthorizedReader(GUILD_A, t3.ticket().ticketNumber(), OPENER));
        }
    }

    @Test
    void closeAdmissionWaitsForParticipantRemovalRenewsLeaseDuringLongCaptureAndClaimsNoticesBeforeDispatch() throws Exception {
        try (var context = startApplication(null)) {
            seedGuildAndConfig(context, 3, "https://bot.example.test");
            var service = context.getBean(TicketService.class);
            var ticketRepo = context.getBean(TicketRepository.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8500);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            String channelId = created.ticket().channelId();
            var staffActor = new TicketStaffActor(STAFF, false, false, Set.of(ROLE_A));

            // Add PARTICIPANT, then start removing PARTICIPANT while closeTicket races on the same channel.
            var removeEntered = new CountDownLatch(1);
            var releaseRemove = new CountDownLatch(1);
            var staffGateway = new FakeStaffGateway(BOT_ID);
            staffGateway.guildMembers.add(PARTICIPANT);
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.addMembers(GUILD_A, channelId, false, PARTICIPANT, staffActor, staffGateway));
            staffGateway.onRemoveOverride = () -> {
                removeEntered.countDown();
                try {
                    assertTrue(releaseRemove.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(ex);
                }
            };

            // Also verify capture renews lease when clock approaches expiry AND notice flag is committed before send.
            var logFlagWasSetBeforeSend = new AtomicReference<>(Boolean.FALSE);
            var closeGateway = new FakeCloseGateway();
            closeGateway.onBeforeLog = ticket -> logFlagWasSetBeforeSend.set(
                    ticketRepo.findById(ticket.id()).orElseThrow().closeLogAttempted());

            var captureGateway = new FakeCaptureGateway();
            captureGateway.onCaptureWithKeepAlive = keepAlive -> {
                // Advance 45s (past the 20s remaining threshold of the 60s lease) -> keepAlive renews in_flight_until.
                clock.advance(Duration.ofSeconds(45));
                assertTrue(keepAlive.getAsBoolean());
                // Advance another 30s (75s total since start, past original 60s lease) -> lease is still active!
                clock.advance(Duration.ofSeconds(30));
                assertInstanceOf(TicketService.CloseOutcome.InProgress.class,
                        service.closeTicket(GUILD_A, channelId, "Concurrent",
                                new TicketCloseActor(ADMIN, false, true, Set.of(), true),
                                new FakeCloseGateway(), new FakeCaptureGateway()));
            };

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                var removeFuture = pool.submit(() ->
                        service.removeMembers(GUILD_A, channelId, false, PARTICIPANT, staffActor, staffGateway));
                assertTrue(removeEntered.await(5, TimeUnit.SECONDS));

                var closeFuture = pool.submit(() ->
                        service.closeTicket(GUILD_A, channelId, "Closed after removal",
                                new TicketCloseActor(OPENER, false, false, Set.of(), true),
                                closeGateway, captureGateway));

                // Let closeFuture queue behind lockForChannel, then release removal so its DB delete commits first.
                releaseRemove.countDown();
                assertInstanceOf(TicketService.ParticipantOutcome.Updated.class, removeFuture.get(5, TimeUnit.SECONDS));
                var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class, closeFuture.get(5, TimeUnit.SECONDS));
                assertTrue(closed.transcriptRetained());
                assertEquals(TicketStatus.CLOSED, closed.ticket().status());
                // Removed participant must NOT be frozen into the retained transcript access snapshot.
                assertFalse(transcriptService.isAuthorizedReader(GUILD_A, 1, PARTICIPANT));
                assertTrue(logFlagWasSetBeforeSend.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private UUID seedGuildAndConfig(ConfigurableApplicationContext context, int maxOpen, @Nullable String publicUrl) {
        var jdbc = context.getBean(JdbcTemplate.class);
        UUID accountId = UUID.randomUUID();
        if (publicUrl != null) {
            jdbc.update("UPDATE installation_configuration SET public_url = ? WHERE id = 1", publicUrl);
        }
        jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0)",
                accountId, OWNER_A, "OwnerA");
        jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", GUILD_A);
        jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", GUILD_A, accountId);
        jdbc.update("""
                INSERT INTO ticket_configuration(guild_id, category_id, support_role_id, log_channel_id,
                                                 max_open_tickets_per_user, auto_close_after_hours)
                VALUES (?, ?, ?, ?, ?, 72)
                """, GUILD_A, CAT_A, ROLE_A, LOG_A, maxOpen);
        var configured = context.getBean(ConfiguredGuilds.class);
        configured.refresh();
        configured.membership(GUILD_A, true);
        return accountId;
    }

    private ConfigurableApplicationContext startApplication(@Nullable TicketCloseAttachmentHook hook) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            if (hook != null) {
                generic.registerBean("testAttachmentHook", TicketCloseAttachmentHook.class, () -> hook,
                        bean -> bean.setPrimary(true));
            }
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

    private record Notice(String channelOrOpener, TicketRecord ticket,
                          @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {}

    private static final class FakeCloseGateway implements TicketCloseGateway {
        final List<Notice> logNotices = Collections.synchronizedList(new ArrayList<>());
        final List<Notice> dmNotices = Collections.synchronizedList(new ArrayList<>());
        final List<String> deletedChannels = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<ChannelDeleteResult> nextDeleteResult =
                new AtomicReference<>(new ChannelDeleteResult.Deleted());
        volatile boolean failLog;
        volatile boolean failDm;
        volatile java.util.function.Consumer<TicketRecord> onBeforeLog = _ -> {};

        @Override
        public void logTicketClosed(String logChannelId, TicketRecord ticket,
                                    @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {
            onBeforeLog.accept(ticket);
            if (failLog) {
                throw new IllegalStateException("log channel missing");
            }
            logNotices.add(new Notice(logChannelId, ticket, transcriptUrl, channelAlreadyDeleted));
        }

        @Override
        public void sendOpenerCloseDm(TicketRecord ticket, @Nullable String transcriptUrl,
                                      boolean channelAlreadyDeleted) {
            if (failDm) {
                throw new IllegalStateException("cannot DM departed opener");
            }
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
        final AtomicReference<@Nullable CaptureOutcome> nextOutcome = new AtomicReference<>();
        volatile Runnable onCapture = () -> {};
        volatile java.util.function.Consumer<java.util.function.BooleanSupplier> onCaptureWithKeepAlive = _ -> {};

        @Override
        public CaptureOutcome capture(String guildId, String channelId, int ticketNumber, @Nullable Instant cutoffAt) {
            return capture(guildId, channelId, ticketNumber, cutoffAt, () -> true);
        }

        @Override
        public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                      @Nullable Instant cutoffAt, java.util.function.BooleanSupplier keepAlive) {
            captureCalls.incrementAndGet();
            lastCutoffAt.set(cutoffAt);
            onCapture.run();
            onCaptureWithKeepAlive.accept(keepAlive);
            CaptureOutcome override = nextOutcome.get();
            if (override != null) {
                return override;
            }
            return new CaptureOutcome.Captured(
                    "ticket-" + ticketNumber,
                    OWNER_A,
                    BOT_ID,
                    List.of(new TranscriptSnapshot.Message(
                            "1001", OPENER, "Opener", null, false,
                            Instant.parse("2026-12-21T12:00:00Z"), null,
                            TranscriptSnapshot.ContentFormat.MARKDOWN, "Need help",
                            TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(), null)),
                    Set.of(STAFF, BOT_ID));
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

        @Override
        public Optional<String> findCorrelatedChannel(String categoryId, String channelName,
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
        final Set<String> guildMembers = ConcurrentHashMap.newKeySet();
        volatile Runnable onRemoveOverride = () -> {};

        FakeStaffGateway(String botUserId) {
            this.botUserId = botUserId;
        }

        @Override public String botUserId() { return botUserId; }
        @Override public boolean removeClaimButton() { return true; }
        @Override public void postClaimNotice(String channelId, String claimerId) {}

        @Override
        public MemberResolution resolveAddTargets(List<String> userIds) {
            List<String> missing = userIds.stream().filter(id -> !guildMembers.contains(id)).toList();
            return missing.isEmpty() ? new MemberResolution.AllValid()
                    : new MemberResolution.InvalidTargets(missing, List.of());
        }

        @Override
        public RemoveTargetCheck checkRemoveTargets(String channelId, List<String> userIds) {
            return new RemoveTargetCheck.Valid();
        }

        @Override
        public PermissionUpdateResult addParticipantOverrides(String channelId, List<String> userIds) {
            return new PermissionUpdateResult.Updated();
        }

        @Override
        public PermissionUpdateResult removeParticipantOverrides(String channelId, List<String> userIds) {
            onRemoveOverride.run();
            return new PermissionUpdateResult.Updated();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-21T12:00:00Z");

        void advance(Duration delta) { now = now.plus(delta); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
