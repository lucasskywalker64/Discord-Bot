package com.github.lucasskywalker64.guild.message;

import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.Draft;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.MessagePreview;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.PartToRemove;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.Result;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleEmoji;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.AssignableRole;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.GuildEmoji;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.TargetChannel;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler.RoleEmoji;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class GuildMessageHandler {

    private static final int MAX_REACTIONS = 20;
    private static final int MAX_TEXT_LENGTH = 2000;
    private static final int MAX_EMBED_DESCRIPTION_LENGTH = 4096;
    private static final int MAX_EMBED_TITLE_LENGTH = 256;
    private static final int MAX_THUMBNAIL_URL_LENGTH = 2000;
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,19}");

    private final ReactionRoleHandler reactionRoles;

    public GuildMessageHandler(ReactionRoleHandler reactionRoles) {
        this.reactionRoles = reactionRoles;
    }

    public record Access(GuildActor actor, String guildId, @Nullable UUID enrollment) {}

    public record Settings(UUID enrollment, List<TargetChannel> channels,
                           List<AssignableRole> roles, Map<String, String> mentionRoles, List<GuildEmoji> emojis) {
        public Settings {
            channels = List.copyOf(channels);
            roles = List.copyOf(roles);
            mentionRoles = Map.copyOf(mentionRoles);
            emojis = List.copyOf(emojis);
        }
    }

    public record MessageChange(String messageId, String message) {}

    public GuildOperationOutcome<Settings> list(Access access, GuildMessageDirectory directory) {
        return reactionRoles.withMessageGuild(access.actor(), access.guildId(), access.enrollment(), directory,
                guild -> {
                    var view = guild.view();
                    var mentionRoles = view.roleNames().entrySet().stream()
                            .filter(entry -> !entry.getKey().equals(access.guildId()))
                            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
                    return new GuildOperationOutcome.Success<>(new Settings(guild.enrollment(), view.channels(),
                            view.botCanManageRoles() ? view.roles() : List.of(), mentionRoles, view.emojis()));
                });
    }

    public GuildOperationOutcome<MessageChange> create(
            Access access, GuildMessageDirectory directory, String channelId, Draft input,
            List<@Nullable RoleEmoji> pairs) {
        Draft draft = normalize(input);
        if (!validDraft(draft, true)) {
            return invalidContent();
        }
        if (pairs.size() > MAX_REACTIONS || pairs.stream().anyMatch(pair -> pair == null
                || !isId(pair.roleId()) || pair.emoji() == null
                || ReactionRoleEmoji.extractCustomId(pair.emoji()).filter(id -> !isId(id)).isPresent())) {
            return new GuildOperationOutcome.ValidationFailed<>("invalid_pairs",
                    "Choose a role and an emoji for each of up to " + MAX_REACTIONS + " reaction-role pairs.");
        }
        var validatedPairs = pairs.stream().map(Objects::requireNonNull).toList();
        return reactionRoles.withMessageGuild(access.actor(), access.guildId(), access.enrollment(), directory, guild -> {
            var targetError = checkChannel(access, directory, guild, channelId);
            if (targetError != null) {
                return targetError;
            }
            var checked = guild.checkNewMappings(validatedPairs);
            if (!(checked instanceof GuildOperationOutcome.Success(var valid))) {
                return GuildOperationOutcome.propagateFailure(checked);
            }

            var posted = directory.createMessage(access.guildId(), guild.applicationId(), channelId, draft);
            if (!(posted instanceof Result.Success(var messageId))) {
                return respond(posted, "Message created.");
            }
            var added = guild.addNewMappings(channelId, messageId, valid);
            if (!(added instanceof GuildOperationOutcome.Success<?>)) {
                var deleted = directory.deleteMessage(access.guildId(), guild.applicationId(), channelId, messageId);
                if (confirmedAbsent(deleted)
                        && guild.removeMappings(channelId, messageId) instanceof GuildOperationOutcome.Success<?>) {
                    return new GuildOperationOutcome.Conflict<>(
                            GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS, "reaction_setup_failed",
                            "Reaction-role setup failed. The new message and its mappings were removed.");
                }
                return cleanupFailed(messageId, "Reaction-role setup failed and cleanup could not be completed");
            }
            return respond(posted, "Message created.");
        });
    }

    public GuildOperationOutcome<MessagePreview> preview(
            Access access, GuildMessageDirectory directory, String channelId, String messageId) {
        if (!isId(messageId)) {
            return invalidMessage();
        }
        if (!isId(channelId)) {
            return invalidChannel();
        }
        return reactionRoles.withMessageGuild(access.actor(), access.guildId(), access.enrollment(), directory, guild -> {
            var ownerFailure = guild.verifyDashboardOwner();
            if (ownerFailure != null) {
                return GuildOperationOutcome.propagateFailure(ownerFailure);
            }
            var result = guild.view().hasTargetChannel(channelId)
                    ? directory.readMessage(access.guildId(), guild.applicationId(), channelId, messageId)
                    : directory.checkArchivedMessage(
                            access.guildId(), guild.applicationId(), channelId, messageId, access.actor().discordId());
            return switch (result) {
                case MessagePreview view -> new GuildOperationOutcome.Success<>(view);
                case Result.Failure.MESSAGE_ABSENT ->
                        new GuildOperationOutcome.Success<>(new MessagePreview(false, true, "", null));
                case Result.Failure failure -> GuildOperationOutcome.propagateFailure(respond(failure, ""));
            };
        });
    }

    public GuildOperationOutcome<MessageChange> edit(
            Access access, GuildMessageDirectory directory, String channelId, String messageId, Draft input) {
        Draft draft = normalize(input);
        if (!validDraft(draft, false)) {
            return invalidContent();
        }
        if (!isId(messageId)) {
            return invalidMessage();
        }
        return reactionRoles.withMessageGuild(access.actor(), access.guildId(), access.enrollment(), directory, guild -> {
            var targetError = checkChannel(access, directory, guild, channelId);
            if (targetError != null) {
                return targetError;
            }
            var edited = directory.editMessage(access.guildId(), guild.applicationId(), channelId, messageId, draft);
            return respond(edited, "Message edited.");
        });
    }

    public GuildOperationOutcome<MessageChange> remove(
            Access access, GuildMessageDirectory directory, String channelId, String messageId) {
        if (!isId(messageId)) {
            return invalidMessage();
        }
        if (!isId(channelId)) {
            return invalidChannel();
        }
        return reactionRoles.withMessageGuild(access.actor(), access.guildId(), access.enrollment(), directory, guild -> {
            Result deleted;
            if (guild.view().hasTargetChannel(channelId)) {
                var targetError = checkChannel(access, directory, guild, channelId);
                if (targetError != null) {
                    return targetError;
                }
                deleted = directory.deleteMessage(access.guildId(), guild.applicationId(), channelId, messageId);
            } else {
                var ownerFailure = guild.verifyDashboardOwner();
                if (ownerFailure != null) {
                    return GuildOperationOutcome.propagateFailure(ownerFailure);
                }
                deleted = directory.checkArchivedMessage(
                        access.guildId(), guild.applicationId(), channelId, messageId, access.actor().discordId());
            }
            if (!confirmedAbsent(deleted)) {
                return respond(deleted, "Message removed.");
            }
            if (!(guild.removeMappings(channelId, messageId) instanceof GuildOperationOutcome.Success<?>)) {
                return cleanupFailed(messageId, "The message is absent but its mapping cleanup could not be completed");
            }
            String notice = deleted == Result.Failure.MESSAGE_ABSENT
                    ? "The message was already absent. Its reaction-role mappings were cleared." : "Message removed.";
            return new GuildOperationOutcome.Success<>(new MessageChange(messageId, notice));
        });
    }

    public static boolean isId(@Nullable String value) {
        if (value == null || !ID.matcher(value).matches()) {
            return false;
        }
        try {
            Long.parseUnsignedLong(value);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static @Nullable GuildOperationOutcome<MessageChange> checkChannel(
            Access access, GuildMessageDirectory directory, ReactionRoleHandler.MessageGuild guild, String channelId) {
        if (!isId(channelId) || !guild.view().hasTargetChannel(channelId)) {
            return invalidChannel();
        }
        if (access.actor() instanceof GuildActor.Discord
                && !directory.canUseMessageChannel(access.guildId(), channelId, access.actor().discordId())) {
            return channelAccessDenied();
        }
        var ownerFailure = guild.verifyDashboardOwner();
        return ownerFailure == null ? null : GuildOperationOutcome.propagateFailure(ownerFailure);
    }

    private static boolean confirmedAbsent(Result result) {
        return result instanceof Result.Success || result == Result.Failure.MESSAGE_ABSENT;
    }

    private static GuildOperationOutcome<MessageChange> respond(Result result, String notice) {
        return switch (result) {
            case Result.Success(var id) -> new GuildOperationOutcome.Success<>(new MessageChange(id, notice));
            case Result.Failure failure -> switch (failure) {
                case MESSAGE_ABSENT -> new GuildOperationOutcome.ValidationFailed<>(
                        "message_not_found", "The message was not found in the selected channel.");
                case ARCHIVED_MESSAGE_EXISTS -> new GuildOperationOutcome.ValidationFailed<>(
                        "archived_message_exists", "This message still exists in an archived public thread.");
                case ACTOR_DENIED -> channelAccessDenied();
                case CHANNEL_ABSENT -> new GuildOperationOutcome.ValidationFailed<>(
                        "invalid_channel", "The selected channel is no longer available.");
                case NOT_BOT_MESSAGE -> new GuildOperationOutcome.Forbidden<>(
                        GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED, "not_bot_message",
                        "You can only edit messages posted by this bot.");
                case PERMISSION_DENIED -> new GuildOperationOutcome.Conflict<>(
                        GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED, "discord_permission_denied",
                        "The bot lacks permission to perform this operation in the selected channel.");
                case INVALID_CONTENT -> invalidContent();
                case UNAVAILABLE -> new GuildOperationOutcome.Unavailable<>(
                        GuildOperationOutcome.Unavailable.Reason.DISCORD, "discord_unavailable",
                        "Discord did not confirm the operation.");
            };
        };
    }

    private static GuildOperationOutcome<MessageChange> cleanupFailed(String messageId, String notice) {
        return new GuildOperationOutcome.Unavailable<>(GuildOperationOutcome.Unavailable.Reason.DISCORD,
                "cleanup_incomplete", "%s for message %s. Retry removal for that message.".formatted(notice, messageId));
    }

    private static GuildOperationOutcome<MessageChange> invalidContent() {
        return new GuildOperationOutcome.ValidationFailed<>("invalid_content",
                "Check the message content, embed title, and thumbnail URL.");
    }

    private static <T> GuildOperationOutcome<T> invalidChannel() {
        return new GuildOperationOutcome.ValidationFailed<>("invalid_channel",
                "Choose a text channel, announcement channel, or active public thread in this guild.");
    }

    private static GuildOperationOutcome<MessageChange> channelAccessDenied() {
        return new GuildOperationOutcome.Forbidden<>(GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED,
                "channel_access_denied", "You cannot manage messages in the selected channel.");
    }

    private static <T> GuildOperationOutcome<T> invalidMessage() {
        return new GuildOperationOutcome.ValidationFailed<>("invalid_message_id", "Enter a valid Discord message ID.");
    }

    private static Draft normalize(Draft input) {
        return new Draft(input.embed(), normalizeText(input.text()), input.embed() ? normalizeText(input.description()) : null,
                input.embed() ? input.title() : null, input.embed() ? input.image() : null,
                input.text() != null && input.notifyRoles(), input.removePart());
    }

    private static @Nullable String normalizeText(@Nullable String value) {
        return value == null ? null : value.replace("\\n", "\n");
    }

    private static boolean validDraft(Draft draft, boolean create) {
        if (!validOptionalText(draft.text(), MAX_TEXT_LENGTH)
                || !validOptionalText(draft.description(), MAX_EMBED_DESCRIPTION_LENGTH)) {
            return false;
        }
        if (create && draft.removePart() != PartToRemove.NONE) {
            return false;
        }
        boolean validFormat = switch (draft.removePart()) {
            case TEXT -> draft.embed() && draft.text() == null;
            case EMBEDS -> !draft.embed();
            case NONE -> draft.embed() ? (create ? draft.description() != null : draft.text() != null || draft.hasEmbedChanges())
                    : draft.text() != null;
        };
        return validFormat && validOptionalText(draft.title(), MAX_EMBED_TITLE_LENGTH)
                && (draft.image() == null || validImage(draft.image()));
    }

    private static boolean validOptionalText(@Nullable String value, int maxLength) {
        return value == null || (!value.isBlank() && value.length() <= maxLength);
    }

    private static boolean validImage(String image) {
        if (image.length() > MAX_THUMBNAIL_URL_LENGTH) {
            return false;
        }
        try {
            URI uri = URI.create(image);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

}
