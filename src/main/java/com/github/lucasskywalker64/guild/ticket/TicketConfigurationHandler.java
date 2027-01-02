package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class TicketConfigurationHandler {

    private static final Logger log = LoggerFactory.getLogger(TicketConfigurationHandler.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final GuildConfigurationRepository configurations;
    private final TicketRepository tickets;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;

    public TicketConfigurationHandler(GuildConfigurationRepository configurations,
                                      TicketRepository tickets,
                                      ConfiguredGuilds configuredGuilds,
                                      PlatformTransactionManager transactionManager,
                                      Clock clock) {
        this.configurations = configurations;
        this.tickets = tickets;
        this.configuredGuilds = configuredGuilds;
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public GuildOperationOutcome<TicketSettingsView> get(GetTicketSettingsQuery query, TicketGuildDirectory directory) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(directory, "directory");
        Precheck precheck = precheck(query.actor(), query.guildId(), null);
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(query.actor(), query.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        return runBounded(readTransactions, () -> {
            TxAuth verified = verifyInTransaction(query.actor(), query.guildId(), null, false);
            if (verified instanceof TxAuth.Rejected(var outcome)) {
                return propagateFailure(outcome);
            }
            UUID enrollment = ((TxAuth.Valid) verified).enrollment();
            var stored = tickets.findConfiguration(query.guildId()).orElse(null);
            return new GuildOperationOutcome.Success<>(buildView(query.guildId(), enrollment, stored, guildView,
                    null, null, null));
        }, TicketConfigurationHandler::storageUnavailable);
    }

    public GuildOperationOutcome<TicketSettingsView> setup(SetupTicketSettingsCommand command,
                                                           TicketGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        int maxOpen = command.maxOpenTicketsPerUser() == null
                ? TicketConstants.DEFAULT_MAX_OPEN_TICKETS
                : command.maxOpenTicketsPerUser();
        int autoClose = command.autoCloseAfterHours() == null
                ? TicketConstants.DEFAULT_AUTO_CLOSE_HOURS
                : command.autoCloseAfterHours();

        var validationError = validateInputs(
                command.categoryId(), command.supportRoleId(), command.logChannelId(),
                maxOpen, autoClose,
                command.introMessage(), command.panelTitle(), command.panelDescription());
        if (validationError != null) {
            return validationError;
        }

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var validPrecheck = (Precheck.Valid) precheck;
        String expectedAppId = validPrecheck.expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();
        if (validPrecheck.existingConfiguration() != null) {
            return alreadyConfigured();
        }

        var resourceError = validateSelectedResources(
                guildView, command.categoryId(), command.supportRoleId(), command.logChannelId());
        if (resourceError != null) {
            return resourceError;
        }

        String createdRoleId = null;
        String createdCategoryId = null;
        String createdLogChannelId = null;
        try {
            String supportRoleId = command.supportRoleId();
            if (supportRoleId == null) {
                var roleResult = directory.createSupportRole(
                        command.guildId(), expectedAppId, TicketConstants.DEFAULT_SUPPORT_ROLE_NAME);
                if (!(roleResult instanceof TicketGuildDirectory.ResourceResult.Created(var id))) {
                    return mapResourceFailure(roleResult, "Unable to create the default support role in Discord.", null, null);
                }
                supportRoleId = id;
                createdRoleId = id;
            }

            String categoryId = command.categoryId();
            if (categoryId == null) {
                var categoryResult = directory.createCategory(
                        command.guildId(), expectedAppId, TicketConstants.DEFAULT_CATEGORY_NAME, supportRoleId);
                if (!(categoryResult instanceof TicketGuildDirectory.ResourceResult.Created(var id))) {
                    cleanupDefaults(directory, command.guildId(), expectedAppId, null, null, createdRoleId);
                    return mapResourceFailure(categoryResult,
                            "Unable to create the default ticket category in Discord.",
                            "invalid_support_role",
                            "Choose an existing assignable role in this guild.");
                }
                categoryId = id;
                createdCategoryId = id;
            }

            String logChannelId = command.logChannelId();
            if (logChannelId == null) {
                var logResult = directory.createLogChannel(
                        command.guildId(), expectedAppId, categoryId, TicketConstants.DEFAULT_LOG_CHANNEL_NAME);
                if (!(logResult instanceof TicketGuildDirectory.ResourceResult.Created(var id))) {
                    cleanupDefaults(directory, command.guildId(), expectedAppId, null, createdCategoryId, createdRoleId);
                    return mapResourceFailure(logResult,
                            "Unable to create the default ticket log channel in Discord.",
                            "invalid_category",
                            "Choose an existing category in this guild.");
                }
                logChannelId = id;
                createdLogChannelId = id;
            }

            var config = new TicketConfiguration(
                    command.guildId(),
                    categoryId,
                    supportRoleId,
                    logChannelId,
                    maxOpen,
                    autoClose,
                    normalizeOptionalText(command.introMessage()),
                    normalizeOptionalText(command.panelTitle()),
                    normalizeOptionalText(command.panelDescription()),
                    1
            );

            String finalCreatedCategory = createdCategoryId;
            String finalCreatedRole = createdRoleId;
            String finalCreatedLog = createdLogChannelId;
            SetupCommit commit = runBounded(writeTransactions, () -> {
                TxAuth verified = verifyInTransaction(
                        command.actor(), command.guildId(), command.expectedEnrollment(), true);
                if (verified instanceof TxAuth.Rejected(var rejected)) {
                    return new SetupCommit.Failed(propagateFailure(rejected), null);
                }
                UUID enrollment = ((TxAuth.Valid) verified).enrollment();
                if (!tickets.insertConfigurationIfAbsent(config)) {
                    var winning = tickets.findConfiguration(command.guildId()).orElse(null);
                    return new SetupCommit.Failed(alreadyConfigured(), winning);
                }
                return new SetupCommit.Succeeded(buildView(
                        command.guildId(), enrollment, config, guildView,
                        finalCreatedCategory, finalCreatedRole, finalCreatedLog));
            }, SetupCommit.StorageFailure::new);

            return switch (commit) {
                case SetupCommit.Succeeded(var view) -> new GuildOperationOutcome.Success<>(view);
                case SetupCommit.Failed(var outcome, var winning) -> {
                    cleanupDefaultsPreserving(directory, command.guildId(), expectedAppId, winning,
                            createdLogChannelId, createdCategoryId, createdRoleId);
                    yield outcome;
                }
                case SetupCommit.StorageFailure _ -> {
                    cleanupDefaultsAfterStorageFailure(directory, command.guildId(), expectedAppId,
                            createdLogChannelId, createdCategoryId, createdRoleId);
                    yield storageUnavailable();
                }
            };
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Ticket setup storage failure", failure);
            cleanupDefaultsAfterStorageFailure(directory, command.guildId(), expectedAppId,
                    createdLogChannelId, createdCategoryId, createdRoleId);
            return storageUnavailable();
        }
    }

    public GuildOperationOutcome<TicketSettingsView> update(UpdateTicketSettingsCommand command,
                                                            TicketGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        var validationError = validateInputs(
                command.categoryId(), command.supportRoleId(), command.logChannelId(),
                command.maxOpenTicketsPerUser(), command.autoCloseAfterHours(),
                command.introMessageSpecified() ? command.introMessage() : null,
                command.panelTitleSpecified() ? command.panelTitle() : null,
                command.panelDescriptionSpecified() ? command.panelDescription() : null);
        if (validationError != null) {
            return validationError;
        }

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var validPrecheck = (Precheck.Valid) precheck;
        String expectedAppId = validPrecheck.expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();
        if (validPrecheck.existingConfiguration() == null) {
            return notConfigured();
        }

        var resourceError = validateSelectedResources(
                guildView, command.categoryId(), command.supportRoleId(), command.logChannelId());
        if (resourceError != null) {
            return resourceError;
        }

        return runBounded(writeTransactions, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), true);
            if (verified instanceof TxAuth.Rejected(var rejected)) {
                return propagateFailure(rejected);
            }
            UUID enrollment = ((TxAuth.Valid) verified).enrollment();
            var existingOpt = tickets.findConfiguration(command.guildId());
            if (existingOpt.isEmpty()) {
                return notConfigured();
            }
            var existing = existingOpt.get();
            if (command.expectedVersion() != null && command.expectedVersion() != existing.version()) {
                return staleSettings();
            }
            var updated = new TicketConfiguration(
                    command.guildId(),
                    command.categoryId() != null ? command.categoryId() : existing.categoryId(),
                    command.supportRoleId() != null ? command.supportRoleId() : existing.supportRoleId(),
                    command.logChannelId() != null ? command.logChannelId() : existing.logChannelId(),
                    command.maxOpenTicketsPerUser() != null
                            ? command.maxOpenTicketsPerUser()
                            : existing.maxOpenTicketsPerUser(),
                    command.autoCloseAfterHours() != null
                            ? command.autoCloseAfterHours()
                            : existing.autoCloseAfterHours(),
                    command.introMessageSpecified()
                            ? normalizeOptionalText(command.introMessage())
                            : existing.introMessage(),
                    command.panelTitleSpecified()
                            ? normalizeOptionalText(command.panelTitle())
                            : existing.panelTitle(),
                    command.panelDescriptionSpecified()
                            ? normalizeOptionalText(command.panelDescription())
                            : existing.panelDescription(),
                    existing.version()
            );
            var saved = tickets.updateConfiguration(updated, command.expectedVersion());
            if (saved.isEmpty()) {
                return tickets.findConfiguration(command.guildId()).isPresent()
                        ? staleSettings()
                        : notConfigured();
            }
            return new GuildOperationOutcome.Success<>(buildView(
                    command.guildId(), enrollment, saved.get(), guildView, null, null, null));
        }, TicketConfigurationHandler::storageUnavailable);
    }

    public GuildOperationOutcome<PostedPanelView> postPanel(PostTicketPanelCommand command,
                                                            TicketGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        if (command.channelId().isBlank()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel", "Choose an existing text channel in this guild.");
        }
        if (command.titleOverride() != null && command.titleOverride().trim().length() > TicketConstants.MAX_PANEL_TITLE_LENGTH) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_panel_title",
                    "Panel title must be at most " + TicketConstants.MAX_PANEL_TITLE_LENGTH + " characters.");
        }
        if (command.descriptionOverride() != null
                && command.descriptionOverride().trim().length() > TicketConstants.MAX_PANEL_DESCRIPTION_LENGTH) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_panel_description",
                    "Panel description must be at most " + TicketConstants.MAX_PANEL_DESCRIPTION_LENGTH + " characters.");
        }

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var validPrecheck = (Precheck.Valid) precheck;
        String expectedAppId = validPrecheck.expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();
        if (validPrecheck.existingConfiguration() == null) {
            return notConfigured();
        }
        if (!guildView.hasTextChannel(command.channelId())) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel", "Choose an existing text channel in this guild.");
        }

        // Re-verify active session/enrollment and read latest stored panel text before posting to Discord.
        GuildOperationOutcome<TicketConfiguration> recheck = runBounded(readTransactions, () -> {
            TxAuth verified = verifyInTransaction(
                    command.actor(), command.guildId(), command.expectedEnrollment(), false);
            if (verified instanceof TxAuth.Rejected(var rejected)) {
                return propagateFailure(rejected);
            }
            var stored = tickets.findConfiguration(command.guildId());
            return stored.<GuildOperationOutcome<TicketConfiguration>>map(GuildOperationOutcome.Success::new)
                    .orElseGet(TicketConfigurationHandler::notConfigured);
        }, TicketConfigurationHandler::storageUnavailable);

        if (!(recheck instanceof GuildOperationOutcome.Success<TicketConfiguration>(var config))) {
            return propagateFailure(recheck);
        }

        String title = command.titleOverride() != null && !command.titleOverride().isBlank()
                ? command.titleOverride().trim()
                : TicketConstants.effectivePanelTitle(config.panelTitle());
        String description = command.descriptionOverride() != null && !command.descriptionOverride().isBlank()
                ? command.descriptionOverride().trim()
                : TicketConstants.effectivePanelDescription(config.panelDescription());

        TicketGuildDirectory.ResourceResult posted;
        try {
            posted = directory.postPanel(command.guildId(), expectedAppId, command.channelId(), title, description);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Ticket panel storage failure during Discord call", failure);
            return storageUnavailable();
        }
        return switch (posted) {
            case TicketGuildDirectory.ResourceResult.Created(var messageId) ->
                    new GuildOperationOutcome.Success<>(new PostedPanelView(
                            command.guildId(), command.channelId(), messageId));
            case TicketGuildDirectory.ResourceResult.NotFound _ -> new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel", "Choose an existing text channel in this guild.");
            case TicketGuildDirectory.ResourceResult.MissingPermissions _ -> new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED,
                    "discord_permission_denied",
                    "The bot lacks Discord permissions to post the ticket panel in that channel.");
            case TicketGuildDirectory.ResourceResult.Absent _ -> botAbsent();
            case TicketGuildDirectory.ResourceResult.Unavailable _ -> discordUnavailable();
        };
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
                var info = ((ClaimCheck.Valid) checked).claim();
                var existing = tickets.findConfiguration(guildId).orElse(null);
                return new Precheck.Valid(info.applicationId(), existing);
            }
            if (!configuredGuilds.contains(guildId)) {
                return new Precheck.Rejected(guildNotConfigured());
            }
            var existing = tickets.findConfiguration(guildId).orElse(null);
            return new Precheck.Valid(null, existing);
        }, () -> new Precheck.Rejected(storageUnavailable()));
    }

    private Inspection inspectAndAuthorize(GuildActor actor, String guildId,
                                           @Nullable String expectedApplicationId,
                                           TicketGuildDirectory directory) {
        TicketGuildDirectory.LookupResult lookup;
        try {
            lookup = directory.inspect(guildId, expectedApplicationId);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Ticket settings storage read failed during Discord lookup", failure);
            return new Inspection.Rejected(storageUnavailable());
        }
        TicketGuildDirectory.GuildView guildView;
        switch (lookup) {
            case TicketGuildDirectory.LookupResult.Absent _ -> {
                return new Inspection.Rejected(botAbsent());
            }
            case TicketGuildDirectory.LookupResult.Unavailable _ -> {
                return new Inspection.Rejected(discordUnavailable());
            }
            case TicketGuildDirectory.LookupResult.Present(var present) -> guildView = present;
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
                        ? tickets.lockActiveGuildEnrollment(guildId, targetEnrollment)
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

    private static @Nullable GuildOperationOutcome<TicketSettingsView> validateInputs(
            @Nullable String categoryId,
            @Nullable String supportRoleId,
            @Nullable String logChannelId,
            @Nullable Integer maxOpenTicketsPerUser,
            @Nullable Integer autoCloseAfterHours,
            @Nullable String introMessage,
            @Nullable String panelTitle,
            @Nullable String panelDescription) {
        if (categoryId != null && categoryId.isBlank()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_category", "Choose an existing category in this guild.");
        }
        if (supportRoleId != null && supportRoleId.isBlank()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_support_role", "Choose an existing assignable role in this guild.");
        }
        if (logChannelId != null && logChannelId.isBlank()) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_log_channel", "Choose an existing text channel in this guild.");
        }
        if (maxOpenTicketsPerUser != null
                && (maxOpenTicketsPerUser < TicketConstants.MIN_MAX_OPEN_TICKETS
                || maxOpenTicketsPerUser > TicketConstants.MAX_MAX_OPEN_TICKETS)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_max_open_tickets",
                    "Maximum open tickets per user must be between "
                            + TicketConstants.MIN_MAX_OPEN_TICKETS + " and " + TicketConstants.MAX_MAX_OPEN_TICKETS + ".");
        }
        if (autoCloseAfterHours != null
                && (autoCloseAfterHours < TicketConstants.MIN_AUTO_CLOSE_HOURS
                || autoCloseAfterHours > TicketConstants.MAX_AUTO_CLOSE_HOURS)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_auto_close_hours",
                    "First-reply deadline must be between "
                            + TicketConstants.MIN_AUTO_CLOSE_HOURS + " and " + TicketConstants.MAX_AUTO_CLOSE_HOURS + " hours.");
        }
        if (introMessage != null && introMessage.trim().length() > TicketConstants.MAX_INTRO_MESSAGE_LENGTH) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_intro_message",
                    "Introduction message must be at most " + TicketConstants.MAX_INTRO_MESSAGE_LENGTH + " characters.");
        }
        if (panelTitle != null && panelTitle.trim().length() > TicketConstants.MAX_PANEL_TITLE_LENGTH) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_panel_title",
                    "Panel title must be at most " + TicketConstants.MAX_PANEL_TITLE_LENGTH + " characters.");
        }
        if (panelDescription != null && panelDescription.trim().length() > TicketConstants.MAX_PANEL_DESCRIPTION_LENGTH) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_panel_description",
                    "Panel description must be at most " + TicketConstants.MAX_PANEL_DESCRIPTION_LENGTH + " characters.");
        }
        return null;
    }

    private static @Nullable GuildOperationOutcome<TicketSettingsView> validateSelectedResources(
            TicketGuildDirectory.GuildView guildView,
            @Nullable String categoryId,
            @Nullable String supportRoleId,
            @Nullable String logChannelId) {
        if (categoryId != null && !guildView.hasCategory(categoryId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_category", "Choose an existing category in this guild.");
        }
        if (supportRoleId != null && !guildView.hasAssignableRole(supportRoleId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_support_role", "Choose an existing assignable role in this guild.");
        }
        if (logChannelId != null && !guildView.hasTextChannel(logChannelId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_log_channel", "Choose an existing text channel in this guild.");
        }
        return null;
    }

    private static TicketSettingsView buildView(String guildId, UUID enrollment,
                                                @Nullable TicketConfiguration config,
                                                TicketGuildDirectory.GuildView guildView,
                                                @Nullable String createdCategoryId,
                                                @Nullable String createdRoleId,
                                                @Nullable String createdLogChannelId) {
        List<TicketGuildDirectory.CategoryChannel> categories = new ArrayList<>(guildView.categories());
        if (createdCategoryId != null && categories.stream().noneMatch(c -> c.id().equals(createdCategoryId))) {
            categories.add(new TicketGuildDirectory.CategoryChannel(
                    createdCategoryId, TicketConstants.DEFAULT_CATEGORY_NAME, categories.size()));
            categories.sort(Comparator.comparingInt(TicketGuildDirectory.CategoryChannel::position)
                    .thenComparing(TicketGuildDirectory.CategoryChannel::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(TicketGuildDirectory.CategoryChannel::id));
        }
        List<TicketGuildDirectory.TextChannel> textChannels = new ArrayList<>(guildView.textChannels());
        if (createdLogChannelId != null && textChannels.stream().noneMatch(c -> c.id().equals(createdLogChannelId))) {
            textChannels.add(new TicketGuildDirectory.TextChannel(
                    createdLogChannelId, TicketConstants.DEFAULT_LOG_CHANNEL_NAME, textChannels.size()));
            textChannels.sort(Comparator.comparingInt(TicketGuildDirectory.TextChannel::position)
                    .thenComparing(TicketGuildDirectory.TextChannel::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(TicketGuildDirectory.TextChannel::id));
        }
        List<TicketGuildDirectory.AssignableRole> roles = new ArrayList<>(guildView.roles());
        if (createdRoleId != null && roles.stream().noneMatch(r -> r.id().equals(createdRoleId))) {
            roles.add(new TicketGuildDirectory.AssignableRole(
                    createdRoleId, TicketConstants.DEFAULT_SUPPORT_ROLE_NAME, 1));
            roles.sort(Comparator.comparingInt(TicketGuildDirectory.AssignableRole::position).reversed()
                    .thenComparing(TicketGuildDirectory.AssignableRole::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(TicketGuildDirectory.AssignableRole::id));
        }
        boolean categoryMissing = config != null
                && !config.categoryId().equals(createdCategoryId)
                && !guildView.hasCategory(config.categoryId());
        boolean roleMissing = config != null
                && !config.supportRoleId().equals(createdRoleId)
                && !guildView.hasAssignableRole(config.supportRoleId());
        boolean logMissing = config != null
                && !config.logChannelId().equals(createdLogChannelId)
                && !guildView.hasTextChannel(config.logChannelId());
        return new TicketSettingsView(
                guildId, enrollment, config, categoryMissing, roleMissing, logMissing,
                categories, textChannels, roles, guildView.emojis());
    }

    private void cleanupDefaultsAfterStorageFailure(TicketGuildDirectory directory, String guildId,
                                                    @Nullable String expectedAppId,
                                                    @Nullable String createdLogChannelId,
                                                    @Nullable String createdCategoryId,
                                                    @Nullable String createdRoleId) {
        if (createdLogChannelId == null && createdCategoryId == null && createdRoleId == null) {
            return;
        }
        Optional<TicketConfiguration> stored;
        try {
            stored = Objects.requireNonNull(readTransactions.execute(_ -> tickets.findConfiguration(guildId)));
        } catch (DataAccessException | TransactionException | PersistenceException readFailure) {
            log.warn("Skipping ticket setup cleanup because storage remains unreachable guildId={}",
                    guildId, readFailure);
            return;
        }
        cleanupDefaultsPreserving(directory, guildId, expectedAppId, stored.orElse(null),
                createdLogChannelId, createdCategoryId, createdRoleId);
    }

    private static void cleanupDefaultsPreserving(TicketGuildDirectory directory, String guildId,
                                                  @Nullable String expectedAppId,
                                                  @Nullable TicketConfiguration preserved,
                                                  @Nullable String logChannelId,
                                                  @Nullable String categoryId,
                                                  @Nullable String roleId) {
        String cleanupLog = preserved != null && Objects.equals(logChannelId, preserved.logChannelId())
                ? null : logChannelId;
        String cleanupCategory = preserved != null && Objects.equals(categoryId, preserved.categoryId())
                ? null : categoryId;
        String cleanupRole = preserved != null && Objects.equals(roleId, preserved.supportRoleId())
                ? null : roleId;
        cleanupDefaults(directory, guildId, expectedAppId, cleanupLog, cleanupCategory, cleanupRole);
    }

    private static void cleanupDefaults(TicketGuildDirectory directory, String guildId,
                                        @Nullable String expectedAppId,
                                        @Nullable String logChannelId,
                                        @Nullable String categoryId,
                                        @Nullable String roleId) {
        if (logChannelId != null) {
            try {
                directory.deleteChannel(guildId, expectedAppId, logChannelId);
            } catch (RuntimeException failure) {
                log.warn("Best-effort cleanup failed for ticket log channel {}", logChannelId, failure);
            }
        }
        if (categoryId != null) {
            try {
                directory.deleteChannel(guildId, expectedAppId, categoryId);
            } catch (RuntimeException failure) {
                log.warn("Best-effort cleanup failed for ticket category {}", categoryId, failure);
            }
        }
        if (roleId != null) {
            try {
                directory.deleteRole(guildId, expectedAppId, roleId);
            } catch (RuntimeException failure) {
                log.warn("Best-effort cleanup failed for ticket support role {}", roleId, failure);
            }
        }
    }

    private static @Nullable String normalizeOptionalText(@Nullable String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Ticket settings storage operation failed", failure);
            return onFailure.get();
        }
    }

    private static GuildOperationOutcome<TicketSettingsView> mapResourceFailure(
            TicketGuildDirectory.ResourceResult result,
            String permissionMessage,
            @Nullable String notFoundCode,
            @Nullable String notFoundMessage) {
        return switch (result) {
            case TicketGuildDirectory.ResourceResult.Created _ ->
                    throw new IllegalStateException("Unexpected Created result");
            case TicketGuildDirectory.ResourceResult.MissingPermissions _ -> new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED,
                    "discord_permission_denied",
                    permissionMessage + " Check the bot's Discord permissions.");
            case TicketGuildDirectory.ResourceResult.NotFound _ -> notFoundCode != null && notFoundMessage != null
                    ? new GuildOperationOutcome.ValidationFailed<>(notFoundCode, notFoundMessage)
                    : botAbsent();
            case TicketGuildDirectory.ResourceResult.Absent _ -> botAbsent();
            case TicketGuildDirectory.ResourceResult.Unavailable _ -> discordUnavailable();
        };
    }

    private static <T, U> GuildOperationOutcome<U> propagateFailure(GuildOperationOutcome<T> failure) {
        return switch (failure) {
            case GuildOperationOutcome.Success<T> _ -> throw new IllegalStateException("Expected failure outcome");
            case GuildOperationOutcome.ValidationFailed<T>(var code, var message) ->
                    new GuildOperationOutcome.ValidationFailed<>(code, message);
            case GuildOperationOutcome.Unauthenticated<T>(var code, var message) ->
                    new GuildOperationOutcome.Unauthenticated<>(code, message);
            case GuildOperationOutcome.Forbidden<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Forbidden<>(reason, code, message);
            case GuildOperationOutcome.Conflict<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Conflict<>(reason, code, message);
            case GuildOperationOutcome.Unavailable<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Unavailable<>(reason, code, message);
        };
    }

    private static <T> GuildOperationOutcome.Unauthenticated<T> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>("stale_session", "Your session expired. Sign in again.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "not_guild_owner",
                "Only the current guild owner can read or change ticket settings from the dashboard.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notAuthorized() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                "not_guild_administrator",
                "Only the guild owner or a Discord administrator can manage ticket settings.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notEnrolled() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_ENROLLED,
                "guild_not_enrolled",
                "This guild is not enrolled on your account.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> guildNotActive() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                "guild_not_active",
                "This guild is not currently active.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> guildNotConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.GUILD_NOT_ACTIVE,
                "guild_not_configured",
                "Use this command in a configured guild.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> staleEnrollment() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_ENROLLMENT,
                "stale_enrollment",
                "Guild enrollment changed. Reload and try again.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> staleSettings() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS,
                "stale_settings",
                "Ticket settings changed since you loaded them. Refresh and try again.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> alreadyConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                "already_configured",
                "Ticket system is already configured. Use update to change settings.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> notConfigured() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "not_configured",
                "Ticket system is not configured yet. Run setup first.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> botAbsent() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.BOT_ABSENT,
                "bot_absent",
                "Bot is not installed in this guild. Invite it again to manage settings.");
    }

    private static <T> GuildOperationOutcome.Unavailable<T> discordUnavailable() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.DISCORD,
                "discord_unavailable",
                "Discord is temporarily unavailable. Try again.");
    }

    private static <T> GuildOperationOutcome.Unavailable<T> storageUnavailable() {
        return new GuildOperationOutcome.Unavailable<>(
                GuildOperationOutcome.Unavailable.Reason.STORAGE,
                "storage_unavailable",
                "Settings storage is temporarily unavailable. Try again.");
    }

    private sealed interface Precheck {
        record Valid(@Nullable String expectedApplicationId,
                     @Nullable TicketConfiguration existingConfiguration) implements Precheck {}

        record Rejected(GuildOperationOutcome<Void> outcome) implements Precheck {}
    }

    private sealed interface Inspection {
        record Valid(TicketGuildDirectory.GuildView guild) implements Inspection {}

        record Rejected(GuildOperationOutcome<Void> outcome) implements Inspection {}
    }

    private sealed interface TxAuth {
        record Valid(UUID enrollment) implements TxAuth {}

        record Rejected(GuildOperationOutcome<Void> outcome) implements TxAuth {}
    }

    private sealed interface ClaimCheck {
        record Valid(GuildConfigurationRepository.ClaimInfo claim) implements ClaimCheck {}

        record Rejected(GuildOperationOutcome<Void> outcome) implements ClaimCheck {}
    }

    private sealed interface SetupCommit {
        record Succeeded(TicketSettingsView view) implements SetupCommit {}

        record Failed(GuildOperationOutcome<TicketSettingsView> outcome,
                      @Nullable TicketConfiguration winningConfiguration) implements SetupCommit {}

        record StorageFailure() implements SetupCommit {}
    }
}
