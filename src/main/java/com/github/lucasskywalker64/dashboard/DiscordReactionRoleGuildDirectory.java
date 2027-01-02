package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleEmoji;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
class DiscordReactionRoleGuildDirectory implements GuildMessageDirectory {

    private static final int GUILD_TEXT_TYPE = 0;
    private static final int GUILD_NEWS_TYPE = 5;
    private static final int PUBLIC_THREAD_TYPE = 11;
    private static final int PERMISSION_ADMINISTRATOR_BIT = 3;
    private static final int PERMISSION_MANAGE_ROLES_BIT = 28;
    private static final int DISCORD_ERR_UNKNOWN_CHANNEL = 10003;
    private static final int DISCORD_ERR_UNKNOWN_GUILD = 10004;
    private static final int DISCORD_ERR_UNKNOWN_MESSAGE = 10008;
    private static final int DISCORD_ERR_UNKNOWN_EMOJI = 10014;
    private static final int DISCORD_ERR_MISSING_ACCESS = 50001;
    private static final int DISCORD_ERR_MISSING_PERMISSIONS = 50013;
    private static final int DISCORD_ERR_REACTION_BLOCKED = 90001;

    private final DiscordGuilds discord;

    DiscordReactionRoleGuildDirectory(DiscordGuilds discord) {
        this.discord = discord;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        try {
            var verified = verifiedBot(expectedApplicationId);
            if (verified == null || verified.botUserId() == null) {
                return new LookupResult.Unavailable();
            }
            String token = verified.token();
            String owner = discord.owner(guildId, token);
            if (owner == null) {
                return new LookupResult.Absent();
            }
            var channels = fetchChannels(guildId, token);
            if (channels == null) {
                return new LookupResult.Absent();
            }
            var threads = fetchActivePublicThreads(guildId, token);
            if (threads == null) {
                return new LookupResult.Absent();
            }
            var allChannels = new ArrayList<TargetChannel>(channels.size() + threads.size());
            allChannels.addAll(channels);
            allChannels.addAll(threads);

            var allRoles = fetchRoles(guildId, token);
            if (allRoles == null) {
                return new LookupResult.Absent();
            }
            var botRoleIds = fetchMemberRoleIds(guildId, verified.botUserId(), token);
            if (botRoleIds == null) {
                return new LookupResult.Absent();
            }
            var emojis = fetchEmojis(guildId, token);
            if (emojis == null) {
                return new LookupResult.Absent();
            }
            return new LookupResult.Present(buildView(owner, guildId, allChannels, allRoles, botRoleIds, emojis));
        } catch (RestClientException _) {
            return new LookupResult.Unavailable();
        }
    }

