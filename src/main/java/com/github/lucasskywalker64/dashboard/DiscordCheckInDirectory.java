package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.twitch.checkin.CheckInGuildDirectory;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

@Component
class DiscordCheckInDirectory implements CheckInGuildDirectory {

    private final DiscordGuilds discord;

    DiscordCheckInDirectory(DiscordGuilds discord) {
        this.discord = discord;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        try {
            String token = discord.authorization();
            if (expectedApplicationId == null || !discord.application(token).equals(expectedApplicationId)) {
                return new LookupResult.Unavailable();
            }
            String owner = discord.owner(guildId, token);
            if (owner == null) {
                return new LookupResult.Absent();
            }
            return new LookupResult.Present(new RemoteGuildView(owner));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    private record RemoteGuildView(String ownerId) implements GuildView {
        @Override
        public boolean isAdministrator(String discordId) {
            return ownerId.equals(discordId);
        }
    }
}
