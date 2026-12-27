package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Service
public class MemberCountService {

    private static final Logger log = LoggerFactory.getLogger(MemberCountService.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int SWEEP_BATCH_SIZE = 200;

    private final GuildConfigurationRepository configurations;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final Clock clock;
    private final Duration syncInterval;
    private final Duration renameTimeout;
    private final ConcurrentHashMap<String, GuildSlot> slots = new ConcurrentHashMap<>();

    @Autowired
    public MemberCountService(
            GuildConfigurationRepository configurations,
            ConfiguredGuilds configuredGuilds,
            PlatformTransactionManager transactionManager,
            Clock clock,
            @Value("${discord.member-count.sync-interval:PT1H}") Duration syncInterval,
            @Value("${discord.member-count.rename-timeout:PT5S}") Duration renameTimeout) {
        this.configurations = Objects.requireNonNull(configurations, "configurations");
        this.configuredGuilds = Objects.requireNonNull(configuredGuilds, "configuredGuilds");
        this.readTransactions = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.syncInterval = Objects.requireNonNull(syncInterval, "syncInterval");
        this.renameTimeout = Objects.requireNonNull(renameTimeout, "renameTimeout");
    }

    public MemberCountStatus status(String guildId, @Nullable String configuredChannelId) {
        Objects.requireNonNull(guildId, "guildId");
        if (configuredChannelId == null) {
            return MemberCountStatus.unset();
        }
        GuildSlot slot = slots.get(guildId);
        if (slot != null) {
            synchronized (slot) {
                if (configuredChannelId.equals(slot.channelId)
                        && slot.status.state() != MemberCountStatus.State.UNSET) {
                    return slot.status;
                }
            }
        }
        return MemberCountStatus.pending();
    }

    public MemberCountStatus status(String guildId, @Nullable String configuredChannelId, boolean channelMissing) {
        Objects.requireNonNull(guildId, "guildId");
        if (configuredChannelId == null) {
            return MemberCountStatus.unset();
        }
        MemberCountStatus recorded = status(guildId, configuredChannelId);
        if (channelMissing) {
            return MemberCountStatus.missingChannel(recorded.lastSyncedAt(), recorded.lastMemberCount());
        }
        if (recorded.state() == MemberCountStatus.State.MISSING_CHANNEL) {
            return MemberCountStatus.pending();
        }
        return recorded;
    }

    public void clearGuild(String guildId) {
        Objects.requireNonNull(guildId, "guildId");
        GuildSlot slot = slots.get(guildId);
        if (slot == null) {
            return;
        }
        synchronized (slot) {
            slot.clear();
            slots.remove(guildId, slot);
        }
    }

    public void invalidateGuild(String guildId) {
        Objects.requireNonNull(guildId, "guildId");
        GuildSlot slot = slots.get(guildId);
        if (slot == null) {
            return;
        }
        synchronized (slot) {
            slot.invalidate();
        }
    }

    public void invalidateAll() {
        for (String guildId : List.copyOf(slots.keySet())) {
            invalidateGuild(guildId);
        }
    }

    public void discardStale() {
        for (var entry : slots.entrySet()) {
            String guildId = entry.getKey();
            GuildSlot slot = entry.getValue();
            UUID activeEnrollment = configuredGuilds.enrollment(guildId);
            synchronized (slot) {
                if (activeEnrollment == null || (slot.enrollment != null && !activeEnrollment.equals(slot.enrollment))) {
                    slot.clear();
                    slots.remove(guildId, slot);
                }
            }
        }
    }

    public MemberCountStatus syncOnSave(String guildId, UUID enrollment, String channelId,
                                        @Nullable MemberCountVoiceChannelGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(enrollment, "enrollment");
        Objects.requireNonNull(channelId, "channelId");
        PreparedSync prepared = prepareSlot(guildId, enrollment, channelId, true);
        if (gateway == null || !enrollment.equals(configuredGuilds.enrollment(guildId))) {
            return MemberCountStatus.pending();
        }
        return executeSync(guildId, enrollment, channelId, prepared.slot(), prepared.generation(), gateway);
    }

    public void syncIfConfigured(String guildId, MemberCountVoiceChannelGateway gateway) {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(gateway, "gateway");
        UUID enrollment = configuredGuilds.enrollment(guildId);
        if (enrollment == null) {
            return;
        }
        switch (readActiveChannel(guildId, enrollment)) {
            case ActiveChannelLookup.Unavailable _ -> {}
            case ActiveChannelLookup.Absent _ -> clearGuild(guildId);
            case ActiveChannelLookup.Found(String channelId) -> {
                PreparedSync prepared = prepareSlot(guildId, enrollment, channelId, false);
                executeSync(guildId, enrollment, channelId, prepared.slot(), prepared.generation(), gateway);
            }
        }
    }

    public void sweepDueGuilds(Function<String, @Nullable MemberCountVoiceChannelGateway> gatewayLookup) {
        Objects.requireNonNull(gatewayLookup, "gatewayLookup");
        Set<String> seenGuildIds = new HashSet<>();
        Instant sweepNow = clock.instant();
        String cursor = "";

        while (true) {
            List<GuildConfigurationRepository.MemberCountTarget> batch = readTargetBatch(cursor);
            if (batch == null) {
                return;
            }
            for (var target : batch) {
                seenGuildIds.add(target.guildId());
                sweepTarget(target, sweepNow, gatewayLookup);
            }
            if (batch.size() < SWEEP_BATCH_SIZE) {
                break;
            }
            cursor = batch.getLast().guildId();
        }

        for (String trackedGuildId : List.copyOf(slots.keySet())) {
            if (!seenGuildIds.contains(trackedGuildId)) {
                UUID activeEnrollment = configuredGuilds.enrollment(trackedGuildId);
                if (activeEnrollment == null
                        || readActiveChannel(trackedGuildId, activeEnrollment) instanceof ActiveChannelLookup.Absent) {
                    clearGuild(trackedGuildId);
                }
            }
        }
    }

    private void sweepTarget(GuildConfigurationRepository.MemberCountTarget target, Instant sweepNow,
                             Function<String, @Nullable MemberCountVoiceChannelGateway> gatewayLookup) {
        String guildId = target.guildId();
        UUID enrollment = target.enrollment();
        String snapshotChannelId = target.channelId();
        if (!enrollment.equals(configuredGuilds.enrollment(guildId))) {
            return;
        }
        if (isScheduledLater(guildId, enrollment, snapshotChannelId, sweepNow)) {
            return;
        }

        // Re-verify live DB state before mutating slot or acquiring the gateway, so a stale sweep
        // snapshot never overwrites a concurrent channel change or clear.
        String liveChannelId;
        switch (readActiveChannel(guildId, enrollment)) {
            case ActiveChannelLookup.Unavailable _ -> {
                return;
            }
            case ActiveChannelLookup.Absent _ -> {
                clearGuild(guildId);
                return;
            }
            case ActiveChannelLookup.Found(String found) -> liveChannelId = found;
        }
        if (!snapshotChannelId.equals(liveChannelId)) {
            // A concurrent save already switched this guild to another channel; let that save own its sync.
            return;
        }

        PreparedSync due = prepareIfDue(guildId, enrollment, liveChannelId, sweepNow);
        if (due == null) {
            return;
        }
        MemberCountVoiceChannelGateway gateway = gatewayLookup.apply(guildId);
        if (gateway == null) {
            return;
        }
        try {
            executeSync(guildId, enrollment, liveChannelId, due.slot(), due.generation(), gateway);
        } catch (RuntimeException failure) {
            log.warn("Unexpected error during member-count sync for guild={}", guildId, failure);
        }
    }

    private boolean isScheduledLater(String guildId, UUID enrollment, String channelId, Instant now) {
        GuildSlot slot = slots.get(guildId);
        if (slot == null) {
            return false;
        }
        synchronized (slot) {
            return slot.matchesTarget(enrollment, channelId) && slot.isDeferredUntilAfter(now);
        }
    }

    private PreparedSync prepareSlot(String guildId, UUID enrollment, String channelId, boolean forceReset) {
        while (true) {
            GuildSlot slot = slots.computeIfAbsent(guildId, _ -> new GuildSlot());
            synchronized (slot) {
                if (slots.get(guildId) != slot) {
                    continue;
                }
                return new PreparedSync(slot, slot.prepare(enrollment, channelId, forceReset));
            }
        }
    }

    private @Nullable PreparedSync prepareIfDue(String guildId, UUID enrollment, String channelId, Instant now) {
        while (true) {
            GuildSlot slot = slots.computeIfAbsent(guildId, _ -> new GuildSlot());
            synchronized (slot) {
                if (slots.get(guildId) != slot) {
                    continue;
                }
                if (slot.matchesTarget(enrollment, channelId) && slot.isDeferredUntilAfter(now)) {
                    return null;
                }
                if (slot.enrollment != null && !slot.matchesTarget(enrollment, channelId)) {
                    // Slot was concurrently updated to another target after our DB read; do not clobber it.
                    return null;
                }
                return new PreparedSync(slot, slot.prepare(enrollment, channelId, false));
            }
        }
    }

    private MemberCountStatus executeSync(String guildId, UUID enrollment, String channelId,
                                          GuildSlot slot, long expectedGeneration,
                                          MemberCountVoiceChannelGateway gateway) {
        if (!enrollment.equals(configuredGuilds.enrollment(guildId))) {
            return MemberCountStatus.unset();
        }
        switch (readActiveChannel(guildId, enrollment)) {
            case ActiveChannelLookup.Unavailable _ -> {
                return currentStatus(slot);
            }
            case ActiveChannelLookup.Absent _ -> {
                clearGuild(guildId);
                return MemberCountStatus.unset();
            }
            case ActiveChannelLookup.Found(String currentChannel) -> {
                if (!channelId.equals(currentChannel)) {
                    return currentStatus(slot);
                }
            }
        }
        synchronized (slot) {
            if (slots.get(guildId) != slot || !slot.matchesExecution(enrollment, channelId, expectedGeneration)) {
                return slot.status;
            }
        }

        MemberCountVoiceChannelGateway.RenameResult result;
        try {
            result = gateway.rename(channelId, renameTimeout);
        } catch (RuntimeException failure) {
            log.warn("Member-count rename failed unexpectedly guild={} channel={}", guildId, channelId, failure);
            result = new MemberCountVoiceChannelGateway.RenameResult.Failed();
        }

        Instant completedAt = clock.instant();
        synchronized (slot) {
            if (slots.get(guildId) != slot || !slot.matchesExecution(enrollment, channelId, expectedGeneration)) {
                return slot.status;
            }
            MemberCountStatus updated = mapResult(guildId, channelId, result, completedAt, slot.status);
            slot.recordResult(updated, completedAt.plus(syncInterval));
            return updated;
        }
    }

    private static MemberCountStatus mapResult(String guildId, String channelId,
                                               MemberCountVoiceChannelGateway.RenameResult result,
                                               Instant completedAt, MemberCountStatus previous) {
        Instant previousSyncedAt = previous.lastSyncedAt();
        Integer previousCount = previous.lastMemberCount();
        return switch (result) {
            case MemberCountVoiceChannelGateway.RenameResult.Renamed(int count) ->
                    MemberCountStatus.active(completedAt, count);
            case MemberCountVoiceChannelGateway.RenameResult.Unchanged(int count) ->
                    MemberCountStatus.active(completedAt, count);
            case MemberCountVoiceChannelGateway.RenameResult.MissingChannel _ -> {
                log.warn("Member-count voice channel missing guild={} channel={}", guildId, channelId);
                yield MemberCountStatus.missingChannel(previousSyncedAt, previousCount);
            }
            case MemberCountVoiceChannelGateway.RenameResult.MissingPermission _ -> {
                log.warn("Missing permission to rename member-count voice channel guild={} channel={}",
                        guildId, channelId);
                yield MemberCountStatus.missingPermission(previousSyncedAt, previousCount);
            }
            case MemberCountVoiceChannelGateway.RenameResult.RateLimited _ -> {
                log.warn("Rate-limited while renaming member-count voice channel guild={} channel={}",
                        guildId, channelId);
                yield MemberCountStatus.rateLimited(previousSyncedAt, previousCount);
            }
            case MemberCountVoiceChannelGateway.RenameResult.Failed _ -> {
                log.warn("Failed to rename member-count voice channel guild={} channel={}", guildId, channelId);
                yield MemberCountStatus.syncFailed(previousSyncedAt, previousCount);
            }
        };
    }

    private @Nullable List<GuildConfigurationRepository.MemberCountTarget> readTargetBatch(String afterGuildId) {
        try {
            return readTransactions.execute(_ -> configurations.activeMemberCountTargets(afterGuildId, SWEEP_BATCH_SIZE));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed to read configured member-count targets during scheduled sweep", failure);
            return null;
        }
    }

    private ActiveChannelLookup readActiveChannel(String guildId, UUID enrollment) {
        try {
            return Objects.requireNonNull(readTransactions.execute(_ -> configurations
                    .findActiveMemberCountChannel(guildId, enrollment)
                    .<ActiveChannelLookup>map(ActiveChannelLookup.Found::new)
                    .orElseGet(ActiveChannelLookup.Absent::new)));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Failed to verify member-count configuration for guild={}", guildId, failure);
            return new ActiveChannelLookup.Unavailable();
        }
    }

    private static MemberCountStatus currentStatus(GuildSlot slot) {
        synchronized (slot) {
            return slot.status;
        }
    }

    private sealed interface ActiveChannelLookup {
        record Found(String channelId) implements ActiveChannelLookup {}

        record Absent() implements ActiveChannelLookup {}

        record Unavailable() implements ActiveChannelLookup {}
    }

    private record PreparedSync(GuildSlot slot, long generation) {}

    private static final class GuildSlot {
        long generation;
        @Nullable UUID enrollment;
        @Nullable String channelId;
        @Nullable Instant nextSyncAt;
        MemberCountStatus status = MemberCountStatus.unset();

        boolean matchesTarget(UUID targetEnrollment, String targetChannelId) {
            return targetEnrollment.equals(enrollment) && targetChannelId.equals(channelId);
        }

        boolean matchesExecution(UUID targetEnrollment, String targetChannelId, long expectedGeneration) {
            return generation == expectedGeneration && matchesTarget(targetEnrollment, targetChannelId);
        }

        boolean isDeferredUntilAfter(Instant now) {
            return nextSyncAt != null && now.isBefore(nextSyncAt);
        }

        long prepare(UUID targetEnrollment, String targetChannelId, boolean forceReset) {
            boolean targetChanged = !matchesTarget(targetEnrollment, targetChannelId);
            if (forceReset || targetChanged) {
                generation++;
                enrollment = targetEnrollment;
                channelId = targetChannelId;
                nextSyncAt = null;
                if (targetChanged || status.state() == MemberCountStatus.State.UNSET) {
                    status = MemberCountStatus.pending();
                }
            }
            return generation;
        }

        void recordResult(MemberCountStatus updated, Instant nextRunAt) {
            status = updated;
            nextSyncAt = nextRunAt;
        }

        void invalidate() {
            generation++;
            nextSyncAt = null;
            if (channelId != null) {
                status = MemberCountStatus.pending();
            }
        }

        void clear() {
            generation++;
            enrollment = null;
            channelId = null;
            nextSyncAt = null;
            status = MemberCountStatus.unset();
        }
    }
}
