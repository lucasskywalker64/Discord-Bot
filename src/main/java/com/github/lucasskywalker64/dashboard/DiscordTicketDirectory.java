package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketGuildDirectory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
class DiscordTicketDirectory implements TicketGuildDirectory {

    private static final Logger log = LoggerFactory.getLogger(DiscordTicketDirectory.class);
    private static final int GUILD_TEXT_TYPE = 0;
    private static final int GUILD_CATEGORY_TYPE = 4;
    private static final String VIEW_CHANNEL_BIT = "1024";
    // VIEW_CHANNEL (1024) | SEND_MESSAGES (2048) | ATTACH_FILES (32768) | READ_MESSAGE_HISTORY (65536)
    private static final String SUPPORT_ROLE_BITS = "101376";

    private final DiscordGuilds discord;

    DiscordTicketDirectory(DiscordGuilds discord) {
        this.discord = discord;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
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
            return new LookupResult.Present(new RemoteTicketGuildView(
                    owner, channels.categories(), channels.textChannels(), roles));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    @Override
    public ResourceResult createSupportRole(String guildId, @Nullable String expectedApplicationId, String name) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ResourceResult.Unavailable();
            }
            var created = discord.api().post().uri("/guilds/{id}/roles", guildId)
                    .header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("name", name, "mentionable", true))
                    .retrieve().body(IdResponse.class);
            if (created == null || created.id() == null || created.id().isBlank()) {
                return new ResourceResult.Unavailable();
            }
            return new ResourceResult.Created(created.id());
        } catch (HttpClientErrorException failure) {
            return mapClientError(failure, false);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    @Override
    public ResourceResult createCategory(String guildId, @Nullable String expectedApplicationId, String name,
                                         String supportRoleId) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ResourceResult.Unavailable();
            }
            var payload = Map.of(
                    "name", name,
                    "type", GUILD_CATEGORY_TYPE,
                    "permission_overwrites", List.of(
                            Map.of("id", guildId, "type", 0, "allow", "0", "deny", VIEW_CHANNEL_BIT),
                            Map.of("id", supportRoleId, "type", 0, "allow", SUPPORT_ROLE_BITS, "deny", "0")
                    )
            );
            var created = discord.api().post().uri("/guilds/{id}/channels", guildId)
                    .header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve().body(IdResponse.class);
            if (created == null || created.id() == null || created.id().isBlank()) {
                return new ResourceResult.Unavailable();
            }
            return new ResourceResult.Created(created.id());
        } catch (HttpClientErrorException failure) {
            return mapClientError(failure, false);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    @Override
    public ResourceResult createLogChannel(String guildId, @Nullable String expectedApplicationId, String categoryId,
                                           String name) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ResourceResult.Unavailable();
            }
            var payload = Map.of(
                    "name", name,
                    "type", GUILD_TEXT_TYPE,
                    "parent_id", categoryId
            );
            var created = discord.api().post().uri("/guilds/{id}/channels", guildId)
                    .header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve().body(IdResponse.class);
            if (created == null || created.id() == null || created.id().isBlank()) {
                return new ResourceResult.Unavailable();
            }
            return new ResourceResult.Created(created.id());
        } catch (HttpClientErrorException failure) {
            return mapClientError(failure, false);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    @Override
    public void deleteRole(String guildId, @Nullable String expectedApplicationId, String roleId) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return;
            }
            discord.api().delete().uri("/guilds/{guildId}/roles/{roleId}", guildId, roleId)
                    .header("Authorization", token)
                    .retrieve().toBodilessEntity();
        } catch (RestClientException failure) {
            log.warn("Best-effort REST role deletion failed guildId={} roleId={}", guildId, roleId, failure);
        }
    }

    @Override
    public void deleteChannel(String guildId, @Nullable String expectedApplicationId, String channelId) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return;
            }
            discord.api().delete().uri("/channels/{channelId}", channelId)
                    .header("Authorization", token)
                    .retrieve().toBodilessEntity();
        } catch (RestClientException failure) {
            log.warn("Best-effort REST channel deletion failed channelId={}", channelId, failure);
        }
    }

    @Override
    public ResourceResult postPanel(String guildId, @Nullable String expectedApplicationId, String channelId,
                                    String title, String description) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ResourceResult.Unavailable();
            }
            var payload = Map.of(
                    "embeds", List.of(Map.of(
                            "title", title,
                            "description", description,
                            "color", TicketConstants.PANEL_EMBED_COLOR
                    )),
                    "components", List.of(Map.of(
                            "type", 1,
                            "components", List.of(Map.of(
                                    "type", 2,
                                    "style", 1,
                                    "custom_id", TicketConstants.CREATE_TICKET_BUTTON_ID,
                                    "label", TicketConstants.CREATE_TICKET_BUTTON_LABEL
                            ))
                    ))
            );
            var created = discord.api().post().uri("/channels/{channelId}/messages", channelId)
                    .header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve().body(IdResponse.class);
            if (created == null || created.id() == null || created.id().isBlank()) {
                return new ResourceResult.Unavailable();
            }
            return new ResourceResult.Created(created.id());
        } catch (HttpClientErrorException failure) {
            return mapClientError(failure, true);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    private @Nullable String verifiedToken(@Nullable String expectedApplicationId) {
        String token = discord.authorization();
        if (expectedApplicationId == null || !discord.application(token).equals(expectedApplicationId)) {
            return null;
        }
        return token;
    }

    private @Nullable ChannelCollections fetchChannels(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/channels", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordChannel[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord channels response");
            }
            var categories = Arrays.stream(result)
                    .filter(c -> c != null && c.type() == GUILD_CATEGORY_TYPE
                            && c.id() != null && !c.id().isBlank()
                            && (c.guildId() == null || guildId.equals(c.guildId())))
                    .map(c -> new CategoryChannel(
                            c.id(),
                            c.name() == null || c.name().isBlank() ? c.id() : c.name(),
                            c.position() == null ? 0 : c.position()))
                    .sorted(Comparator.comparingInt(CategoryChannel::position)
                            .thenComparing(CategoryChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(CategoryChannel::id))
                    .toList();
            var textChannels = Arrays.stream(result)
                    .filter(c -> c != null && c.type() == GUILD_TEXT_TYPE
                            && c.id() != null && !c.id().isBlank()
                            && (c.guildId() == null || guildId.equals(c.guildId())))
                    .map(c -> new TextChannel(
                            c.id(),
                            c.name() == null || c.name().isBlank() ? c.id() : c.name(),
                            c.position() == null ? 0 : c.position()))
                    .sorted(Comparator.comparingInt(TextChannel::position)
                            .thenComparing(TextChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(TextChannel::id))
                    .toList();
            return new ChannelCollections(categories, textChannels);
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<AssignableRole> fetchRoles(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/roles", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordRole[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord roles response");
            }
            return Arrays.stream(result)
                    .filter(r -> r != null && r.id() != null && !r.id().isBlank()
                            && !guildId.equals(r.id())
                            && !Boolean.TRUE.equals(r.managed()))
                    .map(r -> new AssignableRole(
                            r.id(),
                            r.name() == null || r.name().isBlank() ? r.id() : r.name(),
                            r.position() == null ? 0 : r.position()))
                    .sorted(Comparator.comparingInt(AssignableRole::position).reversed()
                            .thenComparing(AssignableRole::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(AssignableRole::id))
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private static ResourceResult mapClientError(HttpClientErrorException failure, boolean channelScoped) {
        var error = parseDiscordError(failure);
        int code = error == null ? 0 : error.code();
        if (code == 10004) {
            return new ResourceResult.Absent();
        }
        if (code == 10003 || code == 10011) {
            return new ResourceResult.NotFound();
        }
        if (code == 50013) {
            return new ResourceResult.MissingPermissions();
        }
        if (code == 50001) {
            return channelScoped ? new ResourceResult.MissingPermissions() : new ResourceResult.Absent();
        }
        if (failure.getStatusCode() == HttpStatus.FORBIDDEN) {
            return new ResourceResult.MissingPermissions();
        }
        if (failure.getStatusCode() == HttpStatus.NOT_FOUND) {
            return new ResourceResult.NotFound();
        }
        return new ResourceResult.Unavailable();
    }

    private static @Nullable DiscordError parseDiscordError(HttpClientErrorException failure) {
        try {
            return failure.getResponseBodyAs(DiscordError.class);
        } catch (RuntimeException _) {
            return null;
        }
    }

    private record ChannelCollections(List<CategoryChannel> categories, List<TextChannel> textChannels) {}

    private record RemoteTicketGuildView(
            String ownerId,
            List<CategoryChannel> categories,
            List<TextChannel> textChannels,
            List<AssignableRole> roles
    ) implements GuildView {
        @Override
        public boolean isAdministrator(String discordId) {
            return ownerId.equals(discordId);
        }

        @Override
        public boolean hasCategory(String categoryId) {
            return categories.stream().anyMatch(c -> c.id().equals(categoryId));
        }

        @Override
        public boolean hasTextChannel(String channelId) {
            return textChannels.stream().anyMatch(c -> c.id().equals(channelId));
        }

        @Override
        public boolean hasAssignableRole(String roleId) {
            return roles.stream().anyMatch(r -> r.id().equals(roleId));
        }
    }

    private record IdResponse(@Nullable String id) {}
    private record DiscordError(int code) {}
    private record DiscordChannel(@Nullable String id, @JsonProperty("guild_id") @Nullable String guildId,
                                  int type, @Nullable String name, @Nullable Integer position) {}
    private record DiscordRole(@Nullable String id, @Nullable String name,
                               @Nullable Integer position, @Nullable Boolean managed) {}
}
