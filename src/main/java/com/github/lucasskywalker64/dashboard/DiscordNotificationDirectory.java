package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

@Component
class DiscordNotificationDirectory implements NotificationGuildDirectory {

    private static final Logger log = LoggerFactory.getLogger(DiscordNotificationDirectory.class);
    private static final int GUILD_TEXT_TYPE = 0;
    private static final int GUILD_NEWS_TYPE = 5;
    private static final int PUBLIC_THREAD_TYPE = 11;

    private final DiscordGuilds discord;

    DiscordNotificationDirectory(DiscordGuilds discord) {
        this.discord = discord;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId, boolean includePublicThreads) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new LookupResult.Unavailable();
            }
            String owner = discord.owner(guildId, token);
            if (owner == null) {
                return new LookupResult.Absent();
            }
            var channels = fetchChannels(guildId, token);
            if (channels == null) {
                return new LookupResult.Absent();
            }
            var roles = fetchRoles(guildId, token);
            if (roles == null) {
                return new LookupResult.Absent();
            }
            if (includePublicThreads) {
                var destinations = new ArrayList<>(channels);
                destinations.addAll(fetchPublicThreads(guildId, token));
                return new LookupResult.Present(new RemoteGuildView(owner, List.copyOf(destinations), roles, List.of()));
            }
            var emojis = fetchEmojis(guildId, token);
            return new LookupResult.Present(new RemoteGuildView(owner, channels, roles, emojis));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    private List<NotificationChannel> fetchPublicThreads(String guildId, String token) {
        var result = discord.api().get().uri("/guilds/{id}/threads/active", guildId)
                .header("Authorization", token).retrieve().body(ActiveThreads.class);
        if (result == null || result.threads() == null) {
            throw new RestClientException("Invalid Discord active threads response");
        }
        return result.threads().stream()
                .filter(thread -> thread != null && Integer.valueOf(PUBLIC_THREAD_TYPE).equals(thread.type())
                        && guildId.equals(thread.guildId()) && thread.id() != null && thread.name() != null)
                .map(thread -> new NotificationChannel(thread.id(), thread.name(), Integer.MAX_VALUE, false))
                .sorted(Comparator.comparing(NotificationChannel::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(NotificationChannel::id))
                .toList();
    }

    private @Nullable String verifiedToken(@Nullable String expectedApplicationId) {
        String token = discord.authorization();
        if (expectedApplicationId == null || !discord.application(token).equals(expectedApplicationId)) {
            return null;
        }
        return token;
    }

    private @Nullable List<NotificationChannel> fetchChannels(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/channels", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordChannel[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord channels response");
            }
            return Arrays.stream(result)
                    .filter(c -> c != null
                            && c.type() != null
                            && (c.type() == GUILD_TEXT_TYPE || c.type() == GUILD_NEWS_TYPE)
                            && c.id() != null && !c.id().isBlank()
                            && (c.guildId() == null || guildId.equals(c.guildId())))
                    .map(c -> new NotificationChannel(
                            c.id(),
                            c.name() == null || c.name().isBlank() ? c.id() : c.name(),
                            c.position() == null ? 0 : c.position(),
                            c.type() == GUILD_NEWS_TYPE))
                    .sorted(Comparator.comparingInt(NotificationChannel::position)
                            .thenComparing(NotificationChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(NotificationChannel::id))
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<PingRole> fetchRoles(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/roles", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordRole[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord roles response");
            }
            var list = new ArrayList<PingRole>();
            list.add(new PingRole(guildId, "@everyone", Integer.MAX_VALUE, true));
            Arrays.stream(result)
                    .filter(r -> r != null && r.id() != null && !r.id().isBlank()
                            && !guildId.equals(r.id())
                            && !Boolean.TRUE.equals(r.managed()))
                    .map(r -> new PingRole(
                            r.id(),
                            r.name() == null || r.name().isBlank() ? r.id() : r.name(),
                            r.position() == null ? 0 : r.position(),
                            false))
                    .sorted(Comparator.comparingInt(PingRole::position).reversed()
                            .thenComparing(PingRole::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(PingRole::id))
                    .forEach(list::add);
            return List.copyOf(list);
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private List<GuildEmoji> fetchEmojis(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/emojis", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordEmoji[].class);
            if (result == null) {
                return List.of();
            }
            return Arrays.stream(result)
                    .filter(e -> e != null
                            && e.id() != null && !e.id().isBlank()
                            && e.name() != null && !e.name().isBlank()
                            && !Boolean.FALSE.equals(e.available()))
                    .map(e -> new GuildEmoji(e.id(), e.name(), Boolean.TRUE.equals(e.animated())))
                    .sorted(Comparator.comparing(GuildEmoji::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(GuildEmoji::id))
                    .toList();
        } catch (RestClientException failure) {
            log.warn("Could not load custom emojis for guildId={}; continuing without emoji suggestions",
                    guildId, failure);
            return List.of();
        }
    }

    private record RemoteGuildView(
            String ownerId,
            List<NotificationChannel> channels,
            List<PingRole> roles,
            List<GuildEmoji> emojis
    ) implements GuildView {
        @Override
        public boolean isAdministrator(String discordId) {
            return ownerId.equals(discordId);
        }

        @Override
        public boolean hasNotificationChannel(String channelId) {
            return channels.stream().anyMatch(c -> c.id().equals(channelId));
        }

        @Override
        public boolean hasPingRole(String roleId) {
            return roles.stream().anyMatch(r -> r.id().equals(roleId));
        }
    }

    private record DiscordChannel(@Nullable String id, @JsonProperty("guild_id") @Nullable String guildId,
                                  @Nullable Integer type, @Nullable String name, @Nullable Integer position) {}

    private record DiscordRole(@Nullable String id, @Nullable String name,
                               @Nullable Integer position, @Nullable Boolean managed) {}

    private record ActiveThreads(@Nullable List<DiscordChannel> threads) {}

    private record DiscordEmoji(@Nullable String id, @Nullable String name,
                                @Nullable Boolean animated, @Nullable Boolean available) {}
}
