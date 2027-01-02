package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public interface TicketGuildDirectory {

    LookupResult inspect(String guildId, @Nullable String expectedApplicationId);

    ResourceResult createSupportRole(String guildId, @Nullable String expectedApplicationId, String name);

    ResourceResult createCategory(String guildId, @Nullable String expectedApplicationId, String name,
                                  String supportRoleId);

    ResourceResult createLogChannel(String guildId, @Nullable String expectedApplicationId, String categoryId,
                                    String name);

    void deleteRole(String guildId, @Nullable String expectedApplicationId, String roleId);

    void deleteChannel(String guildId, @Nullable String expectedApplicationId, String channelId);

    ResourceResult postPanel(String guildId, @Nullable String expectedApplicationId, String channelId,
                             String title, String description);

    record CategoryChannel(String id, String name, int position) {
        public CategoryChannel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    record TextChannel(String id, String name, int position) {
        public TextChannel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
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

        boolean hasCategory(String categoryId);

        boolean hasTextChannel(String channelId);

        boolean hasAssignableRole(String roleId);

        List<CategoryChannel> categories();

        List<TextChannel> textChannels();

        List<AssignableRole> roles();

        default List<GuildEmoji> emojis() {
            return List.of();
        }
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

    sealed interface ResourceResult {
        record Created(String id) implements ResourceResult {
            public Created {
                Objects.requireNonNull(id, "id");
            }
        }

        record MissingPermissions() implements ResourceResult {}

        record NotFound() implements ResourceResult {}

        record Absent() implements ResourceResult {}

        record Unavailable() implements ResourceResult {}
    }
}
