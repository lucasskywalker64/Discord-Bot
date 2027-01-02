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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
class DiscordTicketDirectory implements TicketGuildDirectory {

    private static final Logger log = LoggerFactory.getLogger(DiscordTicketDirectory.class);
    private static final int GUILD_TEXT_TYPE = 0;
    private static final int GUILD_CATEGORY_TYPE = 4;
    private static final int OVERWRITE_ROLE_TYPE = 0;
    private static final int OVERWRITE_MEMBER_TYPE = 1;
    private static final int COMPONENT_ACTION_ROW_TYPE = 1;
    private static final int COMPONENT_BUTTON_TYPE = 2;
    private static final int BUTTON_PRIMARY_STYLE = 1;
    private static final int DISCORD_ERR_UNKNOWN_CHANNEL = 10003;
    private static final int DISCORD_ERR_UNKNOWN_GUILD = 10004;
    private static final int DISCORD_ERR_UNKNOWN_ROLE = 10011;
    private static final int DISCORD_ERR_MISSING_ACCESS = 50001;
    private static final int DISCORD_ERR_MISSING_PERMISSIONS = 50013;
    private static final String VIEW_CHANNEL_BIT = "1024";
    // VIEW_CHANNEL (1024) | SEND_MESSAGES (2048) | ATTACH_FILES (32768) | READ_MESSAGE_HISTORY (65536)
    private static final String SUPPORT_ROLE_BITS = "101376";
    // VIEW_CHANNEL (1024) | MANAGE_CHANNEL (16) | SEND_MESSAGES (2048) | EMBED_LINKS (16384)
    // | ATTACH_FILES (32768) | READ_MESSAGE_HISTORY (65536)
    private static final String BOT_CATEGORY_BITS = "117776";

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
            var emojis = fetchEmojis(guildId, token);
            return new LookupResult.Present(new RemoteTicketGuildView(
                    owner, channels.categories(), channels.textChannels(), roles, emojis));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    @Override
    public ResourceResult createSupportRole(String guildId, @Nullable String expectedApplicationId, String name) {
        return postDiscordResource(expectedApplicationId, "/guilds/{id}/roles",
                Map.of("name", name, "mentionable", true), false, guildId);
    }

    @Override
    public ResourceResult createCategory(String guildId, @Nullable String expectedApplicationId, String name,
                                         String supportRoleId) {
        try {
            var verified = verifiedBot(expectedApplicationId);
            if (verified == null) {
                return new ResourceResult.Unavailable();
            }
            var overwrites = new ArrayList<Map<String, Object>>();
            overwrites.add(Map.of(
                    "id", guildId, "type", OVERWRITE_ROLE_TYPE, "allow", "0", "deny", VIEW_CHANNEL_BIT));
            overwrites.add(Map.of(
                    "id", supportRoleId, "type", OVERWRITE_ROLE_TYPE, "allow", SUPPORT_ROLE_BITS, "deny", "0"));
            if (verified.botUserId() != null) {
                overwrites.add(Map.of(
                        "id", verified.botUserId(), "type", OVERWRITE_MEMBER_TYPE,
                        "allow", BOT_CATEGORY_BITS, "deny", "0"));
            }
            var payload = Map.of(
                    "name", name,
                    "type", GUILD_CATEGORY_TYPE,
                    "permission_overwrites", overwrites
            );
            return postDiscordResourceWithToken(verified.token(), "/guilds/{id}/channels", payload, false, guildId);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    @Override
    public ResourceResult createLogChannel(String guildId, @Nullable String expectedApplicationId, String categoryId,
                                           String name) {
        var payload = Map.of(
                "name", name,
                "type", GUILD_TEXT_TYPE,
                "parent_id", categoryId
        );
        return postDiscordResource(expectedApplicationId, "/guilds/{id}/channels", payload, false, guildId);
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
        var payload = Map.of(
                "embeds", List.of(Map.of(
                        "title", title,
                        "description", description,
                        "color", TicketConstants.PANEL_EMBED_COLOR
                )),
                "components", List.of(Map.of(
                        "type", COMPONENT_ACTION_ROW_TYPE,
                        "components", List.of(Map.of(
                                "type", COMPONENT_BUTTON_TYPE,
                                "style", BUTTON_PRIMARY_STYLE,
                                "custom_id", TicketConstants.CREATE_TICKET_BUTTON_ID,
                                "label", TicketConstants.CREATE_TICKET_BUTTON_LABEL
                        ))
                ))
        );
        return postDiscordResource(expectedApplicationId, "/channels/{channelId}/messages", payload, true, channelId);
    }

    private ResourceResult postDiscordResource(@Nullable String expectedApplicationId, String uriTemplate,
                                               Object payload, boolean channelScoped, Object... uriVars) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ResourceResult.Unavailable();
            }
            return postDiscordResourceWithToken(token, uriTemplate, payload, channelScoped, uriVars);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    private ResourceResult postDiscordResourceWithToken(String token, String uriTemplate,
                                                        Object payload, boolean channelScoped, Object... uriVars) {
        try {
            var created = discord.api().post().uri(uriTemplate, uriVars)
                    .header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve().body(IdResponse.class);
            if (created == null || created.id() == null || created.id().isBlank()) {
                return new ResourceResult.Unavailable();
            }
            return new ResourceResult.Created(created.id());
        } catch (HttpClientErrorException failure) {
            return mapClientError(failure, channelScoped);
        } catch (RestClientException _) {
            return new ResourceResult.Unavailable();
        }
    }

    private @Nullable VerifiedBot verifiedBot(@Nullable String expectedApplicationId) {
        String token = discord.authorization();
        if (expectedApplicationId == null) {
            return null;
        }
        var identity = discord.botIdentity(token);
        if (!identity.applicationId().equals(expectedApplicationId)) {
            return null;
        }
        return new VerifiedBot(token, identity.botUserId());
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
                    .filter(c -> c != null && Integer.valueOf(GUILD_CATEGORY_TYPE).equals(c.type())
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
                    .filter(c -> c != null && Integer.valueOf(GUILD_TEXT_TYPE).equals(c.type())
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

    private static ResourceResult mapClientError(HttpClientErrorException failure, boolean channelScoped) {
        var error = parseDiscordError(failure);
        int code = error == null || error.code() == null ? 0 : error.code();
        if (code == DISCORD_ERR_UNKNOWN_GUILD) {
            return new ResourceResult.Absent();
        }
        if (code == DISCORD_ERR_UNKNOWN_CHANNEL || code == DISCORD_ERR_UNKNOWN_ROLE) {
            return new ResourceResult.NotFound();
        }
        if (code == DISCORD_ERR_MISSING_PERMISSIONS) {
            return new ResourceResult.MissingPermissions();
        }
        if (code == DISCORD_ERR_MISSING_ACCESS) {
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
            List<AssignableRole> roles,
            List<GuildEmoji> emojis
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

    private record VerifiedBot(String token, @Nullable String botUserId) {}
    private record IdResponse(@Nullable String id) {}
    private record DiscordError(@Nullable Integer code) {}
    private record DiscordChannel(@Nullable String id, @JsonProperty("guild_id") @Nullable String guildId,
                                  @Nullable Integer type, @Nullable String name, @Nullable Integer position) {}
    private record DiscordRole(@Nullable String id, @Nullable String name,
                               @Nullable Integer position, @Nullable Boolean managed) {}
    private record DiscordEmoji(@Nullable String id, @Nullable String name,
                                @Nullable Boolean animated, @Nullable Boolean available) {}
}
