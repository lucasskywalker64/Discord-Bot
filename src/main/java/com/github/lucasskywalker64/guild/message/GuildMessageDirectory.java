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

    Result createMessage(String guildId, @Nullable String applicationId, String channelId, Draft draft);

    Result editMessage(String guildId, @Nullable String applicationId, String channelId, String messageId, Draft draft);

    Result deleteMessage(String guildId, @Nullable String applicationId, String channelId, String messageId);

    record Draft(boolean embed, @Nullable String message, @Nullable String title, @Nullable String image) {}

    sealed interface Result {
        record Success(String messageId) implements Result {}

        enum Failure implements Result {
            MESSAGE_ABSENT, CHANNEL_ABSENT, NOT_BOT_MESSAGE, PERMISSION_DENIED, INVALID_CONTENT, UNAVAILABLE
        }
    }
}
