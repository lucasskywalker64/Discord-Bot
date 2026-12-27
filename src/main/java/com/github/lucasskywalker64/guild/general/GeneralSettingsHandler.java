package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfiguration;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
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
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class GeneralSettingsHandler {

    private static final Logger log = LoggerFactory.getLogger(GeneralSettingsHandler.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final GuildConfigurationRepository configurations;
    private final ConfiguredGuilds configuredGuilds;
    private final MemberCountService memberCountService;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;

    public GeneralSettingsHandler(GuildConfigurationRepository configurations, ConfiguredGuilds configuredGuilds,
                                  MemberCountService memberCountService,
                                  PlatformTransactionManager transactionManager, Clock clock) {
        this.configurations = configurations;
        this.configuredGuilds = configuredGuilds;
        this.memberCountService = Objects.requireNonNull(memberCountService, "memberCountService");
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public GuildOperationOutcome<GeneralSettingsView> get(GetGeneralSettingsQuery query, GuildDirectory directory) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(directory, "directory");
        return execute(query.actor(), query.guildId(), new Operation.Read(), directory, null);
    }

    public GuildOperationOutcome<GeneralSettingsView> setMemberCountChannel(SetMemberCountChannelCommand command,
                                                                            GuildDirectory directory) {
        return setMemberCountChannel(command, directory, null);
    }

    public GuildOperationOutcome<GeneralSettingsView> setMemberCountChannel(
            SetMemberCountChannelCommand command,
            GuildDirectory directory,
            @Nullable MemberCountVoiceChannelGateway renameGateway) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");
        return execute(command.actor(), command.guildId(),
                new Operation.Write(command.expectedEnrollment(), command.channelId()), directory, renameGateway);
    }

    private GuildOperationOutcome<GeneralSettingsView> execute(
            GuildActor actor, String guildId, Operation operation,
            GuildDirectory directory,
            @Nullable MemberCountVoiceChannelGateway renameGateway) {
        String expectedApplicationId = null;
        if (actor instanceof GuildActor.Dashboard dashboard) {
            var precheck = runBounded(readTransactions,
                    () -> precheckDashboard(dashboard, guildId, operation),
                    () -> new ClaimCheck.Rejected(storageUnavailable()));
            if (precheck instanceof ClaimCheck.Rejected(var outcome)) {
                return outcome;
            }
            expectedApplicationId = ((ClaimCheck.Valid) precheck).claim().applicationId();
        }

        GuildDirectory.LookupResult lookup;
        try {
            lookup = directory.inspect(guildId, expectedApplicationId);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Guild settings storage read failed during Discord lookup", failure);
            return storageUnavailable();
        }
        GuildDirectory.GuildView guildView;
        switch (lookup) {
            case GuildDirectory.LookupResult.Absent _ -> {
                return new GuildOperationOutcome.Conflict<>(
                        GuildOperationOutcome.Conflict.Reason.BOT_ABSENT,
                        "bot_absent",
                        "Bot is not installed in this guild. Invite it again to manage settings.");
            }
            case GuildDirectory.LookupResult.Unavailable _ -> {
                return new GuildOperationOutcome.Unavailable<>(
                        GuildOperationOutcome.Unavailable.Reason.DISCORD,
                        "discord_unavailable",
                        "Discord is temporarily unavailable. Try again.");
            }
            case GuildDirectory.LookupResult.Present(var present) -> guildView = present;
        }

        if (!guildView.ownerId().equals(actor.discordId())) {
            return notOwner();
        }
        if (operation instanceof Operation.Write(_, var channelId)
                && channelId != null && (channelId.isBlank() || !guildView.hasVoiceChannel(channelId))) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel",
                    "Choose an existing voice channel in this guild.");
        }

        PersistedOutcome persisted = runBounded(writeTransactions, () -> switch (actor) {
            case GuildActor.Discord discord -> executeDiscord(discord, guildId, operation, guildView);
            case GuildActor.Dashboard dashboard -> executeDashboard(dashboard, guildId, operation, guildView);
        }, () -> new PersistedOutcome.Failed(storageUnavailable()));

        return switch (persisted) {
            case PersistedOutcome.Failed(var outcome) -> outcome;
            case PersistedOutcome.Committed(var enrollment, var stored, var previousStored, var missing) -> {
                MemberCountStatus status;
                if (operation instanceof Operation.Write) {
                    if (stored == null) {
                        memberCountService.clearGuild(guildId);
                        status = MemberCountStatus.unset();
                    } else {
                        status = memberCountService.syncOnSave(guildId, enrollment, stored, renameGateway);
                    }
                } else {
                    status = memberCountService.status(guildId, stored, missing);
                }
                yield new GuildOperationOutcome.Success<>(new GeneralSettingsView(
                        guildId, enrollment, stored, missing, guildView.voiceChannels(), status, previousStored));
            }
        };
    }

    private ClaimCheck precheckDashboard(GuildActor.Dashboard dashboard, String guildId, Operation operation) {
        if (!configurations.hasActiveDashboardSession(dashboard.accountId(), dashboard.loginVersion(),
                dashboard.sessionId(), clock.instant())) {
            return new ClaimCheck.Rejected(staleSession());
        }
        return validateClaim(configurations.findClaim(dashboard.accountId(), guildId), operation);
    }

    private PersistedOutcome executeDiscord(GuildActor.Discord actor, String guildId,
                                            Operation operation,
                                            GuildDirectory.GuildView guildView) {
        var found = configurations.lockOwner(actor.discordId())
                .flatMap(account -> configurations.owned(guildId, account, actor.enrollment()));
        if (!configuredGuilds.contains(guildId)) {
            return new PersistedOutcome.Failed(new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                    "guild_not_configured",
                    "Use this command in a configured guild."));
        }
        if (found.isEmpty()) {
            return new PersistedOutcome.Failed(notOwner());
        }
        return finish(guildId, actor.enrollment(), found.orElseThrow(), operation, guildView);
    }

    private PersistedOutcome executeDashboard(GuildActor.Dashboard actor, String guildId,
                                              Operation operation,
                                              GuildDirectory.GuildView guildView) {
        if (configurations.lockDashboardAccount(actor.accountId(), actor.loginVersion(), actor.sessionId(),
                clock.instant()).isEmpty()) {
            return new PersistedOutcome.Failed(staleSession());
        }
        var checked = validateClaim(configurations.lockClaim(actor.accountId(), guildId), operation);
        if (checked instanceof ClaimCheck.Rejected(var outcome)) {
            return new PersistedOutcome.Failed(outcome);
        }
        UUID activeEnrollment = ((ClaimCheck.Valid) checked).claim().enrollment();
        var found = configurations.owned(guildId, actor.accountId(), activeEnrollment);
        if (found.isEmpty()) {
            return new PersistedOutcome.Failed(guildNotActive());
        }
        return finish(guildId, activeEnrollment, found.orElseThrow(), operation, guildView);
    }

    private static ClaimCheck validateClaim(Optional<GuildConfigurationRepository.ClaimInfo> claim,
                                            Operation operation) {
        if (claim.isEmpty()) {
            return new ClaimCheck.Rejected(notEnrolled());
        }
        var info = claim.get();
        if (!"ACTIVE".equals(info.state())) {
            return new ClaimCheck.Rejected(guildNotActive());
        }
        if (operation instanceof Operation.Write(var expectedEnrollment, _)
                && !expectedEnrollment.equals(info.enrollment())) {
            return new ClaimCheck.Rejected(staleEnrollment());
        }
        return new ClaimCheck.Valid(info);
    }

    private PersistedOutcome finish(String guildId, UUID enrollment,
                                    GuildConfiguration configuration, Operation operation,
                                    GuildDirectory.GuildView guildView) {
        String previousStored = configuration.getMemberCountVoiceChannelId();
        String stored;
        if (operation instanceof Operation.Write(_, var channelId)) {
            configurations.saveAndFlush(new GuildConfiguration(guildId, channelId));
            stored = channelId;
        } else {
            stored = previousStored;
        }
        boolean missing = stored != null && !guildView.hasVoiceChannel(stored);
        return new PersistedOutcome.Committed(enrollment, stored, previousStored, missing);
    }

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Guild settings storage operation failed", failure);
            return onFailure.get();
        }
    }

    private static GuildOperationOutcome.Unauthenticated<GeneralSettingsView> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>(
                "stale_session",
                "Your session expired. Sign in again.");
    }

    private static GuildOperationOutcome.Forbidden<GeneralSettingsView> notOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "not_guild_owner",
                "Only the current guild owner can read or change this setting.");
    }

    private static GuildOperationOutcome.Forbidden<GeneralSettingsView> notEnrolled() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_ENROLLED,
                "guild_not_enrolled",
                "This guild is not enrolled on your account.");
    }

    private static GuildOperationOutcome.Conflict<GeneralSettingsView> guildNotActive() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                "guild_not_active",
                "This guild is not currently active.");
    }

    private static GuildOperationOutcome.Conflict<GeneralSettingsView> staleEnrollment() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_ENROLLMENT,
                "stale_enrollment",
                "Guild enrollment changed. Reload and try again.");
    }

    private static GuildOperationOutcome.Unavailable<GeneralSettingsView> storageUnavailable() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.STORAGE,
                "storage_unavailable",
                "Settings storage is temporarily unavailable. Try again.");
    }

    private sealed interface Operation {
        record Read() implements Operation {}

        record Write(UUID expectedEnrollment, @Nullable String channelId) implements Operation {}
    }

    private sealed interface ClaimCheck {
        record Valid(GuildConfigurationRepository.ClaimInfo claim) implements ClaimCheck {}

        record Rejected(GuildOperationOutcome<GeneralSettingsView> outcome) implements ClaimCheck {}
    }

    private sealed interface PersistedOutcome {
        record Committed(UUID enrollment, @Nullable String stored, @Nullable String previousStored, boolean missing)
                implements PersistedOutcome {}

        record Failed(GuildOperationOutcome<GeneralSettingsView> outcome) implements PersistedOutcome {}
    }
}
