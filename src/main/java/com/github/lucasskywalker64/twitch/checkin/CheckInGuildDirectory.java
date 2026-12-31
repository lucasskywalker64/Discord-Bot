package com.github.lucasskywalker64.twitch.checkin;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

public interface CheckInGuildDirectory {

    LookupResult inspect(String guildId, @Nullable String expectedApplicationId);

    interface GuildView {
        String ownerId();

        boolean isAdministrator(String discordId);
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
