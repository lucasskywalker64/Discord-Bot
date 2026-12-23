package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int CHANNEL_LOCK_STRIPES = 64;

    private final TicketRepository tickets;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;
    private final ReentrantLock[] channelMutationLocks;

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
                            () -> tickets.addParticipants(ticket.id(), confirmed, actor.userId(), addedAt));
                }
                return failureOutcome;
            }

            Instant addedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            return runBounded(writeTransactions, () -> {
                tickets.addParticipants(ticket.id(), userIds, actor.userId(), addedAt);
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
                            () -> tickets.removeParticipants(ticket.id(), confirmed));
                }
                return failureOutcome;
            }

            return runBounded(writeTransactions, () -> {
                tickets.removeParticipants(ticket.id(), userIds);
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
                    existing.claimerId(), existing.claimedAt());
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
}
