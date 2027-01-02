package com.github.lucasskywalker64.guild.reaction;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public interface ReactionRoleGuildDirectory {

    LookupResult inspect(String guildId, @Nullable String expectedApplicationId);

    MessageCheckResult verifyMessage(String guildId, @Nullable String expectedApplicationId,
                                     String channelId, String messageId);

    ReactionResult addReaction(String guildId, @Nullable String expectedApplicationId,
                               String channelId, String messageId, String formattedEmoji);

    ReactionResult removeOwnReaction(String guildId, @Nullable String expectedApplicationId,
                                     String channelId, String messageId, String formattedEmoji);

    enum ChannelKind {
        TEXT,
        ANNOUNCEMENT,
        PUBLIC_THREAD
    }

    record TargetChannel(String id, String name, int position, ChannelKind kind) {
        public TargetChannel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(kind, "kind");
        }
    }

    record AssignableRole(String id, String name, int position) {
        public AssignableRole {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record GuildEmoji(String id, String name, boolean animated) {
        public GuildEmoji {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    interface GuildView {
        String ownerId();

        boolean isAdministrator(String discordId);

        boolean hasTargetChannel(String channelId);

        Optional<String> findChannelName(String channelId);

        boolean hasRole(String roleId);

        boolean botCanManageRoles();

        boolean hasAssignableRole(String roleId);

        boolean canActorManageRole(String actorDiscordId, String roleId);

        Optional<String> findRoleName(String roleId);

        Optional<GuildEmoji> findEmojiById(String emojiId);

        List<TargetChannel> channels();

        List<AssignableRole> roles();

        default Map<String, String> roleNames() {
            return Map.of();
        }

        List<GuildEmoji> emojis();
    }

    sealed interface LookupResult {
        record Present(GuildView guild) implements LookupResult {
            public Present {
                Objects.requireNonNull(guild, "guild");
            }
        }

        record Absent() implements LookupResult {}

        record Unavailable() implements LookupResult {}
    }

    sealed interface MessageCheckResult {
        record Exists() implements MessageCheckResult {}

        record NotFound() implements MessageCheckResult {}

        record MissingPermissions() implements MessageCheckResult {}

        record Absent() implements MessageCheckResult {}

        record Unavailable() implements MessageCheckResult {}
    }

    sealed interface ReactionResult {
        record Succeeded() implements ReactionResult {}

        record NotFound() implements ReactionResult {}

        record InvalidEmoji() implements ReactionResult {}

        record MissingPermissions() implements ReactionResult {}

        record Absent() implements ReactionResult {}

        record Unavailable() implements ReactionResult {}
    }
}
