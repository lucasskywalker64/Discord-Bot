package com.github.lucasskywalker64.guild.twitch;

import com.github.lucasskywalker64.guild.NotificationGuildDirectory;
import com.github.lucasskywalker64.guild.GuildActor;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class TwitchNotificationOperations {

    private TwitchNotificationOperations() {
    }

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
            String twitchUsername,
            String channelId,
            String message,
            @Nullable String roleId
    ) {
        public AddCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(twitchUsername, "twitchUsername");
            Objects.requireNonNull(channelId, "channelId");
            Objects.requireNonNull(message, "message");
        }
    }

    public record EditCommand(
            GuildActor actor,
            String guildId,
            @Nullable UUID expectedEnrollment,
            String twitchTarget,
            @Nullable Integer expectedVersion,
            @Nullable String channelId,
            @Nullable String message,
            boolean roleSpecified,
            @Nullable String roleId
    ) {
        public EditCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(twitchTarget, "twitchTarget");
        }
    }

    public record RemoveCommand(
            GuildActor actor,
            String guildId,
            @Nullable UUID expectedEnrollment,
            String twitchTarget
    ) {
        public RemoveCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(twitchTarget, "twitchTarget");
        }
    }

    public enum SubscriptionSyncStatus {
        ACTIVE,
        PENDING,
        FAILED,
        DISABLED
    }

    public record FollowedChannelView(
            String twitchUserId,
            String login,
            String channelId,
            boolean channelMissing,
            String message,
            @Nullable String roleId,
            boolean roleMissing,
            int version,
            SubscriptionSyncStatus syncStatus,
            @Nullable String syncError
    ) {}

    public record SettingsView(
            String guildId,
            UUID enrollment,
            boolean twitchEnabled,
            List<FollowedChannelView> follows,
            List<NotificationGuildDirectory.NotificationChannel> channels,
            List<NotificationGuildDirectory.PingRole> roles,
            List<NotificationGuildDirectory.GuildEmoji> emojis
    ) {
        public SettingsView {
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(enrollment, "enrollment");
            follows = List.copyOf(follows);
            channels = List.copyOf(channels);
            roles = List.copyOf(roles);
            emojis = List.copyOf(emojis);
        }
    }
}
