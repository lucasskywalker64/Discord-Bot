package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import jakarta.persistence.PersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final TicketRepository tickets;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;

    public TicketService(TicketRepository tickets,
                         ConfiguredGuilds configuredGuilds,
                         PlatformTransactionManager transactionManager,
                         Clock clock) {
        this.tickets = tickets;
        this.configuredGuilds = configuredGuilds;
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public CreationOutcome createTicket(String guildId, String openerId, TicketDiscordGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(openerId, "openerId");
        Objects.requireNonNull(gateway, "gateway");

        if (!configuredGuilds.contains(guildId)) {
            return new CreationOutcome.NotConfigured();
        }

        ReservationStep step = runBounded(writeTransactions, () -> acquireReservation(guildId, openerId),
                () -> new ReservationStep.Failed(new CreationOutcome.StorageUnavailable()));
        if (step instanceof ReservationStep.Failed(var outcome)) {
            return outcome;
        }
        var reserved = (ReservationStep.Acquired) step;
        var reservation = reserved.reservation();
        var config = reserved.configuration();
        Instant leaseUntil = Objects.requireNonNull(reservation.inFlightUntil(), "inFlightUntil");
        String expectedChannelName = TicketConstants.channelName(reservation.ticketNumber());

        String channelId = null;
        boolean recovered = false;
        if (reserved.resuming()) {
            try {
                var found = gateway.findCorrelatedChannel(
                        config.categoryId(), expectedChannelName, reservation.correlationId(), openerId);
                if (found.isPresent()) {
                    channelId = found.get();
                    recovered = true;
                }
            } catch (RuntimeException failure) {
                log.warn("Failed searching Discord for correlated ticket channel guildId={} ticketNumber={}",
                        guildId, reservation.ticketNumber(), failure);
                clearLeaseBestEffort(reservation.id(), leaseUntil);
                return new CreationOutcome.DiscordUnavailable();
            }
        }

        if (channelId == null) {
            if (!gateway.hasCategory(config.categoryId())) {
                releaseReservationBestEffort(reservation.id(), leaseUntil);
                return new CreationOutcome.ResourcesMissing(
                        "The configured ticket category is no longer available. Ask a Discord administrator to update ticket settings.");
            }
            if (!gateway.hasSupportRole(config.supportRoleId())) {
                releaseReservationBestEffort(reservation.id(), leaseUntil);
                return new CreationOutcome.ResourcesMissing(
                        "The configured support role is no longer available. Ask a Discord administrator to update ticket settings.");
            }

            TicketDiscordGateway.ChannelCreateResult created;
            try {
                created = gateway.createTicketChannel(
                        config.categoryId(), expectedChannelName, reservation.correlationId(),
                        openerId, config.supportRoleId());
            } catch (RuntimeException failure) {
                log.warn("Unexpected error creating Discord ticket channel guildId={} ticketNumber={}",
                        guildId, reservation.ticketNumber(), failure);
                clearLeaseBestEffort(reservation.id(), leaseUntil);
                return new CreationOutcome.DiscordUnavailable();
            }

            switch (created) {
                case TicketDiscordGateway.ChannelCreateResult.Created(var id) -> channelId = id;
                case TicketDiscordGateway.ChannelCreateResult.DefiniteFailure(var message) -> {
                    releaseReservationBestEffort(reservation.id(), leaseUntil);
                    return new CreationOutcome.ResourcesMissing(message);
                }
                case TicketDiscordGateway.ChannelCreateResult.AmbiguousFailure _ -> {
                    clearLeaseBestEffort(reservation.id(), leaseUntil);
                    return new CreationOutcome.DiscordUnavailable();
                }
            }
        }

        String introDescription = TicketConstants.formatIntroDescription(
                config.introMessage(), config.autoCloseAfterHours());
        TicketDiscordGateway.IntroPostResult introResult;
        try {
            introResult = gateway.ensureIntroPosted(channelId, openerId, config.supportRoleId(), introDescription);
        } catch (RuntimeException failure) {
            log.warn("Failed posting ticket intro message guildId={} channelId={}", guildId, channelId, failure);
            introResult = new TicketDiscordGateway.IntroPostResult.Failed();
        }
        if (!(introResult instanceof TicketDiscordGateway.IntroPostResult.Posted(var openerAlreadyMessaged))) {
            clearLeaseBestEffort(reservation.id(), leaseUntil);
            return new CreationOutcome.DiscordUnavailable();
        }

        String finalChannelId = channelId;
        boolean finalRecovered = recovered;
        Instant deadline = reservation.createdAt().plus(Duration.ofHours(config.autoCloseAfterHours()));
        Instant openedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        FinalizationStep finalization = runBounded(writeTransactions, () -> {
            var completed = openerAlreadyMessaged
                    ? tickets.completeReservationToOpen(reservation.id(), leaseUntil, finalChannelId, openedAt)
                    : tickets.completeReservationToPending(reservation.id(), leaseUntil, finalChannelId, deadline);
            if (completed.isPresent()) {
                return new FinalizationStep.Completed(completed.get());
            }
            var existingOpt = tickets.findById(reservation.id());
            boolean safeToDeleteDuplicate = !finalRecovered && (existingOpt.isEmpty()
                    || (existingOpt.get().status() != TicketStatus.CREATING
                    && existingOpt.get().channelId() != null
                    && !finalChannelId.equals(existingOpt.get().channelId())));
            return new FinalizationStep.LeaseLost(safeToDeleteDuplicate);
        }, FinalizationStep.StorageFailure::new);

        if (finalization instanceof FinalizationStep.LeaseLost(var deleteDuplicate)) {
            if (deleteDuplicate) {
                gateway.deleteChannelBestEffort(finalChannelId);
            }
            return new CreationOutcome.StorageUnavailable();
        }
        if (!(finalization instanceof FinalizationStep.Completed(var ticket))) {
            return new CreationOutcome.StorageUnavailable();
        }
        try {
            gateway.logTicketCreated(config.logChannelId(), ticket.ticketNumber(), openerId);
        } catch (RuntimeException failure) {
            log.warn("Failed logging ticket creation guildId={} ticketNumber={}",
                    guildId, ticket.ticketNumber(), failure);
        }
        return new CreationOutcome.Created(ticket, finalRecovered);
    }

    public boolean markOpenedByOpenerMessage(String guildId, String channelId, String authorId) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(authorId, "authorId");
        if (!configuredGuilds.contains(guildId)) {
            return false;
        }
        return runBounded(writeTransactions,
                () -> tickets.markOpenedIfPending(guildId, channelId, authorId, clock.instant()),
                () -> false);
    }

    public ListOutcome listOpenerTickets(String guildId, String openerId, int requestedPage,
                                         TicketDiscordGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(openerId, "openerId");
        Objects.requireNonNull(gateway, "gateway");

        return runBounded(readTransactions, () -> {
            int totalCount = tickets.countVisibleOpenerTickets(guildId, openerId);
            if (totalCount == 0) {
                return new ListOutcome.Listed(List.of(), 1, 1, 0);
            }
            int totalPages = (totalCount + TicketConstants.LIST_PAGE_SIZE - 1) / TicketConstants.LIST_PAGE_SIZE;
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int offset = (page - 1) * TicketConstants.LIST_PAGE_SIZE;
            List<TicketRecord> rows = tickets.listVisibleOpenerTickets(
                    guildId, openerId, TicketConstants.LIST_PAGE_SIZE, offset);
            List<TicketListEntry> entries = rows.stream()
                    .map(row -> new TicketListEntry(
                            row.ticketNumber(),
                            row.status(),
                            row.channelId(),
                            row.isActive() && row.channelId() != null && gateway.hasTextChannel(row.channelId()),
                            row.createdAt(),
                            row.closedAt()))
                    .toList();
            return new ListOutcome.Listed(entries, page, totalPages, totalCount);
        }, ListOutcome.StorageUnavailable::new);
    }

    private ReservationStep acquireReservation(String guildId, String openerId) {
        var configOpt = tickets.findConfigurationForAdmission(guildId);
        if (configOpt.isEmpty()) {
            return new ReservationStep.Failed(new CreationOutcome.NotConfigured());
        }
        var config = configOpt.get();
        int lockedCounter = tickets.lockGuildCounter(guildId);
        // Truncate to PostgreSQL TIMESTAMPTZ microsecond precision so lease-fenced updates match exactly.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plus(TicketConstants.RESERVATION_LEASE);

        var existingCreating = tickets.findCreatingReservation(guildId, openerId);
        if (existingCreating.isPresent()) {
            var existing = existingCreating.get();
            if (existing.inFlightUntil() != null && existing.inFlightUntil().isAfter(now)) {
                return new ReservationStep.Failed(new CreationOutcome.InProgress());
            }
            tickets.renewReservationLease(existing.id(), leaseUntil);
            var renewed = new TicketRecord(
                    existing.id(), existing.guildId(), existing.ticketNumber(), existing.openerId(),
                    existing.channelId(), existing.status(), existing.correlationId(), leaseUntil,
                    existing.createdAt(), existing.firstReplyDeadlineAt(), existing.openedAt(), existing.closedAt());
            return new ReservationStep.Acquired(renewed, config, true);
        }

        int activeCount = tickets.countActiveTickets(guildId, openerId);
        if (activeCount >= config.maxOpenTicketsPerUser()) {
            return new ReservationStep.Failed(new CreationOutcome.LimitReached(config.maxOpenTicketsPerUser()));
        }

        int ticketNumber = tickets.allocateNextTicketNumber(guildId, lockedCounter);
        var inserted = tickets.insertCreatingReservation(
                UUID.randomUUID(), guildId, ticketNumber, openerId, UUID.randomUUID(), leaseUntil, now);
        return new ReservationStep.Acquired(inserted, config, false);
    }

    private void clearLeaseBestEffort(UUID ticketId, Instant expectedInFlightUntil) {
        try {
            writeTransactions.executeWithoutResult(_ -> tickets.clearReservationLease(ticketId, expectedInFlightUntil));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed clearing in-flight lease for ticket reservation {}", ticketId, failure);
        }
    }

    private void releaseReservationBestEffort(UUID ticketId, Instant expectedInFlightUntil) {
        try {
            writeTransactions.executeWithoutResult(_ -> tickets.deleteCreatingReservation(ticketId, expectedInFlightUntil));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed releasing ticket reservation {}", ticketId, failure);
        }
    }

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Ticket storage operation failed", failure);
            return onFailure.get();
        }
    }

    public sealed interface CreationOutcome {
        record Created(TicketRecord ticket, boolean recovered) implements CreationOutcome {}

        record NotConfigured() implements CreationOutcome {}

        record InProgress() implements CreationOutcome {}

        record LimitReached(int maxOpenTicketsPerUser) implements CreationOutcome {}

        record ResourcesMissing(String message) implements CreationOutcome {}

        record DiscordUnavailable() implements CreationOutcome {}

        record StorageUnavailable() implements CreationOutcome {}
    }

    public record TicketListEntry(
            int ticketNumber,
            TicketStatus status,
            @org.jspecify.annotations.Nullable String channelId,
            boolean channelAvailable,
            Instant createdAt,
            @org.jspecify.annotations.Nullable Instant closedAt
    ) {}

    public sealed interface ListOutcome {
        record Listed(List<TicketListEntry> entries, int page, int totalPages, int totalCount) implements ListOutcome {}

        record StorageUnavailable() implements ListOutcome {}
    }

    private sealed interface ReservationStep {
        record Acquired(TicketRecord reservation, TicketConfiguration configuration,
                        boolean resuming) implements ReservationStep {}

        record Failed(CreationOutcome outcome) implements ReservationStep {}
    }

    private sealed interface FinalizationStep {
        record Completed(TicketRecord ticket) implements FinalizationStep {}

        record LeaseLost(boolean deleteUnadoptedChannel) implements FinalizationStep {}

        record StorageFailure() implements FinalizationStep {}
    }
}
