package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.guild.GuildDirectory;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

@Component
class DiscordGuilds implements GuildDirectory {
    private static final int GUILD_VOICE_TYPE = 2;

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

    RestClient api() {
        return api;
    }

    String authorization() {
        var bot = installation.discordConnectionSettings();
        if (!bot.enabled() || bot.token() == null) {
            throw new RestClientException("Discord bot is unavailable");
        }
        return "Bot " + bot.token();
    }

    record Access(String application, @Nullable String owner) {}

    record BotIdentity(String applicationId, @Nullable String botUserId) {}

    String application(String token) {
        var application = api.get().uri("/oauth2/applications/@me").header("Authorization", token)
                .retrieve().body(Application.class);
        if (application == null || application.id() == null || application.id().isBlank()) {
            throw new RestClientException("Invalid Discord application");
        }
        return application.id();
    }

    BotIdentity botIdentity(String token) {
        var application = api.get().uri("/oauth2/applications/@me").header("Authorization", token)
                .retrieve().body(Application.class);
        if (application == null || application.id() == null || application.id().isBlank()) {
            throw new RestClientException("Invalid Discord application");
        }
        String botUserId = application.bot() != null && application.bot().id() != null
                && !application.bot().id().isBlank()
                ? application.bot().id()
                : selfUserId(token);
        return new BotIdentity(application.id(), botUserId);
    }

    private @Nullable String selfUserId(String token) {
        var user = api.get().uri("/users/@me").header("Authorization", token)
                .retrieve().body(BotUser.class);
        return user == null || user.id() == null || user.id().isBlank() ? null : user.id();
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

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        try {
            var token = authorization();
            if (expectedApplicationId == null || !application(token).equals(expectedApplicationId)) {
                return new LookupResult.Unavailable();
            }
            var owner = owner(guildId, token);
            if (owner == null) {
                return new LookupResult.Absent();
            }
            var channels = voiceChannels(guildId, token);
            if (channels == null) {
                return new LookupResult.Absent();
            }
            return new LookupResult.Present(new RemoteGuildView(owner, channels));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    @Nullable String owner(String guild, String authorization) {
        try {
            var result = api.get().uri("/guilds/{id}", guild).header("Authorization", authorization)
                    .retrieve().body(Membership.class);
            if (result == null || !guild.equals(result.id()) || result.owner() == null) {
                throw new RestClientException("Invalid Discord guild");
            }
            return result.owner();
        } catch (HttpClientErrorException failure) {
            if (isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<VoiceChannel> voiceChannels(String guild, String authorization) {
        try {
            var result = api.get().uri("/guilds/{id}/channels", guild).header("Authorization", authorization)
                    .retrieve().body(DiscordChannel[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord channels response");
            }
            return Arrays.stream(result)
                    .filter(channel -> channel != null
                            && channel.type() == GUILD_VOICE_TYPE
                            && channel.id() != null && !channel.id().isBlank()
                            && (channel.guildId() == null || guild.equals(channel.guildId())))
                    .map(channel -> new VoiceChannel(
                            channel.id(),
                            channel.name() == null || channel.name().isBlank() ? channel.id() : channel.name(),
                            channel.position() == null ? 0 : channel.position()))
                    .sorted(Comparator.comparingInt(VoiceChannel::position)
                            .thenComparing(VoiceChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(VoiceChannel::id))
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (isAbsent(failure)) return null;
            throw failure;
        }
    }

    // Only a Discord Unknown Guild or Missing Access response identifies an absent bot.
    static boolean isAbsent(HttpClientErrorException failure) {
        if (failure.getStatusCode() == HttpStatus.NOT_FOUND || failure.getStatusCode() == HttpStatus.FORBIDDEN) {
            var error = failure.getResponseBodyAs(DiscordError.class);
            return error != null && (error.code() == 10004 || error.code() == 50001);
        }
        return false;
    }

    void leave(String guild, String expected) {
        var token = authorization();
        if (!application(token).equals(expected)) throw new RestClientException("Discord application changed");
        if (owner(guild, token) != null) {
            api.delete().uri("/users/@me/guilds/{id}", guild).header("Authorization", token)
                    .retrieve().toBodilessEntity();
        }
    }

    private record RemoteGuildView(String ownerId, List<VoiceChannel> voiceChannels) implements GuildView {
        @Override
        public boolean hasVoiceChannel(String channelId) {
            return voiceChannels.stream().anyMatch(channel -> channel.id().equals(channelId));
        }
    }

    private record Application(String id, @Nullable BotUser bot) {}
    private record BotUser(@Nullable String id) {}
    private record DiscordError(int code) {}
    private record Membership(String id, @JsonProperty("owner_id") String owner) {}
    private record DiscordChannel(String id, @JsonProperty("guild_id") @Nullable String guildId, int type,
                                  @Nullable String name, @Nullable Integer position) {}
}
