package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int CHANNEL_LOCK_STRIPES = 64;

    private final TicketRepository tickets;
    private final ConfiguredGuilds configuredGuilds;
    private final TranscriptService transcripts;
    private final InstallationConfigurationService installationConfiguration;
    private final TicketCloseAttachmentHook attachmentHook;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;
    private final ReentrantLock[] channelMutationLocks;

    public TicketService(TicketRepository tickets,
                         ConfiguredGuilds configuredGuilds,
                         TranscriptService transcripts,
                         InstallationConfigurationService installationConfiguration,
                         ObjectProvider<TicketCloseAttachmentHook> attachmentHookProvider,
                         PlatformTransactionManager transactionManager,
                         Clock clock) {
        this.tickets = tickets;
        this.configuredGuilds = configuredGuilds;
        this.transcripts = transcripts;
        this.installationConfiguration = installationConfiguration;
        this.attachmentHook = attachmentHookProvider.getIfAvailable(
                () -> (_, _, _, _, _) -> TicketCloseAttachmentHook.ArchiveResult.COMPLETED);
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
        this.channelMutationLocks = new ReentrantLock[CHANNEL_LOCK_STRIPES];
        for (int i = 0; i < CHANNEL_LOCK_STRIPES; i++) {
            this.channelMutationLocks[i] = new ReentrantLock();
        }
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
        return runBounded(writeTransactions, () -> {
            var ticketOpt = tickets.findByGuildAndChannel(guildId, channelId);
            if (ticketOpt.isEmpty()
                    || ticketOpt.get().status() != TicketStatus.PENDING
                    || !authorId.equals(ticketOpt.get().openerId())
                    || tickets.findActiveConfigurationForShare(guildId).isEmpty()) {
                return false;
            }
            return tickets.markOpenedIfPending(
                    guildId, channelId, authorId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        }, () -> false);
    }

    public ListOutcome listOpenerTickets(String guildId, String openerId, int requestedPage,
                                         TicketDiscordGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(openerId, "openerId");
        Objects.requireNonNull(gateway, "gateway");

        String publicUrl = resolvePublicUrlBestEffort();

        return runBounded(readTransactions, () -> {
            int totalCount = tickets.countVisibleOpenerTickets(guildId, openerId);
            if (totalCount == 0) {
                return new ListOutcome.Listed(List.of(), 1, 1, 0);
            }
            int totalPages = (totalCount + TicketConstants.LIST_PAGE_SIZE - 1) / TicketConstants.LIST_PAGE_SIZE;
            int page = Math.max(1, Math.min(requestedPage, totalPages));
            int offset = (page - 1) * TicketConstants.LIST_PAGE_SIZE;
            List<TicketRepository.TicketListRow> rows = tickets.listVisibleOpenerTickets(
                    guildId, openerId, TicketConstants.LIST_PAGE_SIZE, offset);
            List<TicketListEntry> entries = rows.stream()
                    .map(listRow -> {
                        TicketRecord row = listRow.ticket();
                        boolean channelVisible = (row.isActive() || row.status() == TicketStatus.CLOSING)
                                && row.channelId() != null && gateway.hasTextChannel(row.channelId());
                        String transcriptUrl = row.status() == TicketStatus.CLOSED && listRow.hasTranscript()
                                ? TranscriptUrls.canonicalUrl(publicUrl, guildId, row.ticketNumber())
                                : null;
                        return new TicketListEntry(
                                row.ticketNumber(),
                                row.status(),
                                row.channelId(),
                                channelVisible,
                                row.createdAt(),
                                row.closedAt(),
                                transcriptUrl);
                    })
                    .toList();
            return new ListOutcome.Listed(entries, page, totalPages, totalCount);
        }, ListOutcome.StorageUnavailable::new);
    }

    public CloseButtonCheck prepareCloseButton(String guildId, String channelId, TicketCloseActor actor) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(actor, "actor");

        if (!configuredGuilds.contains(guildId)) {
            return new CloseButtonCheck.NotConfigured();
        }
        return runBounded(readTransactions, () -> {
            var configOpt = tickets.findActiveConfiguration(guildId);
            if (configOpt.isEmpty()) {
                return new CloseButtonCheck.NotConfigured();
            }
            var ticketOpt = tickets.findByGuildAndChannel(guildId, channelId);
            if (ticketOpt.isEmpty()) {
                return new CloseButtonCheck.NotATicket();
            }
            var ticket = ticketOpt.get();
            if (!isEligibleCloser(ticket, configOpt.get(), actor)) {
                return new CloseButtonCheck.Forbidden();
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            return switch (ticket.status()) {
                case PENDING, OPEN -> new CloseButtonCheck.ShowModal(guildId, channelId, ticket.ticketNumber());
                case CLOSING -> {
                    if (ticket.inFlightUntil() != null && ticket.inFlightUntil().isAfter(now)) {
                        yield new CloseButtonCheck.InProgress();
                    }
                    yield (!ticket.closeTranscriptRetained() && ticket.closerId() == null)
                            ? new CloseButtonCheck.ShowModal(guildId, channelId, ticket.ticketNumber())
                            : new CloseButtonCheck.ResumeCleanup();
                }
                case CLOSED -> new CloseButtonCheck.AlreadyClosed();
                case CREATING -> new CloseButtonCheck.NotATicket();
            };
        }, CloseButtonCheck.StorageUnavailable::new);
    }

    public CloseOutcome closeTicket(String guildId, String channelId, @Nullable String rawReason,
                                    TicketCloseActor actor, TicketCloseGateway closeGateway,
                                    TranscriptCaptureGateway captureGateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(closeGateway, "closeGateway");
        Objects.requireNonNull(captureGateway, "captureGateway");

        String normalizedReason;
        try {
            normalizedReason = normalizeCloseReason(rawReason);
        } catch (IllegalArgumentException invalid) {
            return new CloseOutcome.InvalidReason(invalid.getMessage());
        }

        if (!configuredGuilds.contains(guildId)) {
            return new CloseOutcome.NotConfigured();
        }

        CloseLeaseStep acquired;
        ReentrantLock lock = lockForChannel(channelId);
        lock.lock();
        try {
            acquired = runBounded(writeTransactions,
                    () -> acquireManualCloseLease(guildId, channelId, normalizedReason, actor),
                    () -> new CloseLeaseStep.Rejected(new CloseOutcome.StorageUnavailable()));
        } finally {
            lock.unlock();
        }
        if (acquired instanceof CloseLeaseStep.Rejected(var outcome)) {
            return outcome;
        }
        var lease = (CloseLeaseStep.Acquired) acquired;
        return executeClose(lease.ticket(), lease.configuration(), lease.leaseUntil(), closeGateway, captureGateway);
    }

    public CloseOutcome closeUnansweredTicket(UUID ticketId,
                                              TicketCloseGateway closeGateway,
                                              TranscriptCaptureGateway captureGateway) {
        return closeUnansweredTicket(ticketId, TicketConstants.AUTO_CLOSE_REASON, closeGateway, captureGateway);
    }

    public CloseOutcome closeUnansweredTicket(UUID ticketId, @Nullable String rawReason,
                                              TicketCloseGateway closeGateway,
                                              TranscriptCaptureGateway captureGateway) {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(closeGateway, "closeGateway");
        Objects.requireNonNull(captureGateway, "captureGateway");

        String normalizedReason;
        try {
            normalizedReason = normalizeCloseReason(rawReason);
        } catch (IllegalArgumentException invalid) {
            return new CloseOutcome.InvalidReason(invalid.getMessage());
        }

        CloseLeaseStep acquired = acquireSystemCloseUnderChannelLock(ticketId, normalizedReason);
        if (acquired instanceof CloseLeaseStep.Rejected(var outcome)) {
            return outcome;
        }
        var lease = (CloseLeaseStep.Acquired) acquired;
        return executeClose(lease.ticket(), lease.configuration(), lease.leaseUntil(), closeGateway, captureGateway);
    }

    public CloseOutcome resumeClosingTicket(UUID ticketId, TicketCloseGateway closeGateway,
                                            TranscriptCaptureGateway captureGateway) {
        Objects.requireNonNull(ticketId, "ticketId");
        Objects.requireNonNull(closeGateway, "closeGateway");
        Objects.requireNonNull(captureGateway, "captureGateway");

        CloseLeaseStep acquired = runBounded(writeTransactions,
                () -> acquireResumeCloseLease(ticketId),
                () -> new CloseLeaseStep.Rejected(new CloseOutcome.StorageUnavailable()));
        if (acquired instanceof CloseLeaseStep.Rejected(var outcome)) {
            return outcome;
        }
        var lease = (CloseLeaseStep.Acquired) acquired;
        return executeClose(lease.ticket(), lease.configuration(), lease.leaseUntil(), closeGateway, captureGateway);
    }

    public List<TicketRecord> findResumableClosingTickets(int limit) {
        return findResumableClosingTickets(null, null, limit);
    }

    public List<TicketRecord> findResumableClosingTickets(@Nullable List<String> availableGuildIds, int limit) {
        return findResumableClosingTickets(availableGuildIds, null, limit);
    }

    public List<TicketRecord> findResumableClosingTickets(@Nullable List<String> availableGuildIds,
                                                          @Nullable List<UUID> excludedTicketIds, int limit) {
        int capped = Math.max(1, Math.min(limit, TicketConstants.MAX_CLOSE_SWEEP_BATCH_SIZE));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return runBounded(readTransactions,
                () -> tickets.findResumableClosingTickets(now, availableGuildIds, excludedTicketIds, capped),
                List::of);
    }

    public List<TicketRecord> findDuePendingTickets(int limit) {
        return findDuePendingTickets(null, null, limit);
    }

    public List<TicketRecord> findDuePendingTickets(@Nullable List<String> availableGuildIds,
                                                    @Nullable List<UUID> excludedTicketIds, int limit) {
        int capped = Math.max(1, Math.min(limit, TicketConstants.MAX_CLOSE_SWEEP_BATCH_SIZE));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return runBounded(readTransactions,
                () -> tickets.findDuePendingTickets(now, availableGuildIds, excludedTicketIds, capped),
                List::of);
    }

    public ClaimOutcome claimTicket(String guildId, String channelId, TicketStaffActor actor,
                                    TicketStaffGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(gateway, "gateway");

        if (!configuredGuilds.contains(guildId)) {
            return new ClaimOutcome.NotConfigured();
        }

        ClaimStep step = runBounded(writeTransactions, () -> {
            var configOpt = tickets.findActiveConfiguration(guildId);
            if (configOpt.isEmpty()) {
                return new ClaimStep.Rejected(new ClaimOutcome.NotConfigured());
            }
            if (!actor.isTicketStaff(configOpt.get().supportRoleId())) {
                return new ClaimStep.Rejected(new ClaimOutcome.Forbidden());
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            var won = tickets.claimTicketIfUnclaimed(guildId, channelId, actor.userId(), now);
            if (won.isPresent()) {
                return new ClaimStep.Won(won.get());
            }
            var existingOpt = tickets.findByGuildAndChannel(guildId, channelId);
            if (existingOpt.isEmpty()) {
                return new ClaimStep.Rejected(new ClaimOutcome.NotATicket());
            }
            var existing = existingOpt.get();
            if (!existing.isActive()) {
                return new ClaimStep.Rejected(new ClaimOutcome.TicketInactive());
            }
            if (existing.claimerId() != null) {
                return new ClaimStep.AlreadyClaimed(existing.claimerId(), existing.claimedAt());
            }
            return new ClaimStep.Rejected(new ClaimOutcome.StorageUnavailable());
        }, () -> new ClaimStep.Rejected(new ClaimOutcome.StorageUnavailable()));

        return switch (step) {
            case ClaimStep.Won(var ticket) -> {
                boolean buttonRemoved = removeClaimButtonBestEffort(guildId, channelId, gateway);
                boolean noticePosted = postClaimNoticeBestEffort(guildId, channelId, actor.userId(), gateway);
                yield new ClaimOutcome.Claimed(ticket, buttonRemoved, noticePosted);
            }
            case ClaimStep.AlreadyClaimed(var existingClaimerId, var claimedAt) -> {
                removeClaimButtonBestEffort(guildId, channelId, gateway);
                yield new ClaimOutcome.AlreadyClaimed(existingClaimerId, claimedAt);
            }
            case ClaimStep.Rejected(var outcome) -> outcome;
        };
    }

    public ParticipantOutcome addMembers(String guildId, @Nullable String channelId, boolean foreignChannel,
                                           String rawMembers, TicketStaffActor actor, TicketStaffGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(gateway, "gateway");

        var authorized = authorizeParticipantChange(guildId, channelId, foreignChannel, actor);
        if (authorized instanceof ParticipantLookup.Rejected(var outcome)) {
            return outcome;
        }
        var ticket = ((ParticipantLookup.Found) authorized).ticket();
        String ticketChannelId = Objects.requireNonNull(ticket.channelId(), "channelId");

        var parsed = parseMembers(rawMembers);
        if (parsed instanceof MemberParseStep.Rejected(var outcome)) {
            return outcome;
        }
        var userIds = ((MemberParseStep.Valid) parsed).userIds();

        if (userIds.contains(ticket.openerId())) {
            return new ParticipantOutcome.InvalidTargets("The ticket opener already has access to this ticket.");
        }
        String botId = gateway.botUserId();
        if (botId != null && userIds.contains(botId)) {
            return new ParticipantOutcome.InvalidTargets("Bots cannot be added to a ticket.");
        }

        TicketStaffGateway.MemberResolution resolution;
        try {
            resolution = gateway.resolveAddTargets(userIds);
        } catch (RuntimeException failure) {
            log.warn("Failed resolving Discord members for ticket add guildId={} channelId={}",
                    guildId, ticketChannelId, failure);
            return new ParticipantOutcome.DiscordUnavailable();
        }
        switch (resolution) {
            case TicketStaffGateway.MemberResolution.AllValid _ -> {}
            case TicketStaffGateway.MemberResolution.InvalidTargets(var missing, var bots) -> {
                List<String> parts = new ArrayList<>();
                if (!missing.isEmpty()) {
                    parts.add("Not in this guild: " + formatMentions(missing));
                }
                if (!bots.isEmpty()) {
                    parts.add("Bots cannot be added: " + formatMentions(bots));
                }
                return new ParticipantOutcome.InvalidTargets(
                        truncateMessage(String.join(". ", parts) + ".", TicketConstants.MAX_REPLY_LENGTH));
            }
            case TicketStaffGateway.MemberResolution.DiscordUnavailable _ -> {
                return new ParticipantOutcome.DiscordUnavailable();
            }
        }

        ReentrantLock lock = lockForChannel(ticketChannelId);
        lock.lock();
        try {
            var activeCheck = verifyTicketStillActiveForParticipantChange(ticket.id());
            if (activeCheck.isPresent()) {
                return activeCheck.get();
            }
            TicketStaffGateway.PermissionUpdateResult updated;
            try {
                updated = gateway.addParticipantOverrides(ticketChannelId, userIds);
            } catch (RuntimeException failure) {
                log.warn("Failed applying Discord member overrides guildId={} channelId={}",
                        guildId, ticketChannelId, failure);
                return new ParticipantOutcome.DiscordUnavailable();
            }
            var failureOutcome = mapPermissionFailure(updated);
            if (failureOutcome != null) {
                var confirmed = confirmedUserIds(updated);
                if (!confirmed.isEmpty()) {
                    Instant addedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    persistConfirmedBestEffort(ticket.id(), confirmed,
                            () -> persistParticipantsIfActive(ticket.id(), confirmed, actor.userId(), addedAt, true));
                }
                return failureOutcome;
            }

            Instant addedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            return runBounded(writeTransactions, () -> {
                if (!persistParticipantsIfActive(ticket.id(), userIds, actor.userId(), addedAt, true)) {
                    return new ParticipantOutcome.TicketInactive();
                }
                return new ParticipantOutcome.Updated(ticketChannelId, userIds);
            }, () -> new ParticipantOutcome.StorageUnavailable(true));
        } finally {
            lock.unlock();
        }
    }

    public ParticipantOutcome removeMembers(String guildId, @Nullable String channelId, boolean foreignChannel,
                                              String rawMembers, TicketStaffActor actor, TicketStaffGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(gateway, "gateway");

        var authorized = authorizeParticipantChange(guildId, channelId, foreignChannel, actor);
        if (authorized instanceof ParticipantLookup.Rejected(var outcome)) {
            return outcome;
        }
        var ticket = ((ParticipantLookup.Found) authorized).ticket();
        String ticketChannelId = Objects.requireNonNull(ticket.channelId(), "channelId");

        var parsed = parseMembers(rawMembers);
        if (parsed instanceof MemberParseStep.Rejected(var outcome)) {
            return outcome;
        }
        var userIds = ((MemberParseStep.Valid) parsed).userIds();

        if (userIds.contains(ticket.openerId())) {
            return new ParticipantOutcome.InvalidTargets("The ticket opener cannot be removed from this ticket.");
        }
        String botId = gateway.botUserId();
        if (botId != null && userIds.contains(botId)) {
            return new ParticipantOutcome.InvalidTargets("The bot cannot be removed from this ticket.");
        }

        ReentrantLock lock = lockForChannel(ticketChannelId);
        lock.lock();
        try {
            var activeCheck = verifyTicketStillActiveForParticipantChange(ticket.id());
            if (activeCheck.isPresent()) {
                return activeCheck.get();
            }
            TicketStaffGateway.RemoveTargetCheck targetCheck;
            try {
                targetCheck = gateway.checkRemoveTargets(ticketChannelId, userIds);
            } catch (RuntimeException failure) {
                log.warn("Failed checking remove targets for ticket guildId={} channelId={}",
                        guildId, ticketChannelId, failure);
                return new ParticipantOutcome.DiscordUnavailable();
            }
            switch (targetCheck) {
                case TicketStaffGateway.RemoveTargetCheck.Valid _ -> {}
                case TicketStaffGateway.RemoveTargetCheck.ProtectedRoles _ -> {
                    return new ParticipantOutcome.InvalidTargets("Role IDs cannot be removed with this command.");
                }
                case TicketStaffGateway.RemoveTargetCheck.ChannelMissing _ -> {
                    return new ParticipantOutcome.DiscordFailure("The ticket channel is no longer available on Discord.");
                }
            }

            TicketStaffGateway.PermissionUpdateResult updated;
            try {
                updated = gateway.removeParticipantOverrides(ticketChannelId, userIds);
            } catch (RuntimeException failure) {
                log.warn("Failed removing Discord member overrides guildId={} channelId={}",
                        guildId, ticketChannelId, failure);
                return new ParticipantOutcome.DiscordUnavailable();
            }
            var failureOutcome = mapPermissionFailure(updated);
            if (failureOutcome != null) {
                var confirmed = confirmedUserIds(updated);
                if (!confirmed.isEmpty()) {
                    persistConfirmedBestEffort(ticket.id(), confirmed,
                            () -> persistParticipantsIfActive(ticket.id(), confirmed, actor.userId(), null, false));
                }
                return failureOutcome;
            }

            return runBounded(writeTransactions, () -> {
                if (!persistParticipantsIfActive(ticket.id(), userIds, actor.userId(), null, false)) {
                    return new ParticipantOutcome.TicketInactive();
                }
                return new ParticipantOutcome.Updated(ticketChannelId, userIds);
            }, () -> new ParticipantOutcome.StorageUnavailable(true));
        } finally {
            lock.unlock();
        }
    }

    private ParticipantLookup authorizeParticipantChange(String guildId, @Nullable String channelId,
                                                         boolean foreignChannel, TicketStaffActor actor) {
        if (!configuredGuilds.contains(guildId)) {
            return new ParticipantLookup.Rejected(new ParticipantOutcome.NotConfigured());
        }
        return runBounded(readTransactions, () -> {
            var configOpt = tickets.findActiveConfiguration(guildId);
            if (configOpt.isEmpty()) {
                return new ParticipantLookup.Rejected(new ParticipantOutcome.NotConfigured());
            }
            if (!actor.isTicketStaff(configOpt.get().supportRoleId())) {
                return new ParticipantLookup.Rejected(new ParticipantOutcome.Forbidden());
            }
            if (foreignChannel || channelId == null) {
                return new ParticipantLookup.Rejected(new ParticipantOutcome.NotATicket());
            }
            var ticketOpt = tickets.findByGuildAndChannel(guildId, channelId);
            if (ticketOpt.isEmpty()) {
                return new ParticipantLookup.Rejected(new ParticipantOutcome.NotATicket());
            }
            var ticket = ticketOpt.get();
            if (!ticket.isActive()) {
                return new ParticipantLookup.Rejected(new ParticipantOutcome.TicketInactive());
            }
            return new ParticipantLookup.Found(ticket);
        }, () -> new ParticipantLookup.Rejected(new ParticipantOutcome.StorageUnavailable(false)));
    }

    private java.util.Optional<ParticipantOutcome> verifyTicketStillActiveForParticipantChange(UUID ticketId) {
        return runBounded(readTransactions, () -> {
            var currentOpt = tickets.findById(ticketId);
            if (currentOpt.isEmpty() || !currentOpt.get().isActive()) {
                return java.util.Optional.<ParticipantOutcome>of(new ParticipantOutcome.TicketInactive());
            }
            return java.util.Optional.<ParticipantOutcome>empty();
        }, () -> java.util.Optional.of(new ParticipantOutcome.StorageUnavailable(false)));
    }

    private boolean persistParticipantsIfActive(UUID ticketId, List<String> userIds,
                                                String addedById, @Nullable Instant addedAt, boolean adding) {
        var lockedOpt = tickets.findByIdForUpdate(ticketId);
        if (lockedOpt.isEmpty() || !lockedOpt.get().isActive()) {
            return false;
        }
        if (adding) {
            tickets.addParticipants(ticketId, userIds, addedById, Objects.requireNonNull(addedAt));
        } else {
            tickets.removeParticipants(ticketId, userIds);
        }
        return true;
    }

    private ReentrantLock lockForChannel(String channelId) {
        return channelMutationLocks[Math.floorMod(channelId.hashCode(), CHANNEL_LOCK_STRIPES)];
    }

    private static MemberParseStep parseMembers(@Nullable String rawMembers) {
        return switch (TicketMemberParser.parse(rawMembers)) {
            case TicketMemberParser.ParseResult.Valid(var ids) -> ids.size() > TicketConstants.MAX_PARTICIPANT_BATCH_SIZE
                    ? new MemberParseStep.Rejected(new ParticipantOutcome.InvalidTargets(
                            "You can update at most " + TicketConstants.MAX_PARTICIPANT_BATCH_SIZE
                                    + " members at a time."))
                    : new MemberParseStep.Valid(ids);
            case TicketMemberParser.ParseResult.Empty _ -> new MemberParseStep.Rejected(
                    new ParticipantOutcome.InvalidTargets(
                            "Provide at least one user mention or 17-20 digit Discord user ID."));
            case TicketMemberParser.ParseResult.Invalid(var invalid) -> new MemberParseStep.Rejected(
                    new ParticipantOutcome.InvalidTargets(truncateMessage(
                            "Unrecognized member values: " + String.join(", ", invalid)
                                    + ". Use user mentions or 17-20 digit Discord user IDs.",
                            TicketConstants.MAX_REPLY_LENGTH)));
        };
    }

    private static String truncateMessage(String message, int maxLength) {
        if (message.length() <= maxLength) {
            return message;
        }
        return message.substring(0, maxLength - 3) + "...";
    }

    private static List<String> confirmedUserIds(TicketStaffGateway.PermissionUpdateResult result) {
        return switch (result) {
            case TicketStaffGateway.PermissionUpdateResult.Updated _ -> List.of();
            case TicketStaffGateway.PermissionUpdateResult.ChannelMissing(var confirmed) -> confirmed;
            case TicketStaffGateway.PermissionUpdateResult.MissingPermissions(var confirmed) -> confirmed;
            case TicketStaffGateway.PermissionUpdateResult.Unavailable(var confirmed) -> confirmed;
        };
    }

    private void persistConfirmedBestEffort(UUID ticketId, List<String> confirmedUserIds, Runnable writeAction) {
        try {
            writeTransactions.executeWithoutResult(_ -> writeAction.run());
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed persisting confirmed participant updates ticketId={} count={}",
                    ticketId, confirmedUserIds.size(), failure);
        }
    }

    private static @Nullable ParticipantOutcome mapPermissionFailure(
            TicketStaffGateway.PermissionUpdateResult result) {
        return switch (result) {
            case TicketStaffGateway.PermissionUpdateResult.Updated _ -> null;
            case TicketStaffGateway.PermissionUpdateResult.ChannelMissing _ ->
                    new ParticipantOutcome.DiscordFailure("The ticket channel is no longer available on Discord.");
            case TicketStaffGateway.PermissionUpdateResult.MissingPermissions _ ->
                    new ParticipantOutcome.DiscordFailure(
                            "The bot lacks Discord permissions to update ticket channel overrides.");
            case TicketStaffGateway.PermissionUpdateResult.Unavailable _ ->
                    new ParticipantOutcome.DiscordUnavailable();
        };
    }

    private static boolean removeClaimButtonBestEffort(String guildId, String channelId, TicketStaffGateway gateway) {
        try {
            return gateway.removeClaimButton();
        } catch (RuntimeException failure) {
            log.warn("Failed removing claim button guildId={} channelId={}", guildId, channelId, failure);
            return false;
        }
    }

    private static boolean postClaimNoticeBestEffort(String guildId, String channelId, String claimerId,
                                                     TicketStaffGateway gateway) {
        try {
            gateway.postClaimNotice(channelId, claimerId);
            return true;
        } catch (RuntimeException failure) {
            log.warn("Failed posting ticket claim notice guildId={} channelId={}", guildId, channelId, failure);
            return false;
        }
    }

    private static String formatMentions(List<String> userIds) {
        return userIds.stream().map(id -> "<@" + id + ">").collect(Collectors.joining(", "));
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
                    existing.createdAt(), existing.firstReplyDeadlineAt(), existing.openedAt(), existing.closedAt(),
                    existing.claimerId(), existing.claimedAt(),
                    existing.closerId(), existing.closeReason(), existing.closePriorStatus(),
                    existing.closeCutoffAt(), existing.closeTranscriptRetained(), existing.closeAttachmentsAttempted(),
                    existing.closeLogAttempted(), existing.closeDmAttempted(), existing.closeChannelDeletedAt(),
                    existing.autoClosePaused());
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

    private boolean isEligibleCloser(TicketRecord ticket, TicketConfiguration config, TicketCloseActor actor) {
        if (!actor.canViewChannel()) {
            return false;
        }
        if (ticket.openerId().equals(actor.userId())) {
            return true;
        }
        if (actor.isTicketStaff(config.supportRoleId())) {
            return true;
        }
        return tickets.isParticipant(ticket.id(), actor.userId());
    }

    private static @Nullable String normalizeCloseReason(@Nullable String rawReason) {
        if (rawReason == null) {
            return null;
        }
        String trimmed = rawReason.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > TicketConstants.MAX_CLOSE_REASON_LENGTH) {
            throw new IllegalArgumentException(
                    "Close reason must be at most " + TicketConstants.MAX_CLOSE_REASON_LENGTH + " characters.");
        }
        return trimmed;
    }

    private CloseLeaseStep acquireManualCloseLease(String guildId, String channelId,
                                                   @Nullable String normalizedReason, TicketCloseActor actor) {
        // Lock guild_claim/ticket_configuration FOR SHARE before locking ticket to match GuildEnrollments#leave order.
        var configOpt = tickets.findActiveConfigurationForShare(guildId);
        if (configOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotConfigured());
        }
        var config = configOpt.get();
        var ticketOpt = tickets.findByGuildAndChannelForUpdate(guildId, channelId);
        if (ticketOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        }
        var ticket = ticketOpt.get();
        if (!isEligibleCloser(ticket, config, actor)) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.Forbidden());
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plus(TicketConstants.CLOSE_LEASE);
        return switch (ticket.status()) {
            case PENDING, OPEN -> startNewCloseLease(ticket, config, now, leaseUntil, actor.userId(), normalizedReason);
            case CLOSING -> (!ticket.closeTranscriptRetained() && ticket.closerId() == null)
                    ? takeOverExpiredAutoCloseForManual(
                            ticket, config, now, leaseUntil, actor.userId(), normalizedReason)
                    : renewClosingLeaseIfExpired(ticket, config, now, leaseUntil);
            case CLOSED -> new CloseLeaseStep.Rejected(new CloseOutcome.AlreadyClosed());
            case CREATING -> new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        };
    }

    private CloseLeaseStep acquireSystemCloseUnderChannelLock(UUID ticketId, @Nullable String normalizedReason) {
        var channelLookup = runBounded(readTransactions,
                () -> tickets.findChannelIdById(ticketId)
                        .<ChannelIdLookup>map(ChannelIdLookup.Found::new)
                        .orElseGet(ChannelIdLookup.Missing::new),
                ChannelIdLookup.StorageFailure::new);
        return switch (channelLookup) {
            case ChannelIdLookup.StorageFailure _ ->
                    new CloseLeaseStep.Rejected(new CloseOutcome.StorageUnavailable());
            case ChannelIdLookup.Missing _ -> runBounded(writeTransactions,
                    () -> acquireSystemCloseLease(ticketId, normalizedReason),
                    () -> new CloseLeaseStep.Rejected(new CloseOutcome.StorageUnavailable()));
            case ChannelIdLookup.Found(var channelId) -> {
                ReentrantLock lock = lockForChannel(channelId);
                lock.lock();
                try {
                    yield runBounded(writeTransactions,
                            () -> acquireSystemCloseLease(ticketId, normalizedReason),
                            () -> new CloseLeaseStep.Rejected(new CloseOutcome.StorageUnavailable()));
                } finally {
                    lock.unlock();
                }
            }
        };
    }

    private CloseLeaseStep acquireSystemCloseLease(UUID ticketId, @Nullable String normalizedReason) {
        var guildIdOpt = tickets.findGuildIdById(ticketId);
        if (guildIdOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        }
        String guildId = guildIdOpt.get();
        if (!configuredGuilds.contains(guildId)) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotConfigured());
        }
        var configOpt = tickets.findActiveConfigurationForShare(guildId);
        if (configOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotConfigured());
        }
        var ticketOpt = tickets.findByIdForUpdate(ticketId);
        if (ticketOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        }
        var ticket = ticketOpt.get();
        var config = configOpt.get();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant leaseUntil = now.plus(TicketConstants.CLOSE_LEASE);
        return switch (ticket.status()) {
            case PENDING -> {
                if (ticket.autoClosePaused()
                        || ticket.firstReplyDeadlineAt() == null
                        || ticket.firstReplyDeadlineAt().isAfter(now)) {
                    yield new CloseLeaseStep.Rejected(new CloseOutcome.DeadlineNotDue());
                }
                yield startNewCloseLease(ticket, config, now, leaseUntil, null, normalizedReason);
            }
            case OPEN -> new CloseLeaseStep.Rejected(new CloseOutcome.TicketNotPending());
            case CLOSING -> {
                if (ticket.closerId() != null) {
                    yield new CloseLeaseStep.Rejected(new CloseOutcome.InProgress());
                }
                yield renewClosingLeaseIfExpired(ticket, config, now, leaseUntil);
            }
            case CLOSED -> new CloseLeaseStep.Rejected(new CloseOutcome.AlreadyClosed());
            case CREATING -> new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        };
    }

    private CloseLeaseStep acquireResumeCloseLease(UUID ticketId) {
        var guildIdOpt = tickets.findGuildIdById(ticketId);
        if (guildIdOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        }
        String guildId = guildIdOpt.get();
        if (!configuredGuilds.contains(guildId)) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotConfigured());
        }
        var configOpt = tickets.findActiveConfigurationForShare(guildId);
        if (configOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotConfigured());
        }
        var ticketOpt = tickets.findByIdForUpdate(ticketId);
        if (ticketOpt.isEmpty()) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        }
        var ticket = ticketOpt.get();
        return switch (ticket.status()) {
            case CLOSING -> {
                Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                yield renewClosingLeaseIfExpired(ticket, configOpt.get(), now, now.plus(TicketConstants.CLOSE_LEASE));
            }
            case CLOSED -> new CloseLeaseStep.Rejected(new CloseOutcome.AlreadyClosed());
            case CREATING, PENDING, OPEN -> new CloseLeaseStep.Rejected(new CloseOutcome.NotATicket());
        };
    }

    private CloseLeaseStep startNewCloseLease(TicketRecord ticket, TicketConfiguration config,
                                              Instant now, Instant leaseUntil,
                                              @Nullable String closerId, @Nullable String normalizedReason) {
        var request = new TicketRepository.CloseStartRequest(
                ticket.id(), ticket.status(), leaseUntil, now, closerId, normalizedReason, now);
        return tickets.startClosing(request)
                .<CloseLeaseStep>map(started -> new CloseLeaseStep.Acquired(started, config, leaseUntil))
                .orElseGet(() -> new CloseLeaseStep.Rejected(new CloseOutcome.InProgress()));
    }

    private CloseLeaseStep takeOverExpiredAutoCloseForManual(TicketRecord ticket, TicketConfiguration config,
                                                             Instant now, Instant leaseUntil,
                                                             String closerId, @Nullable String normalizedReason) {
        if (ticket.inFlightUntil() != null && ticket.inFlightUntil().isAfter(now)) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.InProgress());
        }
        return tickets.takeOverExpiredPreRetentionAutoClose(ticket.id(), now, leaseUntil, closerId, normalizedReason)
                .<CloseLeaseStep>map(takenOver -> new CloseLeaseStep.Acquired(takenOver, config, leaseUntil))
                .orElseGet(() -> new CloseLeaseStep.Rejected(new CloseOutcome.InProgress()));
    }

    private CloseLeaseStep renewClosingLeaseIfExpired(TicketRecord ticket, TicketConfiguration config,
                                                      Instant now, Instant leaseUntil) {
        if (ticket.inFlightUntil() != null && ticket.inFlightUntil().isAfter(now)) {
            return new CloseLeaseStep.Rejected(new CloseOutcome.InProgress());
        }
        return tickets.renewCloseLease(ticket.id(), now, leaseUntil)
                .<CloseLeaseStep>map(renewed -> new CloseLeaseStep.Acquired(renewed, config, leaseUntil))
                .orElseGet(() -> new CloseLeaseStep.Rejected(new CloseOutcome.InProgress()));
    }

    private CloseOutcome executeClose(TicketRecord ticket, TicketConfiguration config, Instant initialLeaseUntil,
                                      TicketCloseGateway closeGateway, TranscriptCaptureGateway captureGateway) {
        TicketRecord current = ticket;
        Instant leaseUntil = initialLeaseUntil;
        TranscriptCaptureGateway.CaptureOutcome.@Nullable Captured captured = null;

        if (!current.closeTranscriptRetained()) {
            var capturePhase = captureAndRetainTranscript(current, config, leaseUntil, closeGateway, captureGateway);
            if (capturePhase instanceof CapturePhaseStep.Finished(var outcome)) {
                return outcome;
            }
            var retained = (CapturePhaseStep.Retained) capturePhase;
            current = retained.ticket();
            leaseUntil = retained.leaseUntil();
            captured = retained.captured();
        }

        if (!current.closeAttachmentsAttempted()) {
            var attachmentPhase = archiveAttachmentsBeforeDeletion(current, leaseUntil, captured, captureGateway);
            if (attachmentPhase instanceof ClosePhaseStep.Failed(var outcome)) {
                return outcome;
            }
            leaseUntil = ((ClosePhaseStep.Completed) attachmentPhase).leaseUntil();
        }

        TicketRecord activeTicket = current;
        String transcriptUrl = TranscriptUrls.canonicalUrl(
                resolvePublicUrlBestEffort(), activeTicket.guildId(), activeTicket.ticketNumber());

        if (!activeTicket.closeLogAttempted()) {
            var logStep = attemptCloseNotice(activeTicket, leaseUntil,
                    () -> sendCloseLogBestEffort(config.logChannelId(), activeTicket, transcriptUrl, false, closeGateway),
                    tickets::claimCloseLogAttempt);
            if (logStep instanceof ClosePhaseStep.Failed(var outcome)) {
                return outcome;
            }
            leaseUntil = ((ClosePhaseStep.Completed) logStep).leaseUntil();
        }

        if (!activeTicket.closeDmAttempted()) {
            var dmStep = attemptCloseNotice(activeTicket, leaseUntil,
                    () -> sendOpenerDmBestEffort(activeTicket, transcriptUrl, false, closeGateway),
                    tickets::claimCloseDmAttempt);
            if (dmStep instanceof ClosePhaseStep.Failed(var outcome)) {
                return outcome;
            }
            leaseUntil = ((ClosePhaseStep.Completed) dmStep).leaseUntil();
        }

        return deleteAndFinalizeChannel(activeTicket, leaseUntil, closeGateway);
    }

    private ClosePhaseStep archiveAttachmentsBeforeDeletion(
            TicketRecord current,
            Instant initialLeaseUntil,
            TranscriptCaptureGateway.CaptureOutcome.@Nullable Captured captured,
            TranscriptCaptureGateway captureGateway) {
        if (!configuredGuilds.contains(current.guildId())) {
            return new ClosePhaseStep.Failed(new CloseOutcome.NotConfigured());
        }
        UUID ticketId = current.id();
        var leaseRef = new AtomicReference<>(initialLeaseUntil);
        var renewalStorageFailed = new AtomicBoolean(false);
        BooleanSupplier keepAlive = createCloseLeaseKeepAlive(
                ticketId, current.guildId(), leaseRef, renewalStorageFailed,
                TicketConstants.CLOSE_ATTACHMENT_LEASE_RENEW_THRESHOLD);

        TicketCloseAttachmentHook.ArchiveResult archiveResult = TicketCloseAttachmentHook.ArchiveResult.COMPLETED;
        try {
            archiveResult = attachmentHook.archiveBeforeDeletion(
                    current, captured, captureGateway, keepAlive, leaseRef::get);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Attachment archival persistence failed during close guildId={} ticketNumber={}",
                    current.guildId(), current.ticketNumber(), failure);
            clearCloseLeaseBestEffort(ticketId, leaseRef.get());
            return new ClosePhaseStep.Failed(new CloseOutcome.StorageUnavailable());
        } catch (RuntimeException failure) {
            log.warn("Attachment archival hook failed during close guildId={} ticketNumber={}",
                    current.guildId(), current.ticketNumber(), failure);
        }

        Instant heldLease = leaseRef.get();
        if (archiveResult == TicketCloseAttachmentHook.ArchiveResult.ABORTED) {
            if (renewalStorageFailed.get()) {
                clearCloseLeaseBestEffort(ticketId, heldLease);
                return new ClosePhaseStep.Failed(new CloseOutcome.StorageUnavailable());
            }
            if (!configuredGuilds.contains(current.guildId())) {
                return new ClosePhaseStep.Failed(new CloseOutcome.NotConfigured());
            }
            return new ClosePhaseStep.Failed(new CloseOutcome.InProgress());
        }

        if (!configuredGuilds.contains(current.guildId())) {
            return new ClosePhaseStep.Failed(new CloseOutcome.NotConfigured());
        }
        Instant nextLease = nextLeaseInstant(heldLease);
        LeaseUpdateStep marked = updateLeaseStep(ticketId,
                () -> tickets.markCloseAttachmentsAttempted(ticketId, heldLease, nextLease));
        if (marked == LeaseUpdateStep.LOST) {
            return new ClosePhaseStep.Failed(new CloseOutcome.InProgress());
        }
        if (marked == LeaseUpdateStep.STORAGE_ERROR) {
            clearCloseLeaseBestEffort(ticketId, heldLease);
            return new ClosePhaseStep.Failed(new CloseOutcome.StorageUnavailable());
        }
        return new ClosePhaseStep.Completed(nextLease);
    }

    private BooleanSupplier createCloseLeaseKeepAlive(UUID ticketId, String guildId,
                                                      AtomicReference<Instant> leaseRef,
                                                      AtomicBoolean renewalStorageFailed,
                                                      Duration renewThreshold) {
        return () -> {
            if (!configuredGuilds.contains(guildId)) {
                return false;
            }
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            Instant held = leaseRef.get();
            if (held.isAfter(now.plus(renewThreshold))) {
                return true;
            }
            var extended = extendHeldLease(ticketId, held);
            if (extended instanceof LeaseExtendStep.Extended(var renewed)) {
                leaseRef.set(renewed);
                return true;
            }
            if (extended instanceof LeaseExtendStep.StorageError) {
                renewalStorageFailed.set(true);
            }
            return false;
        };
    }

    private CapturePhaseStep captureAndRetainTranscript(TicketRecord current, TicketConfiguration config,
                                                        Instant leaseUntil, TicketCloseGateway closeGateway,
                                                        TranscriptCaptureGateway captureGateway) {
        UUID ticketId = current.id();
        String channelId = current.channelId();
        var leaseRef = new AtomicReference<>(leaseUntil);
        var renewalStorageFailed = new AtomicBoolean(false);
        BooleanSupplier keepAlive = createCloseLeaseKeepAlive(
                ticketId, current.guildId(), leaseRef, renewalStorageFailed,
                TicketConstants.CLOSE_LEASE_RENEW_THRESHOLD);

        TranscriptCaptureGateway.CaptureOutcome captureOutcome;
        if (channelId == null) {
            captureOutcome = new TranscriptCaptureGateway.CaptureOutcome.ChannelMissing();
        } else {
            try {
                captureOutcome = captureGateway.capture(
                        current.guildId(), channelId, current.ticketNumber(), current.closeCutoffAt(), keepAlive);
            } catch (RuntimeException failure) {
                log.warn("Unexpected error capturing transcript guildId={} ticketNumber={}",
                        current.guildId(), current.ticketNumber(), failure);
                captureOutcome = new TranscriptCaptureGateway.CaptureOutcome.Failed(
                        "Failed to capture ticket transcript from Discord.");
            }
        }

        Instant activeLease = leaseRef.get();
        return switch (captureOutcome) {
            case TranscriptCaptureGateway.CaptureOutcome.Aborted _ -> {
                if (renewalStorageFailed.get()) {
                    rollbackPreRetentionCloseBestEffort(ticketId, activeLease);
                    yield new CapturePhaseStep.Finished(new CloseOutcome.StorageUnavailable());
                }
                yield new CapturePhaseStep.Finished(new CloseOutcome.InProgress());
            }
            case TranscriptCaptureGateway.CaptureOutcome.Failed(var reason) -> {
                rollbackPreRetentionCloseBestEffort(ticketId, activeLease);
                yield new CapturePhaseStep.Finished(new CloseOutcome.CaptureFailed(reason));
            }
            case TranscriptCaptureGateway.CaptureOutcome.ChannelMissing _ -> {
                Instant deletedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
                var finalization = runBounded(writeTransactions,
                        () -> tickets.completePreCaptureChannelMissing(ticketId, activeLease, deletedAt)
                                .<CloseMutationStep>map(CloseMutationStep.Applied::new)
                                .orElseGet(CloseMutationStep.LeaseLost::new),
                        CloseMutationStep.StorageFailure::new);
                if (finalization instanceof CloseMutationStep.LeaseLost) {
                    yield new CapturePhaseStep.Finished(new CloseOutcome.InProgress());
                }
                if (!(finalization instanceof CloseMutationStep.Applied(var closedTicket))) {
                    rollbackPreRetentionCloseBestEffort(ticketId, activeLease);
                    yield new CapturePhaseStep.Finished(new CloseOutcome.StorageUnavailable());
                }
                if (configuredGuilds.contains(closedTicket.guildId())) {
                    sendCloseLogBestEffort(config.logChannelId(), closedTicket, null, true, closeGateway);
                    sendOpenerDmBestEffort(closedTicket, null, true, closeGateway);
                }
                yield new CapturePhaseStep.Finished(new CloseOutcome.Closed(closedTicket, false));
            }
            case TranscriptCaptureGateway.CaptureOutcome.Captured captured -> {
                var reconciled = reconcileOpenerReplyBeforeRetention(current, activeLease, captured);
                if (reconciled != null) {
                    yield reconciled;
                }
                var prepared = transcripts.prepareRetention(
                        current, captured, current.closerId(), current.closeReason(), current.closedAt());
                Instant renewedLease = nextLeaseInstant(activeLease);
                var retentionStep = runBounded(writeTransactions, () -> {
                    var markedOpt = tickets.markTranscriptRetainedIfLeaseHeld(ticketId, activeLease, renewedLease);
                    if (markedOpt.isEmpty()) {
                        return new CloseMutationStep.LeaseLost();
                    }
                    transcripts.persistPreparedInCurrentTransaction(current, captured, prepared);
                    return new CloseMutationStep.Applied(markedOpt.get());
                }, CloseMutationStep.StorageFailure::new);
                if (retentionStep instanceof CloseMutationStep.LeaseLost) {
                    yield new CapturePhaseStep.Finished(new CloseOutcome.InProgress());
                }
                if (!(retentionStep instanceof CloseMutationStep.Applied(var retained))) {
                    rollbackPreRetentionCloseBestEffort(ticketId, activeLease);
                    yield new CapturePhaseStep.Finished(new CloseOutcome.StorageUnavailable());
                }
                yield new CapturePhaseStep.Retained(retained, renewedLease, captured);
            }
        };
    }

    private ClosePhaseStep attemptCloseNotice(TicketRecord current, Instant currentLease,
                                              Runnable sendNotice, NoticeAttemptClaimer claimAttempt) {
        if (!configuredGuilds.contains(current.guildId())) {
            return new ClosePhaseStep.Failed(new CloseOutcome.NotConfigured());
        }
        Instant nextLease = nextLeaseInstant(currentLease);
        LeaseUpdateStep claimStep = updateLeaseStep(current.id(),
                () -> claimAttempt.claim(current.id(), currentLease, nextLease));
        if (claimStep == LeaseUpdateStep.LOST) {
            return new ClosePhaseStep.Failed(new CloseOutcome.InProgress());
        }
        if (claimStep == LeaseUpdateStep.STORAGE_ERROR) {
            clearCloseLeaseBestEffort(current.id(), currentLease);
            return new ClosePhaseStep.Failed(new CloseOutcome.StorageUnavailable());
        }
        sendNotice.run();
        return new ClosePhaseStep.Completed(nextLease);
    }

    private CloseOutcome deleteAndFinalizeChannel(TicketRecord current, Instant currentLease,
                                                  TicketCloseGateway closeGateway) {
        if (!configuredGuilds.contains(current.guildId())) {
            return new CloseOutcome.NotConfigured();
        }
        var leaseExtend = extendHeldLease(current.id(), currentLease);
        if (leaseExtend instanceof LeaseExtendStep.Lost) {
            return new CloseOutcome.InProgress();
        }
        if (!(leaseExtend instanceof LeaseExtendStep.Extended(var activeLease))) {
            clearCloseLeaseBestEffort(current.id(), currentLease);
            return new CloseOutcome.StorageUnavailable();
        }

        String channelId = current.channelId();
        TicketCloseGateway.ChannelDeleteResult deleteResult;
        if (channelId == null) {
            deleteResult = new TicketCloseGateway.ChannelDeleteResult.AlreadyAbsent();
        } else {
            try {
                deleteResult = closeGateway.deleteTicketChannel(channelId);
            } catch (RuntimeException failure) {
                log.warn("Unexpected error deleting ticket channel guildId={} channelId={}",
                        current.guildId(), channelId, failure);
                deleteResult = new TicketCloseGateway.ChannelDeleteResult.Unavailable();
            }
        }

        UUID ticketId = current.id();
        return switch (deleteResult) {
            case TicketCloseGateway.ChannelDeleteResult.Deleted _,
                 TicketCloseGateway.ChannelDeleteResult.AlreadyAbsent _ -> {
                Instant deletedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
                var completion = runBounded(writeTransactions, () -> {
                    var completedOpt = tickets.completeRetainedClose(ticketId, activeLease, deletedAt);
                    if (completedOpt.isPresent()) {
                        return new CloseMutationStep.Applied(completedOpt.get());
                    }
                    var existingOpt = tickets.findById(ticketId);
                    if (existingOpt.isPresent() && existingOpt.get().status() == TicketStatus.CLOSED) {
                        return new CloseMutationStep.Applied(existingOpt.get());
                    }
                    return new CloseMutationStep.LeaseLost();
                }, CloseMutationStep.StorageFailure::new);
                yield switch (completion) {
                    case CloseMutationStep.Applied(var closed) -> new CloseOutcome.Closed(closed, true);
                    case CloseMutationStep.LeaseLost _ -> new CloseOutcome.InProgress();
                    case CloseMutationStep.StorageFailure _ -> {
                        clearCloseLeaseBestEffort(ticketId, activeLease);
                        yield new CloseOutcome.StorageUnavailable();
                    }
                };
            }
            case TicketCloseGateway.ChannelDeleteResult.MissingPermissions _ -> {
                clearCloseLeaseBestEffort(ticketId, activeLease);
                yield new CloseOutcome.DeleteFailed(
                        "The transcript was saved, but the bot lacks Discord permissions to delete this channel. Grant Manage Channels and retry.");
            }
            case TicketCloseGateway.ChannelDeleteResult.Unavailable _ -> {
                clearCloseLeaseBestEffort(ticketId, activeLease);
                yield new CloseOutcome.DeleteFailed(
                        "The transcript was saved, but deleting the Discord channel failed. Retry closing or wait for automatic cleanup.");
            }
        };
    }

    private @Nullable CapturePhaseStep reconcileOpenerReplyBeforeRetention(
            TicketRecord current, Instant activeLease, TranscriptCaptureGateway.CaptureOutcome.Captured captured) {
        if (current.closerId() != null) {
            return null;
        }
        var existingOpenerReply = captured.findEarliestHumanReply(current.openerId(), current.closeCutoffAt());
        if (existingOpenerReply.isEmpty()) {
            return null;
        }
        Instant openedAt = existingOpenerReply.get().truncatedTo(ChronoUnit.MICROS);
        var reopened = runBounded(writeTransactions,
                () -> tickets.reopenPreRetentionAutoClose(current.id(), activeLease, openedAt)
                        .<CloseMutationStep>map(CloseMutationStep.Applied::new)
                        .orElseGet(CloseMutationStep.LeaseLost::new),
                CloseMutationStep.StorageFailure::new);
        return switch (reopened) {
            case CloseMutationStep.Applied _ -> new CapturePhaseStep.Finished(new CloseOutcome.TicketNotPending());
            case CloseMutationStep.LeaseLost _ -> new CapturePhaseStep.Finished(new CloseOutcome.InProgress());
            case CloseMutationStep.StorageFailure _ -> {
                rollbackPreRetentionCloseBestEffort(current.id(), activeLease);
                yield new CapturePhaseStep.Finished(new CloseOutcome.StorageUnavailable());
            }
        };
    }

    private Instant nextLeaseInstant(Instant expectedLease) {
        Instant renewed = clock.instant().truncatedTo(ChronoUnit.MICROS).plus(TicketConstants.CLOSE_LEASE);
        // Ensure renewed lease strictly differs when the clock has not advanced in deterministic tests,
        // while still keeping exact TIMESTAMPTZ microsecond equality.
        return renewed.equals(expectedLease) ? renewed.plus(1, ChronoUnit.MICROS) : renewed;
    }

    private LeaseExtendStep extendHeldLease(UUID ticketId, Instant expectedLease) {
        Instant finalRenewed = nextLeaseInstant(expectedLease);
        try {
            boolean extended = Boolean.TRUE.equals(writeTransactions.execute(
                    _ -> tickets.extendHeldCloseLease(ticketId, expectedLease, finalRenewed)));
            return extended ? new LeaseExtendStep.Extended(finalRenewed) : new LeaseExtendStep.Lost();
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed extending close lease ticketId={}", ticketId, failure);
            return new LeaseExtendStep.StorageError();
        }
    }

    private void sendCloseLogBestEffort(String logChannelId, TicketRecord ticket,
                                        @Nullable String transcriptUrl, boolean channelAlreadyDeleted,
                                        TicketCloseGateway closeGateway) {
        try {
            closeGateway.logTicketClosed(logChannelId, ticket, transcriptUrl, channelAlreadyDeleted);
        } catch (RuntimeException failure) {
            log.warn("Failed sending ticket close log guildId={} ticketNumber={} logChannelId={}",
                    ticket.guildId(), ticket.ticketNumber(), logChannelId, failure);
        }
    }

    private void sendOpenerDmBestEffort(TicketRecord ticket, @Nullable String transcriptUrl,
                                        boolean channelAlreadyDeleted, TicketCloseGateway closeGateway) {
        try {
            closeGateway.sendOpenerCloseDm(ticket, transcriptUrl, channelAlreadyDeleted);
        } catch (RuntimeException failure) {
            log.warn("Failed sending ticket close DM guildId={} ticketNumber={} openerId={}",
                    ticket.guildId(), ticket.ticketNumber(), ticket.openerId(), failure);
        }
    }

    private LeaseUpdateStep updateLeaseStep(UUID ticketId, Supplier<Boolean> action) {
        try {
            boolean updated = Boolean.TRUE.equals(writeTransactions.execute(_ -> action.get()));
            return updated ? LeaseUpdateStep.UPDATED : LeaseUpdateStep.LOST;
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed updating close progress ticketId={}", ticketId, failure);
            return LeaseUpdateStep.STORAGE_ERROR;
        }
    }

    private void rollbackPreRetentionCloseBestEffort(UUID ticketId, Instant expectedLease) {
        try {
            writeTransactions.executeWithoutResult(_ -> tickets.rollbackPreRetentionClose(ticketId, expectedLease));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed rolling back pre-retention ticket close {}", ticketId, failure);
        }
    }

    private void clearCloseLeaseBestEffort(UUID ticketId, Instant expectedLease) {
        try {
            writeTransactions.executeWithoutResult(_ -> tickets.clearCloseLease(ticketId, expectedLease));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed clearing in-flight close lease for ticket {}", ticketId, failure);
        }
    }

    private @Nullable String resolvePublicUrlBestEffort() {
        try {
            return installationConfiguration.read().publicUrl();
        } catch (RuntimeException failure) {
            log.warn("Failed reading installation publicUrl for transcript links", failure);
            return null;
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
            @org.jspecify.annotations.Nullable Instant closedAt,
            @org.jspecify.annotations.Nullable String transcriptUrl
    ) {}

    public sealed interface CloseButtonCheck {
        record ShowModal(String guildId, String channelId, int ticketNumber) implements CloseButtonCheck {}

        record ResumeCleanup() implements CloseButtonCheck {}

        record InProgress() implements CloseButtonCheck {}

        record AlreadyClosed() implements CloseButtonCheck {}

        record NotConfigured() implements CloseButtonCheck {}

        record Forbidden() implements CloseButtonCheck {}

        record NotATicket() implements CloseButtonCheck {}

        record StorageUnavailable() implements CloseButtonCheck {}
    }

    public sealed interface CloseOutcome {
        record Closed(TicketRecord ticket, boolean transcriptRetained) implements CloseOutcome {}

        record AlreadyClosed() implements CloseOutcome {}

        record InProgress() implements CloseOutcome {}

        record NotConfigured() implements CloseOutcome {}

        record Forbidden() implements CloseOutcome {}

        record NotATicket() implements CloseOutcome {}

        record TicketNotPending() implements CloseOutcome {}

        record DeadlineNotDue() implements CloseOutcome {}

        record InvalidReason(String message) implements CloseOutcome {}

        record CaptureFailed(String reason) implements CloseOutcome {}

        record DeleteFailed(String message) implements CloseOutcome {}

        record StorageUnavailable() implements CloseOutcome {}
    }

    public sealed interface ListOutcome {
        record Listed(List<TicketListEntry> entries, int page, int totalPages, int totalCount) implements ListOutcome {}

        record StorageUnavailable() implements ListOutcome {}
    }

    public sealed interface ClaimOutcome {
        record Claimed(TicketRecord ticket, boolean buttonRemoved, boolean noticePosted) implements ClaimOutcome {}

        record AlreadyClaimed(String claimerId, @Nullable Instant claimedAt) implements ClaimOutcome {}

        record NotConfigured() implements ClaimOutcome {}

        record Forbidden() implements ClaimOutcome {}

        record NotATicket() implements ClaimOutcome {}

        record TicketInactive() implements ClaimOutcome {}

        record StorageUnavailable() implements ClaimOutcome {}
    }

    public sealed interface ParticipantOutcome {
        record Updated(String channelId, List<String> userIds) implements ParticipantOutcome {}

        record NotConfigured() implements ParticipantOutcome {}

        record Forbidden() implements ParticipantOutcome {}

        record NotATicket() implements ParticipantOutcome {}

        record TicketInactive() implements ParticipantOutcome {}

        record InvalidTargets(String message) implements ParticipantOutcome {}

        record DiscordFailure(String message) implements ParticipantOutcome {}

        record DiscordUnavailable() implements ParticipantOutcome {}

        record StorageUnavailable(boolean discordUpdated) implements ParticipantOutcome {}
    }

    private sealed interface ClaimStep {
        record Won(TicketRecord ticket) implements ClaimStep {}

        record AlreadyClaimed(String claimerId, @Nullable Instant claimedAt) implements ClaimStep {}

        record Rejected(ClaimOutcome outcome) implements ClaimStep {}
    }

    private sealed interface ParticipantLookup {
        record Found(TicketRecord ticket) implements ParticipantLookup {}

        record Rejected(ParticipantOutcome outcome) implements ParticipantLookup {}
    }

    private sealed interface MemberParseStep {
        record Valid(List<String> userIds) implements MemberParseStep {}

        record Rejected(ParticipantOutcome outcome) implements MemberParseStep {}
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

    private sealed interface ChannelIdLookup {
        record Found(String channelId) implements ChannelIdLookup {}

        record Missing() implements ChannelIdLookup {}

        record StorageFailure() implements ChannelIdLookup {}
    }

    private sealed interface CloseLeaseStep {
        record Acquired(TicketRecord ticket, TicketConfiguration configuration,
                        Instant leaseUntil) implements CloseLeaseStep {}

        record Rejected(CloseOutcome outcome) implements CloseLeaseStep {}
    }

    private sealed interface CloseMutationStep {
        record Applied(TicketRecord ticket) implements CloseMutationStep {}

        record LeaseLost() implements CloseMutationStep {}

        record StorageFailure() implements CloseMutationStep {}
    }

    private sealed interface CapturePhaseStep {
        record Retained(TicketRecord ticket, Instant leaseUntil,
                        TranscriptCaptureGateway.CaptureOutcome.Captured captured) implements CapturePhaseStep {}

        record Finished(CloseOutcome outcome) implements CapturePhaseStep {}
    }

    private sealed interface ClosePhaseStep {
        record Completed(Instant leaseUntil) implements ClosePhaseStep {}

        record Failed(CloseOutcome outcome) implements ClosePhaseStep {}
    }

    private sealed interface LeaseExtendStep {
        record Extended(Instant leaseUntil) implements LeaseExtendStep {}

        record Lost() implements LeaseExtendStep {}

        record StorageError() implements LeaseExtendStep {}
    }

    @FunctionalInterface
    private interface NoticeAttemptClaimer {
        boolean claim(UUID ticketId, Instant expectedLease, Instant newLeaseUntil);
    }

    private enum LeaseUpdateStep {
        UPDATED,
        LOST,
        STORAGE_ERROR
    }
}
