package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.entities.Guild;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

@Component
public class TicketCloseCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(TicketCloseCleanupWorker.class);
    private static final long BASE_BACKOFF_SECONDS = 30;
    private static final long MAX_BACKOFF_SECONDS = 300;
    private static final int MAX_TRACKED_BACKOFFS = 1000;

    private final TicketService ticketService;
    private final Supplier<List<String>> availableGuildIds;
    private final Function<String, @Nullable Guild> guildLookup;
    private final Clock clock;
    private final Map<UUID, BackoffState> backoffs = new ConcurrentHashMap<>();

    @Autowired
    public TicketCloseCleanupWorker(TicketService ticketService, DiscordLifecycle discordLifecycle, Clock clock) {
        this(ticketService, discordLifecycle::availableGuildIds, discordLifecycle::guildById, clock);
    }

    TicketCloseCleanupWorker(TicketService ticketService, Supplier<List<String>> availableGuildIds,
                             Function<String, @Nullable Guild> guildLookup, Clock clock) {
        this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
        this.availableGuildIds = Objects.requireNonNull(availableGuildIds, "availableGuildIds");
        this.guildLookup = Objects.requireNonNull(guildLookup, "guildLookup");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Scheduled(
            initialDelayString = "${discord.ticket.close-sweep-initial-delay-ms:5000}",
            fixedDelayString = "${discord.ticket.close-sweep-interval-ms:30000}"
    )
    public void sweepOnce() {
        List<String> connectedGuilds = availableGuildIds.get();
        if (connectedGuilds.isEmpty()) {
            return;
        }
        sweepResumableCloses(connectedGuilds);
        sweepDueDeadlines(connectedGuilds);
    }

    private void sweepResumableCloses(List<String> connectedGuilds) {
        List<TicketRecord> candidates = ticketService.findResumableClosingTickets(
                connectedGuilds, activeBackoffIds(clock.instant()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        processSweepBatch(
                candidates,
                (ticket, guild) -> ticketService.resumeClosingTicket(
                        ticket.id(), new JdaTicketCloseGateway(guild), new JdaTranscriptCaptureGateway(guild)),
                "resuming ticket closure");
    }

    private void sweepDueDeadlines(List<String> connectedGuilds) {
        List<TicketRecord> dueTickets = ticketService.findDuePendingTickets(
                connectedGuilds, activeBackoffIds(clock.instant()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        processSweepBatch(
                dueTickets,
                (ticket, guild) -> ticketService.closeUnansweredTicket(
                        ticket.id(), TicketConstants.AUTO_CLOSE_REASON,
                        new JdaTicketCloseGateway(guild), new JdaTranscriptCaptureGateway(guild)),
                "auto-closing unanswered ticket");
    }

    private void processSweepBatch(List<TicketRecord> candidates,
                                   java.util.function.BiFunction<TicketRecord, Guild, TicketService.CloseOutcome> action,
                                   String actionDescription) {
        for (TicketRecord ticket : candidates) {
            Guild guild = guildLookup.apply(ticket.guildId());
            if (guild == null) {
                continue;
            }
            try {
                updateBackoff(ticket.id(), action.apply(ticket, guild));
            } catch (RuntimeException failure) {
                recordFailureBackoff(ticket.id(), clock.instant());
                log.warn("Unexpected error {} ticketId={} guildId={} ticketNumber={}",
                        actionDescription, ticket.id(), ticket.guildId(), ticket.ticketNumber(), failure);
            }
        }
    }

    private List<UUID> activeBackoffIds(Instant now) {
        return backoffs.entrySet().stream()
                .filter(entry -> entry.getValue().retryAfter().isAfter(now))
                .map(Map.Entry::getKey)
                .toList();
    }

    private void updateBackoff(UUID ticketId, TicketService.CloseOutcome outcome) {
        switch (outcome) {
            case TicketService.CloseOutcome.Closed _,
                 TicketService.CloseOutcome.AlreadyClosed _,
                 TicketService.CloseOutcome.NotATicket _,
                 TicketService.CloseOutcome.NotConfigured _,
                 TicketService.CloseOutcome.TicketNotPending _,
                 TicketService.CloseOutcome.DeadlineNotDue _ -> backoffs.remove(ticketId);
            case TicketService.CloseOutcome.InProgress _ -> {}
            case TicketService.CloseOutcome.CaptureFailed _,
                 TicketService.CloseOutcome.DeleteFailed _,
                 TicketService.CloseOutcome.StorageUnavailable _,
                 TicketService.CloseOutcome.Forbidden _,
                 TicketService.CloseOutcome.InvalidReason _ -> recordFailureBackoff(ticketId, clock.instant());
        }
    }

    private void recordFailureBackoff(UUID ticketId, Instant now) {
        if (backoffs.size() >= MAX_TRACKED_BACKOFFS) {
            backoffs.entrySet().removeIf(entry ->
                    !entry.getKey().equals(ticketId) && !entry.getValue().retryAfter().isAfter(now));
        }
        backoffs.compute(ticketId, (_, previous) -> {
            int failures = previous == null ? 1 : previous.failures() + 1;
            long delaySeconds = Math.min(MAX_BACKOFF_SECONDS, BASE_BACKOFF_SECONDS << Math.min(failures - 1, 4));
            return new BackoffState(failures, now.plusSeconds(delaySeconds));
        });
    }

    private record BackoffState(int failures, Instant retryAfter) {}
}
