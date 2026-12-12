package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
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

    record Access(String application, @Nullable String owner) {}

    private String application(String token) {
        var application = api.get().uri("/oauth2/applications/@me").header("Authorization", token)
                .retrieve().body(Application.class);
        if (application == null || application.id() == null || application.id().isBlank()) {
            throw new RestClientException("Invalid Discord application");
        }
        return application.id();
    }

    Access lookup(String guild) {
        var token = authorization();
        return new Access(application(token), owner(guild, token));
    }

    @Nullable String checkedOwner(String guild, String expected) {
        var access = lookup(guild);
        if (!access.application().equals(expected)) throw new RestClientException("Discord application changed");
        return access.owner();
    }

    private @Nullable String owner(String guild, String authorization) {
        try {
            var result = api.get().uri("/guilds/{id}", guild).header("Authorization", authorization)
                    .retrieve().body(Membership.class);
            if (result == null || !guild.equals(result.id()) || result.owner() == null) {
                throw new RestClientException("Invalid Discord guild");
            }
            return result.owner();
        } catch (HttpClientErrorException failure) {
            // Only a Discord Unknown Guild or Missing Access response identifies an absent bot.
            if (failure.getStatusCode() == HttpStatus.NOT_FOUND || failure.getStatusCode() == HttpStatus.FORBIDDEN) {
                var error = failure.getResponseBodyAs(DiscordError.class);
                if (error != null && (error.code() == 10004 || error.code() == 50001)) return null;
            }
            throw failure;
        }
    }

    void leave(String guild, String expected) {
        var token = authorization();
        if (!application(token).equals(expected)) throw new RestClientException("Discord application changed");
        if (owner(guild, token) != null) {
            api.delete().uri("/users/@me/guilds/{id}", guild).header("Authorization", token)
                    .retrieve().toBodilessEntity();
        }
    }

    private record Application(String id) {}
    private record DiscordError(int code) {}
    private record Membership(String id, @JsonProperty("owner_id") String owner) {}
}
