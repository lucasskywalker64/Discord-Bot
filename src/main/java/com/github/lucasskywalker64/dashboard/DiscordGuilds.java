package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;

@Component
class DiscordGuilds {
    private final InstallationConfigurationService installation;
    private final RestClient api;

    DiscordGuilds(InstallationConfigurationService installation,
                  @Value("${dashboard.discord.api-base:https://discord.com/api/v10}") String base) {
        this.installation = installation;
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        transport.setReadTimeout(Duration.ofSeconds(5));
        api = RestClient.builder().baseUrl(base).requestFactory(transport).build();
    }

    String invite(String guild) {
        var settings = installation.discordOAuthSettings();
        return "https://discord.com/oauth2/authorize?scope=bot%20applications.commands&client_id="
                + settings.clientId() + "&guild_id=" + guild + "&disable_guild_select=true";
    }

    private String authorization() {
        var bot = installation.discordConnectionSettings();
        if (!bot.enabled() || bot.token() == null) {
            throw new RestClientException("Discord bot is unavailable");
        }
        return "Bot " + bot.token();
    }

    @Nullable String owner(String guild) {
        try {
            var result = api.get().uri("/guilds/{id}", guild).header("Authorization", authorization())
                    .retrieve().body(Membership.class);
            if (result == null || !guild.equals(result.id()) || result.owner() == null) {
                throw new RestClientException("Invalid Discord guild");
            }
            return result.owner();
        } catch (HttpClientErrorException.NotFound _) {
            return null;
        }
    }

    void leave(String guild) {
        if (owner(guild) != null) {
            api.delete().uri("/users/@me/guilds/{id}", guild).header("Authorization", authorization())
                    .retrieve().toBodilessEntity();
        }
    }

    private record Membership(String id, @JsonProperty("owner_id") String owner) {}
}
