package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentDownloader;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentSourceLookup;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@Service
public class TicketAttachmentService implements TicketCloseAttachmentHook {

    public static final long MAX_ATTACHMENT_BYTES = 50L * 1024 * 1024;
    public static final Duration PER_ATTACHMENT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration PER_TICKET_TIMEOUT = Duration.ofMinutes(2);
    public static final Duration PRESIGN_DURATION = Duration.ofMinutes(15);
    public static final ArchivalLimits DEFAULT_LIMITS =
            new ArchivalLimits(MAX_ATTACHMENT_BYTES, PER_ATTACHMENT_TIMEOUT, PER_TICKET_TIMEOUT);

    private static final Logger log = LoggerFactory.getLogger(TicketAttachmentService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int COPY_BUFFER_SIZE = 8192;
    private static final int MAX_CONTENT_TYPE_LENGTH = 255;
    private static final Duration WORKER_JOIN_TIMEOUT = Duration.ofMillis(100);
    private static final String DEFAULT_UPLOAD_CONTENT_TYPE = "application/octet-stream";

    private final TicketAttachmentRepository attachments;
    private final TranscriptService transcripts;
    private final AttachmentObjectStorage storage;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnlyTx;
    private final ArchivalLimits limits;

    @Autowired
    public TicketAttachmentService(TicketAttachmentRepository attachments,
                                   TranscriptService transcripts,
                                   AttachmentObjectStorage storage,
                                   Clock clock,
                                   PlatformTransactionManager transactions) {
        this(attachments, transcripts, storage, clock, transactions, DEFAULT_LIMITS);
    }

    TicketAttachmentService(TicketAttachmentRepository attachments,
                            TranscriptService transcripts,
                            AttachmentObjectStorage storage,
                            Clock clock,
                            PlatformTransactionManager transactions,
                            ArchivalLimits limits) {
        this.attachments = Objects.requireNonNull(attachments, "attachments");
        this.transcripts = Objects.requireNonNull(transcripts, "transcripts");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.readOnlyTx = new TransactionTemplate(transactions);
        this.readOnlyTx.setReadOnly(true);
        this.readOnlyTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    @Override
    public ArchiveResult archiveBeforeDeletion(TicketRecord ticket,
                                               CaptureOutcome.@Nullable Captured captured,
                                               TranscriptCaptureGateway captureGateway,
                                               BooleanSupplier keepAlive,
                                               Supplier<Instant> activeLease) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(captureGateway, "captureGateway");
        Objects.requireNonNull(keepAlive, "keepAlive");
        Objects.requireNonNull(activeLease, "activeLease");

        List<TranscriptSnapshot.Message> messages;
        if (captured != null) {
            messages = captured.messages();
        } else {
            Optional<TranscriptSnapshot> snapshot = transcripts.findSnapshotByTicketId(ticket.id());
            if (snapshot.isEmpty()) {
                return ArchiveResult.COMPLETED;
            }
            messages = snapshot.get().messages();
        }

        List<PendingAttachment> all = collectUniqueAttachments(messages);
        if (all.isEmpty()) {
            return ArchiveResult.COMPLETED;
        }

        Set<String> existingIds = Objects.requireNonNull(
                readOnlyTx.execute(_ -> attachments.findRecordedAttachmentIds(ticket.id())));
        List<PendingAttachment> pending = all.stream()
                .filter(item -> !existingIds.contains(item.attachment().id()))
                .toList();
        if (pending.isEmpty()) {
            return ArchiveResult.COMPLETED;
        }

        if (Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean()) {
            return ArchiveResult.ABORTED;
        }

        if (!storage.isEnabledOrThrow()) {
            Instant recordedAt = nowMicros();
            for (PendingAttachment item : pending) {
                if (!persistOutcome(ticket.id(), item,
                        AttachmentOutcome.skipped("Attachment storage was disabled", recordedAt), activeLease)) {
                    return ArchiveResult.ABORTED;
                }
            }
            return ArchiveResult.COMPLETED;
        }

        Instant ticketDeadline = clock.instant().plus(limits.perTicketTimeout());
        Map<String, AttachmentDownloader> sources;
        if (captured != null) {
            sources = captured.attachmentSources();
        } else {
            if (ticket.channelId() == null) {
                return recordAllFailed(ticket.id(), pending,
                        "Ticket channel unavailable before attachment archival", activeLease);
            }
            Set<String> neededMessageIds = new LinkedHashSet<>();
            for (PendingAttachment item : pending) {
                if (item.messageId() != null && TranscriptUrls.isValidDiscordId(item.messageId())) {
                    neededMessageIds.add(item.messageId());
                }
            }
            if (neededMessageIds.isEmpty()) {
                return recordAllFailed(ticket.id(), pending,
                        "Attachment source unavailable during archival", activeLease);
            }
            var abortedForResume = new AtomicBoolean(false);
            BooleanSupplier lookupKeepAlive = () -> {
                if (Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean()) {
                    abortedForResume.set(true);
                    return false;
                }
                return clock.instant().isBefore(ticketDeadline);
            };
            AttachmentSourceLookup lookup;
            try {
                lookup = captureGateway.fetchAttachmentSources(
                        ticket.guildId(), ticket.channelId(), neededMessageIds, lookupKeepAlive,
                        () -> Duration.between(clock.instant(), ticketDeadline).toMillis());
            } catch (RuntimeException failure) {
                if (Thread.currentThread().isInterrupted()) {
                    return ArchiveResult.ABORTED;
                }
                log.warn("Failed re-fetching attachment sources guildId={} ticketNumber={}",
                        ticket.guildId(), ticket.ticketNumber(), failure);
                return recordAllFailed(ticket.id(), pending,
                        "Attachment source unavailable during archival", activeLease);
            }
            if (Thread.currentThread().isInterrupted()) {
                return ArchiveResult.ABORTED;
            }
            if (lookup instanceof AttachmentSourceLookup.Aborted) {
                if (abortedForResume.get()) {
                    return ArchiveResult.ABORTED;
                }
                return recordAllFailed(ticket.id(), pending,
                        "Attachment archival time budget exceeded", activeLease);
            }
            if (lookup instanceof AttachmentSourceLookup.ChannelMissing) {
                return recordAllFailed(ticket.id(), pending,
                        "Ticket channel unavailable before attachment archival", activeLease);
            }
            if (lookup instanceof AttachmentSourceLookup.Unavailable) {
                return recordAllFailed(ticket.id(), pending,
                        "Attachment source unavailable during archival", activeLease);
            }
            sources = ((AttachmentSourceLookup.Found) lookup).sources();
        }

        for (PendingAttachment item : pending) {
            if (Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean()) {
                return ArchiveResult.ABORTED;
            }
            if (archiveOne(ticket, item, sources.get(item.attachment().id()), ticketDeadline, keepAlive, activeLease)
                    == ArchiveResult.ABORTED) {
                return ArchiveResult.ABORTED;
            }
        }
        return ArchiveResult.COMPLETED;
    }

    public Map<String, TicketAttachmentRecord> listAttachmentsForTicket(UUID ticketId) {
        Objects.requireNonNull(ticketId, "ticketId");
        return Objects.requireNonNull(readOnlyTx.execute(_ -> attachments.findByTicketIdMap(ticketId)));
    }

    public PresignMapResult presignArchivedAttachments(UUID ticketId) {
        Objects.requireNonNull(ticketId, "ticketId");
        List<TicketAttachmentRecord> archived = Objects.requireNonNull(
                readOnlyTx.execute(_ -> attachments.findArchivedByTicketId(ticketId)));
        if (archived.isEmpty()) {
            return new PresignMapResult.Signed(Map.of());
        }
        if (!storage.isEnabled()) {
            return new PresignMapResult.StorageUnavailable();
        }
        Map<String, String> urls = new LinkedHashMap<>(archived.size());
        try {
            for (TicketAttachmentRecord record : archived) {
                String objectKey = Objects.requireNonNull(record.objectKey());
                urls.put(record.attachmentId(),
                        storage.presignDownload(objectKey, record.originalFileName(), PRESIGN_DURATION));
            }
            return new PresignMapResult.Signed(Map.copyOf(urls));
        } catch (RuntimeException failure) {
            log.warn("Failed presigning attachments for ticketId={}", ticketId, failure);
            return new PresignMapResult.StorageUnavailable();
        }
    }

    public PresignSingleResult presignSingleAttachment(UUID ticketId, String attachmentId) {
        Objects.requireNonNull(ticketId, "ticketId");
        if (!TranscriptUrls.isValidDiscordId(attachmentId)) {
            return new PresignSingleResult.NotFound();
        }
        Optional<TicketAttachmentRecord> found = Objects.requireNonNull(
                readOnlyTx.execute(_ -> attachments.findArchivedByTicketAndAttachmentId(ticketId, attachmentId)));
        if (found.isEmpty()) {
            return new PresignSingleResult.NotFound();
        }
        if (!storage.isEnabled()) {
            return new PresignSingleResult.StorageUnavailable();
        }
        TicketAttachmentRecord record = found.get();
        try {
            String url = storage.presignDownload(
                    Objects.requireNonNull(record.objectKey()),
                    record.originalFileName(),
                    PRESIGN_DURATION);
            return new PresignSingleResult.Signed(url);
        } catch (RuntimeException failure) {
            log.warn("Failed presigning single attachment ticketId={} attachmentId={}", ticketId, attachmentId, failure);
            return new PresignSingleResult.StorageUnavailable();
        }
    }

    public void importAttachments(UUID ticketId, List<ImportedAttachment> imported) {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(imported, "imported");
        if (imported.isEmpty()) {
            return;
        }
        tx.executeWithoutResult(_ -> {
            for (ImportedAttachment item : imported) {
                if (!TranscriptUrls.isValidDiscordId(item.attachmentId())) {
                    throw new IllegalArgumentException("Invalid attachmentId: " + item.attachmentId());
                }
                var record = new TicketAttachmentRecord(
                        ticketId,
                        item.attachmentId(),
                        item.messageId(),
                        item.originalFileName(),
                        normalizeContentType(item.contentType()),
                        item.advertisedSize(),
                        item.storedSize(),
                        item.status(),
                        item.objectKey(),
                        item.failureReason(),
                        item.recordedAt().truncatedTo(ChronoUnit.MICROS)
                );
                attachments.insertIfAbsent(record);
            }
        });
    }

    private ArchiveResult archiveOne(TicketRecord ticket, PendingAttachment item,
                                     @Nullable AttachmentDownloader downloader, Instant ticketDeadline,
                                     BooleanSupplier keepAlive, Supplier<Instant> activeLease) {
        TranscriptSnapshot.Attachment meta = item.attachment();
        Instant start = clock.instant();
        if (!start.isBefore(ticketDeadline)) {
            return persistOutcomeResult(ticket.id(), item,
                    AttachmentOutcome.failed("Attachment archival time budget exceeded", nowMicros()), activeLease);
        }
        if (meta.size() > limits.maxAttachmentBytes()) {
            return persistOutcomeResult(ticket.id(), item,
                    AttachmentOutcome.skipped("Attachment exceeds the 50 MB archival limit", nowMicros()), activeLease);
        }
        if (downloader == null) {
            return persistOutcomeResult(ticket.id(), item,
                    AttachmentOutcome.failed("Attachment source unavailable", nowMicros()), activeLease);
        }

        Instant perAttachmentDeadline = start.plus(limits.perAttachmentTimeout());
        Instant effectiveDeadline = perAttachmentDeadline.isBefore(ticketDeadline)
                ? perAttachmentDeadline : ticketDeadline;
        Duration downloadBudget = Duration.between(start, effectiveDeadline);
        if (downloadBudget.isZero() || downloadBudget.isNegative()) {
            return persistOutcomeResult(ticket.id(), item,
                    AttachmentOutcome.failed("Attachment archival time budget exceeded", nowMicros()), activeLease);
        }

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("ticket-attachment-", ".tmp");
            DownloadOutcome download = downloadToTempFile(downloader, tempFile, downloadBudget);
            if (Thread.currentThread().isInterrupted()) {
                return ArchiveResult.ABORTED;
            }
            return switch (download) {
                case DownloadOutcome.TooLarge _ -> persistOutcomeResult(ticket.id(), item,
                        AttachmentOutcome.skipped("Attachment exceeds the 50 MB archival limit", nowMicros()),
                        activeLease);
                case DownloadOutcome.TimedOut _ -> persistOutcomeResult(ticket.id(), item,
                        AttachmentOutcome.failed("Attachment download timed out", nowMicros()), activeLease);
                case DownloadOutcome.Failed(var reason) -> {
                    log.warn("Attachment download failed guildId={} ticketNumber={} attachmentId={}: {}",
                            ticket.guildId(), ticket.ticketNumber(), meta.id(), reason);
                    yield persistOutcomeResult(ticket.id(), item,
                            AttachmentOutcome.failed("Attachment download failed", nowMicros()), activeLease);
                }
                case DownloadOutcome.Downloaded(long exactBytes) -> {
                    if (Thread.currentThread().isInterrupted() || !keepAlive.getAsBoolean()) {
                        yield ArchiveResult.ABORTED;
                    }
                    Instant beforeUpload = clock.instant();
                    Duration uploadBudget = Duration.between(beforeUpload, effectiveDeadline);
                    if (uploadBudget.isZero() || uploadBudget.isNegative()) {
                        String reason = !beforeUpload.isBefore(ticketDeadline)
                                ? "Attachment archival time budget exceeded"
                                : "Attachment upload timed out";
                        yield persistOutcomeResult(ticket.id(), item,
                                AttachmentOutcome.failed(reason, nowMicros()), activeLease);
                    }
                    String objectKey = TicketAttachmentKeys.buildObjectKey(
                            ticket.guildId(), ticket.ticketNumber(), meta.id(), meta.fileName());
                    String uploadContentType = normalizeContentType(meta.contentType());
                    if (uploadContentType == null) {
                        uploadContentType = DEFAULT_UPLOAD_CONTENT_TYPE;
                    }
                    boolean uploaded = false;
                    try {
                        storage.uploadFile(objectKey, tempFile, exactBytes, uploadContentType, uploadBudget);
                        uploaded = true;
                    } catch (DataAccessException | TransactionException | PersistenceException dbFailure) {
                        throw dbFailure;
                    } catch (RuntimeException uploadFailure) {
                        if (Thread.currentThread().isInterrupted()) {
                            yield ArchiveResult.ABORTED;
                        }
                        log.warn("Attachment upload failed guildId={} ticketNumber={} attachmentId={}",
                                ticket.guildId(), ticket.ticketNumber(), meta.id(), uploadFailure);
                    }
                    if (uploaded) {
                        yield persistOutcomeResult(ticket.id(), item,
                                AttachmentOutcome.archived(exactBytes, objectKey, nowMicros()), activeLease);
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        yield ArchiveResult.ABORTED;
                    }
                    yield persistOutcomeResult(ticket.id(), item,
                            AttachmentOutcome.failed("Attachment upload failed", nowMicros()), activeLease);
                }
            };
        } catch (IOException ioFailure) {
            log.warn("Failed creating temporary file for attachment guildId={} ticketNumber={} attachmentId={}",
                    ticket.guildId(), ticket.ticketNumber(), meta.id(), ioFailure);
            return persistOutcomeResult(ticket.id(), item,
                    AttachmentOutcome.failed("Attachment download failed", nowMicros()), activeLease);
        } finally {
            deleteTempFileQuietly(tempFile);
        }
    }

