package com.github.lucasskywalker64.guild;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public interface NotificationGuildDirectory {

    LookupResult inspect(String guildId, @Nullable String expectedApplicationId, boolean includePublicThreads);

    default LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        return inspect(guildId, expectedApplicationId, false);
    }

    record NotificationChannel(String id, String name, int position, boolean announcement) {
        public NotificationChannel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record PingRole(String id, String name, int position, boolean everyone) {
        public PingRole {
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

        boolean hasNotificationChannel(String channelId);

        boolean hasPingRole(String roleId);

        List<NotificationChannel> channels();

        List<PingRole> roles();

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
}
