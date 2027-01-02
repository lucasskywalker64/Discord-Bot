package com.github.lucasskywalker64.guild.message;

import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory;
import org.jspecify.annotations.Nullable;

public interface GuildMessageDirectory extends ReactionRoleGuildDirectory {

    default boolean canUseMessageChannel(String guildId, String channelId, String actorId) {
        return false;
    }

    default Ownership verifyOwner(String guildId, @Nullable String applicationId, String ownerId) {
        return Ownership.UNAVAILABLE;
    }

    enum Ownership {
        CONFIRMED, CHANGED, UNAVAILABLE
    }

    default MessageRead readMessage(String guildId, @Nullable String applicationId, String channelId, String messageId) {
        return Result.Failure.UNAVAILABLE;
    }

    Result createMessage(String guildId, @Nullable String applicationId, String channelId, Draft draft);

    Result editMessage(String guildId, @Nullable String applicationId, String channelId, String messageId, Draft draft);

    Result deleteMessage(String guildId, @Nullable String applicationId, String channelId, String messageId);

    Result.Failure checkArchivedMessage(
            String guildId, @Nullable String applicationId, String channelId, String messageId, String actorId);

    enum PartToRemove {
        NONE, TEXT, EMBEDS
    }

    record Draft(boolean embed, @Nullable String text, @Nullable String description, @Nullable String title,
                 @Nullable String image, boolean notifyRoles, PartToRemove removePart) {

        public boolean hasEmbedChanges() {
            return embed && (description != null || title != null || image != null);
        }
    }

    sealed interface MessageRead permits MessagePreview, Result.Failure {}

    record MessagePreview(boolean editable, boolean absent, String content,
                          @Nullable EmbedPreview embed) implements MessageRead {}

    record EmbedPreview(@Nullable String description, @Nullable String title, @Nullable String thumbnailUrl) {}

    sealed interface Result {
        record Success(String messageId) implements Result {}

        enum Failure implements Result, MessageRead {
            MESSAGE_ABSENT, ARCHIVED_MESSAGE_EXISTS, CHANNEL_ABSENT, ACTOR_DENIED, NOT_BOT_MESSAGE,
            PERMISSION_DENIED, INVALID_CONTENT, UNAVAILABLE
        }
    }
}
