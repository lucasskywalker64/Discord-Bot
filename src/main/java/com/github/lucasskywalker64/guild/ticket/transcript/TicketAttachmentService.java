package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.TicketCloseAttachmentHook;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentDownloader;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentSourceLookup;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

@Service
public class TicketAttachmentService implements TicketCloseAttachmentHook {

    public static final long MAX_ATTACHMENT_BYTES = 50L * 1024 * 1024;
    public static final Duration PER_ATTACHMENT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration PER_TICKET_TIMEOUT = Duration.ofMinutes(2);
    public static final Duration PRESIGN_DURATION = Duration.ofMinutes(15);

    private static final Logger log = LoggerFactory.getLogger(TicketAttachmentService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int COPY_BUFFER_SIZE = 8192;
    private static final String DEFAULT_UPLOAD_CONTENT_TYPE = "application/octet-stream";

    private final TicketAttachmentRepository attachments;
    private final TranscriptService transcripts;
    private final AttachmentObjectStorage storage;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnlyTx;
    private final long maxAttachmentBytes;
    private final Duration perAttachmentTimeout;
    private final Duration perTicketTimeout;

    @Autowired
    public TicketAttachmentService(TicketAttachmentRepository attachments,
                                   TranscriptService transcripts,
                                   AttachmentObjectStorage storage,
                                   Clock clock,
                                   PlatformTransactionManager transactions) {
        this(attachments, transcripts, storage, clock, transactions,
                MAX_ATTACHMENT_BYTES, PER_ATTACHMENT_TIMEOUT, PER_TICKET_TIMEOUT);
    }

    TicketAttachmentService(TicketAttachmentRepository attachments,
                            TranscriptService transcripts,
                            AttachmentObjectStorage storage,
                            Clock clock,
                            PlatformTransactionManager transactions,
                            long maxAttachmentBytes,
                            Duration perAttachmentTimeout,
                            Duration perTicketTimeout) {
        this.attachments = Objects.requireNonNull(attachments, "attachments");
        this.transcripts = Objects.requireNonNull(transcripts, "transcripts");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.readOnlyTx = new TransactionTemplate(transactions);
        this.readOnlyTx.setReadOnly(true);
        this.readOnlyTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.maxAttachmentBytes = maxAttachmentBytes;
        this.perAttachmentTimeout = Objects.requireNonNull(perAttachmentTimeout, "perAttachmentTimeout");
        this.perTicketTimeout = Objects.requireNonNull(perTicketTimeout, "perTicketTimeout");
    }

    @Override
    public ArchiveResult archiveBeforeDeletion(TicketRecord ticket,
                                               CaptureOutcome.@Nullable Captured captured,
                                               TranscriptCaptureGateway captureGateway,
                                               BooleanSupplier keepAlive) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(captureGateway, "captureGateway");
        Objects.requireNonNull(keepAlive, "keepAlive");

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

        if (!keepAlive.getAsBoolean()) {
            return ArchiveResult.ABORTED;
        }

        if (!storage.isEnabled()) {
            Instant recordedAt = nowMicros();
            for (PendingAttachment item : pending) {
                persistOutcome(ticket.id(), item, TicketAttachmentStatus.SKIPPED, null, null,
                        "Attachment storage was disabled", recordedAt);
            }
            return ArchiveResult.COMPLETED;
        }

        Map<String, AttachmentDownloader> sources;
        if (captured != null) {
            sources = captured.attachmentSources();
        } else {
            if (ticket.channelId() == null) {
                recordAllFailed(ticket.id(), pending, "Ticket channel unavailable before attachment archival");
                return ArchiveResult.COMPLETED;
            }
            Set<String> neededMessageIds = new LinkedHashSet<>();
            for (PendingAttachment item : pending) {
                if (item.messageId() != null && TranscriptUrls.isValidDiscordId(item.messageId())) {
                    neededMessageIds.add(item.messageId());
                }
            }
            if (neededMessageIds.isEmpty()) {
                recordAllFailed(ticket.id(), pending, "Attachment source unavailable during archival");
                return ArchiveResult.COMPLETED;
            }
            AttachmentSourceLookup lookup;
            try {
                lookup = captureGateway.fetchAttachmentSources(ticket.guildId(), ticket.channelId(), neededMessageIds);
            } catch (RuntimeException failure) {
                log.warn("Failed re-fetching attachment sources guildId={} ticketNumber={}",
                        ticket.guildId(), ticket.ticketNumber(), failure);
                recordAllFailed(ticket.id(), pending, "Attachment source unavailable during archival");
                return ArchiveResult.COMPLETED;
            }
            if (lookup instanceof AttachmentSourceLookup.ChannelMissing) {
                recordAllFailed(ticket.id(), pending, "Ticket channel unavailable before attachment archival");
                return ArchiveResult.COMPLETED;
            }
            if (lookup instanceof AttachmentSourceLookup.Unavailable) {
                recordAllFailed(ticket.id(), pending, "Attachment source unavailable during archival");
                return ArchiveResult.COMPLETED;
            }
            sources = ((AttachmentSourceLookup.Found) lookup).sources();
        }

        Instant ticketDeadline = clock.instant().plus(perTicketTimeout);
        for (PendingAttachment item : pending) {
            if (!keepAlive.getAsBoolean()) {
                return ArchiveResult.ABORTED;
            }
            archiveOne(ticket, item, sources.get(item.attachment().id()), ticketDeadline);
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

    private void archiveOne(TicketRecord ticket, PendingAttachment item,
                            @Nullable AttachmentDownloader downloader, Instant ticketDeadline) {
        TranscriptSnapshot.Attachment meta = item.attachment();
        Instant now = clock.instant();
        if (!now.isBefore(ticketDeadline)) {
            persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED, null, null,
                    "Attachment archival time budget exceeded", nowMicros());
            return;
        }
        if (meta.size() > maxAttachmentBytes) {
            persistOutcome(ticket.id(), item, TicketAttachmentStatus.SKIPPED, null, null,
                    "Attachment exceeds the 50 MB archival limit", nowMicros());
            return;
        }
        if (downloader == null) {
            persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED, null, null,
                    "Attachment source unavailable", nowMicros());
            return;
        }

        Duration remainingTicket = Duration.between(now, ticketDeadline);
        Duration effectiveTimeout = remainingTicket.compareTo(perAttachmentTimeout) < 0
                ? remainingTicket : perAttachmentTimeout;
        if (effectiveTimeout.isZero() || effectiveTimeout.isNegative()) {
            persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED, null, null,
                    "Attachment archival time budget exceeded", nowMicros());
            return;
        }

        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("ticket-attachment-", ".tmp");
            DownloadOutcome download = downloadToTempFile(downloader, tempFile, effectiveTimeout);
            switch (download) {
                case DownloadOutcome.TooLarge _ -> persistOutcome(ticket.id(), item, TicketAttachmentStatus.SKIPPED,
                        null, null, "Attachment exceeds the 50 MB archival limit", nowMicros());
                case DownloadOutcome.TimedOut _ -> persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED,
                        null, null, "Attachment download timed out", nowMicros());
                case DownloadOutcome.Failed(var reason) -> {
                    log.warn("Attachment download failed guildId={} ticketNumber={} attachmentId={}: {}",
                            ticket.guildId(), ticket.ticketNumber(), meta.id(), reason);
                    persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED,
                            null, null, "Attachment download failed", nowMicros());
                }
                case DownloadOutcome.Downloaded(long exactBytes) -> {
                    String objectKey = TicketAttachmentKeys.buildObjectKey(
                            ticket.guildId(), ticket.ticketNumber(), meta.id(), meta.fileName());
                    String uploadContentType = normalizeContentType(meta.contentType());
                    if (uploadContentType == null) {
                        uploadContentType = DEFAULT_UPLOAD_CONTENT_TYPE;
                    }
                    try {
                        storage.uploadFile(objectKey, tempFile, exactBytes, uploadContentType);
                        persistOutcome(ticket.id(), item, TicketAttachmentStatus.ARCHIVED,
                                exactBytes, objectKey, null, nowMicros());
                    } catch (RuntimeException uploadFailure) {
                        log.warn("Attachment upload failed guildId={} ticketNumber={} attachmentId={}",
                                ticket.guildId(), ticket.ticketNumber(), meta.id(), uploadFailure);
                        persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED,
                                null, null, "Attachment upload failed", nowMicros());
                    }
                }
            }
        } catch (IOException ioFailure) {
            log.warn("Failed creating temporary file for attachment guildId={} ticketNumber={} attachmentId={}",
                    ticket.guildId(), ticket.ticketNumber(), meta.id(), ioFailure);
            persistOutcome(ticket.id(), item, TicketAttachmentStatus.FAILED,
                    null, null, "Attachment download failed", nowMicros());
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException cleanupFailure) {
                    log.warn("Failed deleting temporary attachment file path={}", tempFile, cleanupFailure);
                }
            }
        }
    }

    private DownloadOutcome downloadToTempFile(AttachmentDownloader downloader, Path tempFile, Duration timeout) {
        var openStreamRef = new AtomicReference<@Nullable InputStream>();
        var result = new CompletableFuture<DownloadOutcome>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try (InputStream in = downloader.openStream(timeout)) {
                if (in == null) {
                    result.complete(new DownloadOutcome.Failed("Attachment stream was null"));
                    return;
                }
                openStreamRef.set(in);
                long total = 0L;
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                try (OutputStream out = Files.newOutputStream(tempFile)) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) {
                            result.complete(new DownloadOutcome.TimedOut());
                            return;
                        }
                        total += read;
                        if (total > maxAttachmentBytes) {
                            result.complete(new DownloadOutcome.TooLarge());
                            return;
                        }
                        out.write(buffer, 0, read);
                    }
                }
                result.complete(new DownloadOutcome.Downloaded(total));
            } catch (IOException ex) {
                result.complete(new DownloadOutcome.Failed(
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            } catch (RuntimeException ex) {
                result.complete(new DownloadOutcome.Failed(
                        ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
            }
        });
        try {
            return result.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException _) {
            closeQuietly(openStreamRef.get());
            worker.interrupt();
            try {
                worker.join(Duration.ofMillis(100));
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return new DownloadOutcome.TimedOut();
        } catch (InterruptedException _) {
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

    private void recordAllFailed(UUID ticketId, List<PendingAttachment> items, String reason) {
        Instant recordedAt = nowMicros();
        for (PendingAttachment item : items) {
            persistOutcome(ticketId, item, TicketAttachmentStatus.FAILED, null, null, reason, recordedAt);
        }
    }

    private void persistOutcome(UUID ticketId, PendingAttachment item, TicketAttachmentStatus status,
                                @Nullable Long storedSize, @Nullable String objectKey,
                                @Nullable String failureReason, Instant recordedAt) {
        TranscriptSnapshot.Attachment meta = item.attachment();
        var record = new TicketAttachmentRecord(
                ticketId,
                meta.id(),
                item.messageId(),
                meta.fileName(),
                normalizeContentType(meta.contentType()),
                meta.size(),
                storedSize,
                status,
                objectKey,
                failureReason,
                recordedAt
        );
        tx.executeWithoutResult(_ -> attachments.insertIfAbsent(record));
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
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static void closeQuietly(@Nullable InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException _) {
            }
        }
    }

    private record PendingAttachment(@Nullable String messageId, TranscriptSnapshot.Attachment attachment) {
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
