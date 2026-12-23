package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class TicketServiceTest {

    private static final String GUILD_A = "100000000000000001";
    private static final String GUILD_B = "100000000000000002";
    private static final String OPENER = "900000000000000001"; // Never registered in dashboard_account
    private static final String STAFF = "900000000000000002";
    private static final String CAT_A = "400000000000000001";
    private static final String CAT_B = "400000000000000002";
    private static final String ROLE_A = "500000000000000001";
    private static final String ROLE_B = "500000000000000002";
    private static final String LOG_A = "600000000000000001";
    private static final String LOG_B = "600000000000000002";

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
    void unregisteredOpenerCreatesIndependentTicketsAcrossTwoGuildsAndTransitionsPendingToOpen() {
        try (var context = startApplication()) {
            seedGuildsAndConfigs(context, 1, 3);
            var service = context.getBean(TicketService.class);
            var gatewayA = new FakeTicketGateway(CAT_A, ROLE_A, 8000);
            var gatewayB = new FakeTicketGateway(CAT_B, ROLE_B, 9000);

            // Guild A cap = 1: first creation succeeds as PENDING with 72h deadline.
            var createdA = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA));
            assertFalse(createdA.recovered());
            assertEquals(1, createdA.ticket().ticketNumber());
            assertEquals(TicketStatus.PENDING, createdA.ticket().status());
            assertEquals(clock.instant().plus(Duration.ofHours(72)), createdA.ticket().firstReplyDeadlineAt());
            assertEquals(1, gatewayA.loggedTicketNumbers.size());

            // Pending ticket counts against Guild A cap -> LimitReached.
            var cappedA = assertInstanceOf(TicketService.CreationOutcome.LimitReached.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA));
            assertEquals(1, cappedA.maxOpenTicketsPerUser());

            // Same opener in Guild B has an independent cap and independent numbering starting at #1.
            var createdB = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_B, OPENER, gatewayB));
            assertEquals(1, createdB.ticket().ticketNumber());

            // Staff message in Guild A ticket does NOT transition PENDING -> OPEN.
            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, createdA.ticket().channelId(), STAFF));

            // Opener's first message transitions PENDING -> OPEN and clears first_reply_deadline_at.
            clock.advance(Duration.ofMinutes(5));
            assertTrue(service.markOpenedByOpenerMessage(GUILD_A, createdA.ticket().channelId(), OPENER));
            assertFalse(service.markOpenedByOpenerMessage(GUILD_A, createdA.ticket().channelId(), OPENER));

            // Verify persisted OPEN state and cleared deadline.
            var listA = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 1, gatewayA));
            assertEquals(1, listA.totalCount());
            assertEquals(TicketStatus.OPEN, listA.entries().getFirst().status());
            assertTrue(listA.entries().getFirst().channelAvailable());
            var jdbc = context.getBean(JdbcTemplate.class);
            assertNull(jdbc.queryForObject("SELECT first_reply_deadline_at FROM ticket WHERE id = ?",
                    Timestamp.class, createdA.ticket().id()));

            // Guild B list only shows Guild B's ticket.
            var listB = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_B, OPENER, 1, gatewayB));
            assertEquals(1, listB.totalCount());
            assertEquals(TicketStatus.PENDING, listB.entries().getFirst().status());
            assertEquals(createdB.ticket().channelId(), listB.entries().getFirst().channelId());
        }
    }

    @Test
    void enforcesInFlightLeaseUnderConcurrentClicksAndRecoversChannelAfterLostCreateResponse() throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8000);

            // Simulate a lost Discord response: Discord creates the channel, then times out before returning it.
            var enteredCreate = new CountDownLatch(1);
            var releaseCreate = new CountDownLatch(1);
            gateway.onCreateChannel = () -> {
                enteredCreate.countDown();
                try {
                    assertTrue(releaseCreate.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            };
            gateway.loseNextCreateResponse = true;

            var firstCall = CompletableFuture.supplyAsync(
                    () -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(enteredCreate.await(5, TimeUnit.SECONDS));

            // Concurrent second click while first is in flight -> InProgress, zero extra channel created.
            var secondCall = service.createTicket(GUILD_A, OPENER, gateway);
            assertInstanceOf(TicketService.CreationOutcome.InProgress.class, secondCall);

            // First call finishes with AmbiguousFailure (channel WAS created on Discord, lease cleared).
            releaseCreate.countDown();
            assertInstanceOf(TicketService.CreationOutcome.DiscordUnavailable.class,
                    firstCall.get(5, TimeUnit.SECONDS));
            assertEquals(1, gateway.createdChannels.size());

            // CREATING reservation is hidden from /ticket list.
            var listedDuringCreating = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 1, gateway));
            assertEquals(0, listedDuringCreating.totalCount());

            // Advance clock before retry to verify first_reply_deadline_at stays anchored to created_at.
            Instant originalCreatedAt = clock.instant();
            clock.advance(Duration.ofSeconds(10));

            // Retry recovers the existing correlated channel instead of creating a second channel!
            gateway.onCreateChannel = () -> {};
            var retried = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            assertTrue(retried.recovered());
            assertEquals(1, retried.ticket().ticketNumber());
            assertEquals(originalCreatedAt.plus(Duration.ofHours(72)), retried.ticket().firstReplyDeadlineAt());
            assertEquals(1, gateway.createdChannels.size());
            assertEquals(gateway.createdChannels.keySet().iterator().next(), retried.ticket().channelId());
            assertEquals(1, gateway.introPostCounts.getOrDefault(retried.ticket().channelId(), 0));
        }
    }

    @Test
    void fencesStaleLeaseDeletionAndLeaseClearingWhenRetryTakesOverAfterExpiry() throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8500);

            // Case A: Thread 1 stalls past 30s lease, Thread 2 takes over, Thread 1 fails with DefiniteFailure
            // and MUST NOT delete Thread 2's renewed reservation.
            var t1Entered = new CountDownLatch(1);
            var t1Release = new CountDownLatch(1);
            var t2Entered = new CountDownLatch(1);
            var t2Release = new CountDownLatch(1);
            var callCount = new AtomicInteger(0);
            gateway.customCreate = () -> {
                int call = callCount.incrementAndGet();
                if (call == 1) {
                    t1Entered.countDown();
                    try {
                        assertTrue(t1Release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return new TicketDiscordGateway.ChannelCreateResult.DefiniteFailure("Stale definite error");
                }
                t2Entered.countDown();
                try {
                    assertTrue(t2Release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return new TicketDiscordGateway.ChannelCreateResult.Created("8501");
            };

            var t1 = CompletableFuture.supplyAsync(() -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(t1Entered.await(5, TimeUnit.SECONDS));

            // Advance clock past 30s lease so Thread 2 can take over the reservation.
            clock.advance(Duration.ofSeconds(31));
            var t2 = CompletableFuture.supplyAsync(() -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(t2Entered.await(5, TimeUnit.SECONDS));

            // Thread 1 finishes with DefiniteFailure while Thread 2 holds the renewed lease.
            t1Release.countDown();
            assertInstanceOf(TicketService.CreationOutcome.ResourcesMissing.class, t1.get(5, TimeUnit.SECONDS));

            // Concurrent third click must still see Thread 2's active lease -> InProgress!
            assertInstanceOf(TicketService.CreationOutcome.InProgress.class,
                    service.createTicket(GUILD_A, OPENER, gateway));

            // Thread 2 completes cleanly -> reservation was NOT deleted by Thread 1.
            t2Release.countDown();
            var t2Result = assertInstanceOf(TicketService.CreationOutcome.Created.class, t2.get(5, TimeUnit.SECONDS));
            assertEquals("8501", t2Result.ticket().channelId());
            assertEquals(1, t2Result.ticket().ticketNumber());
        }
    }

    @Test
    void deletesUnadoptedDuplicateChannelOnConfirmedLeaseLossAndFinalizesDirectlyToOpenWhenOpenerAlreadyMessaged()
            throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8600);

            // Thread 1 stalls past 30s lease and later creates duplicate channel "8601";
            // Thread 2 takes over, creates "8602", and finalizes first.
            // Thread 1 must detect confirmed lease loss and delete unadopted duplicate "8601".
            var t1Entered = new CountDownLatch(1);
            var t1Release = new CountDownLatch(1);
            var callCount = new AtomicInteger(0);
            gateway.customCreate = () -> {
                if (callCount.incrementAndGet() == 1) {
                    t1Entered.countDown();
                    try {
                        assertTrue(t1Release.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return new TicketDiscordGateway.ChannelCreateResult.Created("8601");
                }
                return new TicketDiscordGateway.ChannelCreateResult.Created("8602");
            };

            var t1 = CompletableFuture.supplyAsync(() -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(t1Entered.await(5, TimeUnit.SECONDS));

            clock.advance(Duration.ofSeconds(31));
            var t2Result = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            assertEquals("8602", t2Result.ticket().channelId());

            t1Release.countDown();
            assertInstanceOf(TicketService.CreationOutcome.StorageUnavailable.class, t1.get(5, TimeUnit.SECONDS));
            assertEquals(List.of("8601"), gateway.deletedChannels);

            // Opener already sent a message before finalization -> ticket finalizes directly to OPEN with null deadline.
            gateway.customCreate = null;
            gateway.openerAlreadyMessagedNext = true;
            var openedImmediately = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gateway));
            assertEquals(TicketStatus.OPEN, openedImmediately.ticket().status());
            assertNotNull(openedImmediately.ticket().openedAt());
            assertNull(openedImmediately.ticket().firstReplyDeadlineAt());
        }
    }

    @Test
    void doesNotDeleteChannelWhileReplacementAttemptIsStillCreatingAndBlocksDetachDuringAdmission() throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var gateway = new FakeTicketGateway(CAT_A, ROLE_A, 8700);

            // Thread 1 creates "8701" and pauses in ensureIntroPosted before finalization.
            // Thread 2 renews the expired lease, recovers "8701", and pauses in ensureIntroPosted (row still CREATING).
            // Thread 1 resumes, loses lease, sees status == CREATING, and MUST NOT delete "8701".
            var introCall = new AtomicInteger(0);
            var t1InIntro = new CountDownLatch(1);
            var t1Resume = new CountDownLatch(1);
            var t2InIntro = new CountDownLatch(1);
            var t2Resume = new CountDownLatch(1);
            gateway.onEnsureIntro = () -> {
                int call = introCall.incrementAndGet();
                try {
                    if (call == 1) {
                        t1InIntro.countDown();
                        assertTrue(t1Resume.await(5, TimeUnit.SECONDS));
                    } else if (call == 2) {
                        t2InIntro.countDown();
                        assertTrue(t2Resume.await(5, TimeUnit.SECONDS));
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            };

            var t1 = CompletableFuture.supplyAsync(() -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(t1InIntro.await(5, TimeUnit.SECONDS));

            clock.advance(Duration.ofSeconds(31));
            var t2 = CompletableFuture.supplyAsync(() -> service.createTicket(GUILD_A, OPENER, gateway), pool);
            assertTrue(t2InIntro.await(5, TimeUnit.SECONDS));

            t1Resume.countDown();
            assertInstanceOf(TicketService.CreationOutcome.StorageUnavailable.class, t1.get(5, TimeUnit.SECONDS));
            assertTrue(gateway.deletedChannels.isEmpty(), "Channel still being adopted by CREATING retry must not be deleted");

            t2Resume.countDown();
            var t2Result = assertInstanceOf(TicketService.CreationOutcome.Created.class, t2.get(5, TimeUnit.SECONDS));
            assertTrue(t2Result.recovered());
            assertEquals("8701", t2Result.ticket().channelId());

            // Verify findConfigurationForAdmission holds FOR SHARE lock blocking concurrent guild_configuration delete.
            var repo = context.getBean(TicketRepository.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            var lockHeld = new CountDownLatch(1);
            var releaseLock = new CountDownLatch(1);
            var deleteFinished = new CountDownLatch(1);

            var admissionTx = CompletableFuture.runAsync(() -> tx.executeWithoutResult(_ -> {
                assertTrue(repo.findConfigurationForAdmission(GUILD_A).isPresent());
                lockHeld.countDown();
                try {
                    assertTrue(releaseLock.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }), pool);
            assertTrue(lockHeld.await(5, TimeUnit.SECONDS));

            var deleteTx = CompletableFuture.runAsync(() -> tx.executeWithoutResult(_ -> {
                jdbc.update("DELETE FROM guild_configuration WHERE guild_id = ?", GUILD_A);
                deleteFinished.countDown();
            }), pool);

            // Delete must block while admission holds FOR SHARE on ticket_configuration.
            assertFalse(deleteFinished.await(200, TimeUnit.MILLISECONDS));
            releaseLock.countDown();
            admissionTx.get(5, TimeUnit.SECONDS);
            deleteTx.get(5, TimeUnit.SECONDS);
            assertTrue(repo.findConfigurationForAdmission(GUILD_A).isEmpty());
        }
    }

    @Test
    void releasesReservationOnMissingResourcesAndListsPaginatedTicketsWithoutActiveConfig() {
        try (var context = startApplication()) {
            seedGuildsAndConfigs(context, 1, 3);
            var service = context.getBean(TicketService.class);

            // Missing category releases reservation immediately so slot is not stuck.
            var brokenGateway = new FakeTicketGateway("999999", ROLE_A, 8000);
            assertInstanceOf(TicketService.CreationOutcome.ResourcesMissing.class,
                    service.createTicket(GUILD_A, OPENER, brokenGateway));

            // Now with valid gateway, opener can still create ticket (number continues cleanly).
            var healthyGateway = new FakeTicketGateway(CAT_A, ROLE_A, 8000);
            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, healthyGateway));
            assertNotNull(created.ticket().channelId());

            // Seed 12 tickets (mixed OPEN, PENDING, CLOSED) to verify ordering and 10-per-page pagination.
            var jdbc = context.getBean(JdbcTemplate.class);
            for (int n = 10; n <= 20; n++) {
                String status = n == 19 ? "OPEN" : (n == 20 ? "PENDING" : "CLOSED");
                String channelId = "CLOSED".equals(status) ? null : "ch-" + n;
                if (channelId != null && n == 19) {
                    healthyGateway.existingTextChannels.add(channelId);
                }
                // Note: n == 20 channelId is NOT in existingTextChannels -> channelAvailable=false.
                jdbc.update("""
                        INSERT INTO ticket(id, guild_id, ticket_number, opener_id, channel_id, status,
                                           correlation_id, created_at, closed_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, UUID.randomUUID(), GUILD_A, n, OPENER, channelId, status,
                        UUID.randomUUID(), Timestamp.from(clock.instant()),
                        "CLOSED".equals(status) ? Timestamp.from(clock.instant()) : null);
            }

            // Delete ticket_configuration -> /ticket list must still work for enrolled guild!
            jdbc.update("DELETE FROM ticket_configuration WHERE guild_id = ?", GUILD_A);
            assertInstanceOf(TicketService.CreationOutcome.NotConfigured.class,
                    service.createTicket(GUILD_A, OPENER, healthyGateway));

            var page1 = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 1, healthyGateway));
            assertEquals(12, page1.totalCount());
            assertEquals(2, page1.totalPages());
            assertEquals(10, page1.entries().size());
            // Active first (newest first): #20 (PENDING, missing channel), #19 (OPEN, available), then original created ticket.
            assertEquals(20, page1.entries().get(0).ticketNumber());
            assertFalse(page1.entries().get(0).channelAvailable());
            assertEquals(19, page1.entries().get(1).ticketNumber());
            assertTrue(page1.entries().get(1).channelAvailable());
            assertEquals(created.ticket().ticketNumber(), page1.entries().get(2).ticketNumber());
            assertEquals(TicketStatus.CLOSED, page1.entries().get(3).status());

            var page2 = assertInstanceOf(TicketService.ListOutcome.Listed.class,
                    service.listOpenerTickets(GUILD_A, OPENER, 2, healthyGateway));
            assertEquals(2, page2.page());
            assertEquals(2, page2.entries().size());
        }
    }

    @Test
    void simultaneousClaimsLetFirstWinKeepPendingDeadlineAndLeaveOtherStaffAccessIntact() throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var ticketGateway = new FakeTicketGateway(CAT_A, ROLE_A, 8100);
            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, ticketGateway));
            Instant deadlineBefore = created.ticket().firstReplyDeadlineAt();
            assertEquals(TicketStatus.PENDING, created.ticket().status());
            assertNotNull(deadlineBefore);

            var staff1 = new TicketStaffActor("910000000000000001", false, false, Set.of(ROLE_A));
            var staff2 = new TicketStaffActor("910000000000000002", false, false, Set.of(ROLE_A));
            var staffGateway = new FakeStaffGateway("900000000000000000");

            var ready = new CountDownLatch(2);
            var go = new CountDownLatch(1);
            var first = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return service.claimTicket(GUILD_A, created.ticket().channelId(), staff1, staffGateway);
            }, pool);
            var second = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                return service.claimTicket(GUILD_A, created.ticket().channelId(), staff2, staffGateway);
            }, pool);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            var r1 = first.get(5, TimeUnit.SECONDS);
            var r2 = second.get(5, TimeUnit.SECONDS);

            boolean firstWon = r1 instanceof TicketService.ClaimOutcome.Claimed;
            boolean secondWon = r2 instanceof TicketService.ClaimOutcome.Claimed;
            assertTrue(firstWon ^ secondWon, "Exactly one claimant must win: r1=" + r1 + " r2=" + r2);
            String winnerId = firstWon ? staff1.userId() : staff2.userId();
            var loser = assertInstanceOf(TicketService.ClaimOutcome.AlreadyClaimed.class, firstWon ? r2 : r1);
            assertEquals(winnerId, loser.claimerId());
            assertNotNull(loser.claimedAt());

            // Only one public claim notice posted, claim button removal invoked on both winner and stale click.
            assertEquals(List.of(winnerId), staffGateway.claimNotices);
            assertEquals(2, staffGateway.buttonRemovalCalls.get());

            // Ticket stays PENDING with its original first_reply_deadline_at untouched and raw claimer_id persisted.
            var repo = context.getBean(TicketRepository.class);
            var stored = repo.findById(created.ticket().id()).orElseThrow();
            assertEquals(TicketStatus.PENDING, stored.status());
            assertEquals(deadlineBefore, stored.firstReplyDeadlineAt());
            assertEquals(winnerId, stored.claimerId());
            assertNotNull(stored.claimedAt());
            assertTrue(staffGateway.removedOverrides.isEmpty(), "Claim must leave other staff access intact");
        }
    }

    @Test
    void claimPartialFailuresKeepClaimCommittedAndStaleClickRemovesButtonWithoutSecondNotice() {
        try (var context = startApplication()) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var ticketGateway = new FakeTicketGateway(CAT_A, ROLE_A, 8200);
            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, ticketGateway));
            var staff1 = new TicketStaffActor("910000000000000011", false, false, Set.of(ROLE_A));
            var staff2 = new TicketStaffActor("910000000000000012", false, false, Set.of(ROLE_A));

            var failingGateway = new FakeStaffGateway("900000000000000000");
            failingGateway.buttonRemovalResult = false;
            failingGateway.failClaimNotice = true;
            var outcome = assertInstanceOf(TicketService.ClaimOutcome.Claimed.class,
                    service.claimTicket(GUILD_A, created.ticket().channelId(), staff1, failingGateway));
            assertFalse(outcome.buttonRemoved());
            assertFalse(outcome.noticePosted());
            assertEquals(staff1.userId(), outcome.ticket().claimerId());

            var repo = context.getBean(TicketRepository.class);
            assertEquals(staff1.userId(), repo.findById(created.ticket().id()).orElseThrow().claimerId());

            var retryGateway = new FakeStaffGateway("900000000000000000");
            var stale = assertInstanceOf(TicketService.ClaimOutcome.AlreadyClaimed.class,
                    service.claimTicket(GUILD_A, created.ticket().channelId(), staff2, retryGateway));
            assertEquals(staff1.userId(), stale.claimerId());
            assertEquals(1, retryGateway.buttonRemovalCalls.get());
            assertTrue(retryGateway.claimNotices.isEmpty(), "Stale claim must not post a second public notice");
        }
    }

    @Test
    void enforcesStaffAuthorizationDeletedRoleFallbackInactiveTicketsCrossGuildAndIdentitySwitchIsolation() {
        try (var context = startApplication()) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var repo = context.getBean(TicketRepository.class);
            var gatewayA = new FakeTicketGateway(CAT_A, ROLE_A, 8300);
            var gatewayB = new FakeTicketGateway(CAT_B, ROLE_B, 8400);
            var ticketA = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, gatewayA)).ticket();
            var ticketB = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_B, OPENER, gatewayB)).ticket();

            var staffGateway = new FakeStaffGateway("900000000000000000");
            var nonStaff = new TicketStaffActor("920000000000000001", false, false, Set.of());
            var supportRoleStaff = new TicketStaffActor("920000000000000002", false, false, Set.of(ROLE_A));
            var guildOwner = new TicketStaffActor("3001", true, false, Set.of());
            var guildAdmin = new TicketStaffActor("920000000000000003", false, true, Set.of());
            String participant = "930000000000000001";
            staffGateway.guildMembers.add(participant);

            // Non-staff rejected for claim, add, remove.
            assertInstanceOf(TicketService.ClaimOutcome.Forbidden.class,
                    service.claimTicket(GUILD_A, ticketA.channelId(), nonStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.Forbidden.class,
                    service.addMembers(GUILD_A, ticketA.channelId(), false, participant, nonStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.Forbidden.class,
                    service.removeMembers(GUILD_A, ticketA.channelId(), false, participant, nonStaff, staffGateway));

            // Cross-guild ticket channel rejected without modifying ticketB.
            assertInstanceOf(TicketService.ClaimOutcome.NotATicket.class,
                    service.claimTicket(GUILD_A, ticketB.channelId(), supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.NotATicket.class,
                    service.addMembers(GUILD_A, ticketB.channelId(), false, participant, supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.NotATicket.class,
                    service.addMembers(GUILD_A, ticketB.channelId(), true, participant, supportRoleStaff, staffGateway));
            assertNull(repo.findById(ticketB.id()).orElseThrow().claimerId());

            // CREATING and CLOSED tickets rejected.
            jdbc.update("""
                    INSERT INTO ticket(id, guild_id, ticket_number, opener_id, channel_id, status, correlation_id, created_at)
                    VALUES (?, ?, 50, ?, 'ch-creating', 'CREATING', ?, ?),
                           (?, ?, 51, ?, 'ch-closed', 'CLOSED', ?, ?)
                    """,
                    UUID.randomUUID(), GUILD_A, OPENER, UUID.randomUUID(), Timestamp.from(clock.instant()),
                    UUID.randomUUID(), GUILD_A, OPENER, UUID.randomUUID(), Timestamp.from(clock.instant()));
            assertInstanceOf(TicketService.ClaimOutcome.TicketInactive.class,
                    service.claimTicket(GUILD_A, "ch-creating", supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ClaimOutcome.TicketInactive.class,
                    service.claimTicket(GUILD_A, "ch-closed", supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.TicketInactive.class,
                    service.addMembers(GUILD_A, "ch-closed", false, participant, supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.TicketInactive.class,
                    service.removeMembers(GUILD_A, "ch-closed", false, participant, supportRoleStaff, staffGateway));

            // Support role staff with NO dashboard account claims ticketA and adds participant.
            assertInstanceOf(TicketService.ClaimOutcome.Claimed.class,
                    service.claimTicket(GUILD_A, ticketA.channelId(), supportRoleStaff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.addMembers(GUILD_A, ticketA.channelId(), false, participant, supportRoleStaff, staffGateway));

            // Dashboard identity switch neither rewrites raw ticket IDs nor grants staff access to the new Discord ID.
            jdbc.update("UPDATE dashboard_account SET discord_id = ? WHERE discord_id = '3001'", "940000000000000099");
            assertEquals(supportRoleStaff.userId(), repo.findById(ticketA.id()).orElseThrow().claimerId());
            assertEquals(OPENER, repo.findById(ticketA.id()).orElseThrow().openerId());
            assertEquals(List.of(participant), repo.listParticipantIds(ticketA.id()));
            var switchedNonStaff = new TicketStaffActor("940000000000000099", false, false, Set.of());
            assertInstanceOf(TicketService.ParticipantOutcome.Forbidden.class,
                    service.addMembers(GUILD_A, ticketA.channelId(), false, participant, switchedNonStaff, staffGateway));

            // Even if configured support role was deleted on Discord, guild owner and administrator still operate.
            assertInstanceOf(TicketService.ClaimOutcome.Claimed.class,
                    service.claimTicket(GUILD_B, ticketB.channelId(), guildOwner, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.addMembers(GUILD_B, ticketB.channelId(), false, participant, guildAdmin, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.removeMembers(GUILD_B, ticketB.channelId(), false, participant, guildOwner, staffGateway));
            assertTrue(repo.listParticipantIds(ticketB.id()).isEmpty());

            // Unenrolled / leaving guild rejected even if ticket_configuration still exists.
            jdbc.update("UPDATE guild_claim SET state = 'LEAVING' WHERE guild_id = ?", GUILD_A);
            assertInstanceOf(TicketService.ClaimOutcome.NotConfigured.class,
                    service.claimTicket(GUILD_A, ticketA.channelId(), guildAdmin, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.NotConfigured.class,
                    service.addMembers(GUILD_A, ticketA.channelId(), false, participant, guildAdmin, staffGateway));
        }
    }

    @Test
    void managesParticipantsWithValidationDiscordFirstOrderingInheritedAccessDepartedIdsAndRetryReconciliation() {
        try (var context = startApplication()) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var repo = context.getBean(TicketRepository.class);
            var ticketGateway = new FakeTicketGateway(CAT_A, ROLE_A, 8500);
            var ticket = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, ticketGateway)).ticket();
            String channelId = ticket.channelId();
            var staff = new TicketStaffActor("910000000000000020", false, false, Set.of(ROLE_A));
            String botId = "900000000000000000";
            String user1 = "930000000000000011";
            String user2 = "930000000000000012";
            String departed = "930000000000000099";

            var staffGateway = new FakeStaffGateway(botId);
            staffGateway.guildMembers.addAll(List.of(user1, user2));
            staffGateway.botMembers.add("930000000000000088");
            staffGateway.roleIds.add(ROLE_A);
            staffGateway.roleOverrides.add(ROLE_A);

            // Invalid token rejects entire batch with zero Discord or DB writes.
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, "<@" + user1 + ">, not-a-user", staff, staffGateway));
            assertTrue(staffGateway.addedOverrides.isEmpty());
            assertTrue(repo.listParticipantIds(ticket.id()).isEmpty());

            // Opener, bot, missing member, and bot member are rejected on add.
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, OPENER, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, botId, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, departed, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, "930000000000000088", staff, staffGateway));
            assertTrue(staffGateway.addedOverrides.isEmpty());

            // Batch > 25 members rejected before calling Discord.
            String tooMany = java.util.stream.IntStream.range(0, 26)
                    .mapToObj(i -> String.format("93000000000000%04d", i))
                    .collect(java.util.stream.Collectors.joining(" "));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, tooMany, staff, staffGateway));
            assertTrue(staffGateway.addedOverrides.isEmpty());

            // Long invalid token list is truncated well below Discord's 2000-character message limit.
            String manyBadTokens = java.util.stream.IntStream.range(0, 120)
                    .mapToObj(i -> String.format("invalid_token_%04d", i))
                    .collect(java.util.stream.Collectors.joining(", "));
            var truncatedInvalid = assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, manyBadTokens, staff, staffGateway));
            assertTrue(truncatedInvalid.message().length() <= TicketConstants.MAX_REPLY_LENGTH,
                    "Unexpected length: " + truncatedInvalid.message().length());
            assertTrue(truncatedInvalid.message().endsWith("..."));

            // Pre-Discord DB failure returns StorageUnavailable(false) with zero Discord override calls.
            jdbc.execute("ALTER TABLE ticket_configuration RENAME TO ticket_configuration_down");
            try {
                var preDiscordFail = assertInstanceOf(TicketService.ParticipantOutcome.StorageUnavailable.class,
                        service.addMembers(GUILD_A, channelId, false, user1, staff, staffGateway));
                assertFalse(preDiscordFail.discordUpdated());
                assertTrue(staffGateway.addedOverrides.isEmpty());
            } finally {
                jdbc.execute("ALTER TABLE ticket_configuration_down RENAME TO ticket_configuration");
            }

            // Leading-zero padded aliases of opener and bot are rejected on both add and remove.
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, "0" + OPENER, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.addMembers(GUILD_A, channelId, false, "0" + botId, staff, staffGateway));
            assertTrue(staffGateway.addedOverrides.isEmpty());

            // Discord override failure leaves PostgreSQL unchanged.
            staffGateway.nextAddResult = new TicketStaffGateway.PermissionUpdateResult.MissingPermissions(List.of());
            assertInstanceOf(TicketService.ParticipantOutcome.DiscordFailure.class,
                    service.addMembers(GUILD_A, channelId, false, "<@" + user1 + "> " + user2, staff, staffGateway));
            assertTrue(repo.listParticipantIds(ticket.id()).isEmpty());

            // Partial-batch Discord failure persists already-confirmed IDs while reporting failure.
            staffGateway.nextAddResult = new TicketStaffGateway.PermissionUpdateResult.Unavailable(List.of(user1));
            assertInstanceOf(TicketService.ParticipantOutcome.DiscordUnavailable.class,
                    service.addMembers(GUILD_A, channelId, false, "<@" + user1 + "> " + user2, staff, staffGateway));
            assertEquals(List.of(user1), repo.listParticipantIds(ticket.id()));
            staffGateway.nextAddResult = new TicketStaffGateway.PermissionUpdateResult.Updated();

            // DB failure after Discord confirms add returns StorageUnavailable(true) without acknowledging success; retry reconciles.
            jdbc.execute("ALTER TABLE ticket_participant RENAME TO ticket_participant_down");
            try {
                var postDiscordAddFail = assertInstanceOf(TicketService.ParticipantOutcome.StorageUnavailable.class,
                        service.addMembers(GUILD_A, channelId, false, "<@" + user1 + ">, <@!" + user2 + ">", staff, staffGateway));
                assertTrue(postDiscordAddFail.discordUpdated());
                assertEquals(Set.of(user1, user2), staffGateway.explicitMemberOverrides);
            } finally {
                jdbc.execute("ALTER TABLE ticket_participant_down RENAME TO ticket_participant");
            }
            var reconciledAdd = assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.addMembers(GUILD_A, channelId, false, user1 + " " + user2, staff, staffGateway));
            assertEquals(List.of(user1, user2), reconciledAdd.userIds());
            assertEquals(List.of(user1, user2), repo.listParticipantIds(ticket.id()));

            // Protected targets (opener, bot, padded aliases, role ID) rejected on remove.
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.removeMembers(GUILD_A, channelId, false, OPENER, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.removeMembers(GUILD_A, channelId, false, "0" + OPENER, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.removeMembers(GUILD_A, channelId, false, botId, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.removeMembers(GUILD_A, channelId, false, "0" + botId, staff, staffGateway));
            assertInstanceOf(TicketService.ParticipantOutcome.InvalidTargets.class,
                    service.removeMembers(GUILD_A, channelId, false, ROLE_A, staff, staffGateway));
            assertEquals(List.of(user1, user2), repo.listParticipantIds(ticket.id()));

            // Failed Discord removal leaves ticket_participant untouched.
            staffGateway.nextRemoveResult = new TicketStaffGateway.PermissionUpdateResult.Unavailable(List.of());
            assertInstanceOf(TicketService.ParticipantOutcome.DiscordUnavailable.class,
                    service.removeMembers(GUILD_A, channelId, false, user1, staff, staffGateway));
            assertEquals(List.of(user1, user2), repo.listParticipantIds(ticket.id()));
            assertTrue(staffGateway.explicitMemberOverrides.contains(user1));
            staffGateway.nextRemoveResult = new TicketStaffGateway.PermissionUpdateResult.Updated();

            // DB failure after Discord confirms removal returns StorageUnavailable(true) without restoring override; retry reconciles.
            jdbc.execute("ALTER TABLE ticket_participant RENAME TO ticket_participant_down");
            try {
                var postDiscordRemoveFail = assertInstanceOf(TicketService.ParticipantOutcome.StorageUnavailable.class,
                        service.removeMembers(GUILD_A, channelId, false, user1, staff, staffGateway));
                assertTrue(postDiscordRemoveFail.discordUpdated());
                assertFalse(staffGateway.explicitMemberOverrides.contains(user1));
            } finally {
                jdbc.execute("ALTER TABLE ticket_participant_down RENAME TO ticket_participant");
            }
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.removeMembers(GUILD_A, channelId, false, user1, staff, staffGateway));
            assertEquals(List.of(user2), repo.listParticipantIds(ticket.id()));

            // Removing user2 strips only explicit member override; inherited role override remains intact.
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.removeMembers(GUILD_A, channelId, false, user2, staff, staffGateway));
            assertTrue(staffGateway.roleOverrides.contains(ROLE_A), "Inherited role access must remain intact");
            assertFalse(staffGateway.explicitMemberOverrides.contains(user2));
            assertTrue(repo.listParticipantIds(ticket.id()).isEmpty());

            // Removing a departed member raw ID succeeds idempotently even with no explicit override.
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class,
                    service.removeMembers(GUILD_A, channelId, false, departed, staff, staffGateway));
        }
    }

    @Test
    void serializesConcurrentParticipantMutationsOnSameChannel() throws Exception {
        try (var context = startApplication(); var pool = Executors.newFixedThreadPool(2)) {
            seedGuildsAndConfigs(context, 3, 3);
            var service = context.getBean(TicketService.class);
            var ticketGateway = new FakeTicketGateway(CAT_A, ROLE_A, 8600);
            var ticket = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    service.createTicket(GUILD_A, OPENER, ticketGateway)).ticket();
            String channelId = ticket.channelId();
            var staff = new TicketStaffActor("910000000000000030", false, false, Set.of(ROLE_A));
            String user1 = "930000000000000031";
            String user2 = "930000000000000032";

            var staffGateway = new FakeStaffGateway("900000000000000000");
            staffGateway.guildMembers.addAll(List.of(user1, user2));
            var inFlight = new AtomicInteger();
            var maxObserved = new AtomicInteger();
            var firstEntered = new CountDownLatch(1);
            var releaseFirst = new CountDownLatch(1);
            staffGateway.onOverrideUpdate = () -> {
                int current = inFlight.incrementAndGet();
                maxObserved.accumulateAndGet(current, Math::max);
                try {
                    if (firstEntered.getCount() > 0) {
                        firstEntered.countDown();
                        assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlight.decrementAndGet();
                }
            };

            var secondReachedLockBoundary = new CountDownLatch(1);
            var botIdCalls = new AtomicInteger();
            staffGateway.onBotUserId = () -> {
                if (botIdCalls.incrementAndGet() == 2) {
                    secondReachedLockBoundary.countDown();
                }
            };

            var addFuture = CompletableFuture.supplyAsync(
                    () -> service.addMembers(GUILD_A, channelId, false, user1, staff, staffGateway), pool);
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));

            var removeFuture = CompletableFuture.supplyAsync(
                    () -> service.removeMembers(GUILD_A, channelId, false, user2, staff, staffGateway), pool);
            assertTrue(secondReachedLockBoundary.await(5, TimeUnit.SECONDS));
            assertFalse(removeFuture.isDone(), "Second operation must block while first holds the channel lock");
            assertEquals(1, maxObserved.get(), "Concurrent override updates on the same channel must not overlap");

            releaseFirst.countDown();
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class, addFuture.get(5, TimeUnit.SECONDS));
            assertInstanceOf(TicketService.ParticipantOutcome.Updated.class, removeFuture.get(5, TimeUnit.SECONDS));
            assertEquals(1, maxObserved.get());
        }
    }

    private void seedGuildsAndConfigs(ConfigurableApplicationContext context, int maxA, int maxB) {
        var jdbc = context.getBean(JdbcTemplate.class);
        UUID accA = UUID.randomUUID();
        UUID accB = UUID.randomUUID();
        jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0), (?,?,?,0)",
                accA, "3001", "OwnerA", accB, "3002", "OwnerB");
        jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?), (?)", GUILD_A, GUILD_B);
        jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE'), (?,?,'ACTIVE')",
                GUILD_A, accA, GUILD_B, accB);
        jdbc.update("""
                INSERT INTO ticket_configuration(guild_id, category_id, support_role_id, log_channel_id,
                                                 max_open_tickets_per_user, auto_close_after_hours)
                VALUES (?, ?, ?, ?, ?, 72), (?, ?, ?, ?, ?, 72)
                """, GUILD_A, CAT_A, ROLE_A, LOG_A, maxA, GUILD_B, CAT_B, ROLE_B, LOG_B, maxB);
        var configured = context.getBean(ConfiguredGuilds.class);
        configured.refresh();
        configured.membership(GUILD_A, true);
        configured.membership(GUILD_B, true);
    }

    private ConfigurableApplicationContext startApplication() {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> ((GenericApplicationContext) context)
                .registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true)));
        var context = application.run(
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
        var completed = new CompletableFuture<Void>();
        context.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        return context;
    }

    private static final class FakeTicketGateway implements TicketDiscordGateway {
        private final String existingCategoryId;
        private final String existingSupportRoleId;
        private final AtomicInteger channelSeq;
        final Map<String, CreatedChannel> createdChannels = new ConcurrentHashMap<>();
        final Set<String> existingTextChannels = ConcurrentHashMap.newKeySet();
        final Map<String, Integer> introPostCounts = new ConcurrentHashMap<>();
        final List<Integer> loggedTicketNumbers = new ArrayList<>();
        final List<String> deletedChannels = new ArrayList<>();
        volatile boolean loseNextCreateResponse;
        volatile boolean openerAlreadyMessagedNext;
        volatile Runnable onCreateChannel = () -> {};
        volatile Runnable onEnsureIntro = () -> {};
        volatile java.util.function.Supplier<ChannelCreateResult> customCreate;

        FakeTicketGateway(String existingCategoryId, String existingSupportRoleId, int startChannelId) {
            this.existingCategoryId = existingCategoryId;
            this.existingSupportRoleId = existingSupportRoleId;
            this.channelSeq = new AtomicInteger(startChannelId);
        }

        @Override public boolean hasCategory(String categoryId) { return existingCategoryId.equals(categoryId); }
        @Override public boolean hasSupportRole(String supportRoleId) { return existingSupportRoleId.equals(supportRoleId); }
        @Override public boolean hasTextChannel(String channelId) {
            return createdChannels.containsKey(channelId) || existingTextChannels.contains(channelId);
        }

        @Override
        public Optional<String> findCorrelatedChannel(String categoryId, String channelName,
                                                      UUID correlationId, String openerId) {
            String token = TicketConstants.correlationTopic(correlationId);
            return createdChannels.values().stream()
                    .filter(ch -> ch.topic().contains(token)
                            || (ch.categoryId().equals(categoryId)
                            && ch.name().equals(channelName)
                            && ch.openerId().equals(openerId)))
                    .map(CreatedChannel::id)
                    .findFirst();
        }

        @Override
        public ChannelCreateResult createTicketChannel(String categoryId, String channelName,
                                                       UUID correlationId, String openerId, String supportRoleId) {
            if (customCreate != null) {
                var result = customCreate.get();
                if (result instanceof ChannelCreateResult.Created(var id)) {
                    createdChannels.put(id, new CreatedChannel(id, categoryId, channelName,
                            TicketConstants.correlationTopic(correlationId), openerId));
                }
                return result;
            }
            onCreateChannel.run();
            String id = String.valueOf(channelSeq.incrementAndGet());
            createdChannels.put(id, new CreatedChannel(id, categoryId, channelName,
                    TicketConstants.correlationTopic(correlationId), openerId));
            if (loseNextCreateResponse) {
                loseNextCreateResponse = false;
                return new ChannelCreateResult.AmbiguousFailure();
            }
            return new ChannelCreateResult.Created(id);
        }

        @Override
        public IntroPostResult ensureIntroPosted(String channelId, String openerId,
                                                 String supportRoleId, String introDescription) {
            onEnsureIntro.run();
            introPostCounts.merge(channelId, 1, Integer::sum);
            boolean alreadyMessaged = openerAlreadyMessagedNext;
            openerAlreadyMessagedNext = false;
            return new IntroPostResult.Posted(alreadyMessaged);
        }

        @Override
        public void deleteChannelBestEffort(String channelId) {
            deletedChannels.add(channelId);
        }

        @Override
        public void logTicketCreated(String logChannelId, int ticketNumber, String openerId) {
            loggedTicketNumbers.add(ticketNumber);
        }

        private record CreatedChannel(String id, String categoryId, String name, String topic, String openerId) {}
    }

    private static final class FakeStaffGateway implements TicketStaffGateway {
        private final String botUserId;
        final Set<String> guildMembers = ConcurrentHashMap.newKeySet();
        final Set<String> botMembers = ConcurrentHashMap.newKeySet();
        final Set<String> roleIds = ConcurrentHashMap.newKeySet();
        final Set<String> roleOverrides = ConcurrentHashMap.newKeySet();
        final Set<String> explicitMemberOverrides = ConcurrentHashMap.newKeySet();
        final List<String> addedOverrides = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> removedOverrides = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> claimNotices = java.util.Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger buttonRemovalCalls = new AtomicInteger();
        volatile boolean buttonRemovalResult = true;
        volatile boolean failClaimNotice;
        volatile PermissionUpdateResult nextAddResult = new PermissionUpdateResult.Updated();
        volatile PermissionUpdateResult nextRemoveResult = new PermissionUpdateResult.Updated();
        volatile Runnable onOverrideUpdate = () -> {};
        volatile Runnable onBotUserId = () -> {};

        FakeStaffGateway(String botUserId) {
            this.botUserId = botUserId;
        }

        @Override public String botUserId() {
            onBotUserId.run();
            return botUserId;
        }

        @Override
        public boolean removeClaimButton() {
            buttonRemovalCalls.incrementAndGet();
            return buttonRemovalResult;
        }

        @Override
        public void postClaimNotice(String channelId, String claimerId) {
            if (failClaimNotice) {
                throw new IllegalStateException("Discord notice failed");
            }
            claimNotices.add(claimerId);
        }

        @Override
        public MemberResolution resolveAddTargets(List<String> userIds) {
            List<String> missing = new ArrayList<>();
            List<String> bots = new ArrayList<>();
            for (String userId : userIds) {
                if (botMembers.contains(userId)) {
                    bots.add(userId);
                } else if (!guildMembers.contains(userId)) {
                    missing.add(userId);
                }
            }
            return (missing.isEmpty() && bots.isEmpty())
                    ? new MemberResolution.AllValid()
                    : new MemberResolution.InvalidTargets(missing, bots);
        }

        @Override
        public RemoveTargetCheck checkRemoveTargets(String channelId, List<String> userIds) {
            List<String> protectedRoles = userIds.stream()
                    .filter(id -> roleIds.contains(id) || roleOverrides.contains(id))
                    .toList();
            return protectedRoles.isEmpty()
                    ? new RemoveTargetCheck.Valid()
                    : new RemoveTargetCheck.ProtectedRoles(protectedRoles);
        }

        @Override
        public PermissionUpdateResult addParticipantOverrides(String channelId, List<String> userIds) {
            onOverrideUpdate.run();
            if (nextAddResult instanceof PermissionUpdateResult.Updated) {
                explicitMemberOverrides.addAll(userIds);
                addedOverrides.addAll(userIds);
            }
            return nextAddResult;
        }

        @Override
        public PermissionUpdateResult removeParticipantOverrides(String channelId, List<String> userIds) {
            onOverrideUpdate.run();
            if (nextRemoveResult instanceof PermissionUpdateResult.Updated) {
                explicitMemberOverrides.removeAll(userIds);
                removedOverrides.addAll(userIds);
            }
            return nextRemoveResult;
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
