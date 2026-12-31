package com.github.lucasskywalker64.guild.reaction;

import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.AssignableRole;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.GuildEmoji;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory.TargetChannel;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class ReactionRoleOperations {

    private ReactionRoleOperations() {}

    public record ListQuery(GuildActor actor, String guildId) {
        public ListQuery {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
        }
    }

    public record AddCommand(
            GuildActor actor,
            String guildId,
            @Nullable UUID expectedEnrollment,
            @Nullable String channelId,
            String messageInput,
            String roleId,
            String emoji
    ) {
        public AddCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(messageInput, "messageInput");
            Objects.requireNonNull(roleId, "roleId");
            Objects.requireNonNull(emoji, "emoji");
        }
    }

    public record RemoveCommand(
            GuildActor actor,
            String guildId,
            @Nullable UUID expectedEnrollment,
            String roleId
    ) {
        public RemoveCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(roleId, "roleId");
        }
    }

    public record RemoveByMessageCommand(
            GuildActor actor,
            String guildId,
            @Nullable UUID expectedEnrollment,
            String channelId,
            String messageId,
            boolean removeReactions
    ) {
        public RemoveByMessageCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(channelId, "channelId");
            Objects.requireNonNull(messageId, "messageId");
        }
    }

    public record MappingView(
            String roleId,
            String roleName,
            String channelId,
            @Nullable String channelName,
            String messageId,
            String emoji,
            boolean channelMissing,
            boolean roleMissing,
            boolean roleUnassignable
    ) {
        public MappingView {
            Objects.requireNonNull(roleId, "roleId");
            Objects.requireNonNull(roleName, "roleName");
            Objects.requireNonNull(channelId, "channelId");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(emoji, "emoji");
        }
    }

    public record SettingsView(
            String guildId,
            UUID enrollment,
            List<MappingView> mappings,
            List<TargetChannel> channels,
            List<AssignableRole> roles,
            List<GuildEmoji> emojis
    ) {
        public SettingsView {
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(enrollment, "enrollment");
            mappings = List.copyOf(Objects.requireNonNull(mappings, "mappings"));
            channels = List.copyOf(Objects.requireNonNull(channels, "channels"));
            roles = List.copyOf(Objects.requireNonNull(roles, "roles"));
            emojis = List.copyOf(Objects.requireNonNull(emojis, "emojis"));
        }
    }

    public record AddResult(MappingView added, SettingsView settings) {
        public AddResult {
            Objects.requireNonNull(added, "added");
            Objects.requireNonNull(settings, "settings");
        }
    }

    public record RemoveResult(
            ReactionRoleMapping removed,
            @Nullable String warning,
            SettingsView settings
    ) {
        public RemoveResult {
            Objects.requireNonNull(removed, "removed");
            Objects.requireNonNull(settings, "settings");
        }
    }

    public record BulkRemoveResult(
            List<ReactionRoleMapping> removed,
            List<String> warnings,
            SettingsView settings
    ) {
        public BulkRemoveResult {
            removed = List.copyOf(Objects.requireNonNull(removed, "removed"));
            warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings"));
            Objects.requireNonNull(settings, "settings");
        }
    }
}
