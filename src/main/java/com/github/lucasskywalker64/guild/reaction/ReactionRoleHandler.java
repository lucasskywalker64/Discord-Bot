package com.github.lucasskywalker64.guild.reaction;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddResult;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.BulkRemoveResult;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.ListQuery;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.MappingView;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveByMessageCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveResult;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.SettingsView;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.github.lucasskywalker64.guild.GuildOperationOutcome.propagateFailure;

@Service
public class ReactionRoleHandler {

    private static final Logger log = LoggerFactory.getLogger(ReactionRoleHandler.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int MAX_ROLE_NAME_LENGTH = 100;
    private static final int GUILD_LOCK_STRIPES = 64;

    private final GuildConfigurationRepository configurations;
    private final ReactionRoleRepository repository;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate readTransactions;
    private final TransactionTemplate writeTransactions;
    private final Clock clock;
    private final ReentrantLock[] guildLocks;

    public ReactionRoleHandler(GuildConfigurationRepository configurations,
                               ReactionRoleRepository repository,
                               ConfiguredGuilds configuredGuilds,
                               PlatformTransactionManager transactionManager,
                               Clock clock) {
        this.configurations = configurations;
        this.repository = repository;
        this.configuredGuilds = configuredGuilds;
        this.readTransactions = new TransactionTemplate(transactionManager);
        this.readTransactions.setReadOnly(true);
        this.readTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTransactions = new TransactionTemplate(transactionManager);
        this.writeTransactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
        this.guildLocks = new ReentrantLock[GUILD_LOCK_STRIPES];
        for (int i = 0; i < GUILD_LOCK_STRIPES; i++) {
            this.guildLocks[i] = new ReentrantLock();
        }
    }

    public GuildOperationOutcome<SettingsView> list(ListQuery query, ReactionRoleGuildDirectory directory) {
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
            var mappings = repository.findByGuild(query.guildId());
            return new GuildOperationOutcome.Success<>(buildView(query.guildId(), enrollment, mappings, guildView));
        }, ReactionRoleHandler::storageUnavailable);
    }

    public GuildOperationOutcome<AddResult> add(AddCommand command, ReactionRoleGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        var resolvedTarget = ReactionRoleMessageTarget.resolve(
                command.guildId(), command.channelId(), command.messageInput());
        if (resolvedTarget instanceof ReactionRoleMessageTarget.Resolution.Error(var code, var message)) {
            return new GuildOperationOutcome.ValidationFailed<>(code, message);
        }
        var target = (ReactionRoleMessageTarget.Resolution.Valid) resolvedTarget;

        if (!guildView.hasTargetChannel(target.channelId())) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_channel",
                    "Choose an existing text channel, announcement channel, or active public thread in this guild.");
        }

        var pair = checkPair(command.guildId(), command.actor().discordId(), guildView,
                new RoleEmoji(command.roleId(), command.emoji()));
        if (!(pair instanceof GuildOperationOutcome.Success(var checked))) {
            return propagateFailure(pair);
        }
        return addMapping(command.actor(), command.guildId(), command.expectedEnrollment(), target.channelId(),
                target.messageId(), directory, expectedAppId, guildView, checked);
    }

    private static GuildOperationOutcome<CheckedPair> checkPair(
            String guildId, String actorId, ReactionRoleGuildDirectory.GuildView guildView, RoleEmoji pair) {
        String roleId = pair.roleId().trim();
        if (!ReactionRoleMessageTarget.isSnowflake(roleId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_role", "Choose an existing assignable role in this guild.");
        }

        if (!guildView.botCanManageRoles()) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED,
                    "discord_permission_denied",
                    "The bot lacks the Manage Roles permission in this guild.");
        }

        if (!guildView.hasAssignableRole(roleId)) {
            if (guildId.equals(roleId) || guildView.hasRole(roleId)) {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "invalid_role",
                        "That role cannot be assigned because it is @everyone, managed by an integration, or at or above the bot's highest role.");
            }
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_role", "Choose an existing assignable role in this guild.");
        }

        if (!guildView.canActorManageRole(actorId, roleId)) {
            return new GuildOperationOutcome.Forbidden<>(
                    GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                    "role_above_actor",
                    "You cannot configure a reaction role for a role at or above your highest role.");
        }

        var parsedEmoji = ReactionRoleEmoji.parse(pair.emoji());
        String canonicalEmoji;
        String customEmojiId;
        switch (parsedEmoji) {
            case ReactionRoleEmoji.Parsed.Invalid _ -> {
                return new GuildOperationOutcome.ValidationFailed<>(
                        "invalid_emoji", "Use a standard Unicode emoji or a custom emoji from this guild.");
            }
            case ReactionRoleEmoji.Parsed.Unicode(var unicode) -> {
                canonicalEmoji = unicode;
                customEmojiId = null;
            }
            case ReactionRoleEmoji.Parsed.Custom(var id, _, _) -> {
                var guildEmoji = guildView.findEmojiById(id);
                if (guildEmoji.isEmpty()) {
                    return new GuildOperationOutcome.ValidationFailed<>(
                            "invalid_emoji", "Use a standard Unicode emoji or a custom emoji from this guild.");
                }
                var found = guildEmoji.get();
                canonicalEmoji = ReactionRoleEmoji.formatCustom(found.id(), found.name(), found.animated());
                customEmojiId = found.id();
            }
        }
        return new GuildOperationOutcome.Success<>(new CheckedPair(roleId, canonicalEmoji, customEmojiId));
    }

    private GuildOperationOutcome<AddResult> addMapping(
            GuildActor actor, String guildId, @Nullable UUID enrollment, String channelId, String messageId,
            ReactionRoleGuildDirectory directory, @Nullable String expectedAppId,
            ReactionRoleGuildDirectory.GuildView guildView, CheckedPair checked) {
        String roleId = checked.roleId();
        String canonicalEmoji = checked.emoji();
        String customEmojiId = checked.customEmojiId();
        // Serialize Discord reaction mutations, DB commits, and cleanup per guild so concurrent
        // removes cannot strip the seed reaction of a newly added mapping.
        return withGuildLock(guildId, () -> {
            Optional<GuildOperationOutcome<Void>> preDuplicateCheck = runBounded(readTransactions, () -> {
                TxAuth verified = verifyInTransaction(
                        actor, guildId, enrollment, false);
                if (verified instanceof TxAuth.Rejected(var outcome)) {
                    return Optional.of(propagateFailure(outcome));
                }
                return Optional.ofNullable(checkDuplicateOrLimits(
                        guildId, roleId, channelId, messageId,
                        canonicalEmoji, customEmojiId));
            }, () -> Optional.of(storageUnavailable()));
            if (preDuplicateCheck.isPresent()) {
                return propagateFailure(preDuplicateCheck.get());
            }

            ReactionRoleGuildDirectory.MessageCheckResult messageCheck;
            try {
                messageCheck = directory.verifyMessage(
                        guildId, expectedAppId, channelId, messageId);
            } catch (DataAccessException | TransactionException | PersistenceException failure) {
                log.warn("Reaction role storage failure during message verification", failure);
                return storageUnavailable();
            }
            switch (messageCheck) {
                case ReactionRoleGuildDirectory.MessageCheckResult.Exists _ -> {}
                case ReactionRoleGuildDirectory.MessageCheckResult.NotFound _ -> {
                    return new GuildOperationOutcome.ValidationFailed<>(
                            "message_not_found", "The target message was not found in the selected channel.");
                }
                case ReactionRoleGuildDirectory.MessageCheckResult.MissingPermissions _ -> {
                    return new GuildOperationOutcome.Conflict<>(
                            GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED,
                            "discord_permission_denied",
                            "The bot lacks Discord permissions to read messages in that channel.");
                }
                case ReactionRoleGuildDirectory.MessageCheckResult.Absent _ -> {
                    return botAbsent();
                }
                case ReactionRoleGuildDirectory.MessageCheckResult.Unavailable _ -> {
                    return discordUnavailable();
                }
            }

            var seedFailure = seedReaction(directory, guildId, expectedAppId, channelId, messageId, canonicalEmoji);
            if (seedFailure != null) {
                return propagateFailure(seedFailure);
            }

            var mapping = newMapping(guildId, channelId, messageId, guildView, checked);

            AddCommit commit = runBounded(writeTransactions, () -> {
                TxAuth verified = verifyInTransaction(
                        actor, guildId, enrollment, true);
                if (verified instanceof TxAuth.Rejected(var rejected)) {
                    return new AddCommit.Failed(propagateFailure(rejected), true);
                }
                UUID activeEnrollment = ((TxAuth.Valid) verified).enrollment();

                GuildOperationOutcome<Void> duplicate = checkDuplicateOrLimits(
                        guildId, roleId, channelId, messageId,
                        canonicalEmoji, customEmojiId);
                if (duplicate != null) {
                    boolean emojiAlreadyOwned = hasMatchingEmojiMapping(
                            guildId, channelId, messageId, canonicalEmoji, customEmojiId);
                    return new AddCommit.Failed(propagateFailure(duplicate), !emojiAlreadyOwned);
                }

                if (!repository.insert(mapping)) {
                    boolean emojiAlreadyOwned = hasMatchingEmojiMapping(
                            guildId, channelId, messageId, canonicalEmoji, customEmojiId);
                    return new AddCommit.Failed(roleOrEmojiConflict(guildId, roleId), !emojiAlreadyOwned);
                }

                var all = repository.findByGuild(guildId);
                var view = buildView(guildId, activeEnrollment, all, guildView);
                var addedView = view.mappings().stream()
                        .filter(m -> m.roleId().equals(roleId))
                        .findFirst()
                        .orElseGet(() -> toMappingView(mapping, guildView));
                return new AddCommit.Succeeded(new AddResult(addedView, view));
            }, AddCommit.StorageFailure::new);

            return switch (commit) {
                case AddCommit.Succeeded(var result) -> new GuildOperationOutcome.Success<>(result);
                case AddCommit.Failed(var outcome, var revertReaction) -> {
                    if (revertReaction) {
                        bestEffortRemoveReaction(directory, guildId, expectedAppId,
                                channelId, messageId, canonicalEmoji);
                    }
                    yield outcome;
                }
                case AddCommit.StorageFailure _ -> {
                    cleanupReactionAfterStorageFailure(directory, guildId, expectedAppId,
                            channelId, messageId, canonicalEmoji, customEmojiId);
                    yield storageUnavailable();
                }
            };
        });
    }

    private static @Nullable GuildOperationOutcome<Void> seedReaction(
            ReactionRoleGuildDirectory directory, String guildId, @Nullable String expectedAppId,
            String channelId, String messageId, String canonicalEmoji) {
        ReactionRoleGuildDirectory.ReactionResult reactionResult;
        try {
            reactionResult = directory.addReaction(
                    guildId, expectedAppId, channelId, messageId, canonicalEmoji);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Reaction role storage failure during Discord reaction add", failure);
            return storageUnavailable();
        }
        return switch (reactionResult) {
            case ReactionRoleGuildDirectory.ReactionResult.Succeeded _ -> null;
            case ReactionRoleGuildDirectory.ReactionResult.NotFound _ ->
                    new GuildOperationOutcome.ValidationFailed<>(
                            "message_not_found", "The target message was not found in the selected channel.");
            case ReactionRoleGuildDirectory.ReactionResult.InvalidEmoji _ ->
                    new GuildOperationOutcome.ValidationFailed<>(
                            "invalid_emoji", "That emoji could not be used as a reaction on the target message.");
            case ReactionRoleGuildDirectory.ReactionResult.MissingPermissions _ ->
                    new GuildOperationOutcome.Conflict<>(GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED,
                            "discord_permission_denied", "The bot lacks Discord permissions to add reactions in that channel.");
            case ReactionRoleGuildDirectory.ReactionResult.Absent _ -> botAbsent();
            case ReactionRoleGuildDirectory.ReactionResult.Unavailable _ -> discordUnavailable();
        };
    }

    private ReactionRoleMapping newMapping(String guildId, String channelId, String messageId,
                                           ReactionRoleGuildDirectory.GuildView view, CheckedPair checked) {
        String roleName = truncateRoleName(view.findRoleName(checked.roleId()).orElse(checked.roleId()));
        return new ReactionRoleMapping(guildId, checked.roleId(), roleName, channelId, messageId,
                checked.emoji(), clock.instant());
    }

    public GuildOperationOutcome<RemoveResult> remove(RemoveCommand command, ReactionRoleGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        String roleId = command.roleId().trim();
        if (!ReactionRoleMessageTarget.isSnowflake(roleId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_role", "Specify a valid role ID to remove.");
        }

        return withGuildLock(command.guildId(), () -> {
            RemoveCommit commit = runBounded(writeTransactions, () -> {
                TxAuth verified = verifyInTransaction(
                        command.actor(), command.guildId(), command.expectedEnrollment(), true);
                if (verified instanceof TxAuth.Rejected(var rejected)) {
                    return new RemoveCommit.Failed(propagateFailure(rejected));
                }
                UUID enrollment = ((TxAuth.Valid) verified).enrollment();

                var deletedOpt = repository.deleteByGuildAndRole(command.guildId(), roleId);
                if (deletedOpt.isEmpty()) {
                    return new RemoveCommit.Failed(mappingNotFound());
                }
                var remaining = repository.findByGuild(command.guildId());
                return new RemoveCommit.Succeeded(
                        deletedOpt.get(),
                        buildView(command.guildId(), enrollment, remaining, guildView));
            }, RemoveCommit.StorageFailure::new);

            return switch (commit) {
                case RemoveCommit.Failed(var outcome) -> outcome;
                case RemoveCommit.StorageFailure _ -> storageUnavailable();
                case RemoveCommit.Succeeded(var removed, var updatedView) -> {
                    String warning = cleanupRemovedReaction(directory, command.guildId(), expectedAppId, removed);
                    yield new GuildOperationOutcome.Success<>(new RemoveResult(removed, warning, updatedView));
                }
            };
        });
    }

    public GuildOperationOutcome<BulkRemoveResult> removeByMessage(RemoveByMessageCommand command,
                                                                   ReactionRoleGuildDirectory directory) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(directory, "directory");

        Precheck precheck = precheck(command.actor(), command.guildId(), command.expectedEnrollment());
        if (precheck instanceof Precheck.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();

        Inspection inspected = inspectAndAuthorize(command.actor(), command.guildId(), expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected(var outcome)) {
            return propagateFailure(outcome);
        }
        var guildView = ((Inspection.Valid) inspected).guild();

        String channelId = command.channelId().trim();
        String messageId = command.messageId().trim();
        if (!ReactionRoleMessageTarget.isSnowflake(channelId) || !ReactionRoleMessageTarget.isSnowflake(messageId)) {
            return new GuildOperationOutcome.ValidationFailed<>(
                    "invalid_message_id", "Provide a valid channel ID and message ID.");
        }

        return removeMessageMappings(command.actor(), command.guildId(), command.expectedEnrollment(),
                channelId, messageId, directory, expectedAppId, guildView, command.removeReactions());
    }

    private GuildOperationOutcome<BulkRemoveResult> removeMessageMappings(
            GuildActor actor, String guildId, @Nullable UUID enrollment, String channelId, String messageId,
            ReactionRoleGuildDirectory directory, @Nullable String expectedAppId,
            ReactionRoleGuildDirectory.GuildView guildView, boolean removeReactions) {
        return withGuildLock(guildId, () -> {
            BulkRemoveCommit commit = runBounded(writeTransactions, () -> {
                TxAuth verified = verifyInTransaction(
                        actor, guildId, enrollment, true);
                if (verified instanceof TxAuth.Rejected(var rejected)) {
                    return new BulkRemoveCommit.Failed(propagateFailure(rejected));
                }
                UUID activeEnrollment = ((TxAuth.Valid) verified).enrollment();
                var deleted = repository.deleteByMessage(guildId, channelId, messageId);
                var remaining = repository.findByGuild(guildId);
                return new BulkRemoveCommit.Succeeded(
                        deleted,
                        buildView(guildId, activeEnrollment, remaining, guildView));
            }, BulkRemoveCommit.StorageFailure::new);

            return switch (commit) {
                case BulkRemoveCommit.Failed(var outcome) -> outcome;
                case BulkRemoveCommit.StorageFailure _ -> storageUnavailable();
                case BulkRemoveCommit.Succeeded(var removed, var updatedView) -> {
                    List<String> warnings = new ArrayList<>();
                    if (removeReactions) {
                        for (ReactionRoleMapping mapping : removed) {
                            String warning = cleanupRemovedReaction(directory, guildId, expectedAppId, mapping);
                            if (warning != null) {
                                warnings.add(warning);
                            }
                        }
                    }
                    yield new GuildOperationOutcome.Success<>(new BulkRemoveResult(removed, warnings, updatedView));
                }
            };
        });
    }

    public <T> GuildOperationOutcome<T> withMessageGuild(
            GuildActor actor, String guildId, @Nullable UUID expectedEnrollment, GuildMessageDirectory directory,
            Function<MessageGuild, GuildOperationOutcome<T>> action) {
        return withGuildLock(guildId, () -> {
            Precheck precheck = actor instanceof GuildActor.Discord discord
                    ? precheckDiscordMessage(guildId, discord.enrollment())
                    : precheck(actor, guildId, expectedEnrollment);
            if (precheck instanceof Precheck.Rejected(var outcome)) {
                return propagateFailure(outcome);
            }
            String applicationId = ((Precheck.Valid) precheck).expectedApplicationId();
            Inspection inspection = inspectAndAuthorize(actor, guildId, applicationId, directory, false);
            if (inspection instanceof Inspection.Rejected(var outcome)) {
                return propagateFailure(outcome);
            }
            var view = ((Inspection.Valid) inspection).guild();
            TxAuth verified = runBounded(readTransactions,
                    () -> verifyInTransaction(actor, guildId, expectedEnrollment, false),
                    () -> new TxAuth.Rejected(storageUnavailable()));
            return switch (verified) {
                case TxAuth.Valid(var enrollment) -> action.apply(
                        new MessageGuild(actor, guildId, enrollment, applicationId, directory, view));
                case TxAuth.Rejected(var outcome) -> propagateFailure(outcome);
            };
        });
    }

    private Precheck precheckDiscordMessage(String guildId, UUID enrollment) {
        if (!enrollment.equals(configuredGuilds.enrollment(guildId))) {
            return new Precheck.Rejected(guildNotConfigured());
        }
        return runBounded(readTransactions, () -> configurations.findActiveApplicationId(guildId, enrollment)
                .<Precheck>map(Precheck.Valid::new)
                .orElseGet(() -> new Precheck.Rejected(discordUnavailable())),
                () -> new Precheck.Rejected(storageUnavailable()));
    }

    public record RoleEmoji(String roleId, String emoji) {}

    private record CheckedPair(String roleId, String emoji, @Nullable String customEmojiId) {}

    public static final class NewMappings {
        private final List<CheckedPair> pairs;

        private NewMappings(List<CheckedPair> pairs) {
            this.pairs = List.copyOf(pairs);
        }
    }

    public final class MessageGuild {
        private final GuildActor actor;
        private final String guildId;
        private final UUID enrollment;
        private final @Nullable String applicationId;
        private final GuildMessageDirectory directory;
        private final ReactionRoleGuildDirectory.GuildView view;

        private MessageGuild(GuildActor actor, String guildId, UUID enrollment, @Nullable String applicationId,
                             GuildMessageDirectory directory, ReactionRoleGuildDirectory.GuildView view) {
            this.actor = actor;
            this.guildId = guildId;
            this.enrollment = enrollment;
            this.applicationId = applicationId;
            this.directory = directory;
            this.view = view;
        }

        public UUID enrollment() {
            return enrollment;
        }

        public @Nullable String applicationId() {
            return applicationId;
        }

        public ReactionRoleGuildDirectory.GuildView view() {
            return view;
        }

        public GuildOperationOutcome<NewMappings> checkNewMappings(List<RoleEmoji> pairs) {
            if (pairs.isEmpty()) {
                return new GuildOperationOutcome.Success<>(new NewMappings(List.of()));
            }
            if (actor instanceof GuildActor.Discord && !view.ownerId().equals(actor.discordId())
                    && !view.isAdministrator(actor.discordId())) {
                return notAuthorized();
            }
            var checked = new ArrayList<CheckedPair>();
            var roles = new HashSet<String>();
            for (RoleEmoji pair : pairs) {
                var result = checkPair(guildId, actor.discordId(), view, pair);
                if (!(result instanceof GuildOperationOutcome.Success(var valid))) {
                    return propagateFailure(result);
                }
                if (!roles.add(valid.roleId()) || checked.stream().anyMatch(existing ->
                        ReactionRoleEmoji.matches(existing.emoji(), valid.emoji(), valid.customEmojiId()))) {
                    return new GuildOperationOutcome.ValidationFailed<>(
                            "duplicate_pair", "Use each role and emoji only once on the new message.");
                }
                checked.add(valid);
            }
            return runBounded(readTransactions, () -> {
                if (repository.countByGuild(guildId) + pairs.size()
                        > ReactionRoleRepository.MAX_GUILD_MAPPINGS) {
                    return new GuildOperationOutcome.Conflict<>(
                            GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED, "mapping_limit_reached",
                            "This guild does not have room for all the requested reaction-role mappings.");
                }
                for (String role : roles) {
                    if (repository.findByGuildAndRole(guildId, role).isPresent()) {
                        return new GuildOperationOutcome.Conflict<>(
                                GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED, "role_already_mapped",
                                "One or more roles are already configured as reaction roles in this guild.");
                    }
                }
                return new GuildOperationOutcome.Success<>(new NewMappings(checked));
            }, ReactionRoleHandler::storageUnavailable);
        }

        public @Nullable GuildOperationOutcome<Void> verifyDashboardOwner() {
            if (!(actor instanceof GuildActor.Dashboard dashboard)) {
                return null;
            }
            return switch (directory.verifyOwner(guildId, applicationId, dashboard.discordId())) {
                case CONFIRMED -> null;
                case CHANGED -> notMessageOwner();
                case UNAVAILABLE -> discordUnavailable();
            };
        }

        public GuildOperationOutcome<Boolean> addNewMappings(String channelId, String messageId, NewMappings mappings) {
            if (mappings.pairs.isEmpty()) {
                return new GuildOperationOutcome.Success<>(true);
            }
            // The caller holds the same guild lock as standalone reaction-role mutations. Publish the entire
            // batch after every seed succeeds so rollback never leaves a partially active set of mappings.
            for (CheckedPair pair : mappings.pairs) {
                var failure = seedReaction(directory, guildId, applicationId, channelId, messageId, pair.emoji());
                if (failure != null) {
                    return propagateFailure(failure);
                }
            }
            var ownerFailure = verifyDashboardOwner();
            if (ownerFailure != null) {
                return propagateFailure(ownerFailure);
            }
            return runBounded(writeTransactions, () -> {
                TxAuth verified = verifyInTransaction(actor, guildId, enrollment, true);
                if (verified instanceof TxAuth.Rejected(var outcome)) {
                    return propagateFailure(outcome);
                }
                for (CheckedPair pair : mappings.pairs) {
                    if (!repository.insert(newMapping(guildId, channelId, messageId, view, pair))) {
                        throw new DataIntegrityViolationException(
                                "New message reaction-role mappings changed concurrently");
                    }
                }
                return new GuildOperationOutcome.Success<>(true);
            }, ReactionRoleHandler::storageUnavailable);
        }

        public GuildOperationOutcome<BulkRemoveResult> removeMappings(String channelId, String messageId) {
            return removeMessageMappings(actor, guildId, enrollment, channelId, messageId,
                    directory, applicationId, view, false);
        }
    }

    public List<ReactionRoleMapping> autocompleteMappings(GuildActor actor, String guildId, String query,
                                                          int limit, ReactionRoleGuildDirectory directory) {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(directory, "directory");
        Precheck precheck = precheck(actor, guildId, null);
        if (precheck instanceof Precheck.Rejected) {
            return List.of();
        }
        String expectedAppId = ((Precheck.Valid) precheck).expectedApplicationId();
        Inspection inspected = inspectAndAuthorize(actor, guildId, expectedAppId, directory);
        if (inspected instanceof Inspection.Rejected) {
            return List.of();
        }
        try {
            return Objects.requireNonNull(readTransactions.execute(_ ->
                    repository.findAutocompleteMappings(guildId, query == null ? "" : query, limit)));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Reaction role autocomplete lookup failed guildId={}", guildId, failure);
            return List.of();
        }
    }

    private <T> T withGuildLock(String guildId, Supplier<T> action) {
        ReentrantLock lock = guildLocks[Math.floorMod(guildId.hashCode(), GUILD_LOCK_STRIPES)];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private @Nullable GuildOperationOutcome<Void> checkDuplicateOrLimits(String guildId, String roleId,
                                                                         String channelId, String messageId,
                                                                         String canonicalEmoji,
                                                                         @Nullable String customEmojiId) {
        if (repository.findByGuildAndRole(guildId, roleId).isPresent()) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                    "role_already_mapped",
                    "That role is already configured as a reaction role in this guild.");
        }
        if (hasMatchingEmojiMapping(guildId, channelId, messageId, canonicalEmoji, customEmojiId)) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                    "emoji_already_mapped",
                    "That emoji is already mapped on the target message.");
        }
        if (repository.countByGuild(guildId) >= ReactionRoleRepository.MAX_GUILD_MAPPINGS) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                    "mapping_limit_reached",
                    "This guild has reached the maximum of " + ReactionRoleRepository.MAX_GUILD_MAPPINGS
                            + " reaction-role mappings. Remove unused mappings before adding more.");
        }
        if (repository.countByMessage(guildId, channelId, messageId) >= ReactionRoleRepository.MAX_MESSAGE_MAPPINGS) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                    "mapping_limit_reached",
                    "This message has reached the maximum of " + ReactionRoleRepository.MAX_MESSAGE_MAPPINGS
                            + " reaction-role mappings. Remove unused mappings before adding more.");
        }
        return null;
    }

    private boolean hasMatchingEmojiMapping(String guildId, String channelId, String messageId,
                                            String canonicalEmoji, @Nullable String customEmojiId) {
        var existing = repository.findByMessage(guildId, channelId, messageId);
        for (ReactionRoleMapping mapping : existing) {
            if (ReactionRoleEmoji.matches(mapping.emoji(), canonicalEmoji, customEmojiId)) {
                return true;
            }
        }
        return false;
    }

    private GuildOperationOutcome<AddResult> roleOrEmojiConflict(String guildId, String roleId) {
        if (repository.findByGuildAndRole(guildId, roleId).isPresent()) {
            return new GuildOperationOutcome.Conflict<>(
                    GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                    "role_already_mapped",
                    "That role is already configured as a reaction role in this guild.");
        }
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED,
                "emoji_already_mapped",
                "That emoji is already mapped on the target message.");
    }

    private void cleanupReactionAfterStorageFailure(ReactionRoleGuildDirectory directory, String guildId,
                                                    @Nullable String expectedAppId, String channelId,
                                                    String messageId, String canonicalEmoji,
                                                    @Nullable String customEmojiId) {
        boolean owned;
        try {
            owned = Boolean.TRUE.equals(readTransactions.execute(_ ->
                    hasMatchingEmojiMapping(guildId, channelId, messageId, canonicalEmoji, customEmojiId)));
        } catch (DataAccessException | TransactionException | PersistenceException readFailure) {
            log.warn("Skipping reaction cleanup because storage remains unreachable guildId={}",
                    guildId, readFailure);
            return;
        }
        if (!owned) {
            bestEffortRemoveReaction(directory, guildId, expectedAppId, channelId, messageId, canonicalEmoji);
        }
    }

    private static void bestEffortRemoveReaction(ReactionRoleGuildDirectory directory, String guildId,
                                                 @Nullable String expectedAppId, String channelId,
                                                 String messageId, String canonicalEmoji) {
        try {
            directory.removeOwnReaction(guildId, expectedAppId, channelId, messageId, canonicalEmoji);
        } catch (RuntimeException failure) {
            log.warn("Best-effort reaction rollback failed guildId={} channelId={} messageId={}",
                    guildId, channelId, messageId, failure);
        }
    }

    private static @Nullable String cleanupRemovedReaction(ReactionRoleGuildDirectory directory, String guildId,
                                                           @Nullable String expectedAppId,
                                                           ReactionRoleMapping removed) {
        ReactionRoleGuildDirectory.ReactionResult result;
        try {
            result = directory.removeOwnReaction(
                    guildId, expectedAppId, removed.channelId(), removed.messageId(), removed.emoji());
        } catch (RuntimeException failure) {
            log.warn("Best-effort reaction cleanup threw guildId={} channelId={} messageId={}",
                    guildId, removed.channelId(), removed.messageId(), failure);
            return "Mapping removed, but Discord could not be reached to remove the bot's reaction from the message.";
        }
        return switch (result) {
            case ReactionRoleGuildDirectory.ReactionResult.Succeeded _,
                 ReactionRoleGuildDirectory.ReactionResult.NotFound _,
                 ReactionRoleGuildDirectory.ReactionResult.InvalidEmoji _ -> null;
            case ReactionRoleGuildDirectory.ReactionResult.MissingPermissions _ ->
                    "Mapping removed, but the bot lacked Discord permissions to remove its reaction from the message.";
            case ReactionRoleGuildDirectory.ReactionResult.Absent _,
                 ReactionRoleGuildDirectory.ReactionResult.Unavailable _ ->
                    "Mapping removed, but Discord could not be reached to remove the bot's reaction from the message.";
        };
    }

    private Precheck precheck(GuildActor actor, String guildId, @Nullable UUID expectedEnrollment) {
        return runBounded(readTransactions, () -> {
            if (actor instanceof GuildActor.Dashboard dashboard) {
                if (!configurations.hasActiveDashboardSession(
                        dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant())) {
                    return new Precheck.Rejected(staleSession());
                }
                ClaimCheck checked = validateClaim(
                        configurations.findClaim(dashboard.accountId(), guildId), expectedEnrollment);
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
                                           ReactionRoleGuildDirectory directory) {
        return inspectAndAuthorize(actor, guildId, expectedApplicationId, directory, true);
    }

    private Inspection inspectAndAuthorize(GuildActor actor, String guildId,
                                           @Nullable String expectedApplicationId,
                                           ReactionRoleGuildDirectory directory,
                                           boolean reactionRoles) {
        ReactionRoleGuildDirectory.LookupResult lookup;
        try {
            lookup = directory.inspect(guildId, expectedApplicationId);
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Reaction role storage read failed during Discord lookup", failure);
            return new Inspection.Rejected(storageUnavailable());
        }
        ReactionRoleGuildDirectory.GuildView guildView;
        switch (lookup) {
            case ReactionRoleGuildDirectory.LookupResult.Absent _ -> {
                return new Inspection.Rejected(botAbsent());
            }
            case ReactionRoleGuildDirectory.LookupResult.Unavailable _ -> {
                return new Inspection.Rejected(discordUnavailable());
            }
            case ReactionRoleGuildDirectory.LookupResult.Present(var present) -> guildView = present;
        }
        return switch (actor) {
            case GuildActor.Dashboard dashboard -> {
                if (!guildView.ownerId().equals(dashboard.discordId())) {
                    yield new Inspection.Rejected(reactionRoles ? notOwner() : notMessageOwner());
                }
                yield new Inspection.Valid(guildView);
            }
            case GuildActor.Discord discord -> {
                boolean allowed = !reactionRoles || guildView.ownerId().equals(discord.discordId())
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

    private static SettingsView buildView(String guildId, UUID enrollment,
                                          List<ReactionRoleMapping> mappings,
                                          ReactionRoleGuildDirectory.GuildView guildView) {
        List<MappingView> views = mappings.stream()
                .map(m -> toMappingView(m, guildView))
                .toList();
        return new SettingsView(guildId, enrollment, views, guildView.channels(), guildView.roles(), guildView.emojis());
    }

    private static MappingView toMappingView(ReactionRoleMapping mapping,
                                             ReactionRoleGuildDirectory.GuildView guildView) {
        boolean channelMissing = !guildView.hasTargetChannel(mapping.channelId());
        boolean roleExists = guildView.hasRole(mapping.roleId());
        boolean roleMissing = !roleExists;
        boolean roleUnassignable = roleExists
                && (!guildView.botCanManageRoles() || !guildView.hasAssignableRole(mapping.roleId()));
        String roleName = guildView.findRoleName(mapping.roleId()).orElse(mapping.roleName());
        String channelName = guildView.findChannelName(mapping.channelId()).orElse(null);
        return new MappingView(
                mapping.roleId(),
                roleName,
                mapping.channelId(),
                channelName,
                mapping.messageId(),
                mapping.emoji(),
                channelMissing,
                roleMissing,
                roleUnassignable);
    }

    private static String truncateRoleName(String name) {
        String trimmed = name.trim();
        if (trimmed.length() <= MAX_ROLE_NAME_LENGTH) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_ROLE_NAME_LENGTH);
    }

    private <T> T runBounded(TransactionTemplate template, Supplier<T> action, Supplier<T> onFailure) {
        try {
            return Objects.requireNonNull(template.execute(_ -> action.get()));
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            log.warn("Reaction role storage operation failed", failure);
            return onFailure.get();
        }
    }

    private static <T> GuildOperationOutcome.Unauthenticated<T> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>("stale_session", "Your session expired. Sign in again.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER,
                "not_guild_owner",
                "Only the current guild owner can read or change reaction roles from the dashboard.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notMessageOwner() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_OWNER, "not_guild_owner",
                "Only the current guild owner can manage messages from the dashboard.");
    }

    private static <T> GuildOperationOutcome.Forbidden<T> notAuthorized() {
        return new GuildOperationOutcome.Forbidden<>(
                GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                "not_guild_administrator",
                "Only the guild owner or a Discord administrator can manage reaction roles.");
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

    private static <T> GuildOperationOutcome.Conflict<T> botAbsent() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.BOT_ABSENT,
                "bot_absent",
                "The bot is not currently installed in this guild.");
    }

    private static <T> GuildOperationOutcome.Conflict<T> mappingNotFound() {
        return new GuildOperationOutcome.Conflict<>(
                GuildOperationOutcome.Conflict.Reason.NOT_CONFIGURED,
                "mapping_not_found",
                "That role does not have a reaction-role mapping in this guild.");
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
        record Valid(@Nullable String expectedApplicationId) implements Precheck {}
        record Rejected(GuildOperationOutcome<Void> outcome) implements Precheck {}
    }

    private sealed interface ClaimCheck {
        record Valid(GuildConfigurationRepository.ClaimInfo claim) implements ClaimCheck {}
        record Rejected(GuildOperationOutcome<Void> outcome) implements ClaimCheck {}
    }

    private sealed interface Inspection {
        record Valid(ReactionRoleGuildDirectory.GuildView guild) implements Inspection {}
        record Rejected(GuildOperationOutcome<Void> outcome) implements Inspection {}
    }

    private sealed interface TxAuth {
        record Valid(UUID enrollment) implements TxAuth {}
        record Rejected(GuildOperationOutcome<Void> outcome) implements TxAuth {}
    }

    private sealed interface AddCommit {
        record Succeeded(AddResult result) implements AddCommit {}
        record Failed(GuildOperationOutcome<AddResult> outcome, boolean revertReaction) implements AddCommit {}
        record StorageFailure() implements AddCommit {}
    }

    private sealed interface RemoveCommit {
        record Succeeded(ReactionRoleMapping removed, SettingsView view) implements RemoveCommit {}
        record Failed(GuildOperationOutcome<RemoveResult> outcome) implements RemoveCommit {}
        record StorageFailure() implements RemoveCommit {}
    }

    private sealed interface BulkRemoveCommit {
        record Succeeded(List<ReactionRoleMapping> removed, SettingsView view) implements BulkRemoveCommit {}
        record Failed(GuildOperationOutcome<BulkRemoveResult> outcome) implements BulkRemoveCommit {}
        record StorageFailure() implements BulkRemoveCommit {}
    }
}
