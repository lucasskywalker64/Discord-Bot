package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.TicketCloseActor;
import com.github.lucasskywalker64.guild.ticket.TicketCloseGateway;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketDiscordGateway;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.TicketRepository;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import com.github.lucasskywalker64.guild.ticket.TicketStatus;
import com.github.lucasskywalker64.guild.ticket.transcript.AttachmentObjectStorage.StorageUnavailableException;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentDownloader;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentSourceLookup;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class TicketAttachmentArchivalIntegrationTest {

    private static final String GUILD_A = "111111111111111111";
    private static final String OWNER_A = "800000000000000001";
    private static final String OPENER = "900000000000000001";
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
    void archivesExactDownloadedBytesWithSpacesUnicodePartialFailureAndRepeatedProcessing() {
        var fakeStorage = new FakeAttachmentStorage();
        // Fail only the second attachment on upload while succeeding on the first and third.
        fakeStorage.failKeysContaining.add("200000000000000002");

        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var attachmentService = context.getBean(TicketAttachmentService.class);
            var ticketRepo = context.getBean(TicketRepository.class);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, new FakeTicketGateway()));
            String channelId = created.ticket().channelId();
            assertNotNull(channelId);

            // Actual downloaded payload (19 bytes) differs from Discord advertised size (999 bytes).
            byte[] actualPayload1 = "exact-unicode-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] actualPayload3 = "no-mime-payload".getBytes(StandardCharsets.UTF_8);

            var att1 = new TranscriptSnapshot.Attachment("200000000000000001", "スクリーン ショット 1.png", "image/png", 999L);
            var att2 = new TranscriptSnapshot.Attachment("200000000000000002", "broken upload.pdf", "application/pdf", 500L);
            var att3 = new TranscriptSnapshot.Attachment("200000000000000003", "mystery file", null, 15L);

            var message = new TranscriptSnapshot.Message(
                    "300000000000000001", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "Attached files",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(att1, att2, att3), null);

            Map<String, AttachmentDownloader> sources = Map.of(
                    att1.id(), _ -> new ByteArrayInputStream(actualPayload1),
                    att2.id(), _ -> new ByteArrayInputStream("fail-me".getBytes(StandardCharsets.UTF_8)),
                    att3.id(), _ -> new ByteArrayInputStream(actualPayload3)
            );
            var captured = new CaptureOutcome.Captured("ticket-1", OWNER_A, BOT_ID, List.of(message), Set.of(OPENER), sources);
            var closeGateway = new FakeCloseGateway();
            var actor = new TicketCloseActor(OPENER, false, false, Set.of(), true);

            var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.closeTicket(GUILD_A, channelId, "done", actor, closeGateway,
                            (_, _, _, _) -> captured));
            assertEquals(TicketStatus.CLOSED, closed.ticket().status());
            assertTrue(closed.ticket().closeAttachmentsAttempted());
            assertEquals(List.of(channelId), closeGateway.deletedChannels);

            Map<String, TicketAttachmentRecord> recorded = attachmentService.listAttachmentsForTicket(closed.ticket().id());
            assertEquals(3, recorded.size());

            TicketAttachmentRecord r1 = recorded.get(att1.id());
            assertEquals(TicketAttachmentStatus.ARCHIVED, r1.status());
            assertEquals("スクリーン ショット 1.png", r1.originalFileName());
            assertEquals(999L, r1.advertisedSize());
            assertEquals((long) actualPayload1.length, r1.storedSize());
            assertNotNull(r1.objectKey());
            assertTrue(r1.objectKey().startsWith("guild-" + GUILD_A + "/ticket-1/200000000000000001-"));
            assertArrayEquals(actualPayload1, fakeStorage.objects.get(r1.objectKey()));
            assertEquals((long) actualPayload1.length, fakeStorage.uploadedLengths.get(r1.objectKey()));

            TicketAttachmentRecord r2 = recorded.get(att2.id());
            assertEquals(TicketAttachmentStatus.FAILED, r2.status());
            assertNull(r2.objectKey());
            assertNotNull(r2.failureReason());

            TicketAttachmentRecord r3 = recorded.get(att3.id());
            assertEquals(TicketAttachmentStatus.ARCHIVED, r3.status());
            assertNull(r3.contentType());
            assertEquals("application/octet-stream", fakeStorage.uploadedContentTypes.get(r3.objectKey()));
            assertArrayEquals(actualPayload3, fakeStorage.objects.get(r3.objectKey()));

            // Repeated processing must be a strict no-op: no extra uploads, keys unchanged.
            int uploadsBefore = fakeStorage.uploadCalls.get();
            TicketRecord savedTicket = ticketRepo.findById(closed.ticket().id()).orElseThrow();
            attachmentService.archiveBeforeDeletion(
                    savedTicket, captured, (_, _, _, _) -> captured, () -> true, () -> clock.instant().plusSeconds(60));
            assertEquals(uploadsBefore, fakeStorage.uploadCalls.get());
            assertEquals(r1.objectKey(), attachmentService.listAttachmentsForTicket(closed.ticket().id()).get(att1.id()).objectKey());
        }
    }

    @Test
    void resumesUnrecordedAttachmentsAfterCrashWithoutReuploadingAlreadyArchivedOnes() {
        var fakeStorage = new FakeAttachmentStorage();
        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var attachmentRepo = context.getBean(TicketAttachmentRepository.class);
            var attachmentService = context.getBean(TicketAttachmentService.class);
            var jdbc = context.getBean(JdbcTemplate.class);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, new FakeTicketGateway()));
            UUID ticketId = created.ticket().id();
            String channelId = created.ticket().channelId();
            assertNotNull(channelId);

            // Simulate a crash after transcript retention + 1 of 2 attachments saved, with expired lease.
            var att1 = new TranscriptSnapshot.Attachment("200000000000000011", "first.png", "image/png", 5L);
            var att2 = new TranscriptSnapshot.Attachment("200000000000000012", "second.txt", "text/plain", 6L);
            var msg = new TranscriptSnapshot.Message(
                    "300000000000000011", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "two files",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(att1, att2), null);
            var snapshot = new TranscriptSnapshot(
                    TranscriptSnapshot.CURRENT_FORMAT_VERSION, GUILD_A, 1, "ticket-1",
                    OPENER, null, OPENER, "crash test", clock.instant(), clock.instant(), clock.instant(), List.of(msg));
            transcriptService.importSnapshot(ticketId, snapshot, Set.of(OPENER));

            String originalKey1 = "guild-" + GUILD_A + "/ticket-1/200000000000000011-first.png";
            attachmentRepo.insertIfAbsent(new TicketAttachmentRecord(
                    ticketId, att1.id(), msg.id(), att1.fileName(), att1.contentType(), 5L, 5L,
                    TicketAttachmentStatus.ARCHIVED, originalKey1, null, clock.instant()));

            jdbc.update("""
                    UPDATE ticket
                    SET status = 'CLOSING',
                        in_flight_until = ?,
                        close_prior_status = 'OPEN',
                        close_cutoff_at = ?,
                        closer_id = ?,
                        closed_at = ?,
                        close_transcript_retained = TRUE,
                        close_attachments_attempted = FALSE
                    WHERE id = ?
                    """, Timestamp.from(clock.instant().minusSeconds(120)), Timestamp.from(clock.instant()),
                    OPENER, Timestamp.from(clock.instant()), ticketId);

            var lookupCalls = new AtomicInteger();
            TranscriptCaptureGateway resumeGateway = new TranscriptCaptureGateway() {
                @Override
                public CaptureOutcome capture(String guildId, String chId, int ticketNumber, @Nullable Instant cutoffAt) {
                    throw new AssertionError("Should not recapture transcript on post-retention resume");
                }

                @Override
                public AttachmentSourceLookup fetchAttachmentSources(String guildId, String chId, Set<String> messageIds) {
                    lookupCalls.incrementAndGet();
                    assertEquals(Set.of(msg.id()), messageIds);
                    return new AttachmentSourceLookup.Found(Map.of(
                            att1.id(), _ -> {
                                throw new AssertionError("Should not re-download already archived att1");
                            },
                            att2.id(), _ -> new ByteArrayInputStream("second".getBytes(StandardCharsets.UTF_8))
                    ));
                }
            };

            var closeGateway = new FakeCloseGateway();
            var outcome = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.resumeClosingTicket(ticketId, closeGateway, resumeGateway));
            assertEquals(TicketStatus.CLOSED, outcome.ticket().status());
            assertTrue(outcome.ticket().closeAttachmentsAttempted());
            assertEquals(1, lookupCalls.get());
            assertEquals(1, fakeStorage.uploadCalls.get());

            Map<String, TicketAttachmentRecord> all = attachmentService.listAttachmentsForTicket(ticketId);
            assertEquals(originalKey1, all.get(att1.id()).objectKey());
            assertEquals(TicketAttachmentStatus.ARCHIVED, all.get(att2.id()).status());
            assertArrayEquals("second".getBytes(StandardCharsets.UTF_8), fakeStorage.objects.get(all.get(att2.id()).objectKey()));
        }
    }

    @Test
    void resumeTransientLookupFailureMarksRemainingFailedAndStillDeletesChannel() {
        var fakeStorage = new FakeAttachmentStorage();
        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var attachmentService = context.getBean(TicketAttachmentService.class);
            var jdbc = context.getBean(JdbcTemplate.class);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, new FakeTicketGateway()));
            UUID ticketId = created.ticket().id();

            var att = new TranscriptSnapshot.Attachment("200000000000000021", "lost.png", "image/png", 10L);
            var msg = new TranscriptSnapshot.Message(
                    "300000000000000021", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "file",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(att), null);
            var snapshot = new TranscriptSnapshot(
                    TranscriptSnapshot.CURRENT_FORMAT_VERSION, GUILD_A, 1, "ticket-1",
                    OPENER, null, OPENER, null, clock.instant(), clock.instant(), clock.instant(), List.of(msg));
            transcriptService.importSnapshot(ticketId, snapshot, Set.of(OPENER));

            jdbc.update("""
                    UPDATE ticket
                    SET status = 'CLOSING', in_flight_until = ?, close_prior_status = 'OPEN',
                        close_cutoff_at = ?, closer_id = ?, closed_at = ?,
                        close_transcript_retained = TRUE, close_attachments_attempted = FALSE
                    WHERE id = ?
                    """, Timestamp.from(clock.instant().minusSeconds(120)), Timestamp.from(clock.instant()),
                    OPENER, Timestamp.from(clock.instant()), ticketId);

            TranscriptCaptureGateway failingLookup = new TranscriptCaptureGateway() {
                @Override
                public CaptureOutcome capture(String guildId, String chId, int ticketNumber, @Nullable Instant cutoffAt) {
                    throw new AssertionError("Should not recapture");
                }

                @Override
                public AttachmentSourceLookup fetchAttachmentSources(String guildId, String chId, Set<String> messageIds) {
                    return new AttachmentSourceLookup.Unavailable("Discord 503");
                }
            };

            var closeGateway = new FakeCloseGateway();
            var outcome = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.resumeClosingTicket(ticketId, closeGateway, failingLookup));
            assertEquals(TicketStatus.CLOSED, outcome.ticket().status());
            assertTrue(outcome.ticket().closeAttachmentsAttempted());
            assertEquals(1, closeGateway.deletedChannels.size());
            assertEquals(TicketAttachmentStatus.FAILED,
                    attachmentService.listAttachmentsForTicket(ticketId).get(att.id()).status());
        }
    }

    @Test
    void handlesDisabledStorageOversizedFilesTimeoutsAndLegacyImportKeysVerbatim() throws Exception {
        var fakeStorage = new FakeAttachmentStorage();
        fakeStorage.enabled = false;

        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var attachmentRepo = context.getBean(TicketAttachmentRepository.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var txManager = context.getBean(PlatformTransactionManager.class);

            // 1. Disabled storage records SKIPPED without touching S3.
            var ticketGateway = new FakeTicketGateway();
            var created1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            var attDisabled = new TranscriptSnapshot.Attachment("200000000000000031", "pic.png", "image/png", 10L);
            var msg1 = new TranscriptSnapshot.Message(
                    "300000000000000031", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attDisabled), null);
            var cap1 = new CaptureOutcome.Captured("ticket-1", OWNER_A, BOT_ID, List.of(msg1), Set.of(OPENER),
                    Map.of(attDisabled.id(), _ -> new ByteArrayInputStream("1234567890".getBytes(StandardCharsets.UTF_8))));
            var closed1 = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.closeTicket(GUILD_A, created1.ticket().channelId(), null,
                            new TicketCloseActor(OPENER, false, false, Set.of(), true),
                            new FakeCloseGateway(), (_, _, _, _) -> cap1));
            var skippedRec = attachmentRepo.findByTicketIdMap(closed1.ticket().id()).get(attDisabled.id());
            assertEquals(TicketAttachmentStatus.SKIPPED, skippedRec.status());
            assertEquals("Attachment storage was disabled", skippedRec.failureReason());
            assertEquals(0, fakeStorage.uploadCalls.get());

            // 2. Bounded caps & timeouts using tight limits (latch-controlled, no wall-clock sleeps) and zero temp-file leak.
            fakeStorage.enabled = true;
            var tightService = new TicketAttachmentService(
                    attachmentRepo, transcriptService, fakeStorage, clock, txManager,
                    new TicketAttachmentService.ArchivalLimits(10L, Duration.ofMillis(80), Duration.ofSeconds(5)));
            var created2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            var attAdvertisedTooBig = new TranscriptSnapshot.Attachment("200000000000000041", "huge.bin", "application/octet-stream", 100L);
            var attStreamTooBig = new TranscriptSnapshot.Attachment("200000000000000042", "sneaky.bin", "application/octet-stream", 5L);
            var attSlow = new TranscriptSnapshot.Attachment("200000000000000043", "slow.bin", "application/octet-stream", 5L);
            var attBudget = new TranscriptSnapshot.Attachment("200000000000000044", "after-budget.bin", "application/octet-stream", 5L);
            var releaseSlowOpen = new CountDownLatch(1);
            var lateStreamReturned = new CountDownLatch(1);
            var msg2 = new TranscriptSnapshot.Message(
                    "300000000000000041", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(),
                    List.of(attAdvertisedTooBig, attStreamTooBig, attSlow, attBudget), null);
            var cap2 = new CaptureOutcome.Captured("ticket-2", OWNER_A, BOT_ID, List.of(msg2), Set.of(OPENER),
                    Map.of(
                            attAdvertisedTooBig.id(), _ -> new ByteArrayInputStream(new byte[100]),
                            attStreamTooBig.id(), _ -> new ByteArrayInputStream(new byte[25]),
                            attSlow.id(), _ -> {
                                clock.advance(Duration.ofSeconds(10));
                                try {
                                    releaseSlowOpen.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException _) {
                                    // Simulate a downloader returning late even after interrupt/timeout.
                                }
                                lateStreamReturned.countDown();
                                return new ByteArrayInputStream("late-bytes".getBytes(StandardCharsets.UTF_8));
                            },
                            attBudget.id(), _ -> new ByteArrayInputStream("late".getBytes(StandardCharsets.UTF_8))
                    ));
            Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));
            Set<Path> tmpBefore;
            try (var listing = Files.list(tmpDir)) {
                tmpBefore = listing.filter(p -> p.getFileName().toString().startsWith("ticket-attachment-"))
                        .collect(java.util.stream.Collectors.toSet());
            }
            Instant lease2 = markClosingWithLease(context.getBean(JdbcTemplate.class), created2.ticket().id());
            tightService.archiveBeforeDeletion(created2.ticket(), cap2, (_, _, _, _) -> cap2, () -> true, () -> lease2);
            releaseSlowOpen.countDown();
            assertTrue(lateStreamReturned.await(5, TimeUnit.SECONDS));
            Map<String, TicketAttachmentRecord> bounded = attachmentRepo.findByTicketIdMap(created2.ticket().id());
            assertEquals(TicketAttachmentStatus.SKIPPED, bounded.get(attAdvertisedTooBig.id()).status());
            assertEquals(TicketAttachmentStatus.SKIPPED, bounded.get(attStreamTooBig.id()).status());
            assertEquals(TicketAttachmentStatus.FAILED, bounded.get(attSlow.id()).status());
            assertEquals("Attachment download timed out", bounded.get(attSlow.id()).failureReason());
            assertEquals(TicketAttachmentStatus.FAILED, bounded.get(attBudget.id()).status());
            assertEquals("Attachment archival time budget exceeded", bounded.get(attBudget.id()).failureReason());

            // Verify zero leaked temporary files even after late-completing stream returned.
            Set<Path> tmpAfter;
            try (var listing = Files.list(tmpDir)) {
                tmpAfter = listing.filter(p -> p.getFileName().toString().startsWith("ticket-attachment-"))
                        .filter(p -> !tmpBefore.contains(p))
                        .collect(java.util.stream.Collectors.toSet());
            }
            assertTrue(tmpAfter.isEmpty(), "Expected zero leaked temp files, found " + tmpAfter);
            context.getBean(JdbcTemplate.class).update(
                    "UPDATE ticket SET status = 'CLOSED', in_flight_until = NULL WHERE id = ?", created2.ticket().id());

            // 3. Lease stays renewed across long attachment archival so cleanup worker cannot steal the ticket mid-upload.
            var created3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            var attLong1 = new TranscriptSnapshot.Attachment("200000000000000051", "long1.bin", "application/octet-stream", 4L);
            var attLong2 = new TranscriptSnapshot.Attachment("200000000000000052", "long2.bin", "application/octet-stream", 4L);
            var msg3 = new TranscriptSnapshot.Message(
                    "300000000000000051", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attLong1, attLong2), null);
            var cap3 = new CaptureOutcome.Captured("ticket-3", OWNER_A, BOT_ID, List.of(msg3), Set.of(OPENER),
                    Map.of(
                            attLong1.id(), _ -> {
                                clock.advance(Duration.ofSeconds(28));
                                return new ByteArrayInputStream("one!".getBytes(StandardCharsets.UTF_8));
                            },
                            attLong2.id(), _ -> {
                                clock.advance(Duration.ofSeconds(28));
                                // Lease must still be active (never reclaimable by cleanup sweep).
                                assertTrue(ticketService.findResumableClosingTickets(List.of(GUILD_A), List.of(), 10).isEmpty());
                                return new ByteArrayInputStream("two!".getBytes(StandardCharsets.UTF_8));
                            }
                    ));
            var closed3 = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.closeTicket(GUILD_A, created3.ticket().channelId(), null,
                            new TicketCloseActor(OPENER, false, false, Set.of(), true),
                            new FakeCloseGateway(), (_, _, _, _) -> cap3));
            assertEquals(TicketStatus.CLOSED, closed3.ticket().status());
            assertEquals(2, attachmentRepo.findArchivedByTicketId(closed3.ticket().id()).size());

            // 3. #74 import preserves original legacy S3 keys verbatim and is idempotent.
            String legacyKey = "guild-111111111111111111/ticket-3/1553961213367427112-attachment_a1.png";
            tightService.importAttachments(closed1.ticket().id(), List.of(
                    new TicketAttachmentService.ImportedAttachment(
                            "1553961213367427112", null, "attachment_a1.png", "image/png",
                            148290L, 148290L, TicketAttachmentStatus.ARCHIVED, legacyKey, null, clock.instant())));
            // Re-importing with a different key must keep the original authoritative key.
            tightService.importAttachments(closed1.ticket().id(), List.of(
                    new TicketAttachmentService.ImportedAttachment(
                            "1553961213367427112", null, "changed.png", "image/png",
                            1L, 1L, TicketAttachmentStatus.ARCHIVED, "guild-other/ticket-9/replaced.png", null, clock.instant())));
            var imported = attachmentRepo.findByTicketIdMap(closed1.ticket().id()).get("1553961213367427112");
            assertEquals(legacyKey, imported.objectKey());
            assertEquals("attachment_a1.png", imported.originalFileName());
            assertFalse(attachmentRepo.findArchivedByTicketId(closed1.ticket().id()).isEmpty());
        }
    }

    @Test
    void storageConfigDbOutageDuringArchivalReturnsStorageUnavailableWithoutRecordingSkippedOrDeletingChannel() {
        var fakeStorage = new FakeAttachmentStorage();
        fakeStorage.failEnabledCheck.set(new TransientDataAccessResourceException("PostgreSQL read timeout"));

        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var attachmentRepo = context.getBean(TicketAttachmentRepository.class);
            var ticketRepo = context.getBean(TicketRepository.class);

            var created = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, new FakeTicketGateway()));
            String channelId = created.ticket().channelId();
            assertNotNull(channelId);

            var att = new TranscriptSnapshot.Attachment("200000000000000071", "important.png", "image/png", 10L);
            var msg = new TranscriptSnapshot.Message(
                    "300000000000000071", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "proof",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(att), null);
            var captured = new CaptureOutcome.Captured("ticket-1", OWNER_A, BOT_ID, List.of(msg), Set.of(OPENER),
                    Map.of(att.id(), _ -> new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8))));
            var closeGateway = new FakeCloseGateway();
            var actor = new TicketCloseActor(OPENER, false, false, Set.of(), true);

            assertInstanceOf(TicketService.CloseOutcome.StorageUnavailable.class,
                    ticketService.closeTicket(GUILD_A, channelId, "done", actor, closeGateway,
                            (_, _, _, _) -> captured));
            assertTrue(closeGateway.deletedChannels.isEmpty(), "Channel must not be deleted on Postgres outage");
            assertTrue(attachmentRepo.findByTicketIdMap(created.ticket().id()).isEmpty(),
                    "Must not record SKIPPED when storage config read failed");
            TicketRecord closing = ticketRepo.findById(created.ticket().id()).orElseThrow();
            assertEquals(TicketStatus.CLOSING, closing.status());
            assertFalse(closing.closeAttachmentsAttempted());

            // Once Postgres recovers, resuming archives the attachment and closes the ticket.
            fakeStorage.failEnabledCheck.set(null);
            clock.advance(Duration.ofSeconds(120));
            TranscriptCaptureGateway resumeGateway = new TranscriptCaptureGateway() {
                @Override
                public CaptureOutcome capture(String guildId, String chId, int ticketNumber, @Nullable Instant cutoffAt) {
                    throw new AssertionError("Transcript already retained");
                }

                @Override
                public AttachmentSourceLookup fetchAttachmentSources(String guildId, String chId, Set<String> messageIds) {
                    return new AttachmentSourceLookup.Found(Map.of(
                            att.id(), _ -> new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.UTF_8))));
                }
            };
            var closed = assertInstanceOf(TicketService.CloseOutcome.Closed.class,
                    ticketService.resumeClosingTicket(created.ticket().id(), closeGateway, resumeGateway));
            assertEquals(TicketStatus.CLOSED, closed.ticket().status());
            assertEquals(TicketAttachmentStatus.ARCHIVED,
                    attachmentRepo.findByTicketIdMap(created.ticket().id()).get(att.id()).status());
        }
    }

    @Test
    void uploadPersistenceDbFailureDoesNotWriteFailedRowAndThreadInterruptAbortsCleanly() {
        var fakeStorage = new FakeAttachmentStorage();
        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var attachmentRepo = context.getBean(TicketAttachmentRepository.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var txManager = context.getBean(PlatformTransactionManager.class);

            var ticketGateway = new FakeTicketGateway();
            var created1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            var att1 = new TranscriptSnapshot.Attachment("200000000000000081", "evidence.png", "image/png", 6L);
            var msg1 = new TranscriptSnapshot.Message(
                    "300000000000000081", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(att1), null);
            var cap1 = new CaptureOutcome.Captured("ticket-1", OWNER_A, BOT_ID, List.of(msg1), Set.of(OPENER),
                    Map.of(att1.id(), _ -> new ByteArrayInputStream("upload".getBytes(StandardCharsets.UTF_8))));

            // 1. Transient DB failure while persisting ARCHIVED outcome propagates without falling back to FAILED.
            TicketAttachmentRepository failingRepo = org.mockito.Mockito.spy(attachmentRepo);
            org.mockito.Mockito.doThrow(new TransientDataAccessResourceException("DB write failed"))
                    .when(failingRepo).insertIfAbsentHoldingLease(
                            org.mockito.ArgumentMatchers.argThat(
                                    record -> record.status() == TicketAttachmentStatus.ARCHIVED),
                            org.mockito.ArgumentMatchers.any());
            var serviceWithFailingRepo = new TicketAttachmentService(
                    failingRepo, transcriptService, fakeStorage, clock, txManager,
                    TicketAttachmentService.DEFAULT_LIMITS);

            var jdbc = context.getBean(JdbcTemplate.class);
            Instant lease1 = markClosingWithLease(jdbc, created1.ticket().id());
            org.junit.jupiter.api.Assertions.assertThrows(TransientDataAccessResourceException.class,
                    () -> serviceWithFailingRepo.archiveBeforeDeletion(
                            created1.ticket(), cap1, (_, _, _, _) -> cap1, () -> true, () -> lease1));
            assertTrue(attachmentRepo.findByTicketIdMap(created1.ticket().id()).isEmpty(),
                    "DB write failure after successful upload must not record a FAILED fallback row");
            org.mockito.Mockito.verify(failingRepo, org.mockito.Mockito.never()).insertIfAbsentHoldingLease(
                    org.mockito.ArgumentMatchers.argThat(record -> record.status() == TicketAttachmentStatus.FAILED),
                    org.mockito.ArgumentMatchers.any());

            // 2. Interrupting the archiving thread during download aborts cleanly without recording FAILED.
            var created2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            Instant lease2 = markClosingWithLease(jdbc, created2.ticket().id());
            var attA = new TranscriptSnapshot.Attachment("200000000000000082", "first.bin", "application/octet-stream", 4L);
            var attB = new TranscriptSnapshot.Attachment("200000000000000083", "second.bin", "application/octet-stream", 4L);
            var msg2 = new TranscriptSnapshot.Message(
                    "300000000000000082", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attA, attB), null);
            var downloadStarted = new CountDownLatch(1);
            var cap2 = new CaptureOutcome.Captured("ticket-2", OWNER_A, BOT_ID, List.of(msg2), Set.of(OPENER),
                    Map.of(
                            attA.id(), _ -> {
                                downloadStarted.countDown();
                                try {
                                    new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException _) {
                                    Thread.currentThread().interrupt();
                                }
                                return new ByteArrayInputStream("late".getBytes(StandardCharsets.UTF_8));
                            },
                            attB.id(), _ -> new ByteArrayInputStream("next".getBytes(StandardCharsets.UTF_8))
                    ));
            var attachmentService = context.getBean(TicketAttachmentService.class);
            var outcomeRef = new AtomicReference<com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult>();
            var interruptedAfterReturn = new java.util.concurrent.atomic.AtomicBoolean();
            Thread archiveThread = Thread.ofPlatform().start(() -> {
                outcomeRef.set(attachmentService.archiveBeforeDeletion(
                        created2.ticket(), cap2, (_, _, _, _) -> cap2, () -> true, () -> lease2));
                interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
            });
            try {
                assertTrue(downloadStarted.await(5, TimeUnit.SECONDS));
                archiveThread.interrupt();
                archiveThread.join(5000);
                assertFalse(archiveThread.isAlive());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            assertEquals(com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult.ABORTED,
                    outcomeRef.get());
            assertTrue(interruptedAfterReturn.get(), "Interrupt status must remain set after aborting");
            assertTrue(attachmentRepo.findByTicketIdMap(created2.ticket().id()).isEmpty(),
                    "Interrupted download must not persist FAILED rows for interrupted or remaining attachments");
        }
    }

    @Test
    void abortsOnUploadOrLookupInterruptPropagatesDbUploadSettingsErrorAndFencesStaleLeaseWrites() {
        var fakeStorage = new FakeAttachmentStorage();
        try (var context = startApplication(fakeStorage)) {
            seedGuildAndConfig(context);
            var ticketService = context.getBean(TicketService.class);
            var attachmentRepo = context.getBean(TicketAttachmentRepository.class);
            var transcriptService = context.getBean(TranscriptService.class);
            var attachmentService = context.getBean(TicketAttachmentService.class);
            var jdbc = context.getBean(JdbcTemplate.class);
            var ticketGateway = new FakeTicketGateway();

            // 1. Interrupting the worker thread during storage.uploadFile aborts without writing FAILED.
            var created1 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            Instant lease1 = markClosingWithLease(jdbc, created1.ticket().id());
            var attUploadInt = new TranscriptSnapshot.Attachment("200000000000000091", "up.bin", "application/octet-stream", 4L);
            var msg1 = new TranscriptSnapshot.Message(
                    "300000000000000091", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attUploadInt), null);
            var cap1 = new CaptureOutcome.Captured("ticket-1", OWNER_A, BOT_ID, List.of(msg1), Set.of(OPENER),
                    Map.of(attUploadInt.id(), _ -> new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8))));
            var uploadInterruptResult = new AtomicReference<com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult>();
            var uploadInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
            fakeStorage.onUpload = _ -> {
                Thread.currentThread().interrupt();
                throw new AttachmentObjectStorage.StorageUnavailableException("Interrupted S3 upload");
            };
            Thread uploadThread = Thread.ofPlatform().start(() -> {
                uploadInterruptResult.set(attachmentService.archiveBeforeDeletion(
                        created1.ticket(), cap1, (_, _, _, _) -> cap1, () -> true, () -> lease1));
                uploadInterrupted.set(Thread.currentThread().isInterrupted());
            });
            try {
                uploadThread.join(5000);
                assertFalse(uploadThread.isAlive());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            } finally {
                fakeStorage.onUpload = null;
            }
            assertEquals(com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult.ABORTED,
                    uploadInterruptResult.get());
            assertTrue(uploadInterrupted.get(), "Interrupt status must remain set after upload abort");
            assertTrue(attachmentRepo.findByTicketIdMap(created1.ticket().id()).isEmpty(),
                    "Interrupted upload must not persist FAILED");

            // 2. Interrupting the worker thread during crash-resume attachment lookup aborts without writing FAILED.
            var created2 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            Instant lease2 = markClosingWithLease(jdbc, created2.ticket().id());
            var attResume = new TranscriptSnapshot.Attachment("200000000000000092", "resume.bin", "application/octet-stream", 4L);
            var msg2 = new TranscriptSnapshot.Message(
                    "300000000000000092", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attResume), null);
            transcriptService.importSnapshot(created2.ticket().id(),
                    new TranscriptSnapshot(TranscriptSnapshot.CURRENT_FORMAT_VERSION, GUILD_A, 2, "ticket-2",
                            OPENER, null, OPENER, null, clock.instant(), clock.instant(), clock.instant(), List.of(msg2)),
                    Set.of(OPENER));
            var lookupInterruptResult = new AtomicReference<com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult>();
            var lookupInterrupted = new java.util.concurrent.atomic.AtomicBoolean();
            TranscriptCaptureGateway interruptingGateway = new TranscriptCaptureGateway() {
                @Override
                public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                              @Nullable Instant cutoff) {
                    throw new AssertionError("Should not recapture during resume");
                }

                @Override
                public AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId,
                                                                     Set<String> messageIds,
                                                                     java.util.function.BooleanSupplier keepAlive,
                                                                     java.util.function.LongSupplier remainingBudgetMs) {
                    Thread.currentThread().interrupt();
                    assertFalse(keepAlive.getAsBoolean(), "lookupKeepAlive must stop immediately on interrupt");
                    return new AttachmentSourceLookup.Unavailable("Interrupted");
                }
            };
            Thread lookupThread = Thread.ofPlatform().start(() -> {
                lookupInterruptResult.set(attachmentService.archiveBeforeDeletion(
                        created2.ticket(), null, interruptingGateway, () -> true, () -> lease2));
                lookupInterrupted.set(Thread.currentThread().isInterrupted());
            });
            try {
                lookupThread.join(5000);
                assertFalse(lookupThread.isAlive());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            assertEquals(com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult.ABORTED,
                    lookupInterruptResult.get());
            assertTrue(lookupInterrupted.get(), "Interrupt status must remain set after lookup abort");
            assertTrue(attachmentRepo.findByTicketIdMap(created2.ticket().id()).isEmpty(),
                    "Interrupted crash-resume lookup must not persist FAILED");

            // 3. Transient DB settings-read failure during uploadFile propagates for retry without recording FAILED.
            var created3 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, OPENER, ticketGateway));
            Instant lease3 = markClosingWithLease(jdbc, created3.ticket().id());
            var attDb = new TranscriptSnapshot.Attachment("200000000000000093", "db.bin", "application/octet-stream", 4L);
            var msg3 = new TranscriptSnapshot.Message(
                    "300000000000000093", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attDb), null);
            var cap3 = new CaptureOutcome.Captured("ticket-3", OWNER_A, BOT_ID, List.of(msg3), Set.of(OPENER),
                    Map.of(attDb.id(), _ -> new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8))));
            fakeStorage.onUpload = _ -> {
                throw new TransientDataAccessResourceException("settings DB read failed");
            };
            try {
                org.junit.jupiter.api.Assertions.assertThrows(TransientDataAccessResourceException.class,
                        () -> attachmentService.archiveBeforeDeletion(
                                created3.ticket(), cap3, (_, _, _, _) -> cap3, () -> true, () -> lease3));
            } finally {
                fakeStorage.onUpload = null;
            }
            assertTrue(attachmentRepo.findByTicketIdMap(created3.ticket().id()).isEmpty(),
                    "DB settings failure during upload must not record terminal FAILED");

            // 4. Stale worker that lost its CLOSING lease cannot write FAILED and aborts so successor can archive.
            var created4 = assertInstanceOf(TicketService.CreationOutcome.Created.class,
                    ticketService.createTicket(GUILD_A, "900000000000000002", ticketGateway));
            Instant staleLease = markClosingWithLease(jdbc, created4.ticket().id());
            Instant successorLease = staleLease.plusSeconds(120);
            var attFenced = new TranscriptSnapshot.Attachment("200000000000000094", "fenced.bin", "application/octet-stream", 4L);
            var msg4 = new TranscriptSnapshot.Message(
                    "300000000000000094", OPENER, "opener", null, false, clock.instant(), null,
                    TranscriptSnapshot.ContentFormat.MARKDOWN, "",
                    TranscriptSnapshot.Mentions.EMPTY, null, List.of(), List.of(attFenced), null);
            var cap4 = new CaptureOutcome.Captured("ticket-4", OWNER_A, BOT_ID, List.of(msg4), Set.of(OPENER),
                    Map.of(attFenced.id(), _ -> new ByteArrayInputStream("data".getBytes(StandardCharsets.UTF_8))));
            fakeStorage.onUpload = _ -> {
                // Simulate successor taking over the lease while stale worker's upload was stalled/failing.
                jdbc.update("UPDATE ticket SET in_flight_until = ? WHERE id = ?",
                        Timestamp.from(successorLease), created4.ticket().id());
                throw new AttachmentObjectStorage.StorageUnavailableException("Stale worker timed out");
            };
            com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult staleResult;
            try {
                staleResult = attachmentService.archiveBeforeDeletion(
                        created4.ticket(), cap4, (_, _, _, _) -> cap4, () -> true, () -> staleLease);
            } finally {
                fakeStorage.onUpload = null;
            }
            assertEquals(com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult.ABORTED,
                    staleResult);
            assertTrue(attachmentRepo.findByTicketIdMap(created4.ticket().id()).isEmpty(),
                    "Stale worker that lost its lease must not write a FAILED row");

            // Successor holding successorLease archives the attachment cleanly.
            var successorResult = attachmentService.archiveBeforeDeletion(
                    created4.ticket(), cap4, (_, _, _, _) -> cap4, () -> true, () -> successorLease);
            assertEquals(com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook.ArchiveResult.COMPLETED,
                    successorResult);
            assertEquals(TicketAttachmentStatus.ARCHIVED,
                    attachmentRepo.findByTicketIdMap(created4.ticket().id()).get(attFenced.id()).status());
        }
    }

    private Instant markClosingWithLease(JdbcTemplate jdbc, UUID ticketId) {
        Instant leaseUntil = clock.instant().plusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        jdbc.update("""
                UPDATE ticket
                SET status = 'CLOSING',
                    in_flight_until = ?,
                    close_transcript_retained = TRUE
                WHERE id = ?
                """, Timestamp.from(leaseUntil), ticketId);
        return leaseUntil;
    }

    private ConfigurableApplicationContext startApplication(AttachmentObjectStorage storage) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            generic.registerBean("testAttachmentStorage", AttachmentObjectStorage.class, () -> storage,
                    bean -> bean.setPrimary(true));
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

    private void seedGuildAndConfig(ConfigurableApplicationContext context) {
        var jdbc = context.getBean(JdbcTemplate.class);
        var configured = context.getBean(ConfiguredGuilds.class);
        UUID accountId = UUID.randomUUID();
        jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0)",
                accountId, OWNER_A, "OwnerA");
        jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?)", GUILD_A);
        jdbc.update("INSERT INTO guild_claim(guild_id, account_id, state) VALUES (?,?,'ACTIVE')", GUILD_A, accountId);
        jdbc.update("""
                INSERT INTO ticket_configuration (
                    guild_id, category_id, support_role_id, log_channel_id,
                    max_open_tickets_per_user, auto_close_after_hours,
                    intro_message, panel_title, panel_description, version
                ) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL, 1)
                """, GUILD_A, CAT_A, ROLE_A, LOG_A, 3, TicketConstants.DEFAULT_AUTO_CLOSE_HOURS);
        configured.refresh();
        configured.membership(GUILD_A, true);
    }

    private static final class FakeAttachmentStorage implements AttachmentObjectStorage {
        volatile boolean enabled = true;
        final AtomicReference<@Nullable RuntimeException> failEnabledCheck = new AtomicReference<>();
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final Map<String, Long> uploadedLengths = new ConcurrentHashMap<>();
        final Map<String, String> uploadedContentTypes = new ConcurrentHashMap<>();
        final List<String> failKeysContaining = new CopyOnWriteArrayList<>();
        final AtomicInteger uploadCalls = new AtomicInteger();

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public boolean isEnabledOrThrow() {
            RuntimeException failure = failEnabledCheck.get();
            if (failure != null) {
                throw failure;
            }
            return enabled;
        }

        @Override
        public @Nullable String configuredEndpointOrigin() {
            return enabled ? "https://s3.example.test" : null;
        }

        volatile java.util.function.@Nullable Consumer<String> onUpload;

        @Override
        public void uploadFile(String objectKey, Path file, long contentLength, String contentType, Duration timeout) {
            uploadCalls.incrementAndGet();
            var hook = onUpload;
            if (hook != null) {
                hook.accept(objectKey);
            }
            for (String pattern : failKeysContaining) {
                if (objectKey.contains(pattern)) {
                    throw new StorageUnavailableException("Simulated S3 upload error");
                }
            }
            try {
                byte[] bytes = Files.readAllBytes(file);
                assertEquals(contentLength, bytes.length, "Uploaded Content-Length must equal temp file bytes");
                objects.put(objectKey, bytes);
                uploadedLengths.put(objectKey, contentLength);
                uploadedContentTypes.put(objectKey, contentType);
            } catch (IOException ex) {
                throw new StorageUnavailableException("Failed reading temp file", ex);
            }
        }

        @Override
        public String presignDownload(String objectKey, String originalFileName, Duration duration) {
            if (!enabled) {
                throw new StorageUnavailableException("Storage disabled");
            }
            return "https://s3.example.test/attachments/" + objectKey + "?signed=1";
        }
    }

    private static final class FakeTicketGateway implements TicketDiscordGateway {
        private final AtomicInteger channelSeq = new AtomicInteger(7000);

        @Override
        public boolean hasCategory(String categoryId) {
            return true;
        }

        @Override
        public boolean hasSupportRole(String supportRoleId) {
            return true;
        }

        @Override
        public boolean hasTextChannel(String channelId) {
            return true;
        }

        @Override
        public java.util.Optional<String> findCorrelatedChannel(String categoryId, String channelName,
                                                                UUID correlationId, String openerId) {
            return java.util.Optional.empty();
        }

        @Override
        public ChannelCreateResult createTicketChannel(String categoryId, String channelName,
                                                       UUID correlationId, String openerId, String supportRoleId) {
            return new ChannelCreateResult.Created(String.valueOf(channelSeq.incrementAndGet()));
        }

        @Override
        public IntroPostResult ensureIntroPosted(String channelId, String openerId, String supportRoleId,
                                                 String introDescription) {
            return new IntroPostResult.Posted(false);
        }

        @Override
        public void deleteChannelBestEffort(String channelId) {
        }

        @Override
        public void logTicketCreated(String logChannelId, int ticketNumber, String openerId) {
        }
    }

    private static final class FakeCloseGateway implements TicketCloseGateway {
        final List<String> deletedChannels = new CopyOnWriteArrayList<>();

        @Override
        public void logTicketClosed(String logChannelId, TicketRecord ticket, @Nullable String transcriptUrl,
                                    boolean channelAlreadyDeleted) {
        }

        @Override
        public void sendOpenerCloseDm(TicketRecord ticket, @Nullable String transcriptUrl,
                                      boolean channelAlreadyDeleted) {
        }

        @Override
        public ChannelDeleteResult deleteTicketChannel(String channelId) {
            deletedChannels.add(channelId);
            return new ChannelDeleteResult.Deleted();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(Instant.parse("2026-12-26T16:00:00Z"));

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }
    }
}
