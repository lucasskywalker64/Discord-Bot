package com.github.lucasskywalker64.guild.twitch;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.AddCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.EditCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.FollowedChannelView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.ListQuery;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.TwitchUser;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.UserLookupResult;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository.SubscriptionRecord;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class TwitchNotificationHandler {

    private static final Logger log = LoggerFactory.getLogger(TwitchNotificationHandler.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final GuildConfigurationRepository configurations;
    private final TwitchNotificationRepository notifications;
    private final EventSubSubscriptionRepository subscriptions;
    private final ConfiguredGuilds configuredGuilds;
    private final InstallationConfigurationService installation;
    private final TwitchHelixClient helix;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;

    public TwitchNotificationHandler(GuildConfigurationRepository configurations,
                                     TwitchNotificationRepository notifications,
                                     EventSubSubscriptionRepository subscriptions,
                                     ConfiguredGuilds configuredGuilds,
                                     InstallationConfigurationService installation,
                                     TwitchHelixClient helix,
                                     PlatformTransactionManager transactionManager,
                                     Clock clock) {
        this.configurations = configurations;
        this.notifications = notifications;
        this.subscriptions = subscriptions;
        this.configuredGuilds = configuredGuilds;
        this.installation = installation;
        this.helix = helix;
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public GuildOperationOutcome<SettingsView> list(ListQuery query, NotificationGuildDirectory directory) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(directory, "directory");

        Precheck precheck = precheck(query.actor(), query.guildId(), null);
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return outcome;
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(query.actor(), query.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        return runBounded(readTransactions, () -> {
            TxAuth verified = verifyInTransaction(query.actor(), query.guildId(), null, false);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return outcome;
            }
            return new GuildOperationOutcome.Success<>(
                    buildView(query.guildId(), ((TxAuth.Valid) verified).enrollment(), guildView));
        }, TwitchNotificationHandler::storageUnavailable);
    }

    public GuildOperationOutcome<SettingsView> add(AddCommand command, NotificationGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String normalizedUsername = normalizeLoginInput(command.twitchUsername());
        if (normalizedUsername == null) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_twitch_username",
                    "Enter a valid Twitch username (1 to 25 letters, digits, or underscores).");
        }
        String normalizedMessage = normalizeOptionalMessage(command.message());
        if (normalizedMessage == null) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_message",
                    "Enter an announcement message up to " + TwitchNotificationConstants.MAX_MESSAGE_LENGTH + " characters.");
        }
        if (command.channelId().isBlank()) {
            return invalidChannel();
        }
        String roleId = normalizeOptionalId(command.roleId());

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return outcome;
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        var guildView = ((Inspection.Valid) inspected).guild();
        if (!guildView.hasNotificationChannel(command.channelId())) {
            return invalidChannel();
        }
        if (roleId != null && !guildView.hasPingRole(roleId)) {
            return invalidRole();
        }

        UserLookupResult lookup = helix.lookupUserByLogin(normalizedUsername);
        TwitchUser resolved;
        switch (lookup) {
            case UserLookupResult.Found(var user) -> resolved = user;
            case UserLookupResult.NotFound _ -> {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "twitch_user_not_found",
                        "Twitch channel '" + normalizedUsername + "' was not found.");
            }
            case UserLookupResult.Disabled _ -> {
                return new GuildOperationOutcome.Unavailable<>(
                        GuildOperationOutcome.Unavailable.Reason.TWITCH,
                        "twitch_disabled",
                        "Twitch integration is currently disabled by the installation administrator.");
            }
            case UserLookupResult.Unavailable(var message) -> {
                return new GuildOperationOutcome.Unavailable<>(
                        GuildOperationOutcome.Unavailable.Reason.TWITCH,
                        "twitch_unavailable",
                        message);
            }
        }

        return runBounded(writeTransactions, () -> {
            TxAuth verified = verifyInTransaction(command.actor(), command.guildId(), command.expectedEnrollment(), true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return outcome;
            }
            if (notifications.exists(command.guildId(), resolved.id())) {
                return new GuildOperationOutcome.Conflict<>(
                        GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                        "already_followed",
                        "Twitch channel '" + resolved.login() + "' is already followed in this guild.");
            }
            if (notifications.countByGuild(command.guildId()) >= TwitchNotificationConstants.MAX_FOLLOWED_CHANNELS_PER_GUILD) {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "follow_limit_reached",
                        "A guild can follow at most "
                                + TwitchNotificationConstants.MAX_FOLLOWED_CHANNELS_PER_GUILD + " Twitch channels.");
            }
            Instant now = clock.instant();
            notifications.upsertIdentityAndLock(resolved.id(), resolved.login(), now);
            if (!notifications.insertSourceIfAbsent(
                    command.guildId(), resolved.id(), command.channelId(), normalizedMessage, roleId, now)) {
                return new GuildOperationOutcome.Conflict<>(
                        GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                        "already_followed",
                        "Twitch channel '" + resolved.login() + "' is already followed in this guild.");
            }
            return new GuildOperationOutcome.Success<>(
                    buildView(command.guildId(), ((TxAuth.Valid) verified).enrollment(), guildView));
        }, TwitchNotificationHandler::storageUnavailable);
    }

    public GuildOperationOutcome<SettingsView> edit(EditCommand command, NotificationGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String target = command.twitchTarget().trim();
        if (target.isEmpty()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_twitch_username", "Specify the followed Twitch channel to edit.");
        }
        String channelId = command.channelId() != null ? command.channelId().trim() : null;
        if (channelId != null && channelId.isEmpty()) {
            return invalidChannel();
        }
        String normalizedMessage = null;
        if (command.message() != null) {
            normalizedMessage = normalizeOptionalMessage(command.message());
            if (normalizedMessage == null) {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "invalid_message",
                        "Enter an announcement message up to " + TwitchNotificationConstants.MAX_MESSAGE_LENGTH + " characters.");
            }
        }
        String roleId = command.roleSpecified() ? normalizeOptionalId(command.roleId()) : null;
        if (channelId == null && normalizedMessage == null && !command.roleSpecified()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "no_changes", "Specify at least one field to update.");
        }

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return outcome;
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        var guildView = ((Inspection.Valid) inspected).guild();
        if (channelId != null && !guildView.hasNotificationChannel(channelId)) {
            return invalidChannel();
        }
        if (command.roleSpecified() && roleId != null && !guildView.hasPingRole(roleId)) {
            return invalidRole();
        }

        final String finalChannel = channelId;
        final String finalMessage = normalizedMessage;
        return runBounded(writeTransactions, () -> {
            TxAuth verified = verifyInTransaction(command.actor(), command.guildId(), command.expectedEnrollment(), true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return outcome;
            }
            var existingOpt = notifications.findInGuildByTarget(command.guildId(), target);
            if (existingOpt.isEmpty()) {
                return notFollowed(target);
            }
            var existing = existingOpt.get();
            if (command.expectedVersion() != null && command.expectedVersion() != existing.version()) {
                return staleSettings();
            }
            String nextChannel = finalChannel != null ? finalChannel : existing.channelId();
            String nextMessage = finalMessage != null ? finalMessage : existing.message();
            String nextRole = command.roleSpecified() ? roleId : existing.roleId();
            if (!notifications.updateSource(
                    command.guildId(), existing.twitchUserId(), nextChannel, nextMessage, nextRole,
                    command.expectedVersion(), clock.instant())) {
                return notifications.exists(command.guildId(), existing.twitchUserId())
                        ? staleSettings()
                        : notFollowed(target);
            }
            return new GuildOperationOutcome.Success<>(
                    buildView(command.guildId(), ((TxAuth.Valid) verified).enrollment(), guildView));
        }, TwitchNotificationHandler::storageUnavailable);
    }

    public GuildOperationOutcome<SettingsView> remove(RemoveCommand command, NotificationGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String target = command.twitchTarget().trim();
        if (target.isEmpty()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_twitch_username", "Specify the followed Twitch channel to remove.");
        }

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return outcome;
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        return runBounded(writeTransactions, () -> {
            TxAuth verified = verifyInTransaction(command.actor(), command.guildId(), command.expectedEnrollment(), true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return outcome;
            }
            var existingOpt = notifications.findInGuildByTarget(command.guildId(), target);
            if (existingOpt.isEmpty()) {
                return notFollowed(target);
            }
            var existing = existingOpt.get();
            if (!notifications.removeSource(command.guildId(), existing.twitchUserId(), clock.instant())) {
                return notFollowed(target);
            }
            return new GuildOperationOutcome.Success<>(
                    buildView(command.guildId(), ((TxAuth.Valid) verified).enrollment(), guildView));
        }, TwitchNotificationHandler::storageUnavailable);
    }

    public List<String> autocompleteLogins(String guildId, String prefix, int limit) {
        if (!configuredGuilds.contains(guildId)) {
            return List.of();
        }
        return runBounded(readTransactions,
                () -> notifications.findLoginsByGuildPrefix(guildId, prefix, limit),
                List::of);
    }

    private SettingsView buildView(String guildId, UUID enrollment, NotificationGuildDirectory.GuildView guildView) {
        boolean twitchEnabled = installation.twitchEventSubSettings().isReady();
        var sources = notifications.findByGuild(guildId);
        List<String> broadcasterIds = sources.stream().map(TwitchNotificationRepository.SourceRecord::twitchUserId).toList();
        Map<String, List<SubscriptionRecord>> subsByBroadcaster = subscriptions.findByBroadcasterIds(broadcasterIds)
                .stream()
                .collect(Collectors.groupingBy(SubscriptionRecord::broadcasterUserId));

        List<FollowedChannelView> follows = sources.stream().map(source -> {
            boolean channelMissing = !guildView.hasNotificationChannel(source.channelId());
            boolean roleMissing = source.roleId() != null && !guildView.hasPingRole(source.roleId());
            var sync = computeSyncStatus(twitchEnabled, subsByBroadcaster.getOrDefault(source.twitchUserId(), List.of()));
            return new FollowedChannelView(
                    source.twitchUserId(),
                    source.login(),
                    source.channelId(),
                    channelMissing,
                    source.message(),
                    source.roleId(),
                    roleMissing,
                    source.version(),
                    sync.status(),
                    sync.error());
        }).toList();

        return new SettingsView(guildId, enrollment, twitchEnabled, follows,
                guildView.channels(), guildView.roles(), guildView.emojis());
    }

    private static SyncSummary computeSyncStatus(boolean twitchReady, List<SubscriptionRecord> records) {
        if (!twitchReady) {
            return new SyncSummary(SubscriptionSyncStatus.DISABLED, null);
        }
        SubscriptionRecord online = null;
        SubscriptionRecord offline = null;
        for (var rec : records) {
            if (TwitchNotificationConstants.EVENT_STREAM_ONLINE.equals(rec.subscriptionType()) && rec.desired()) {
                online = rec;
            } else if (TwitchNotificationConstants.EVENT_STREAM_OFFLINE.equals(rec.subscriptionType()) && rec.desired()) {
                offline = rec;
            }
        }
        if (online == null || offline == null) {
            return new SyncSummary(SubscriptionSyncStatus.PENDING, null);
        }
        if (EventSubSubscriptionRepository.STATE_FAILED.equals(online.state())
                || EventSubSubscriptionRepository.STATE_REVOKED.equals(online.state())) {
            return new SyncSummary(SubscriptionSyncStatus.FAILED, online.lastError());
        }
        if (EventSubSubscriptionRepository.STATE_FAILED.equals(offline.state())
                || EventSubSubscriptionRepository.STATE_REVOKED.equals(offline.state())) {
            return new SyncSummary(SubscriptionSyncStatus.FAILED, offline.lastError());
        }
        if (EventSubSubscriptionRepository.STATE_ENABLED.equals(online.state())
                && EventSubSubscriptionRepository.STATE_ENABLED.equals(offline.state())) {
            return new SyncSummary(SubscriptionSyncStatus.ACTIVE, null);
        }
        String err = online.lastError() != null ? online.lastError() : offline.lastError();
        return new SyncSummary(SubscriptionSyncStatus.PENDING, err);
    }

    private Precheck precheck(GuildActor actor, String guildId, @Nullable UUID expectedEnrollment) {
        return runBounded(readTransactions, () -> {
            if (actor instanceof GuildActor.Dashboard dashboard) {
                if (!configurations.hasActiveDashboardSession(
                        dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant())) {
                    return new Precheck.Rejected(staleSession());
                }
                var claim = configurations.findClaim(dashboard.accountId(), guildId);
                ClaimCheck checked = validateClaim(claim, expectedEnrollment);
                if (checked instanceof ClaimCheck.Rejected(var outcome)) {
                    return new Precheck.Rejected(outcome);
                }
                return new Precheck.Valid(((ClaimCheck.Valid) checked).claim().applicationId());
            }
            if (!configuredGuilds.contains(guildId)) {
                return new Precheck.Rejected(guildNotConfigured());
            }
            return new Precheck.Valid(null);
        }, () -> new Precheck.Rejected(storageUnavailable()));
    }

    private Inspection inspectAndAuthorize(GuildActor actor, String guildId,
                                           @Nullable String expectedApplicationId,
                                           NotificationGuildDirectory directory) {
        NotificationGuildDirectory.LookupResult lookup;
        try {
            lookup = directory.inspect(guildId, expectedApplicationId);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Twitch notification storage read failed during Discord lookup", failure);
            return new Inspection.Rejected(storageUnavailable());
        }
        NotificationGuildDirectory.GuildView guildView;
        switch (lookup) {
            case NotificationGuildDirectory.LookupResult.Absent _ -> {
                return new Inspection.Rejected(botAbsent());
            }
            case NotificationGuildDirectory.LookupResult.Unavailable _ -> {
                return new Inspection.Rejected(discordUnavailable());
            }
            case NotificationGuildDirectory.LookupResult.Present(var present) -> guildView = present;
        }
        return switch (actor) {
            case GuildActor.Dashboard dashboard -> {
                if (!guildView.ownerId().equals(dashboard.discordId())) {
                    yield new Inspection.Rejected(notOwner());
                }
                yield new Inspection.Valid(guildView);
            }
            case GuildActor.Discord discord -> {
                boolean allowed = guildView.ownerId().equals(discord.discordId())
                        || guildView.isAdministrator(discord.discordId());
                if (!allowed) {
                    yield new Inspection.Rejected(notAuthorized());
                }
                yield new Inspection.Valid(guildView);
            }
        };
    }

    private TxAuth verifyInTransaction(GuildActor actor, String guildId,
                                       @Nullable UUID expectedEnrollment, boolean lockForWrite) {
        return switch (actor) {
            case GuildActor.Discord discord -> {
                if (!configuredGuilds.contains(guildId)) {
                    yield new TxAuth.Rejected(guildNotConfigured());
                }
                UUID targetEnrollment = expectedEnrollment != null ? expectedEnrollment : discord.enrollment();
                boolean active = lockForWrite
                        ? configurations.lockActiveEnrollment(guildId, targetEnrollment).isPresent()
                        : targetEnrollment.equals(configuredGuilds.enrollment(guildId));
                if (!active) {
                    yield new TxAuth.Rejected(guildNotConfigured());
                }
                yield new TxAuth.Valid(targetEnrollment);
            }
            case GuildActor.Dashboard dashboard -> {
                if (lockForWrite) {
                    if (configurations.lockDashboardAccount(
                            dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant())
                            .isEmpty()) {
                        yield new TxAuth.Rejected(staleSession());
                    }
                    ClaimCheck checked = validateClaim(
                            configurations.lockClaim(dashboard.accountId(), guildId), expectedEnrollment);
                    if (checked instanceof ClaimCheck.Rejected(var outcome)) {
                        yield new TxAuth.Rejected(outcome);
                    }
                    UUID activeEnrollment = ((ClaimCheck.Valid) checked).claim().enrollment();
                    if (configurations.owned(guildId, dashboard.accountId(), activeEnrollment).isEmpty()) {
                        yield new TxAuth.Rejected(guildNotActive());
                    }
                    yield new TxAuth.Valid(activeEnrollment);
                } else {
                    if (!configurations.hasActiveDashboardSession(
                            dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant())) {
                        yield new TxAuth.Rejected(staleSession());
                    }
                    ClaimCheck checked = validateClaim(
                            configurations.findClaim(dashboard.accountId(), guildId), expectedEnrollment);
                    if (checked instanceof ClaimCheck.Rejected(var outcome)) {
                        yield new TxAuth.Rejected(outcome);
                    }
                    yield new TxAuth.Valid(((ClaimCheck.Valid) checked).claim().enrollment());
                }
            }
        };
    }

    private static ClaimCheck validateClaim(Optional<GuildConfigurationRepository.ClaimInfo> claim,
                                            @Nullable UUID expectedEnrollment) {
        if (claim.isEmpty()) {
            return new ClaimCheck.Rejected(notEnrolled());
        }
        var info = claim.get();
        if (!"ACTIVE".equals(info.state())) {
            return new ClaimCheck.Rejected(guildNotActive());
        }
        if (expectedEnrollment != null && !expectedEnrollment.equals(info.enrollment())) {
            return new ClaimCheck.Rejected(staleEnrollment());
        }
        return new ClaimCheck.Valid(info);
    }

    private static @Nullable String normalizeLoginInput(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("@")) {
            trimmed = trimmed.substring(1);
        }
        if (!TwitchNotificationConstants.TWITCH_LOGIN_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        return trimmed.toLowerCase(java.util.Locale.ROOT);
    }

    private static @Nullable String normalizeOptionalMessage(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String normalized = raw
                .replace("\r\n", "\n")
                .replace("\\r\\n", "\n")
                .replace("\\n", "\n")
                .trim();
        if (normalized.length() > TwitchNotificationConstants.MAX_MESSAGE_LENGTH) {
            return null;
        }
        return normalized;
    }

    private static @Nullable String normalizeOptionalId(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Twitch notification storage operation failed", failure);
            return onFailure.get();
        }
    }

    private static GuildOperationOutcome<SettingsView> invalidChannel() {
        return new GuildOperationOutcome.ValidationFailed<>(
                "invalid_channel", "Choose an existing text or announcement channel in this guild.");
    }

    private static GuildOperationOutcome<SettingsView> invalidRole() {
        return new GuildOperationOutcome.ValidationFailed<>(
                "invalid_role", "Choose an existing guild role or @everyone.");
    }

    private static GuildOperationOutcome<SettingsView> notFollowed(String target) {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "not_followed",
                "Twitch channel '" + target + "' is not followed in this guild.");
    }

    private static GuildOperationOutcome<SettingsView> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>("stale_session", "Your session expired. Sign in again.");
    }

    private static GuildOperationOutcome<SettingsView> notOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "not_guild_owner",
                "Only the current guild owner can manage Twitch notifications from the dashboard.");
    }

    private static GuildOperationOutcome<SettingsView> notAuthorized() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                "not_guild_administrator",
                "Only the guild owner or a Discord administrator can manage Twitch notifications.");
    }

    private static GuildOperationOutcome<SettingsView> notEnrolled() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_ENROLLED,
                "guild_not_enrolled",
                "This guild is not enrolled on your account.");
    }

    private static GuildOperationOutcome<SettingsView> botAbsent() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.BOT_ABSENT,
                "bot_absent",
                "Bot is not installed in this guild. Invite it again to manage Twitch notifications.");
    }

    private static GuildOperationOutcome<SettingsView> guildNotActive() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                "guild_not_active",
                "This guild is not currently active.");
    }

    private static GuildOperationOutcome<SettingsView> guildNotConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                "guild_not_configured",
                "Use this command in a configured guild.");
    }

    private static GuildOperationOutcome<SettingsView> staleEnrollment() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_ENROLLMENT,
                "stale_enrollment",
                "Guild enrollment changed. Reload and try again.");
    }

    private static GuildOperationOutcome<SettingsView> staleSettings() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS,
                "stale_settings",
                "Followed channel settings changed. Reload and try again.");
    }

    private static GuildOperationOutcome<SettingsView> discordUnavailable() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.DISCORD,
                "discord_unavailable",
                "Discord is temporarily unavailable. Try again.");
    }

    private static GuildOperationOutcome<SettingsView> storageUnavailable() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.STORAGE,
                "storage_unavailable",
                "Settings storage is temporarily unavailable. Try again.");
    }

    private record SyncSummary(SubscriptionSyncStatus status, @Nullable String error) {}

    private sealed interface Precheck {
        record Valid(@Nullable String expectedApplicationId) implements Precheck {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements Precheck {}
    }

    private sealed interface Inspection {
        record Valid(NotificationGuildDirectory.GuildView guild) implements Inspection {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements Inspection {}
    }

    private sealed interface TxAuth {
        record Valid(UUID enrollment) implements TxAuth {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements TxAuth {}
    }

    private sealed interface ClaimCheck {
        record Valid(GuildConfigurationRepository.ClaimInfo claim) implements ClaimCheck {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements ClaimCheck {}
    }
}