    private DownloadOutcome downloadToTempFile(AttachmentDownloader downloader, Path tempFile, Duration timeout) {
        var openStreamRef = new AtomicReference<@Nullable InputStream>();
        var cancelled = new AtomicBoolean(false);
        var result = new CompletableFuture<DownloadOutcome>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try (InputStream in = downloader.openStream(timeout)) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    result.complete(new DownloadOutcome.TimedOut());
                    return;
                }
                if (in == null) {
                    result.complete(new DownloadOutcome.Failed("Attachment stream was null"));
                    return;
                }
                openStreamRef.set(in);
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    result.complete(new DownloadOutcome.TimedOut());
                    return;
                }
                long total = 0L;
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                try (OutputStream out = Files.newOutputStream(tempFile)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                            result.complete(new DownloadOutcome.TimedOut());
                            return;
                        }
                        total += read;
                        if (total > limits.maxAttachmentBytes()) {
                            result.complete(new DownloadOutcome.TooLarge());
                            return;
                        }
                        out.write(buffer, 0, read);
                    }
                }
                if (cancelled.get()) {
                    result.complete(new DownloadOutcome.TimedOut());
                    return;
                }
                result.complete(new DownloadOutcome.Downloaded(total));
            } catch (IOException ex) {
                result.complete(new DownloadOutcome.Failed(
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            } catch (RuntimeException ex) {
                result.complete(new DownloadOutcome.Failed(
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            } finally {
                if (cancelled.get()) {
                    deleteTempFileQuietly(tempFile);
                }
            }
        });
        try {
            return result.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            cancelled.set(true);
            closeQuietly(openStreamRef.get());
            worker.interrupt();
            try {
                worker.join(WORKER_JOIN_TIMEOUT);
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new DownloadOutcome.TimedOut();
        } catch (InterruptedException _) {
            cancelled.set(true);
            closeQuietly(openStreamRef.get());
            worker.interrupt();
            Thread.currentThread().interrupt();
            return new DownloadOutcome.Failed("Interrupted during download");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            return new DownloadOutcome.Failed(cause.getMessage() == null
                    ? cause.getClass().getSimpleName() : cause.getMessage());
        }
    }

    private ArchiveResult recordAllFailed(UUID ticketId, List<PendingAttachment> items,
                                          String reason, Supplier<Instant> activeLease) {
        Instant recordedAt = nowMicros();
        for (PendingAttachment item : items) {
            if (!persistOutcome(ticketId, item, AttachmentOutcome.failed(reason, recordedAt), activeLease)) {
                return ArchiveResult.ABORTED;
            }
        }
        return ArchiveResult.COMPLETED;
    }

    private ArchiveResult persistOutcomeResult(UUID ticketId, PendingAttachment item,
                                               AttachmentOutcome outcome, Supplier<Instant> activeLease) {
        return persistOutcome(ticketId, item, outcome, activeLease)
                ? ArchiveResult.COMPLETED : ArchiveResult.ABORTED;
    }

    private boolean persistOutcome(UUID ticketId, PendingAttachment item,
                                   AttachmentOutcome outcome, Supplier<Instant> activeLease) {
        Instant expectedLease = Objects.requireNonNull(activeLease.get(), "activeLease");
        TranscriptSnapshot.Attachment meta = item.attachment();
        var record = new TicketAttachmentRecord(
                ticketId,
                meta.id(),
                item.messageId(),
                meta.fileName(),
                normalizeContentType(meta.contentType()),
                meta.size(),
                outcome.storedSize(),
                outcome.status(),
                outcome.objectKey(),
                outcome.failureReason(),
                outcome.recordedAt()
        );
        return Boolean.TRUE.equals(tx.execute(_ -> attachments.insertIfAbsentHoldingLease(record, expectedLease)));
    }

    private static List<PendingAttachment> collectUniqueAttachments(List<TranscriptSnapshot.Message> messages) {
        Map<String, PendingAttachment> unique = new LinkedHashMap<>();
        for (TranscriptSnapshot.Message msg : messages) {
            for (TranscriptSnapshot.Attachment att : msg.attachments()) {
                if (TranscriptUrls.isValidDiscordId(att.id())) {
                    unique.putIfAbsent(att.id(), new PendingAttachment(msg.id(), att));
                }
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static @Nullable String normalizeContentType(@Nullable String contentType) {
        if (contentType == null) {
            return null;
        }
        String trimmed = contentType.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > MAX_CONTENT_TYPE_LENGTH ? trimmed.substring(0, MAX_CONTENT_TYPE_LENGTH) : trimmed;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static void closeQuietly(@Nullable InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException failure) {
                log.debug("Failed closing timed-out attachment stream", failure);
            }
        }
    }

    private static void deleteTempFileQuietly(@Nullable Path tempFile) {
        if (tempFile != null) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException cleanupFailure) {
                log.warn("Failed deleting temporary attachment file path={}", tempFile, cleanupFailure);
            }
        }
    }

    public record ArchivalLimits(long maxAttachmentBytes, Duration perAttachmentTimeout, Duration perTicketTimeout) {
        public ArchivalLimits {
            if (maxAttachmentBytes <= 0) {
                throw new IllegalArgumentException("maxAttachmentBytes must be > 0");
            }
            Objects.requireNonNull(perAttachmentTimeout, "perAttachmentTimeout");
            Objects.requireNonNull(perTicketTimeout, "perTicketTimeout");
        }
    }

    private record PendingAttachment(@Nullable String messageId, TranscriptSnapshot.Attachment attachment) {
    }

    private record AttachmentOutcome(
            TicketAttachmentStatus status,
            @Nullable Long storedSize,
            @Nullable String objectKey,
            @Nullable String failureReason,
            Instant recordedAt
    ) {
        static AttachmentOutcome archived(long storedSize, String objectKey, Instant recordedAt) {
            return new AttachmentOutcome(TicketAttachmentStatus.ARCHIVED, storedSize, objectKey, null, recordedAt);
        }

        static AttachmentOutcome failed(String reason, Instant recordedAt) {
            return new AttachmentOutcome(TicketAttachmentStatus.FAILED, null, null, reason, recordedAt);
        }

        static AttachmentOutcome skipped(String reason, Instant recordedAt) {
            return new AttachmentOutcome(TicketAttachmentStatus.SKIPPED, null, null, reason, recordedAt);
        }
    }

    private sealed interface DownloadOutcome {
        record Downloaded(long exactBytes) implements DownloadOutcome {
        }

        record TooLarge() implements DownloadOutcome {
        }

        record TimedOut() implements DownloadOutcome {
        }

        record Failed(String reason) implements DownloadOutcome {
        }
    }

    public record ImportedAttachment(
            String attachmentId,
            @Nullable String messageId,
            String originalFileName,
            @Nullable String contentType,
            long advertisedSize,
            @Nullable Long storedSize,
            TicketAttachmentStatus status,
            @Nullable String objectKey,
            @Nullable String failureReason,
            Instant recordedAt
    ) {
    }

    public sealed interface PresignMapResult {
        record Signed(Map<String, String> urls) implements PresignMapResult {
        }

        record StorageUnavailable() implements PresignMapResult {
        }
    }

    public sealed interface PresignSingleResult {
        record Signed(String url) implements PresignSingleResult {
        }

        record NotFound() implements PresignSingleResult {
        }

        record StorageUnavailable() implements PresignSingleResult {
        }
    }
}
