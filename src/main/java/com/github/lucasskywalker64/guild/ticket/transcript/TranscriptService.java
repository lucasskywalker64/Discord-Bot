package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.TicketRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptRepository.StoredTranscript;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class TranscriptService {

    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int MAX_CHANNEL_NAME_LENGTH = 100;

    private final TicketRepository tickets;
    private final TranscriptRepository transcripts;
    private final JsonMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnlyTx;

    public TranscriptService(TicketRepository tickets, TranscriptRepository transcripts,
                             JsonMapper json, Clock clock, PlatformTransactionManager transactions) {
        this.tickets = Objects.requireNonNull(tickets, "tickets");
        this.transcripts = Objects.requireNonNull(transcripts, "transcripts");
        this.json = Objects.requireNonNull(json, "json");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.readOnlyTx = new TransactionTemplate(transactions);
        this.readOnlyTx.setReadOnly(true);
        this.readOnlyTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    }

    public CaptureResult captureAndPersist(UUID ticketId, String channelId, @Nullable String closerId,
                                           @Nullable String closeReason, @Nullable Instant closedAt,
                                           TranscriptCaptureGateway gateway) {
        return captureAndPersist(ticketId, channelId, closerId, closeReason, closedAt, null, gateway);
    }

    public CaptureResult captureAndPersist(UUID ticketId, String channelId, @Nullable String closerId,
                                           @Nullable String closeReason, @Nullable Instant closedAt,
                                           @Nullable Instant cutoffAt, TranscriptCaptureGateway gateway) {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(gateway, "gateway");

        var initial = readOnlyTx.execute(_ -> loadTicketAndExisting(ticketId));
        if (initial == null || initial.ticket() == null) {
            return new CaptureResult.TicketNotFound();
        }
        if (initial.existing() != null) {
            return new CaptureResult.AlreadyRetained(initial.existing());
        }

        TicketRecord ticket = initial.ticket();
        CaptureOutcome outcome = gateway.capture(ticket.guildId(), channelId, ticket.ticketNumber(), cutoffAt);
        if (outcome instanceof CaptureOutcome.ChannelMissing) {
            return new CaptureResult.CaptureFailed("Ticket channel is no longer available on Discord");
        }
        if (outcome instanceof CaptureOutcome.Aborted) {
            return new CaptureResult.CaptureFailed("Transcript capture was aborted");
        }
        if (outcome instanceof CaptureOutcome.Failed failed) {
            return new CaptureResult.CaptureFailed(failed.reason());
        }
        var captured = (CaptureOutcome.Captured) outcome;

        PreparedRetention prepared = prepareRetention(ticket, captured, closerId, closeReason, closedAt);

        return Objects.requireNonNull(tx.execute(_ -> persistPreparedInCurrentTransaction(ticket, captured, prepared)));
    }

    public PreparedRetention prepareRetention(TicketRecord ticket, CaptureOutcome.Captured captured,
                                              @Nullable String closerId, @Nullable String closeReason,
                                              @Nullable Instant closedAt) {
        Instant capturedAt = clock.instant();
        String normalizedReason = closeReason == null || closeReason.isBlank() ? null : closeReason.strip();
        String humanCloser = normalizeReaderId(closerId, captured.botUserId());

        var snapshot = new TranscriptSnapshot(
                TranscriptSnapshot.CURRENT_FORMAT_VERSION,
                ticket.guildId(),
                ticket.ticketNumber(),
                truncateChannelName(captured.channelName()),
                ticket.openerId(),
                ticket.claimerId(),
                humanCloser,
                normalizedReason,
                ticket.createdAt(),
                closedAt,
                capturedAt,
                captured.messages()
        );
        return new PreparedRetention(snapshot, serialize(snapshot), humanCloser, capturedAt);
    }

    public CaptureResult persistPreparedInCurrentTransaction(TicketRecord ticket, CaptureOutcome.Captured captured,
                                                             PreparedRetention prepared) {
        Optional<StoredTranscript> existing = transcripts.findByTicketId(ticket.id());
        if (existing.isPresent()) {
            return new CaptureResult.AlreadyRetained(existing.orElseThrow());
        }
        List<String> participantIds = tickets.listParticipantIds(ticket.id());
        Set<String> readers = buildAccessSnapshot(ticket, prepared.humanCloser(), captured.guildOwnerId(),
                captured.botUserId(), captured.channelViewerIds(), participantIds);
        boolean inserted = transcripts.saveSnapshotAndReadersIfAbsent(
                ticket.id(),
                prepared.snapshot().formatVersion(),
                prepared.snapshot().channelName(),
                prepared.snapshot().messages().size(),
                prepared.snapshotJson(),
                prepared.capturedAt(),
                readers);
        StoredTranscript saved = transcripts.findByTicketId(ticket.id())
                .orElseThrow(() -> new IllegalStateException("Saved transcript not found for ticket " + ticket.id()));
        return inserted ? new CaptureResult.Captured(saved, readers) : new CaptureResult.AlreadyRetained(saved);
    }

    public StoredTranscript importSnapshot(UUID ticketId, TranscriptSnapshot snapshot, Set<String> authorizedReaderIds) {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(authorizedReaderIds, "authorizedReaderIds");

        Set<String> cleanedReaders = new LinkedHashSet<>();
        for (String id : authorizedReaderIds) {
            if (TranscriptUrls.isValidDiscordId(id)) {
                cleanedReaders.add(id);
            }
        }
        String snapshotJson = serialize(snapshot);
        return Objects.requireNonNull(tx.execute(_ -> {
            transcripts.saveSnapshotAndReadersIfAbsent(
                    ticketId,
                    snapshot.formatVersion(),
                    truncateChannelName(snapshot.channelName()),
                    snapshot.messages().size(),
                    snapshotJson,
                    snapshot.capturedAt(),
                    cleanedReaders);
            return transcripts.findByTicketId(ticketId)
                    .orElseThrow(() -> new IllegalStateException("Imported transcript not found for ticket " + ticketId));
        }));
    }

    public Optional<LoadedTranscript> findAuthorizedTranscript(String guildId, int ticketNumber, String discordUserId) {
        if (!TranscriptUrls.isValidDiscordId(guildId) || !TranscriptUrls.isValidTicketNumber(ticketNumber)
                || !TranscriptUrls.isValidDiscordId(discordUserId)) {
            return Optional.empty();
        }
        return readOnlyTx.execute(_ -> transcripts.findAuthorizedTranscript(guildId, ticketNumber, discordUserId)
                .map(stored -> new LoadedTranscript(stored, deserialize(stored.snapshotJson()))));
    }

    public boolean isAuthorizedReader(String guildId, int ticketNumber, String discordUserId) {
        return findAuthorizedTicketId(guildId, ticketNumber, discordUserId).isPresent();
    }

    public Optional<UUID> findAuthorizedTicketId(String guildId, int ticketNumber, String discordUserId) {
        if (!TranscriptUrls.isValidDiscordId(guildId) || !TranscriptUrls.isValidTicketNumber(ticketNumber)
                || !TranscriptUrls.isValidDiscordId(discordUserId)) {
            return Optional.empty();
        }
        return readOnlyTx.execute(_ -> transcripts.findAuthorizedTicketId(guildId, ticketNumber, discordUserId));
    }

    public Optional<TranscriptSnapshot> findSnapshotByTicketId(UUID ticketId) {
        Objects.requireNonNull(ticketId, "ticketId");
        return readOnlyTx.execute(_ -> transcripts.findByTicketId(ticketId)
                .map(stored -> deserialize(stored.snapshotJson())));
    }

    private InitialLookup loadTicketAndExisting(UUID ticketId) {
        TicketRecord ticket = tickets.findById(ticketId).orElse(null);
        if (ticket == null) {
            return new InitialLookup(null, null);
        }
        StoredTranscript existing = transcripts.findByTicketId(ticketId).orElse(null);
        return new InitialLookup(ticket, existing);
    }

    private static Set<String> buildAccessSnapshot(TicketRecord ticket, @Nullable String humanCloser,
                                                   @Nullable String guildOwnerId, @Nullable String botUserId,
                                                   Set<String> channelViewerIds, List<String> participantIds) {
        Set<String> readers = new LinkedHashSet<>();
        addReaderIfValid(readers, ticket.openerId(), botUserId);
        addReaderIfValid(readers, humanCloser, botUserId);
        addReaderIfValid(readers, guildOwnerId, botUserId);
        for (String id : participantIds) {
            addReaderIfValid(readers, id, botUserId);
        }
        for (String id : channelViewerIds) {
            addReaderIfValid(readers, id, botUserId);
        }
        return Set.copyOf(readers);
    }

    private static void addReaderIfValid(Set<String> readers, @Nullable String userId, @Nullable String botUserId) {
        String valid = normalizeReaderId(userId, botUserId);
        if (valid != null) {
            readers.add(valid);
        }
    }

    private static @Nullable String normalizeReaderId(@Nullable String userId, @Nullable String botUserId) {
        if (userId == null || !TranscriptUrls.isValidDiscordId(userId)) {
            return null;
        }
        if (botUserId != null && botUserId.equals(userId)) {
            return null;
        }
        return userId;
    }

    private static String truncateChannelName(String channelName) {
        String trimmed = channelName.strip();
        if (trimmed.isEmpty()) {
            return "ticket";
        }
        return trimmed.length() > MAX_CHANNEL_NAME_LENGTH
                ? trimmed.substring(0, MAX_CHANNEL_NAME_LENGTH) : trimmed;
    }

    private String serialize(TranscriptSnapshot snapshot) {
        try {
            return json.writeValueAsString(snapshot);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize transcript snapshot", ex);
        }
    }

    private TranscriptSnapshot deserialize(String rawJson) {
        try {
            return json.readValue(rawJson, TranscriptSnapshot.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to deserialize transcript snapshot", ex);
        }
    }

    private record InitialLookup(@Nullable TicketRecord ticket, @Nullable StoredTranscript existing) {
    }

    public record LoadedTranscript(StoredTranscript stored, TranscriptSnapshot snapshot) {
    }

    public record PreparedRetention(
            TranscriptSnapshot snapshot,
            String snapshotJson,
            @Nullable String humanCloser,
            Instant capturedAt
    ) {
    }

    public sealed interface CaptureResult {
        record Captured(StoredTranscript transcript, Set<String> authorizedReaderIds) implements CaptureResult {
        }

        record AlreadyRetained(StoredTranscript transcript) implements CaptureResult {
        }

        record CaptureFailed(String reason) implements CaptureResult {
        }

        record TicketNotFound() implements CaptureResult {
        }
    }
}
