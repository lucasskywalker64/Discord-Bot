package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.CustomRewardsHttpResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.HelixCustomReward;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.AddCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.AvailableRewardView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.CatalogStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ChatStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ConfiguredRewardView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.EditCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ListQuery;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.RemoveCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerState;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerSummary;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatusView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.ActiveStreamerContext;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.ChatStateRow;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.CheckInRewardRecord;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.BroadcasterVipSummary;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
public class CheckInRewardHandler {

    private static final Logger log = LoggerFactory.getLogger(CheckInRewardHandler.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final GuildConfigurationRepository configurations;
    private final CheckInRewardRepository rewards;
    private final TwitchVipRepository vips;
    private final EventSubSubscriptionRepository subscriptions;
    private final ConfiguredGuilds configuredGuilds;
    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final TwitchHelixClient helix;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;

    public CheckInRewardHandler(GuildConfigurationRepository configurations,
                                CheckInRewardRepository rewards,
                                TwitchVipRepository vips,
                                EventSubSubscriptionRepository subscriptions,
                                ConfiguredGuilds configuredGuilds,
                                InstallationConfigurationService installation,
                                TwitchGrants grants,
                                TwitchHelixClient helix,
                                PlatformTransactionManager transactionManager,
                                Clock clock) {
        this.configurations = configurations;
        this.rewards = rewards;
        this.vips = vips;
        this.subscriptions = subscriptions;
        this.configuredGuilds = configuredGuilds;
        this.installation = installation;
        this.grants = grants;
        this.helix = helix;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public GuildOperationOutcome<SettingsView> list(ListQuery query, CheckInGuildDirectory directory) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(directory, "directory");

        Inspection authorized = authorizeBeforeTx(query.actor(), query.guildId(), null, directory);
        if (authorized instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        String liveGuildOwnerId = ((Inspection.Valid) authorized).guild().ownerId();

        SnapshotOutcome loaded = runBounded(readTx, () -> {
            TxAuth verified = verifyInTransaction(query.actor(), query.guildId(), null, liveGuildOwnerId, false);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return new SnapshotOutcome.Rejected(outcome);
            }
            var auth = (TxAuth.Valid) verified;
            return new SnapshotOutcome.Loaded(loadDbSnapshot(query.guildId(), auth.enrollment(), auth.accountId()));
        }, () -> new SnapshotOutcome.Rejected(storageUnavailable()));
        if (loaded instanceof SnapshotOutcome.Rejected(var outcome)) {
            return outcome;
        }

        var snapshot = ((SnapshotOutcome.Loaded) loaded).snapshot();
        CatalogFetch catalog = fetchCatalogForSnapshot(snapshot);
        return new GuildOperationOutcome.Success<>(assembleView(snapshot, catalog));
    }

    public GuildOperationOutcome<SettingsView> add(AddCommand command, CheckInGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String rewardId = command.rewardId().trim();
        if (rewardId.isEmpty() || rewardId.length() > CheckInConstants.MAX_REWARD_ID_LENGTH) {
            return invalidRewardId();
        }
        var validation = validateModeSettings(
                command.mode(), command.vipEnabled(), command.requiredCount(), command.durationDays());
        if (validation != null) {
            return validation;
        }
        boolean effectiveVipEnabled = command.mode() == TrackingMode.CHECK_IN
                && !Boolean.FALSE.equals(command.vipEnabled());

        Inspection authorized = authorizeBeforeTx(
                command.actor(), command.guildId(), command.expectedEnrollment(), directory);
        if (authorized instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        String liveGuildOwnerId = ((Inspection.Valid) authorized).guild().ownerId();

        SnapshotOutcome preRead = runBounded(readTx, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), liveGuildOwnerId, false);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return new SnapshotOutcome.Rejected(outcome);
            }
            var auth = (TxAuth.Valid) verified;
            return new SnapshotOutcome.Loaded(loadDbSnapshot(command.guildId(), auth.enrollment(), auth.accountId()));
        }, () -> new SnapshotOutcome.Rejected(storageUnavailable()));
        if (preRead instanceof SnapshotOutcome.Rejected(var outcome)) {
            return outcome;
        }

        DbSnapshot preSnapshot = ((SnapshotOutcome.Loaded) preRead).snapshot();
        GuildOperationOutcome<SettingsView> streamerCheck = validateMutableStreamer(
                preSnapshot, command.expectedStreamerBindingId());
        if (streamerCheck != null) {
            return streamerCheck;
        }
        if (!preSnapshot.twitchEnabled()) {
            return twitchDisabled();
        }
        var streamer = Objects.requireNonNull(preSnapshot.streamer());
        if (!streamer.redemptionsCapabilityReady()) {
            return reauthorizationRequired();
        }

        CatalogFetch catalog = fetchCustomRewards(streamer.grantId(), streamer.twitchUserId());
        if (catalog.status() != CatalogStatus.AVAILABLE) {
            return switch (catalog.status()) {
                case NOT_AFFILIATE -> notAffiliate();
                case REAUTHORIZATION_REQUIRED -> reauthorizationRequired();
                case TWITCH_DISABLED -> twitchDisabled();
                case UNAVAILABLE, NO_STREAMER, AVAILABLE ->
                        twitchUnavailable(catalog.message() != null
                                ? catalog.message()
                                : "Twitch is temporarily unavailable. Try again.");
            };
        }

        HelixCustomReward selected = catalog.rewards().stream()
                .filter(r -> r.id().equals(rewardId))
                .findFirst()
                .orElse(null);
        if (selected == null) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_reward",
                    "Selected Twitch Channel Points reward was not found for the connected streamer.");
        }

        // The Twitch catalog request can outlast the initial Discord ownership lookup.
        Inspection stillAuthorized = authorizeBeforeTx(
                command.actor(), command.guildId(), command.expectedEnrollment(), directory);
        if (stillAuthorized instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        String currentGuildOwnerId = ((Inspection.Valid) stillAuthorized).guild().ownerId();

        SnapshotOutcome written = runBounded(writeTx, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), currentGuildOwnerId, true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return new SnapshotOutcome.Rejected(outcome);
            }
            var auth = (TxAuth.Valid) verified;
            var currentStreamerOpt = rewards.findStreamerForAccount(auth.accountId(), true);
            if (rewards.hasTransitioningStreamer(auth.accountId())) {
                return new SnapshotOutcome.Rejected(streamerTransitioning());
            }
            if (currentStreamerOpt.isEmpty() || !"ACTIVE".equals(currentStreamerOpt.get().state())) {
                return new SnapshotOutcome.Rejected(noActiveStreamer());
            }
            var currentStreamer = currentStreamerOpt.get();
            if (!currentStreamer.bindingId().equals(command.expectedStreamerBindingId())) {
                return new SnapshotOutcome.Rejected(streamerChanged());
            }
            if (rewards.lockReward(currentStreamer.twitchUserId(), selected.id()).isPresent()) {
                return new SnapshotOutcome.Rejected(alreadyConfigured());
            }
            if (rewards.countByBroadcaster(currentStreamer.twitchUserId())
                    >= CheckInRewardRepository.MAX_REWARDS_PER_BROADCASTER) {
                return new SnapshotOutcome.Rejected(rewardLimitReached());
            }
            Instant now = clock.instant();
            if (!rewards.insertIfAbsent(
                    currentStreamer.twitchUserId(),
                    selected.id(),
                    selected.title(),
                    command.mode(),
                    effectiveVipEnabled,
                    command.requiredCount(),
                    command.durationDays(),
                    now)) {
                return new SnapshotOutcome.Rejected(alreadyConfigured());
            }
            subscriptions.ensureDesired(
                    CheckInConstants.EVENT_REDEMPTION_ADD,
                    CheckInConstants.EVENT_VERSION_1,
                    currentStreamer.twitchUserId(),
                    Map.of("broadcaster_user_id", currentStreamer.twitchUserId()),
                    now);
            return new SnapshotOutcome.Loaded(loadDbSnapshot(command.guildId(), auth.enrollment(), auth.accountId()));
        }, () -> new SnapshotOutcome.Rejected(storageUnavailable()));
        if (written instanceof SnapshotOutcome.Rejected(var outcome)) {
            return outcome;
        }

        return new GuildOperationOutcome.Success<>(
                assembleView(((SnapshotOutcome.Loaded) written).snapshot(), catalog));
    }

    public GuildOperationOutcome<SettingsView> edit(EditCommand command, CheckInGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String rewardId = command.rewardId().trim();
        if (rewardId.isEmpty() || rewardId.length() > CheckInConstants.MAX_REWARD_ID_LENGTH) {
            return invalidRewardId();
        }
        var validation = validateModeSettings(
                command.mode(), command.vipEnabled(), command.requiredCount(), command.durationDays());
        if (validation != null) {
            return validation;
        }
        boolean effectiveVipEnabled = command.mode() == TrackingMode.CHECK_IN
                && !Boolean.FALSE.equals(command.vipEnabled());

        Inspection authorized = authorizeBeforeTx(
                command.actor(), command.guildId(), command.expectedEnrollment(), directory);
        if (authorized instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        String liveGuildOwnerId = ((Inspection.Valid) authorized).guild().ownerId();

        SnapshotOutcome written = runBounded(writeTx, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), liveGuildOwnerId, true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return new SnapshotOutcome.Rejected(outcome);
            }
            var auth = (TxAuth.Valid) verified;
            var currentStreamerOpt = rewards.findStreamerForAccount(auth.accountId(), true);
            if (rewards.hasTransitioningStreamer(auth.accountId())) {
                return new SnapshotOutcome.Rejected(streamerTransitioning());
            }
            if (currentStreamerOpt.isEmpty() || !"ACTIVE".equals(currentStreamerOpt.get().state())) {
                return new SnapshotOutcome.Rejected(noActiveStreamer());
            }
            var currentStreamer = currentStreamerOpt.get();
            if (!command.expectedStreamerBindingId().equals(currentStreamer.bindingId())) {
                return new SnapshotOutcome.Rejected(streamerChanged());
            }
            var existingOpt = rewards.lockReward(currentStreamer.twitchUserId(), rewardId);
            if (existingOpt.isEmpty()) {
                return new SnapshotOutcome.Rejected(rewardNotConfigured());
            }
            var existing = existingOpt.get();
            if (command.expectedVersion() != existing.version()) {
                return new SnapshotOutcome.Rejected(staleSettings());
            }
            rewards.update(existing, command.mode(), effectiveVipEnabled,
                    command.requiredCount(), command.durationDays(), clock.instant());
            return new SnapshotOutcome.Loaded(loadDbSnapshot(command.guildId(), auth.enrollment(), auth.accountId()));
        }, () -> new SnapshotOutcome.Rejected(storageUnavailable()));
        if (written instanceof SnapshotOutcome.Rejected(var outcome)) {
            return outcome;
        }

        var snapshot = ((SnapshotOutcome.Loaded) written).snapshot();
        CatalogFetch catalog = fetchCatalogForSnapshot(snapshot);
        return new GuildOperationOutcome.Success<>(assembleView(snapshot, catalog));
    }

    public GuildOperationOutcome<SettingsView> remove(RemoveCommand command, CheckInGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        String rewardId = command.rewardId().trim();
        if (rewardId.isEmpty() || rewardId.length() > CheckInConstants.MAX_REWARD_ID_LENGTH) {
            return invalidRewardId();
        }

        Inspection authorized = authorizeBeforeTx(
                command.actor(), command.guildId(), command.expectedEnrollment(), directory);
        if (authorized instanceof Inspection.Rejected(var outcome)) {
            return outcome;
        }
        String liveGuildOwnerId = ((Inspection.Valid) authorized).guild().ownerId();

        SnapshotOutcome written = runBounded(writeTx, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), liveGuildOwnerId, true);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return new SnapshotOutcome.Rejected(outcome);
            }
            var auth = (TxAuth.Valid) verified;
            var currentStreamerOpt = rewards.findStreamerForAccount(auth.accountId(), true);
            if (rewards.hasTransitioningStreamer(auth.accountId())) {
                return new SnapshotOutcome.Rejected(streamerTransitioning());
            }
            if (currentStreamerOpt.isEmpty() || !"ACTIVE".equals(currentStreamerOpt.get().state())) {
                return new SnapshotOutcome.Rejected(noActiveStreamer());
            }
            var currentStreamer = currentStreamerOpt.get();
            if (!command.expectedStreamerBindingId().equals(currentStreamer.bindingId())) {
                return new SnapshotOutcome.Rejected(streamerChanged());
            }
            var existingOpt = rewards.lockReward(currentStreamer.twitchUserId(), rewardId);
            if (existingOpt.isEmpty()) {
                return new SnapshotOutcome.Rejected(rewardNotConfigured());
            }
            var existing = existingOpt.get();
            if (command.expectedVersion() != existing.version()) {
                return new SnapshotOutcome.Rejected(staleSettings());
            }
            rewards.delete(currentStreamer.twitchUserId(), rewardId);
            return new SnapshotOutcome.Loaded(loadDbSnapshot(command.guildId(), auth.enrollment(), auth.accountId()));
        }, () -> new SnapshotOutcome.Rejected(storageUnavailable()));
        if (written instanceof SnapshotOutcome.Rejected(var outcome)) {
            return outcome;
        }

        var snapshot = ((SnapshotOutcome.Loaded) written).snapshot();
        CatalogFetch catalog = fetchCatalogForSnapshot(snapshot);
        return new GuildOperationOutcome.Success<>(assembleView(snapshot, catalog));
    }

    private DbSnapshot loadDbSnapshot(String guildId, UUID enrollment, UUID accountId) {
        var oauthSettings = installation.twitchOAuthSettings();
        var eventSubSettings = installation.twitchEventSubSettings();
        boolean twitchEnabled = oauthSettings.enabled()
                && oauthSettings.clientId() != null
                && oauthSettings.clientSecret() != null;
        String activeClientId = twitchEnabled ? oauthSettings.clientId() : null;

        boolean transitioning = rewards.hasTransitioningStreamer(accountId);
        var streamerOpt = rewards.findStreamerForAccount(accountId, false);
        if (streamerOpt.isEmpty()) {
            return new DbSnapshot(guildId, enrollment, twitchEnabled, eventSubSettings.isReady(),
                    StreamerState.NONE, null, ChatStatus.NOT_CONFIGURED, null,
                    SubscriptionSyncStatus.DISABLED, null,
                    new VipStatusView(VipStatus.NO_STREAMER, null, 0, 0, 0, null, null, null),
                    List.of());
        }
        ActiveStreamerContext row = streamerOpt.get();
        StreamerState state = transitioning || !"ACTIVE".equals(row.state())
                ? StreamerState.TRANSITIONING
                : StreamerState.ACTIVE;

        boolean clientMismatch = activeClientId != null && !Objects.equals(row.grantClientId(), activeClientId);
        boolean grantHealthy = !clientMismatch && row.grantStatus() == TwitchGrants.Status.ACTIVE;
        String effectiveReason = clientMismatch ? "CLIENT_CHANGED" : row.grantStatusReason();
        boolean redemptionsReady = grantHealthy
                && TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(row.scopes());
        boolean vipManagementReady = grantHealthy
                && TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(row.scopes());
        boolean reauthRequired = !redemptionsReady || !vipManagementReady;

        var streamer = new StreamerInfo(
                row.bindingId(),
                row.twitchUserId(),
                row.login(),
                row.grantId(),
                reauthRequired,
                effectiveReason,
                redemptionsReady,
                vipManagementReady);

        List<CheckInRewardRecord> configured = rewards.findByBroadcaster(row.twitchUserId());
        var chatSummary = computeChatStatus(
                twitchEnabled, activeClientId, rewards.findChatState(accountId, row.bindingId()).orElse(null));
        var eventSubSummary = computeEventSubStatus(
                eventSubSettings.isReady(), state, redemptionsReady,
                subscriptions.findByBroadcasterIds(List.of(row.twitchUserId())));
        BroadcasterVipSummary vipSummary = state == StreamerState.ACTIVE
                ? vips.summarizeForBroadcaster(row.twitchUserId(), row.bindingId(), clock.instant())
                : null;
        VipStatusView vipStatus = computeVipStatus(twitchEnabled, state, streamer, grantHealthy, vipSummary);

        return new DbSnapshot(guildId, enrollment, twitchEnabled, eventSubSettings.isReady(),
                state, streamer, chatSummary.status(), chatSummary.detail(),
                eventSubSummary.status(), eventSubSummary.error(), vipStatus, configured);
    }

    private CatalogFetch fetchCatalogForSnapshot(DbSnapshot snapshot) {
        if (snapshot.streamerState() != StreamerState.ACTIVE || snapshot.streamer() == null) {
            return new CatalogFetch(CatalogStatus.NO_STREAMER, null, List.of());
        }
        if (!snapshot.twitchEnabled()) {
            return new CatalogFetch(CatalogStatus.TWITCH_DISABLED,
                    "Twitch integration is currently disabled by the installation administrator.", List.of());
        }
        if (!snapshot.streamer().redemptionsCapabilityReady()) {
            return new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                    "Reauthorize your primary Twitch streamer with Channel Points redemption permission to load custom rewards.",
                    List.of());
        }
        return fetchCustomRewards(snapshot.streamer().grantId(), snapshot.streamer().twitchUserId());
    }

    private CatalogFetch fetchCustomRewards(UUID grantId, String broadcasterUserId) {
        var token = grants.accessToken(grantId);
        if (!(token instanceof TokenResult.Available(var clientId, var accessToken, var scopes))) {
            return mapTokenFailureToCatalog(token);
        }
        if (!TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(scopes)) {
            return new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                    "Primary Twitch streamer grant is missing the Channel Points redemptions scope. Reauthorize to continue.",
                    List.of());
        }

        var first = helix.listCustomRewards(clientId, accessToken, broadcasterUserId);
        if (!(first instanceof CustomRewardsHttpResult.Unauthorized)) {
            return mapHttpResultToCatalog(first);
        }

        var refreshed = grants.forceRefresh(grantId, accessToken);
        if (!(refreshed instanceof TokenResult.Available(var refreshedClientId, var refreshedToken, var refreshedScopes))) {
            return mapTokenFailureToCatalog(refreshed);
        }
        if (!TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(refreshedScopes)) {
            return new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                    "Primary Twitch streamer grant is missing the Channel Points redemptions scope. Reauthorize to continue.",
                    List.of());
        }

        var retry = helix.listCustomRewards(refreshedClientId, refreshedToken, broadcasterUserId);
        if (retry instanceof CustomRewardsHttpResult.Unauthorized) {
            var verified = grants.verifyRejectedToken(grantId, refreshedToken);
            if (verified instanceof TokenResult.Available(_, _, var verifiedScopes)) {
                if (!TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(verifiedScopes)) {
                    return new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                            "Primary Twitch streamer grant is missing the Channel Points redemptions scope. Reauthorize to continue.",
                            List.of());
                }
                return new CatalogFetch(CatalogStatus.UNAVAILABLE,
                        "Twitch rejected the custom rewards request temporarily. Try again.", List.of());
            }
            return mapTokenFailureToCatalog(verified);
        }
        return mapHttpResultToCatalog(retry);
    }

    private static CatalogFetch mapTokenFailureToCatalog(TokenResult result) {
        return switch (result) {
            case TokenResult.Paused _ -> new CatalogFetch(CatalogStatus.TWITCH_DISABLED,
                    "Twitch integration is currently disabled by the installation administrator.", List.of());
            case TokenResult.ReauthorizationRequired _ -> new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                    "Primary Twitch streamer authorization expired or was revoked. Reauthorize to manage tracked rewards.",
                    List.of());
            case TokenResult.NotFound _ -> new CatalogFetch(CatalogStatus.NO_STREAMER,
                    "No active primary Twitch streamer grant was found.", List.of());
            case TokenResult.TemporarilyUnavailable _ -> new CatalogFetch(CatalogStatus.UNAVAILABLE,
                    "Twitch is temporarily unavailable while refreshing authorization. Try again.", List.of());
            case TokenResult.Available _ -> throw new IllegalStateException("Unexpected available token");
        };
    }

    private static CatalogFetch mapHttpResultToCatalog(CustomRewardsHttpResult result) {
        return switch (result) {
            case CustomRewardsHttpResult.Ok(var rewards) -> new CatalogFetch(CatalogStatus.AVAILABLE, null, rewards);
            case CustomRewardsHttpResult.Forbidden _ -> new CatalogFetch(CatalogStatus.NOT_AFFILIATE,
                    "Channel Points custom rewards are only available to Twitch Affiliates and Partners.",
                    List.of());
            case CustomRewardsHttpResult.Unavailable(var message) ->
                    new CatalogFetch(CatalogStatus.UNAVAILABLE, message, List.of());
            case CustomRewardsHttpResult.Unauthorized _ ->
                    new CatalogFetch(CatalogStatus.REAUTHORIZATION_REQUIRED,
                            "Primary Twitch streamer authorization is required to load custom rewards.", List.of());
        };
    }

    private static SettingsView assembleView(DbSnapshot snapshot, CatalogFetch catalog) {
        Map<String, HelixCustomReward> liveById = new LinkedHashMap<>();
        for (var reward : catalog.rewards()) {
            liveById.put(reward.id(), reward);
        }
        Set<String> configuredIds = snapshot.configured().stream()
                .map(CheckInRewardRecord::rewardId)
                .collect(Collectors.toSet());

        boolean verifiedCatalog = catalog.status() == CatalogStatus.AVAILABLE;
        List<ConfiguredRewardView> configuredViews = snapshot.configured().stream()
                .map(rec -> {
                    HelixCustomReward live = liveById.get(rec.rewardId());
                    boolean missingOnTwitch = verifiedCatalog && live == null;
                    String title = live != null ? live.title() : rec.rewardTitle();
                    boolean enabled = live != null ? live.enabled() : !missingOnTwitch;
                    boolean paused = live != null && live.paused();
                    return new ConfiguredRewardView(
                            rec.rewardId(),
                            title,
                            rec.mode(),
                            rec.vipEnabled(),
                            rec.requiredCount(),
                            rec.durationDays(),
                            rec.version(),
                            missingOnTwitch,
                            enabled,
                            paused);
                })
                .sorted(Comparator.comparing(ConfiguredRewardView::title, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(ConfiguredRewardView::rewardId))
                .toList();

        List<AvailableRewardView> availableViews = verifiedCatalog
                ? catalog.rewards().stream()
                        .map(r -> new AvailableRewardView(
                                r.id(), r.title(), r.cost(), r.enabled(), r.paused(), configuredIds.contains(r.id())))
                        .sorted(Comparator.comparing(AvailableRewardView::title, String.CASE_INSENSITIVE_ORDER)
                                .thenComparing(AvailableRewardView::rewardId))
                        .toList()
                : List.of();

        StreamerSummary streamerSummary = snapshot.streamer() == null ? null : new StreamerSummary(
                snapshot.streamer().bindingId(),
                snapshot.streamer().twitchUserId(),
                snapshot.streamer().login(),
                snapshot.streamer().reauthorizationRequired(),
                snapshot.streamer().reauthorizationReason(),
                snapshot.streamer().redemptionsCapabilityReady(),
                snapshot.streamer().vipManagementCapabilityReady());

        return new SettingsView(
                snapshot.guildId(),
                snapshot.enrollment(),
                snapshot.twitchEnabled(),
                snapshot.streamerState(),
                streamerSummary,
                snapshot.chatStatus(),
                snapshot.chatDetail(),
                snapshot.eventSubStatus(),
                snapshot.eventSubError(),
                catalog.status(),
                catalog.message(),
                snapshot.vipStatus(),
                availableViews,
                configuredViews);
    }

    private static @Nullable GuildOperationOutcome<SettingsView> validateMutableStreamer(
            DbSnapshot snapshot, UUID expectedStreamerBindingId) {
        if (snapshot.streamerState() == StreamerState.TRANSITIONING) {
            return streamerTransitioning();
        }
        if (snapshot.streamerState() != StreamerState.ACTIVE || snapshot.streamer() == null) {
            return noActiveStreamer();
        }
        if (!expectedStreamerBindingId.equals(snapshot.streamer().bindingId())) {
            return streamerChanged();
        }
        return null;
    }

    private static ChatSummary computeChatStatus(boolean twitchEnabled,
                                                 @Nullable String activeClientId,
                                                 @Nullable ChatStateRow chat) {
        if (!twitchEnabled) {
            return new ChatSummary(ChatStatus.TWITCH_DISABLED,
                    "Twitch integration is currently disabled by the installation administrator.");
        }
        if (chat == null) {
            return new ChatSummary(ChatStatus.NOT_CONFIGURED,
                    "No Twitch chat account is assigned. Redemption counts are still recorded, "
                            + "but chat responses require an assigned chat account.");
        }
        if (chat.mode() == ChatAssignments.ChatMode.SHARED && !Boolean.TRUE.equals(chat.sharedEnabled())) {
            return new ChatSummary(ChatStatus.DISABLED_BY_ADMIN,
                    "The administrator-provided chat account is disabled. Chat responses are paused until re-enabled "
                            + "or another chat mode is selected.");
        }
        boolean clientMismatch = activeClientId != null && !Objects.equals(chat.grantClientId(), activeClientId);
        boolean healthy = !clientMismatch
                && chat.grantStatus() == TwitchGrants.Status.ACTIVE
                && TwitchCapability.CHAT_SEND.isSatisfiedBy(chat.scopes());
        if (!healthy) {
            String message = chat.mode() == ChatAssignments.ChatMode.SHARED
                    ? "The administrator-provided chat account requires administrator reauthorization. "
                            + "Chat responses are paused until restored."
                    : "The assigned Twitch chat account requires reauthorization before chat responses can be sent.";
            return new ChatSummary(ChatStatus.REAUTHORIZATION_REQUIRED, message);
        }
        return new ChatSummary(ChatStatus.READY, null);
    }

    private static VipStatusView computeVipStatus(boolean twitchEnabled,
                                                  StreamerState state,
                                                  StreamerInfo streamer,
                                                  boolean grantHealthy,
                                                  @Nullable BroadcasterVipSummary summary) {
        int activeManaged = summary == null ? 0 : summary.activeManagedVipCount();
        int pendingGrants = summary == null ? 0 : summary.pendingGrantRetries();
        int pendingExpirations = summary == null ? 0 : summary.pendingExpirationRetries();
        boolean reconcilePending = summary != null && summary.reconcilePending();
        String failureCode = summary == null ? null : summary.lastFailureCode();
        String failureMessage = summary == null ? null : summary.lastFailureMessage();
        Instant failureAt = summary == null ? null : summary.lastFailureAt();

        if (state != StreamerState.ACTIVE) {
            return new VipStatusView(VipStatus.NO_STREAMER, null, activeManaged, pendingGrants, pendingExpirations,
                    null, null, null);
        }
        if (!twitchEnabled) {
            return new VipStatusView(VipStatus.TWITCH_DISABLED,
                    "Twitch integration is currently disabled by the installation administrator.",
                    activeManaged, pendingGrants, pendingExpirations, failureCode, failureMessage, failureAt);
        }
        if (!streamer.vipManagementCapabilityReady()) {
            if (!grantHealthy) {
                return new VipStatusView(VipStatus.REAUTHORIZATION_REQUIRED,
                        TwitchVipWorker.MSG_REAUTH_REQUIRED,
                        activeManaged, pendingGrants, pendingExpirations,
                        TwitchVipRepository.FAILURE_REAUTH_REQUIRED, TwitchVipWorker.MSG_REAUTH_REQUIRED, failureAt);
            }
            return new VipStatusView(VipStatus.CAPABILITY_MISSING,
                    TwitchVipWorker.MSG_MISSING_CAPABILITY,
                    activeManaged, pendingGrants, pendingExpirations,
                    TwitchVipRepository.FAILURE_MISSING_CAPABILITY, TwitchVipWorker.MSG_MISSING_CAPABILITY, failureAt);
        }
        if (failureCode != null && failureMessage != null) {
            return new VipStatusView(VipStatus.FAILED, failureMessage,
                    activeManaged, pendingGrants, pendingExpirations, failureCode, failureMessage, failureAt);
        }
        if (pendingGrants > 0 || pendingExpirations > 0 || reconcilePending) {
            String detail = reconcilePending
                    ? "Reconciling managed VIPs with Twitch."
                    : "Pending VIP actions are retrying automatically after a temporary Twitch failure.";
            return new VipStatusView(VipStatus.RETRYING, detail,
                    activeManaged, pendingGrants, pendingExpirations, null, null, null);
        }
        return new VipStatusView(VipStatus.READY, null, activeManaged, 0, 0, null, null, null);
    }

    private static SyncSummary computeEventSubStatus(boolean eventSubReady,
                                                     StreamerState streamerState,
                                                     boolean redemptionsReady,
                                                     List<SubscriptionRecord> records) {
        if (!eventSubReady || streamerState != StreamerState.ACTIVE || !redemptionsReady) {
            return new SyncSummary(SubscriptionSyncStatus.DISABLED, null);
        }
        SubscriptionRecord match = null;
        for (var rec : records) {
            if (CheckInConstants.EVENT_REDEMPTION_ADD.equals(rec.subscriptionType()) && rec.desired()) {
                match = rec;
                break;
            }
        }
        if (match == null) {
            return new SyncSummary(SubscriptionSyncStatus.PENDING, null);
        }
        if (EventSubSubscriptionRepository.STATE_FAILED.equals(match.state())
                || EventSubSubscriptionRepository.STATE_REVOKED.equals(match.state())) {
            return new SyncSummary(SubscriptionSyncStatus.FAILED, match.lastError());
        }
        if (EventSubSubscriptionRepository.STATE_ENABLED.equals(match.state())) {
            return new SyncSummary(SubscriptionSyncStatus.ACTIVE, null);
        }
        return new SyncSummary(SubscriptionSyncStatus.PENDING, match.lastError());
    }

    private Inspection authorizeBeforeTx(GuildActor actor,
                                         String guildId,
                                         @Nullable UUID expectedEnrollment,
                                         CheckInGuildDirectory directory) {
        Precheck precheck = precheck(actor, guildId, expectedEnrollment);
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return new Inspection.Rejected(outcome);
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();
        return inspectAndAuthorize(actor, guildId, expectedAppId, directory);
    }

    private Precheck precheck(GuildActor actor, String guildId, @Nullable UUID expectedEnrollment) {
        return runBounded(readTx, () -> {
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
                                           CheckInGuildDirectory directory) {
        CheckInGuildDirectory.LookupResult lookup;
        try {
            lookup = directory.inspect(guildId, expectedApplicationId);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Check-in reward storage read failed during Discord lookup", failure);
            return new Inspection.Rejected(storageUnavailable());
        }
        CheckInGuildDirectory.GuildView guildView;
        switch (lookup) {
            case CheckInGuildDirectory.LookupResult.Absent _ -> {
                return new Inspection.Rejected(botAbsent());
            }
            case CheckInGuildDirectory.LookupResult.Unavailable _ -> {
                return new Inspection.Rejected(discordUnavailable());
            }
            case CheckInGuildDirectory.LookupResult.Present(var present) -> guildView = present;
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
                                       @Nullable UUID expectedEnrollment,
                                       String liveGuildOwnerId,
                                       boolean lockForWrite) {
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
                var ownerOpt = rewards.findActiveGuildOwner(guildId, targetEnrollment);
                if (ownerOpt.isEmpty()) {
                    yield new TxAuth.Rejected(guildNotConfigured());
                }
                var owner = ownerOpt.get();
                if (!owner.discordId().equals(liveGuildOwnerId)) {
                    yield new TxAuth.Rejected(ownershipChanged());
                }
                yield new TxAuth.Valid(targetEnrollment, owner.accountId());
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
                    yield new TxAuth.Valid(activeEnrollment, dashboard.accountId());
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
                    yield new TxAuth.Valid(((ClaimCheck.Valid) checked).claim().enrollment(), dashboard.accountId());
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

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Check-in reward storage operation failed", failure);
            return onFailure.get();
        }
    }

    private static GuildOperationOutcome<SettingsView> invalidRewardId() {
        return new GuildOperationOutcome.ValidationFailed<>(
                "invalid_reward", "Select a valid Twitch Channel Points reward.");
    }

    private static @Nullable GuildOperationOutcome<SettingsView> validateModeSettings(
            TrackingMode mode, @Nullable Boolean vipEnabled,
            @Nullable Integer requiredCount, @Nullable Integer durationDays) {
        if (mode == TrackingMode.FIRST) {
            if (Boolean.TRUE.equals(vipEnabled) || requiredCount != null || durationDays != null) {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "unexpected_vip_settings", "FIRST tracking does not accept a threshold, VIP enablement, or VIP duration.");
            }
            return null;
        }
        if (requiredCount == null || requiredCount < 1) {
            return invalidRequiredCount();
        }
        if (durationDays == null || durationDays < 1) {
            return invalidDurationDays();
        }
        return null;
    }

    private static GuildOperationOutcome<SettingsView> invalidRequiredCount() {
        return new GuildOperationOutcome.ValidationFailed<>(
                "invalid_required_count", "Required redemptions must be at least 1.");
    }

    private static GuildOperationOutcome<SettingsView> invalidDurationDays() {
        return new GuildOperationOutcome.ValidationFailed<>(
                "invalid_duration_days", "VIP duration in days must be at least 1.");
    }

    private static GuildOperationOutcome<SettingsView> noActiveStreamer() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "no_active_streamer",
                "Connect an active primary Twitch streamer before configuring tracked rewards.");
    }

    private static GuildOperationOutcome<SettingsView> streamerTransitioning() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS,
                "streamer_transitioning",
                "Wait for the primary Twitch streamer transition to finish before changing tracked rewards.");
    }

    private static GuildOperationOutcome<SettingsView> streamerChanged() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS,
                "streamer_changed",
                "Your active primary Twitch streamer changed. Reload and try again.");
    }

    private static GuildOperationOutcome<SettingsView> reauthorizationRequired() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "reauthorization_required",
                "Reauthorize the primary Twitch streamer with Channel Points redemption permission to manage tracked rewards.");
    }

    private static GuildOperationOutcome<SettingsView> notAffiliate() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "not_affiliate",
                "Channel Points custom rewards are only available to Twitch Affiliates and Partners.");
    }

    private static GuildOperationOutcome<SettingsView> alreadyConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                "already_configured",
                "That reward is already configured for tracking.");
    }

    private static GuildOperationOutcome<SettingsView> rewardLimitReached() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                "reward_limit_reached",
                "At most " + CheckInRewardRepository.MAX_REWARDS_PER_BROADCASTER
                        + " tracked rewards can be configured per streamer. Remove unused or deleted rewards first.");
    }

    private static GuildOperationOutcome<SettingsView> ownershipChanged() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "guild_ownership_changed",
                "Guild ownership changed since enrollment. Detach or release the guild before managing Twitch tracked rewards.");
    }

    private static GuildOperationOutcome<SettingsView> rewardNotConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "reward_not_configured",
                "That check-in reward is not configured.");
    }

    private static GuildOperationOutcome<SettingsView> staleSettings() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS,
                "stale_settings",
                "Reward tracking settings changed. Reload and try again.");
    }

    private static GuildOperationOutcome<SettingsView> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>("stale_session", "Your session expired. Sign in again.");
    }

    private static GuildOperationOutcome<SettingsView> notOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "not_guild_owner",
                "Only the current guild owner can manage Twitch tracked rewards from the dashboard.");
    }

    private static GuildOperationOutcome<SettingsView> notAuthorized() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                "not_guild_administrator",
                "Only the guild owner or a Discord administrator can manage Twitch tracked rewards.");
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
                "Bot is not installed in this guild. Invite it again to manage Twitch tracked rewards.");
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

    private static GuildOperationOutcome<SettingsView> twitchDisabled() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.TWITCH,
                "twitch_disabled",
                "Twitch integration is currently disabled by the installation administrator.");
    }

    private static GuildOperationOutcome<SettingsView> twitchUnavailable(String message) {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.TWITCH,
                "twitch_unavailable",
                message);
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

    private record StreamerInfo(
            UUID bindingId,
            String twitchUserId,
            String login,
            UUID grantId,
            boolean reauthorizationRequired,
            @Nullable String reauthorizationReason,
            boolean redemptionsCapabilityReady,
            boolean vipManagementCapabilityReady
    ) {}

    private record DbSnapshot(
            String guildId,
            UUID enrollment,
            boolean twitchEnabled,
            boolean eventSubReady,
            StreamerState streamerState,
            @Nullable StreamerInfo streamer,
            ChatStatus chatStatus,
            @Nullable String chatDetail,
            SubscriptionSyncStatus eventSubStatus,
            @Nullable String eventSubError,
            VipStatusView vipStatus,
            List<CheckInRewardRecord> configured
    ) {}

    private record CatalogFetch(
            CatalogStatus status,
            @Nullable String message,
            List<HelixCustomReward> rewards
    ) {}

    private record ChatSummary(ChatStatus status, @Nullable String detail) {}

    private record SyncSummary(SubscriptionSyncStatus status, @Nullable String error) {}

    private sealed interface SnapshotOutcome {
        record Loaded(DbSnapshot snapshot) implements SnapshotOutcome {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements SnapshotOutcome {}
    }

    private sealed interface Precheck {
        record Valid(@Nullable String expectedApplicationId) implements Precheck {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements Precheck {}
    }

    private sealed interface Inspection {
        record Valid(CheckInGuildDirectory.GuildView guild) implements Inspection {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements Inspection {}
    }

    private sealed interface TxAuth {
        record Valid(UUID enrollment, UUID accountId) implements TxAuth {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements TxAuth {}
    }

    private sealed interface ClaimCheck {
        record Valid(GuildConfigurationRepository.ClaimInfo claim) implements ClaimCheck {}
        record Rejected(GuildOperationOutcome<SettingsView> outcome) implements ClaimCheck {}
    }
}
