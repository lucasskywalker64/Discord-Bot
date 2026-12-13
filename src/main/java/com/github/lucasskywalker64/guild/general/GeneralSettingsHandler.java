package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfiguration;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class GeneralSettingsHandler {

    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final GuildConfigurationRepository configurations;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;

    public GeneralSettingsHandler(GuildConfigurationRepository configurations, ConfiguredGuilds configuredGuilds,
                                  PlatformTransactionManager transactionManager, Clock clock) {
        this.configurations = configurations;
        this.configuredGuilds = configuredGuilds;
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
        return execute(query.actor(), query.guildId(), null, false, null, directory);
    }

    public GuildOperationOutcome<GeneralSettingsView> setMemberCountChannel(SetMemberCountChannelCommand command,
                                                                            GuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");
        return execute(command.actor(), command.guildId(), command.expectedEnrollment(), true, command.channelId(),
                directory);
    }

    private GuildOperationOutcome<GeneralSettingsView> execute(GuildActor actor, String guildId,
                                                               @Nullable UUID expectedEnrollment, boolean write,
                                                               @Nullable String channelId, GuildDirectory directory) {
        String expectedApplicationId = null;
        if (actor instanceof GuildActor.Dashboard dashboard) {
            var precheck = runBounded(readTransactions, () -> precheckDashboard(dashboard, guildId, expectedEnrollment, write));
            if (precheck instanceof Precheck.Rejected(var outcome)) {
                return outcome;
            }
            expectedApplicationId = ((Precheck.Ready) precheck).applicationId();
        }

        var lookup = directory.inspect(guildId, expectedApplicationId);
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
        if (write && channelId != null && (channelId.isBlank() || !guildView.hasVoiceChannel(channelId))) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel",
                    "Choose an existing voice channel in this guild.");
        }

        return runBoundedOutcome(writeTransactions, () -> switch (actor) {
            case GuildActor.Discord discord -> executeDiscord(discord, guildId, write, channelId, guildView);
            case GuildActor.Dashboard dashboard -> executeDashboard(dashboard, guildId, expectedEnrollment, write,
                    channelId, guildView);
        });
    }

    private Precheck precheckDashboard(GuildActor.Dashboard dashboard, String guildId,
                                       @Nullable UUID expectedEnrollment, boolean write) {
        var claim = configurations.findClaim(dashboard.accountId(), guildId);
        if (claim.isEmpty()) {
            return new Precheck.Rejected(notEnrolled());
        }
        var info = claim.get();
        if (!"ACTIVE".equals(info.state())) {
            return new Precheck.Rejected(guildNotActive());
        }
        if (write && expectedEnrollment != null && !expectedEnrollment.equals(info.enrollment())) {
            return new Precheck.Rejected(staleEnrollment());
        }
        return new Precheck.Ready(info.applicationId());
    }

    private GuildOperationOutcome<GeneralSettingsView> executeDiscord(GuildActor.Discord actor, String guildId,
                                                                      boolean write, @Nullable String channelId,
                                                                      GuildDirectory.GuildView guildView) {
        var found = configurations.lockOwner(actor.discordId())
                .flatMap(account -> configurations.owned(guildId, account, actor.enrollment()));
        if (!configuredGuilds.contains(guildId)) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                    "guild_not_configured",
                    "Use this command in a configured guild.");
        }
        if (found.isEmpty()) {
            return notOwner();
        }
        return finish(guildId, actor.enrollment(), found.orElseThrow(), write, channelId, guildView);
    }

    private GuildOperationOutcome<GeneralSettingsView> executeDashboard(GuildActor.Dashboard actor, String guildId,
                                                                        @Nullable UUID expectedEnrollment, boolean write,
                                                                        @Nullable String channelId,
                                                                        GuildDirectory.GuildView guildView) {
        if (configurations.lockDashboardAccount(actor.accountId(), actor.loginVersion(), actor.sessionId(),
                clock.instant()).isEmpty()) {
            return new GuildOperationOutcome.Unauthenticated<>(
                    "stale_session",
                    "Your session expired. Sign in again.");
        }
        var claim = configurations.lockClaim(actor.accountId(), guildId);
        if (claim.isEmpty()) {
            return notEnrolled();
        }
        var info = claim.get();
        if (!"ACTIVE".equals(info.state())) {
            return guildNotActive();
        }
        UUID activeEnrollment = info.enrollment();
        if (write && expectedEnrollment != null && !expectedEnrollment.equals(activeEnrollment)) {
            return staleEnrollment();
        }
        var found = configurations.owned(guildId, actor.accountId(), activeEnrollment);
        if (found.isEmpty()) {
            return guildNotActive();
        }
        return finish(guildId, activeEnrollment, found.orElseThrow(), write, channelId, guildView);
    }

    private GuildOperationOutcome<GeneralSettingsView> finish(String guildId, UUID enrollment,
                                                              GuildConfiguration configuration, boolean write,
                                                              @Nullable String channelId,
                                                              GuildDirectory.GuildView guildView) {
        if (write) {
            configurations.saveAndFlush(new GuildConfiguration(guildId, channelId));
        }
        String stored = write ? channelId : configuration.getMemberCountVoiceChannelId();
        boolean missing = stored != null && !guildView.hasVoiceChannel(stored);
        return new GuildOperationOutcome.Success<>(new GeneralSettingsView(
                guildId, enrollment, stored, missing, guildView.voiceChannels()));
    }

    private Precheck runBounded(TransactionTemplate template, Supplier<Precheck> action) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException _) {
            return new Precheck.Rejected(storageUnavailable());
        }
    }

    private GuildOperationOutcome<GeneralSettingsView> runBoundedOutcome(
            TransactionTemplate template, Supplier<GuildOperationOutcome<GeneralSettingsView>> action) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException _) {
            return storageUnavailable();
        }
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

    private sealed interface Precheck {
        record Ready(@Nullable String applicationId) implements Precheck {}

        record Rejected(GuildOperationOutcome<GeneralSettingsView> outcome) implements Precheck {}
    }
}