    @Override
    public MessageCheckResult verifyMessage(String guildId, @Nullable String expectedApplicationId,
                                            String channelId, String messageId) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new MessageCheckResult.Unavailable();
            }
            var message = discord.api().get()
                    .uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                    .header("Authorization", token)
                    .retrieve()
                    .body(DiscordMessage.class);
            if (message == null || !messageId.equals(message.id())
                    || (message.channelId() != null && !channelId.equals(message.channelId()))) {
                return new MessageCheckResult.NotFound();
            }
            return new MessageCheckResult.Exists();
        } catch (HttpClientErrorException failure) {
            return mapMessageError(failure);
        } catch (RestClientException _) {
            return new MessageCheckResult.Unavailable();
        }
    }

    @Override
    public ReactionResult addReaction(String guildId, @Nullable String expectedApplicationId,
                                      String channelId, String messageId, String formattedEmoji) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ReactionResult.Unavailable();
            }
            String reactionCode = ReactionRoleEmoji.toReactionCode(formattedEmoji);
            discord.api().put()
                    .uri("/channels/{channelId}/messages/{messageId}/reactions/{emoji}/@me",
                            channelId, messageId, reactionCode)
                    .header("Authorization", token)
                    .retrieve()
                    .toBodilessEntity();
            return new ReactionResult.Succeeded();
        } catch (HttpClientErrorException failure) {
            return mapReactionError(failure);
        } catch (RestClientException _) {
            return new ReactionResult.Unavailable();
        }
    }

    @Override
    public ReactionResult removeOwnReaction(String guildId, @Nullable String expectedApplicationId,
                                            String channelId, String messageId, String formattedEmoji) {
        try {
            String token = verifiedToken(expectedApplicationId);
            if (token == null) {
                return new ReactionResult.Unavailable();
            }
            String reactionCode = ReactionRoleEmoji.toReactionCode(formattedEmoji);
            discord.api().delete()
                    .uri("/channels/{channelId}/messages/{messageId}/reactions/{emoji}/@me",
                            channelId, messageId, reactionCode)
                    .header("Authorization", token)
                    .retrieve()
                    .toBodilessEntity();
            return new ReactionResult.Succeeded();
        } catch (HttpClientErrorException failure) {
            return mapReactionError(failure);
        } catch (RestClientException _) {
            return new ReactionResult.Unavailable();
        }
    }

    @Override
    public Ownership verifyOwner(String guildId, @Nullable String applicationId, String ownerId) {
        try {
            String token = verifiedToken(applicationId);
            if (token == null) {
                return Ownership.UNAVAILABLE;
            }
            String currentOwner = discord.owner(guildId, token);
            if (currentOwner == null) {
                return Ownership.UNAVAILABLE;
            }
            return ownerId.equals(currentOwner) ? Ownership.CONFIRMED : Ownership.CHANGED;
        } catch (RestClientException _) {
            return Ownership.UNAVAILABLE;
        }
    }

    @Override
    public MessageRead readMessage(String guildId, @Nullable String applicationId, String channelId, String messageId) {
        try {
            var bot = verifiedBot(applicationId);
            if (bot == null || bot.botUserId() == null) {
                return Result.Failure.UNAVAILABLE;
            }
            var message = discord.api().get().uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                    .header("Authorization", bot.token()).retrieve().body(JsonNode.class);
            if (message == null || !matchesMessage(message, channelId, messageId)) {
                return Result.Failure.UNAVAILABLE;
            }
            String authorId = message.path("author").path("id").stringValue(null);
            String content = message.path("content").stringValue(null);
            if (authorId == null || authorId.isBlank() || content == null || !message.path("embeds").isArray()) {
                return Result.Failure.UNAVAILABLE;
            }
            var embed = message.path("embeds").path(0);
            var preview = "rich".equals(embed.path("type").stringValue(null)) ? new EmbedPreview(embed.path("description").stringValue(null),
                    embed.path("title").stringValue(null), embed.path("thumbnail").path("url").stringValue(null)) : null;
            return new MessagePreview(bot.botUserId().equals(authorId), false, content, preview);
        } catch (HttpClientErrorException failure) {
            return classifyMessageFailure(failure);
        } catch (RestClientException _) {
            return Result.Failure.UNAVAILABLE;
        }
    }

    @Override
    public Result createMessage(String guildId, @Nullable String applicationId, String channelId, Draft draft) {
        try {
            String token = verifiedToken(applicationId);
            if (token == null) {
                return Result.Failure.UNAVAILABLE;
            }
            var body = payload(draft);
            if (draft.embed()) {
                applyDraft(body.putArray("embeds").addObject(), draft);
            }
            var response = discord.api().post().uri("/channels/{channelId}/messages", channelId)
                    .header("Authorization", token).body(body)
                    .retrieve().body(JsonNode.class);
            String messageId = response == null ? null : response.path("id").stringValue(null);
            return GuildMessageHandler.isId(messageId) && channelId.equals(response.path("channel_id").stringValue(null))
                    ? new Result.Success(messageId) : Result.Failure.UNAVAILABLE;
        } catch (HttpClientErrorException failure) {
            return classifyMessageFailure(failure);
        } catch (RestClientException _) {
            return Result.Failure.UNAVAILABLE;
        }
    }

    @Override
    public Result editMessage(String guildId, @Nullable String applicationId, String channelId,
                              String messageId, Draft draft) {
        try {
            var bot = verifiedBot(applicationId);
            if (bot == null || bot.botUserId() == null) {
                return Result.Failure.UNAVAILABLE;
            }
            var old = discord.api().get().uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                    .header("Authorization", bot.token())
                    .retrieve().body(JsonNode.class);
            if (old == null || !matchesMessage(old, channelId, messageId)) {
                return Result.Failure.UNAVAILABLE;
            }
            String authorId = old.path("author").path("id").stringValue(null);
            if (authorId == null || authorId.isBlank()) {
                return Result.Failure.UNAVAILABLE;
            }
            if (!bot.botUserId().equals(authorId)) {
                return Result.Failure.NOT_BOT_MESSAGE;
            }
            var body = payload(draft);
            JsonNode originalEmbeds = old.path("embeds");
            switch (draft.removePart()) {
                case TEXT -> {
                    if (!draft.hasEmbedChanges() && (!originalEmbeds.isArray() || originalEmbeds.isEmpty())) {
                        return Result.Failure.INVALID_CONTENT;
                    }
                    body.put("content", "");
                }
                case EMBEDS -> {
                    String originalText = old.path("content").stringValue(null);
                    if (draft.text() == null && (originalText == null || originalText.isBlank())) {
                        return Result.Failure.INVALID_CONTENT;
                    }
                    body.putArray("embeds");
                }
                case NONE -> { }
            }
            if (draft.hasEmbedChanges()) {
                if (!originalEmbeds.isArray()) {
                    return Result.Failure.UNAVAILABLE;
                }
                var embeds = body.putArray("embeds");
                for (JsonNode embed : originalEmbeds) {
                    String type = embed.path("type").stringValue(null);
                    if (type == null || !(embed instanceof ObjectNode object)) {
                        return Result.Failure.UNAVAILABLE;
                    }
                    if (!"rich".equals(type)) {
                        return Result.Failure.INVALID_CONTENT;
                    }
                    embeds.add(editableEmbed(object));
                }
                ObjectNode first = embeds.isEmpty() ? embeds.addObject() : (ObjectNode) embeds.get(0);
                applyDraft(first, draft);
            }
            var edited = discord.api().patch().uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                    .header("Authorization", bot.token()).body(body)
                    .retrieve().body(JsonNode.class);
            return matchesMessage(edited, channelId, messageId)
                    ? new Result.Success(messageId) : Result.Failure.UNAVAILABLE;
        } catch (HttpClientErrorException failure) {
            return classifyMessageFailure(failure);
        } catch (RestClientException _) {
            return Result.Failure.UNAVAILABLE;
        }
    }

    @Override
    public Result deleteMessage(String guildId, @Nullable String applicationId, String channelId, String messageId) {
        try {
            String token = verifiedToken(applicationId);
            if (token == null) {
                return Result.Failure.UNAVAILABLE;
            }
            var response = discord.api().delete().uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                    .header("Authorization", token).retrieve().toBodilessEntity();
            return response.getStatusCode() == HttpStatus.NO_CONTENT
                    ? new Result.Success(messageId) : Result.Failure.UNAVAILABLE;
        } catch (HttpClientErrorException failure) {
            return classifyMessageFailure(failure);
        } catch (RestClientException _) {
            return Result.Failure.UNAVAILABLE;
        }
    }

    @Override
    public Result.Failure checkArchivedMessage(
            String guildId, @Nullable String applicationId, String channelId, String messageId, String actorId) {
        try {
            String token = verifiedToken(applicationId);
            if (token == null) {
                return Result.Failure.UNAVAILABLE;
            }
            var thread = discord.api().get().uri("/channels/{channelId}", channelId)
                    .header("Authorization", token).retrieve().body(JsonNode.class);
            if (thread == null || !channelId.equals(thread.path("id").stringValue(null))
                    || !guildId.equals(thread.path("guild_id").stringValue(null))
                    || !thread.path("type").isIntegralNumber() || thread.path("type").intValue(-1) != PUBLIC_THREAD_TYPE
                    || !thread.path("thread_metadata").path("archived").booleanValue(false)) {
                return Result.Failure.CHANNEL_ABSENT;
            }

            try {
                var message = discord.api().get().uri("/channels/{channelId}/messages/{messageId}", channelId, messageId)
                        .header("Authorization", token).retrieve().body(JsonNode.class);
                return matchesMessage(message, channelId, messageId)
                        ? Result.Failure.ARCHIVED_MESSAGE_EXISTS : Result.Failure.UNAVAILABLE;
            } catch (HttpClientErrorException failure) {
                return classifyMessageFailure(failure);
            }
        } catch (HttpClientErrorException failure) {
            var result = classifyMessageFailure(failure);
            return result == Result.Failure.MESSAGE_ABSENT ? Result.Failure.CHANNEL_ABSENT : result;
        } catch (RestClientException _) {
            return Result.Failure.UNAVAILABLE;
        }
    }

    private static boolean matchesMessage(@Nullable JsonNode message, String channelId, String messageId) {
        return message != null && messageId.equals(message.path("id").stringValue(null))
                && channelId.equals(message.path("channel_id").stringValue(null));
    }

    private static ObjectNode payload(Draft draft) {
        var body = JsonNodeFactory.instance.objectNode();
        var mentions = body.putObject("allowed_mentions").putArray("parse");
        if (draft.text() != null) {
            body.put("content", draft.text());
            if (draft.notifyRoles()) {
                mentions.add("roles");
            }
        }
        return body;
    }

    private static ObjectNode editableEmbed(ObjectNode original) {
        var embed = original.deepCopy();
        embed.remove(List.of("type", "provider", "video"));
        for (String section : List.of("author", "footer", "image", "thumbnail")) {
            if (embed.path(section) instanceof ObjectNode media) {
                media.remove(List.of("proxy_url", "proxy_icon_url", "height", "width"));
            }
        }
        return embed;
    }

    private static void applyDraft(ObjectNode embed, Draft draft) {
        if (draft.description() != null) {
            embed.put("description", draft.description());
        }
        if (draft.title() != null) {
            embed.put("title", draft.title());
        }
        if (draft.image() != null) {
            embed.putObject("thumbnail").put("url", draft.image());
        }
    }

    private static Result.Failure classifyMessageFailure(HttpClientErrorException failure) {
        int code = errorCode(failure);
        if (failure.getStatusCode() == HttpStatus.FORBIDDEN
                || code == DISCORD_ERR_MISSING_ACCESS || code == DISCORD_ERR_MISSING_PERMISSIONS) {
            return Result.Failure.PERMISSION_DENIED;
        }
        if (failure.getStatusCode() == HttpStatus.NOT_FOUND) {
            return switch (code) {
                case DISCORD_ERR_UNKNOWN_MESSAGE -> Result.Failure.MESSAGE_ABSENT;
                case DISCORD_ERR_UNKNOWN_CHANNEL -> Result.Failure.CHANNEL_ABSENT;
                default -> Result.Failure.UNAVAILABLE;
            };
        }
        return failure.getStatusCode() == HttpStatus.BAD_REQUEST
                ? Result.Failure.INVALID_CONTENT : Result.Failure.UNAVAILABLE;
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

    private @Nullable List<TargetChannel> fetchChannels(String guildId, String token) {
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
                    .map(c -> new TargetChannel(
                            c.id(),
                            c.name() == null || c.name().isBlank() ? c.id() : c.name(),
                            c.position() == null ? 0 : c.position(),
                            c.type() == GUILD_NEWS_TYPE ? ChannelKind.ANNOUNCEMENT : ChannelKind.TEXT))
                    .sorted(Comparator.comparingInt(TargetChannel::position)
                            .thenComparing(TargetChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(TargetChannel::id))
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<TargetChannel> fetchActivePublicThreads(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/threads/active", guildId)
                    .header("Authorization", token)
                    .retrieve().body(ActiveThreads.class);
            if (result == null || result.threads() == null) {
                throw new RestClientException("Invalid Discord active threads response");
            }
            return result.threads().stream()
                    .filter(t -> t != null
                            && Integer.valueOf(PUBLIC_THREAD_TYPE).equals(t.type())
                            && (t.guildId() == null || guildId.equals(t.guildId()))
                            && t.id() != null && !t.id().isBlank()
                            && (t.threadMetadata() == null || !Boolean.TRUE.equals(t.threadMetadata().archived())))
                    .map(t -> new TargetChannel(
                            t.id(),
                            t.name() == null || t.name().isBlank() ? t.id() : t.name(),
                            Integer.MAX_VALUE,
                            ChannelKind.PUBLIC_THREAD))
                    .sorted(Comparator.comparing(TargetChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(TargetChannel::id))
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<DiscordRole> fetchRoles(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/roles", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordRole[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord roles response");
            }
            return Arrays.stream(result)
                    .filter(r -> r != null && r.id() != null && !r.id().isBlank())
                    .toList();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private @Nullable List<String> fetchMemberRoleIds(String guildId, String userId, String token) {
        try {
            var member = discord.api().get().uri("/guilds/{id}/members/{userId}", guildId, userId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordMember.class);
            if (member == null || member.roles() == null) {
                throw new RestClientException("Invalid Discord guild member response");
            }
            return member.roles();
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure) || failure.getStatusCode() == HttpStatus.NOT_FOUND) {
                return null;
            }
            throw failure;
        }
    }

    private @Nullable List<GuildEmoji> fetchEmojis(String guildId, String token) {
        try {
            var result = discord.api().get().uri("/guilds/{id}/emojis", guildId)
                    .header("Authorization", token)
                    .retrieve().body(DiscordEmoji[].class);
            if (result == null) {
                throw new RestClientException("Invalid Discord emojis response");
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
        } catch (HttpClientErrorException failure) {
            if (DiscordGuilds.isAbsent(failure)) return null;
            throw failure;
        }
    }

    private static RemoteGuildView buildView(String ownerId, String guildId, List<TargetChannel> channels,
                                             List<DiscordRole> allRoles, List<String> botRoleIds,
                                             List<GuildEmoji> emojis) {
        Map<String, DiscordRole> roleById = new HashMap<>();
        for (DiscordRole role : allRoles) {
            roleById.put(role.id(), role);
        }

        BigInteger botPermissions = BigInteger.ZERO;
        DiscordRole everyoneRole = roleById.get(guildId);
        if (everyoneRole != null) {
            botPermissions = botPermissions.or(parsePermissions(everyoneRole.permissions()));
        }

        DiscordRole highestBotRole = null;
        for (String botRoleId : botRoleIds) {
            DiscordRole candidate = roleById.get(botRoleId);
            if (candidate != null) {
                botPermissions = botPermissions.or(parsePermissions(candidate.permissions()));
                if (highestBotRole == null || isStrictlyHigher(candidate, highestBotRole)) {
                    highestBotRole = candidate;
                }
            }
        }
        boolean botCanManageRoles = botPermissions.testBit(PERMISSION_ADMINISTRATOR_BIT)
                || botPermissions.testBit(PERMISSION_MANAGE_ROLES_BIT);

        DiscordRole finalHighestBotRole = highestBotRole;
        List<AssignableRole> assignableRoles = allRoles.stream()
                .filter(r -> !guildId.equals(r.id())
                        && !Boolean.TRUE.equals(r.managed())
                        && finalHighestBotRole != null
                        && isStrictlyHigher(finalHighestBotRole, r))
                .map(r -> new AssignableRole(
                        r.id(),
                        r.name() == null || r.name().isBlank() ? r.id() : r.name(),
                        r.position() == null ? 0 : r.position()))
                .sorted(Comparator.comparingInt(AssignableRole::position).reversed()
                        .thenComparing(AssignableRole::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(AssignableRole::id))
                .toList();

        Map<String, String> allRoleNames = new HashMap<>();
        for (DiscordRole role : allRoles) {
            allRoleNames.put(role.id(), role.name() == null || role.name().isBlank() ? role.id() : role.name());
        }
        return new RemoteGuildView(ownerId, botCanManageRoles, List.copyOf(channels), assignableRoles,
                Map.copyOf(allRoleNames), emojis);
    }

    private static BigInteger parsePermissions(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(raw.trim());
        } catch (NumberFormatException _) {
            return BigInteger.ZERO;
        }
    }

    static boolean isStrictlyHigher(DiscordRole a, DiscordRole b) {
        if (a.id().equals(b.id())) {
            return false;
        }
        int posA = a.position() == null ? 0 : a.position();
        int posB = b.position() == null ? 0 : b.position();
        if (posA != posB) {
            return posA > posB;
        }
        try {
            return Long.compareUnsigned(Long.parseUnsignedLong(a.id()), Long.parseUnsignedLong(b.id())) < 0;
        } catch (NumberFormatException _) {
            return a.id().compareTo(b.id()) < 0;
        }
    }

    private static MessageCheckResult mapMessageError(HttpClientErrorException failure) {
        int code = errorCode(failure);
        if (code == DISCORD_ERR_UNKNOWN_GUILD) {
            return new MessageCheckResult.Absent();
        }
        if (code == DISCORD_ERR_UNKNOWN_CHANNEL || code == DISCORD_ERR_UNKNOWN_MESSAGE
                || failure.getStatusCode() == HttpStatus.NOT_FOUND) {
            return new MessageCheckResult.NotFound();
        }
        if (code == DISCORD_ERR_MISSING_ACCESS || code == DISCORD_ERR_MISSING_PERMISSIONS
                || failure.getStatusCode() == HttpStatus.FORBIDDEN) {
            return new MessageCheckResult.MissingPermissions();
        }
        return new MessageCheckResult.Unavailable();
    }

    private static ReactionResult mapReactionError(HttpClientErrorException failure) {
        int code = errorCode(failure);
        if (code == DISCORD_ERR_UNKNOWN_EMOJI || failure.getStatusCode() == HttpStatus.BAD_REQUEST) {
            return new ReactionResult.InvalidEmoji();
        }
        if (code == DISCORD_ERR_UNKNOWN_GUILD) {
            return new ReactionResult.Absent();
        }
        if (code == DISCORD_ERR_UNKNOWN_CHANNEL || code == DISCORD_ERR_UNKNOWN_MESSAGE
                || failure.getStatusCode() == HttpStatus.NOT_FOUND) {
            return new ReactionResult.NotFound();
        }
        if (code == DISCORD_ERR_MISSING_ACCESS || code == DISCORD_ERR_MISSING_PERMISSIONS
                || code == DISCORD_ERR_REACTION_BLOCKED
                || failure.getStatusCode() == HttpStatus.FORBIDDEN) {
            return new ReactionResult.MissingPermissions();
        }
        return new ReactionResult.Unavailable();
    }

    private static int errorCode(HttpClientErrorException failure) {
        try {
            var body = failure.getResponseBodyAs(DiscordError.class);
            return body == null || body.code() == null ? 0 : body.code();
        } catch (RuntimeException _) {
            return 0;
        }
    }

    private record RemoteGuildView(
            String ownerId,
            boolean botCanManageRoles,
            List<TargetChannel> channels,
            List<AssignableRole> roles,
            Map<String, String> allRoleNames,
            List<GuildEmoji> emojis
    ) implements GuildView {
        @Override
        public boolean isAdministrator(String discordId) {
            return ownerId.equals(discordId);
        }

        @Override
        public boolean hasTargetChannel(String channelId) {
            return channels.stream().anyMatch(c -> c.id().equals(channelId));
        }

        @Override
        public Optional<String> findChannelName(String channelId) {
            return channels.stream()
                    .filter(c -> c.id().equals(channelId))
                    .map(TargetChannel::name)
                    .findFirst();
        }

        @Override
        public boolean hasRole(String roleId) {
            return allRoleNames.containsKey(roleId);
        }

        @Override
        public boolean hasAssignableRole(String roleId) {
            return roles.stream().anyMatch(r -> r.id().equals(roleId));
        }

        @Override
        public boolean canActorManageRole(String actorDiscordId, String roleId) {
            return ownerId.equals(actorDiscordId);
        }

        @Override
        public Optional<String> findRoleName(String roleId) {
            return Optional.ofNullable(allRoleNames.get(roleId));
        }

        @Override
        public Map<String, String> roleNames() {
            return allRoleNames;
        }

        @Override
        public Optional<GuildEmoji> findEmojiById(String emojiId) {
            return emojis.stream().filter(e -> e.id().equals(emojiId)).findFirst();
        }
    }

    private record VerifiedBot(String token, @Nullable String botUserId) {}
    private record DiscordError(@Nullable Integer code) {}
    private record ThreadMetadata(@Nullable Boolean archived) {}
    private record DiscordChannel(@Nullable String id, @JsonProperty("guild_id") @Nullable String guildId,
                                  @Nullable Integer type, @Nullable String name, @Nullable Integer position,
                                  @JsonProperty("thread_metadata") @Nullable ThreadMetadata threadMetadata) {}
    private record ActiveThreads(@Nullable List<DiscordChannel> threads) {}
    record DiscordRole(@Nullable String id, @Nullable String name,
                       @Nullable Integer position, @Nullable Boolean managed,
                       @Nullable String permissions) {}
    private record DiscordMember(@Nullable List<String> roles) {}
    private record DiscordEmoji(@Nullable String id, @Nullable String name,
                                @Nullable Boolean animated, @Nullable Boolean available) {}
    private record DiscordMessage(@Nullable String id, @JsonProperty("channel_id") @Nullable String channelId) {}
}
