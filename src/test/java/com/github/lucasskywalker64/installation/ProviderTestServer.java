package com.github.lucasskywalker64.installation;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.context.support.GenericApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ProviderTestServer implements AutoCloseable {
    private static final JsonMapper JSON = new JsonMapper();
    private final HttpServer server;
    private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
    private final Map<String, Received> requests = new ConcurrentHashMap<>();
    public volatile String lastYouTubeApiKey;
    public volatile String discovery = """
            [{"id":"111","name":"First","owner":true},{"id":"222","name":"Other","owner":false}]
            """;
    public volatile boolean failLeave;
    public volatile Consumer<String> onGuildLookup = _ -> {};
    public volatile Runnable onReactionPut = () -> {};
    public volatile Runnable onTwitchRefresh = () -> {};
    public final Map<String, String> guildOwners = new ConcurrentHashMap<>();
    public final Map<String, String> guildChannels = new ConcurrentHashMap<>();
    public final Map<String, String> guildThreads = new ConcurrentHashMap<>();
    public final Map<String, String> guildRoles = new ConcurrentHashMap<>();
    public final Map<String, String> guildBotMembers = new ConcurrentHashMap<>();
    public final Map<String, String> guildEmojis = new ConcurrentHashMap<>();
    public final Map<String, String> channelDetails = new ConcurrentHashMap<>();
    public final Map<String, String> messageResponseOverrides = new ConcurrentHashMap<>();
    public final Map<String, String> channelMessages = new ConcurrentHashMap<>();
    private final List<Received> discordMutations = new CopyOnWriteArrayList<>();
    private final AtomicInteger discordIdSequence = new AtomicInteger(70000);
    private final Map<String, String> discordChallenges = new ConcurrentHashMap<>();
    private final Map<String, TwitchCodeFixture> twitchCodes = new ConcurrentHashMap<>();
    private final Map<String, TwitchTokenFixture> twitchTokens = new ConcurrentHashMap<>();
    private final Map<String, TwitchRefreshFixture> twitchRefreshes = new ConcurrentHashMap<>();
    private final List<Received> twitchTokenRequests = new CopyOnWriteArrayList<>();
    private final List<Received> twitchRevokeRequests = new CopyOnWriteArrayList<>();
    private final List<ChatReceived> twitchChatRequests = new CopyOnWriteArrayList<>();
    public final List<Received> twitchShoutoutRequests = new CopyOnWriteArrayList<>();
    public volatile Function<Received, ChatResponse> twitchShoutoutHandler = _ -> new ChatResponse(204, "");
    private final AtomicInteger chatMessageSequence = new AtomicInteger();
    public volatile Function<ChatReceived, ChatResponse> twitchChatHandler;
    public final Map<String, String> twitchUsersByLogin = new ConcurrentHashMap<>();
    public final Map<String, String> twitchUsersById = new ConcurrentHashMap<>();
    public final Map<String, String> twitchStreamsByUserId = new ConcurrentHashMap<>();
    public final Map<String, String> twitchGamesById = new ConcurrentHashMap<>();
    public final Map<String, String> twitchArchiveVideosByUserId = new ConcurrentHashMap<>();
    public final Map<String, String> twitchCustomRewardsByBroadcasterId = new ConcurrentHashMap<>();
    public final Map<String, Integer> twitchCustomRewardsStatusByBroadcasterId = new ConcurrentHashMap<>();
    public final List<Received> twitchCustomRewardsRequests = new CopyOnWriteArrayList<>();
    public final Map<String, Set<String>> twitchVipsByBroadcasterId = new ConcurrentHashMap<>();
    public final Map<String, Set<String>> twitchModeratorsByBroadcasterId = new ConcurrentHashMap<>();
    public final List<Received> twitchVipRequests = new CopyOnWriteArrayList<>();
    public final List<Received> twitchModeratorRequests = new CopyOnWriteArrayList<>();
    public volatile Function<Received, ChatResponse> twitchVipHandler;
    public volatile Function<Received, ChatResponse> twitchModeratorsHandler;
    public final Map<String, String> remoteEventSubSubscriptions = new ConcurrentHashMap<>();
    public final List<Received> twitchEventSubRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger eventSubSequence = new AtomicInteger();
    private final List<Received> storageRequests = new CopyOnWriteArrayList<>();
    private final Map<String, String> storageObjects = new ConcurrentHashMap<>();
    private final Map<String, StorageError> storageErrors = new ConcurrentHashMap<>();
    private volatile String versionId;
    private volatile boolean rejectVersionedRequests;
    private volatile String downloadOverride;

    public ProviderTestServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(task -> Thread.startVirtualThread(task));
        server.createContext("/discord/oauth2/applications/@me", request -> {
            if (!bot(request)) return;
            boolean other = "Bot other-token".equals(request.getRequestHeaders().getFirst("Authorization"));
            respond(request, other
                    ? "{\"id\":\"other-client\",\"bot\":{\"id\":\"other-bot-user\"}}"
                    : "{\"id\":\"test-client\",\"bot\":{\"id\":\"test-bot-user\"}}");
        });
        server.createContext("/discord/guilds/", request -> {
            if (!bot(request)) return;
            String rest = request.getRequestURI().getPath().substring("/discord/guilds/".length());
            if (rest.endsWith("/threads/active")) {
                String id = rest.substring(0, rest.length() - "/threads/active".length());
                if (!guildOwners.containsKey(id)) sendAbsentGuild(request, id);
                else respond(request, guildThreads.getOrDefault(id, "{\"threads\":[]}"));
                return;
            }
            if (rest.endsWith("/channels")) {
                String id = rest.substring(0, rest.length() - "/channels".length());
                if (!guildOwners.containsKey(id)) {
                    sendAbsentGuild(request, id);
                } else if ("POST".equals(request.getRequestMethod())) {
                    handleDiscordMutation(request, "{\"id\":\"" + discordIdSequence.incrementAndGet() + "\"}", 200);
                } else {
                    respond(request, guildChannels.getOrDefault(id, "[]"));
                }
                return;
            }
            if (rest.endsWith("/roles")) {
                String id = rest.substring(0, rest.length() - "/roles".length());
                if (!guildOwners.containsKey(id)) {
                    sendAbsentGuild(request, id);
                } else if ("POST".equals(request.getRequestMethod())) {
                    handleDiscordMutation(request, "{\"id\":\"" + discordIdSequence.incrementAndGet() + "\"}", 200);
                } else {
                    respond(request, guildRoles.getOrDefault(id, "[]"));
                }
                return;
            }
            if (rest.endsWith("/emojis")) {
                String id = rest.substring(0, rest.length() - "/emojis".length());
                if (!guildOwners.containsKey(id)) {
                    sendAbsentGuild(request, id);
                } else {
                    respond(request, guildEmojis.getOrDefault(id, "[]"));
                }
                return;
            }
            if (rest.contains("/members/")) {
                String id = rest.substring(0, rest.indexOf("/members/"));
                if (!guildOwners.containsKey(id)) {
                    sendAbsentGuild(request, id);
                } else {
                    respond(request, guildBotMembers.getOrDefault(id, "{\"roles\":[]}"));
                }
                return;
            }
            if (rest.contains("/roles/") && "DELETE".equals(request.getRequestMethod())) {
                handleDiscordMutation(request, "", 204);
                return;
            }
            String id = rest;
            String owner = guildOwners.get(id);
            onGuildLookup.accept(id);
            if (owner == null) {
                sendAbsentGuild(request, id);
            } else {
                respond(request, "{\"id\":\"" + id + "\",\"owner_id\":\"" + owner + "\"}");
            }
        });
        server.createContext("/discord/channels/", request -> {
            if (!bot(request)) return;
            String method = request.getRequestMethod();
            String path = request.getRequestURI().getPath();
            String rest = path.substring("/discord/channels/".length());
            if ("POST".equals(method) && rest.endsWith("/messages")) {
                handleMessageChange(request, rest);
                return;
            }
            if (("PUT".equals(method) || "DELETE".equals(method)) && rest.contains("/reactions/") && rest.endsWith("/@me")) {
                handleReactionMutation(request, rest);
                return;
            }
            if ("GET".equals(method) && rest.contains("/messages/")) {
                handleMessageLookup(request, rest);
                return;
            }
            if (("PATCH".equals(method) || "DELETE".equals(method)) && rest.contains("/messages/")) {
                handleMessageChange(request, rest);
                return;
            }
            if ("GET".equals(method) && channelDetails.containsKey(rest)) {
                respond(request, channelDetails.get(rest));
                return;
            }
            if ("DELETE".equals(method)) {
                handleDiscordMutation(request, "", 204);
                return;
            }
            try (request) {
                send(request, "{}", 404);
            }
        });
        server.createContext("/discord/users/@me", this::discordUser);
        server.createContext("/discord/users/@me/guilds", request -> {
            if (request.getRequestMethod().equals("DELETE")) {
                if (!bot(request)) return;
                var path = request.getRequestURI().getPath();
                guildOwners.remove(path.substring(path.lastIndexOf('/') + 1));
                try (request) {
                    send(request, "{}", failLeave ? 503 : 200);
                }
            } else {
                respond(request, discovery);
            }
        });
        server.createContext("/discord/oauth2/token", this::discordToken);
        server.createContext("/twitch/oauth2/token", this::twitchToken);
        server.createContext("/twitch/oauth2/validate", this::twitchValidate);
        server.createContext("/twitch/oauth2/revoke", this::twitchRevoke);
        server.createContext("/twitch/helix/chat/messages", this::twitchChatMessages);
        server.createContext("/twitch/helix/chat/shoutouts", request -> {
            try (request) {
                var received = receive(request);
                twitchShoutoutRequests.add(received);
                String authorization = received.authorization();
                var token = authorization != null && authorization.startsWith("Bearer ")
                        ? twitchTokens.get(authorization.substring("Bearer ".length())) : null;
                if (token == null || !token.clientId().equals(request.getRequestHeaders().getFirst("Client-Id"))) {
                    send(request, "{}", 401);
                    return;
                }
                var response = twitchShoutoutHandler.apply(received);
                response.headers().forEach((name, value) -> request.getResponseHeaders().set(name, value));
                send(request, response.body(), response.status());
            }
        });
        server.createContext("/twitch/helix/users", this::twitchHelixUsers);
        server.createContext("/twitch/helix/streams", this::twitchHelixStreams);
        server.createContext("/twitch/helix/games", this::twitchHelixGames);
        server.createContext("/twitch/helix/videos", this::twitchHelixVideos);
        server.createContext("/twitch/helix/channel_points/custom_rewards", this::twitchHelixCustomRewards);
        server.createContext("/twitch/helix/channels/vips", this::twitchHelixChannelVips);
        server.createContext("/twitch/helix/moderation/moderators", this::twitchHelixModerators);
        server.createContext("/twitch/helix/eventsub/subscriptions", this::twitchHelixEventSub);
        server.createContext("/youtube/channels", request -> {
            lastYouTubeApiKey = request.getRequestHeaders().getFirst("X-Goog-Api-Key");
            respond(request, "{\"kind\":\"youtube#channelListResponse\",\"pageInfo\":{\"totalResults\":1,\"resultsPerPage\":5}}");
        });
        registerStorageBucket("attachments");
        server.start();
    }

    private static void sendAbsentGuild(HttpExchange request, String id) throws IOException {
        try (request) {
            request.getResponseHeaders().set("Content-Type", "application/json");
            if (id.equals("111")) send(request, "{\"code\":50001}", 403);
            else send(request, "{\"code\":10004}", 404);
        }
    }

    private static boolean bot(HttpExchange request) throws IOException {
        var header = request.getRequestHeaders().getFirst("Authorization");
        if ("Bot test-bot-token".equals(header) || "Bot rotated-token".equals(header)
                || "Bot other-token".equals(header)) return true;
        try (request) {
            send(request, "{}", 401);
            return false;
        }
    }

    public void register(GenericApplicationContext context) {
        context.registerBean("testProviderChecks", ProviderConfigurationChecks.class,
                this::checks, bean -> bean.setPrimary(true));
    }

    ProviderConfigurationChecks checks() {
        return new ProviderConfigurationChecks(endpoint() + "/discord", endpoint() + "/twitch", endpoint() + "/youtube");
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void status(String path, int status) {
        statuses.put(path, status);
    }

    public void expectDiscordChallenge(String code, String challenge) {
        discordChallenges.put(code, challenge);
    }

    public void registerTwitchCode(String code, String accessToken, String refreshToken, long expiresIn,
                                   String clientId, String userId, String login, List<String> scopes) {
        twitchCodes.put(code, new TwitchCodeFixture(accessToken, refreshToken, expiresIn, scopes, 200));
        twitchTokens.put(accessToken, new TwitchTokenFixture(clientId, userId, login, scopes, expiresIn, 200));
    }

    public void rejectTwitchCode(String code, int status) {
        twitchCodes.put(code, new TwitchCodeFixture("", "", 0, List.of(), status));
    }

    public void updateTwitchValidation(String accessToken, String clientId, String userId, String login,
                                       List<String> scopes, long expiresIn, int status) {
        twitchTokens.put(accessToken, new TwitchTokenFixture(clientId, userId, login, scopes, expiresIn, status));
    }

    public void registerTwitchRefresh(String oldRefreshToken, String newAccessToken, String newRefreshToken,
                                      long expiresIn, String clientId, String userId, String login,
                                      List<String> scopes, int status) {
        twitchRefreshes.put(oldRefreshToken,
                new TwitchRefreshFixture(newAccessToken, newRefreshToken, expiresIn, scopes, status));
        if (status == 200) {
            twitchTokens.put(newAccessToken, new TwitchTokenFixture(clientId, userId, login, scopes, expiresIn, 200));
        }
    }

    public List<Received> twitchTokenRequests() {
        return List.copyOf(twitchTokenRequests);
    }

    public List<Received> twitchRevokeRequests() {
        return List.copyOf(twitchRevokeRequests);
    }

    public List<ChatReceived> twitchChatRequests() {
        return List.copyOf(twitchChatRequests);
    }

    public void clearTwitchChatRequests() {
        twitchChatRequests.clear();
    }

    public Set<String> twitchVips(String broadcasterId) {
        return twitchVipsByBroadcasterId.computeIfAbsent(broadcasterId, _ -> ConcurrentHashMap.newKeySet());
    }

    public Set<String> twitchModerators(String broadcasterId) {
        return twitchModeratorsByBroadcasterId.computeIfAbsent(broadcasterId, _ -> ConcurrentHashMap.newKeySet());
    }

    public void storageError(String method, int status, String code) {
        storageErrors.put(method, new StorageError(status, code));
    }

    public void registerStorageBucket(String bucket) {
        server.createContext("/" + bucket + "/", this::storage);
    }

    void versionUploads(String version) {
        versionId = version;
    }

    void rejectVersionedRequests() {
        rejectVersionedRequests = true;
    }

    void overrideDownload(String body) {
        downloadOverride = body;
    }

    public List<Received> storageRequests() {
        return List.copyOf(storageRequests);
    }

    int storedObjects() {
        return storageObjects.size();
    }

    Received received(String path) {
        return requests.get(path);
    }

    public List<Received> discordMutations() {
        return List.copyOf(discordMutations);
    }

    public void clearDiscordMutations() {
        discordMutations.clear();
    }

    private void handleMessageChange(HttpExchange request, String rest) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            discordMutations.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.method() + " " + received.path());
            if (override == null) {
                override = statuses.get(received.path());
            }
            if (override != null && override != 200 && override != 204) {
                var body = switch (override) {
                    case 403 -> "{\"code\":50013}";
                    case 404 -> "{\"code\":10003}";
                    default -> "{}";
                };
                send(request, body, override);
                return;
            }
            String[] segments = rest.split("/");
            String channelId = segments[0];
            boolean create = "POST".equals(received.method());
            String messageId = create ? Integer.toString(discordIdSequence.incrementAndGet()) : segments[2];
            String key = channelId + ":" + messageId;
            if ("DELETE".equals(received.method())) {
                if (channelMessages.remove(key) == null) {
                    send(request, "{\"code\":10008}", 404);
                } else {
                    send(request, "", 204);
                }
                return;
            }

            var message = JSON.createObjectNode();
            if (create) {
                message.put("content", "");
                message.putArray("embeds");
            } else {
                String original = channelMessages.get(key);
                if (original == null) {
                    send(request, "{\"code\":10008}", 404);
                    return;
                }
                message = (tools.jackson.databind.node.ObjectNode) JSON.readTree(original);
            }
            var body = (tools.jackson.databind.node.ObjectNode) JSON.readTree(received.body());
            if (body.path("embeds").isArray()) {
                for (var embed : body.path("embeds")) {
                    ((tools.jackson.databind.node.ObjectNode) embed).put("type", "rich");
                }
            }
            message.setAll(body);
            message.put("id", messageId);
            message.put("channel_id", channelId);
            if (create) {
                message.putObject("author").put("id", "test-bot-user");
            }
            String response = JSON.writeValueAsString(message);
            channelMessages.put(key, response);
            send(request, messageResponseOverrides.getOrDefault(received.method() + " " + received.path(), response), 200);
        }
    }

    private void handleMessageLookup(HttpExchange request, String rest) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                String body = override == 403 ? "{\"code\":50001,\"message\":\"Missing Access\"}"
                        : override == 404 ? "{\"code\":10008,\"message\":\"Unknown Message\"}"
                        : "{\"message\":\"error\"}";
                send(request, messageResponseOverrides.getOrDefault("GET " + received.path(), body), override);
                return;
            }
            int idx = rest.indexOf("/messages/");
            String channelId = rest.substring(0, idx);
            String messageId = rest.substring(idx + "/messages/".length());
            String stored = channelMessages.get(channelId + ":" + messageId);
            if (stored == null) {
                send(request, "{\"code\":10008,\"message\":\"Unknown Message\"}", 404);
            } else {
                send(request, stored, 200);
            }
        }
    }

    private void handleReactionMutation(HttpExchange request, String rest) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            discordMutations.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override == null) {
                override = statuses.get(received.method() + " " + received.path());
            }
            if (override == null) {
                String prefix = "/discord/channels/" + rest.substring(0, rest.indexOf("/reactions/")) + "/reactions";
                override = statuses.get(received.method() + " " + prefix);
                if (override == null) {
                    override = statuses.get(prefix);
                }
            }
            if (override != null && override != 200 && override != 204) {
                String body = override == 400 ? "{\"code\":10014,\"message\":\"Unknown Emoji\"}"
                        : override == 403 ? "{\"code\":50013,\"message\":\"Missing Permissions\"}"
                        : override == 404 ? "{\"code\":10008,\"message\":\"Unknown Message\"}"
                        : "{\"message\":\"error\"}";
                send(request, body, override);
                return;
            }
            int msgIdx = rest.indexOf("/messages/");
            int reactIdx = rest.indexOf("/reactions/");
            String channelId = rest.substring(0, msgIdx);
            String messageId = rest.substring(msgIdx + "/messages/".length(), reactIdx);
            if (!channelMessages.containsKey(channelId + ":" + messageId)) {
                send(request, "{\"code\":10008,\"message\":\"Unknown Message\"}", 404);
                return;
            }
            if ("PUT".equals(received.method())) {
                onReactionPut.run();
            }
            send(request, "", 204);
        }
    }

    private void handleDiscordMutation(HttpExchange request, String okJson, int okStatus) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            discordMutations.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200 && override != 204) {
                String body = override == 403 ? "{\"code\":50013,\"message\":\"Missing Permissions\"}"
                        : override == 404 ? "{\"code\":10003,\"message\":\"Unknown Channel\"}"
                        : "{\"message\":\"error\"}";
                send(request, body, override);
                return;
            }
            send(request, okJson, okStatus);
        }
    }

    private void respond(HttpExchange request, String json) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            send(request, json, statuses.getOrDefault(received.path(), 200));
        }
    }

    private void twitchToken(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            twitchTokenRequests.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String grantType = formField(received.body(), "grant_type");
            if ("client_credentials".equals(grantType) || grantType.isEmpty()) {
                send(request, "{\"access_token\":\"twitch-test\",\"expires_in\":3600,\"token_type\":\"bearer\"}", 200);
                return;
            }
            if ("authorization_code".equals(grantType)) {
                String code = formField(received.body(), "code");
                var fixture = twitchCodes.get(code);
                if (fixture == null) {
                    if ("rejected".equals(code)) {
                        send(request, "{\"status\":400,\"message\":\"Invalid authorization code\"}", 400);
                    } else {
                        send(request, "{\"access_token\":\"twitch-test-token\",\"refresh_token\":\"twitch-test-refresh\","
                                + "\"expires_in\":14400,\"scope\":[],\"token_type\":\"bearer\"}", 200);
                    }
                    return;
                }
                if (fixture.status() != 200) {
                    send(request, "{\"status\":" + fixture.status() + ",\"message\":\"rejected\"}", fixture.status());
                    return;
                }
                send(request, twitchTokenJson(fixture.accessToken(), fixture.refreshToken(),
                        fixture.expiresIn(), fixture.scopes()), 200);
                return;
            }
            if ("refresh_token".equals(grantType)) {
                onTwitchRefresh.run();
                String refresh = formField(received.body(), "refresh_token");
                var fixture = twitchRefreshes.get(refresh);
                if (fixture == null || fixture.status() != 200) {
                    int status = fixture == null ? 400 : fixture.status();
                    send(request, "{\"status\":" + status + ",\"message\":\"Invalid refresh token\"}", status);
                    return;
                }
                send(request, twitchTokenJson(fixture.accessToken(), fixture.refreshToken(),
                        fixture.expiresIn(), fixture.scopes()), 200);
                return;
            }
            send(request, "{\"status\":400,\"message\":\"Unsupported grant_type\"}", 400);
        }
    }

    private void twitchValidate(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String auth = received.authorization();
            if (auth == null || !auth.startsWith("OAuth ")) {
                send(request, "{\"status\":401,\"message\":\"missing authorization token\"}", 401);
                return;
            }
            String token = auth.substring("OAuth ".length());
            var fixture = twitchTokens.get(token);
            if (fixture == null || fixture.status() != 200) {
                int status = fixture == null ? 401 : fixture.status();
                send(request, "{\"status\":" + status + ",\"message\":\"invalid access token\"}", status);
                return;
            }
            String scopesJson = fixture.scopes().stream().map(s -> "\"" + s + "\"")
                    .reduce((a, b) -> a + "," + b).orElse("");
            send(request, "{\"client_id\":\"" + fixture.clientId() + "\",\"login\":\"" + fixture.login()
                    + "\",\"scopes\":[" + scopesJson + "],\"user_id\":\"" + fixture.userId()
                    + "\",\"expires_in\":" + fixture.expiresIn() + "}", 200);
        }
    }

    private void twitchRevoke(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            twitchRevokeRequests.add(received);
            send(request, "", 200);
        }
    }

    private void twitchChatMessages(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            String clientId = request.getRequestHeaders().getFirst("Client-Id");
            var chatReceived = new ChatReceived(received.authorization(), clientId, received.body());
            twitchChatRequests.add(chatReceived);
            request.getResponseHeaders().set("Content-Type", "application/json");
            var custom = twitchChatHandler;
            if (custom != null) {
                var response = custom.apply(chatReceived);
                if (response != null) {
                    response.headers().forEach((k, v) -> request.getResponseHeaders().set(k, v));
                    send(request, response.body(), response.status());
                    return;
                }
            }
            String auth = received.authorization();
            if (auth == null || !auth.startsWith("Bearer ")) {
                send(request, "{\"status\":401,\"message\":\"Missing bearer token\"}", 401);
                return;
            }
            String token = auth.substring("Bearer ".length());
            var fixture = twitchTokens.get(token);
            if (fixture == null || fixture.status() != 200) {
                send(request, "{\"status\":401,\"message\":\"Invalid OAuth token\"}", 401);
                return;
            }
            if (!fixture.clientId().equals(clientId)) {
                send(request, "{\"status\":401,\"message\":\"Client-Id mismatch\"}", 401);
                return;
            }
            if (!fixture.scopes().contains("user:write:chat")) {
                send(request, "{\"status\":401,\"message\":\"Missing user:write:chat scope\"}", 401);
                return;
            }
            var payload = JSON.readTree(received.body());
            String broadcasterId = payload.path("broadcaster_id").asString("");
            String senderId = payload.path("sender_id").asString("");
            String message = payload.path("message").asString("");
            if (broadcasterId.isBlank() || senderId.isBlank() || message.isBlank()) {
                send(request, "{\"status\":400,\"message\":\"broadcaster_id, sender_id, and message are required\"}", 400);
                return;
            }
            if (!fixture.userId().equals(senderId)) {
                send(request, "{\"status\":401,\"message\":\"sender_id does not match OAuth token user\"}", 401);
                return;
            }
            String messageId = "msg-" + chatMessageSequence.incrementAndGet();
            send(request, "{\"data\":[{\"message_id\":\"" + messageId + "\",\"is_sent\":true,\"drop_reason\":null}]}", 200);
        }
    }

    private void twitchHelixUsers(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String query = received.query() == null ? "" : received.query();
            String login = formField(query, "login");
            String id = formField(query, "id");
            String item = !login.isEmpty() ? twitchUsersByLogin.get(login.toLowerCase())
                    : !id.isEmpty() ? twitchUsersById.get(id) : null;
            send(request, item == null ? "{\"data\":[]}" : "{\"data\":[" + item + "]}", 200);
        }
    }

    private void twitchHelixStreams(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String userId = formField(received.query() == null ? "" : received.query(), "user_id");
            String item = twitchStreamsByUserId.get(userId);
            send(request, item == null ? "{\"data\":[]}" : "{\"data\":[" + item + "]}", 200);
        }
    }

    private void twitchHelixGames(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String id = formField(received.query() == null ? "" : received.query(), "id");
            String item = twitchGamesById.get(id);
            send(request, item == null ? "{\"data\":[]}" : "{\"data\":[" + item + "]}", 200);
        }
    }

    private void twitchHelixVideos(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            String userId = formField(received.query() == null ? "" : received.query(), "user_id");
            String item = twitchArchiveVideosByUserId.get(userId);
            send(request, item == null ? "{\"data\":[]}" : "{\"data\":[" + item + "]}", 200);
        }
    }

    private void twitchHelixCustomRewards(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            twitchCustomRewardsRequests.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer globalOverride = statuses.get(received.path());
            if (globalOverride != null && globalOverride != 200) {
                send(request, "{\"status\":" + globalOverride + ",\"message\":\"override\"}", globalOverride);
                return;
            }
            String auth = received.authorization();
            String clientId = request.getRequestHeaders().getFirst("Client-Id");
            if (auth == null || !auth.startsWith("Bearer ")) {
                send(request, "{\"status\":401,\"message\":\"Missing bearer token\"}", 401);
                return;
            }
            String token = auth.substring("Bearer ".length());
            var fixture = twitchTokens.get(token);
            if (fixture == null || fixture.status() != 200) {
                send(request, "{\"status\":401,\"message\":\"Invalid OAuth token\"}", 401);
                return;
            }
            if (!fixture.clientId().equals(clientId)) {
                send(request, "{\"status\":401,\"message\":\"Client-Id mismatch\"}", 401);
                return;
            }
            if (!fixture.scopes().contains("channel:read:redemptions")) {
                send(request, "{\"status\":401,\"message\":\"Missing channel:read:redemptions scope\"}", 401);
                return;
            }
            String broadcasterId = formField(received.query() == null ? "" : received.query(), "broadcaster_id");
            if (broadcasterId.isEmpty() || !fixture.userId().equals(broadcasterId)) {
                send(request, "{\"status\":401,\"message\":\"broadcaster_id does not match OAuth token user\"}", 401);
                return;
            }
            Integer broadcasterOverride = twitchCustomRewardsStatusByBroadcasterId.get(broadcasterId);
            if (broadcasterOverride != null && broadcasterOverride != 200) {
                String msg = broadcasterOverride == 403
                        ? "The broadcaster is not a partner or affiliate"
                        : "override";
                send(request, "{\"status\":" + broadcasterOverride + ",\"message\":\"" + msg + "\"}", broadcasterOverride);
                return;
            }
            String items = twitchCustomRewardsByBroadcasterId.getOrDefault(broadcasterId, "");
            send(request, "{\"data\":[" + items + "]}", 200);
        }
    }

    private void twitchHelixChannelVips(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            twitchVipRequests.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            var custom = twitchVipHandler;
            if (custom != null) {
                var response = custom.apply(received);
                if (response != null) {
                    response.headers().forEach((k, v) -> request.getResponseHeaders().set(k, v));
                    send(request, response.body(), response.status());
                    return;
                }
            }
            var fixture = validateTwitchUserToken(request, received, "channel:manage:vips");
            if (fixture == null) {
                return;
            }
            String query = received.query() == null ? "" : received.query();
            String broadcasterId = formField(query, "broadcaster_id");
            if (broadcasterId.isEmpty() || !fixture.userId().equals(broadcasterId)) {
                send(request, "{\"status\":401,\"message\":\"broadcaster_id does not match OAuth token user\"}", 401);
                return;
            }
            Set<String> vips = twitchVips(broadcasterId);
            switch (received.method()) {
                case "GET" -> {
                    List<String> requestedUsers = formFields(query, "user_id");
                    var matched = requestedUsers.isEmpty()
                            ? vips.stream().sorted().toList()
                            : requestedUsers.stream().filter(vips::contains).distinct().toList();
                    String data = matched.stream()
                            .map(id -> "{\"user_id\":\"" + id + "\",\"user_login\":\"user_" + id
                                    + "\",\"user_name\":\"User" + id + "\"}")
                            .reduce((a, b) -> a + "," + b)
                            .orElse("");
                    send(request, "{\"data\":[" + data + "],\"pagination\":{}}", 200);
                }
                case "POST" -> {
                    String userId = formField(query, "user_id");
                    if (userId.isEmpty() || broadcasterId.equals(userId)) {
                        send(request, "{\"status\":422,\"message\":\"Invalid VIP target\"}", 422);
                        return;
                    }
                    if (twitchModerators(broadcasterId).contains(userId)) {
                        send(request, "{\"status\":422,\"message\":\"The user is already a moderator\"}", 422);
                        return;
                    }
                    if (!vips.add(userId)) {
                        send(request, "{\"status\":422,\"message\":\"The user is already a VIP\"}", 422);
                        return;
                    }
                    send(request, "", 204);
                }
                case "DELETE" -> {
                    String userId = formField(query, "user_id");
                    if (userId.isEmpty() || !vips.remove(userId)) {
                        send(request, "{\"status\":422,\"message\":\"The user is not a VIP\"}", 422);
                        return;
                    }
                    send(request, "", 204);
                }
                default -> send(request, "{}", 405);
            }
        }
    }

    private void twitchHelixModerators(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            twitchModeratorRequests.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            var custom = twitchModeratorsHandler;
            if (custom != null) {
                var response = custom.apply(received);
                if (response != null) {
                    response.headers().forEach((k, v) -> request.getResponseHeaders().set(k, v));
                    send(request, response.body(), response.status());
                    return;
                }
            }
            var fixture = validateTwitchUserToken(request, received, "moderation:read");
            if (fixture == null) {
                return;
            }
            String query = received.query() == null ? "" : received.query();
            String broadcasterId = formField(query, "broadcaster_id");
            if (broadcasterId.isEmpty() || !fixture.userId().equals(broadcasterId)) {
                send(request, "{\"status\":401,\"message\":\"broadcaster_id does not match OAuth token user\"}", 401);
                return;
            }
            Set<String> mods = twitchModerators(broadcasterId);
            List<String> requestedUsers = formFields(query, "user_id");
            var matched = requestedUsers.isEmpty()
                    ? mods.stream().sorted().toList()
                    : requestedUsers.stream().filter(mods::contains).distinct().toList();
            String data = matched.stream()
                    .map(id -> "{\"user_id\":\"" + id + "\",\"user_login\":\"mod_" + id
                            + "\",\"user_name\":\"Mod" + id + "\"}")
                    .reduce((a, b) -> a + "," + b)
                    .orElse("");
            send(request, "{\"data\":[" + data + "],\"pagination\":{}}", 200);
        }
    }

    private TwitchTokenFixture validateTwitchUserToken(HttpExchange request, Received received, String requiredScope)
            throws IOException {
        String auth = received.authorization();
        String clientId = request.getRequestHeaders().getFirst("Client-Id");
        if (auth == null || !auth.startsWith("Bearer ")) {
            send(request, "{\"status\":401,\"message\":\"Missing bearer token\"}", 401);
            return null;
        }
        String token = auth.substring("Bearer ".length());
        var fixture = twitchTokens.get(token);
        if (fixture == null || fixture.status() != 200) {
            send(request, "{\"status\":401,\"message\":\"Invalid OAuth token\"}", 401);
            return null;
        }
        if (!fixture.clientId().equals(clientId)) {
            send(request, "{\"status\":401,\"message\":\"Client-Id mismatch\"}", 401);
            return null;
        }
        if (!fixture.scopes().contains(requiredScope)) {
            send(request, "{\"status\":401,\"message\":\"Missing " + requiredScope + " scope\"}", 401);
            return null;
        }
        return fixture;
    }

    private void twitchHelixEventSub(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            twitchEventSubRequests.add(received);
            request.getResponseHeaders().set("Content-Type", "application/json");
            Integer override = statuses.get(received.path());
            if (override != null && override != 200 && override != 202 && override != 204) {
                send(request, "{\"status\":" + override + ",\"message\":\"override\"}", override);
                return;
            }
            switch (received.method()) {
                case "GET" -> {
                    String query = received.query() == null ? "" : received.query();
                    String type = formField(query, "type");
                    String userId = formField(query, "user_id");
                    if (!type.isEmpty() && !userId.isEmpty()) {
                        send(request, "{\"status\":400,\"message\":\"cannot combine type and user_id filters\"}", 400);
                        return;
                    }
                    String data = remoteEventSubSubscriptions.values().stream()
                            .filter(s -> type.isEmpty() || s.contains("\"type\":\"" + type + "\""))
                            .filter(s -> userId.isEmpty() || s.contains("\"broadcaster_user_id\":\"" + userId + "\""))
                            .reduce((a, b) -> a + "," + b)
                            .orElse("");
                    send(request, "{\"data\":[" + data + "],\"pagination\":{}}", 200);
                }
                case "POST" -> {
                    var body = JSON.readTree(received.body());
                    String subId = "sub-" + eventSubSequence.incrementAndGet();
                    String type = body.path("type").asString("");
                    String version = body.path("version").asString("1");
                    String condition = JSON.writeValueAsString(body.path("condition"));
                    String callback = body.path("transport").path("callback").asString("");
                    String recordJson = "{\"id\":\"" + subId + "\",\"status\":\"webhook_callback_verification_pending\","
                            + "\"type\":\"" + type + "\",\"version\":\"" + version + "\",\"condition\":" + condition
                            + ",\"transport\":{\"method\":\"webhook\",\"callback\":\"" + callback + "\"}}";
                    remoteEventSubSubscriptions.put(subId, recordJson);
                    send(request, "{\"data\":[" + recordJson + "]}", 202);
                }
                case "DELETE" -> {
                    String id = formField(received.query() == null ? "" : received.query(), "id");
                    if (remoteEventSubSubscriptions.remove(id) != null) {
                        send(request, "", 204);
                    } else {
                        send(request, "{\"status\":404,\"message\":\"not found\"}", 404);
                    }
                }
                default -> send(request, "{}", 405);
            }
        }
    }

    private static String twitchTokenJson(String accessToken, String refreshToken, long expiresIn, List<String> scopes) {
        String scopesJson = scopes.stream().map(s -> "\"" + s + "\"")
                .reduce((a, b) -> a + "," + b).orElse("");
        return "{\"access_token\":\"" + accessToken + "\",\"refresh_token\":\"" + refreshToken
                + "\",\"expires_in\":" + expiresIn + ",\"scope\":[" + scopesJson + "],\"token_type\":\"bearer\"}";
    }

    private void discordToken(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            requests.put(received.path(), received);
            String code = formField(received.body(), "code");
            String expectedChallenge = discordChallenges.get(code);
            boolean rejected = code.equals("rejected") || (expectedChallenge != null
                    && !expectedChallenge.equals(challenge(formField(received.body(), "code_verifier"))));
            int status = statuses.getOrDefault(received.path(), rejected ? 400 : 200);
            String token = code.matches("[0-9]+") ? "dashboard-user-" + code : "discord-test";
            request.getResponseHeaders().set("Content-Type", "application/json");
            send(request, "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\"}", status);
        }
    }

    private static String formField(String body, String name) {
        return Arrays.stream(body.split("&")).filter(field -> field.startsWith(name + "=")).findFirst()
                .map(field -> URLDecoder.decode(field.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElse("");
    }

    private static List<String> formFields(String body, String name) {
        if (body.isEmpty()) {
            return List.of();
        }
        return Arrays.stream(body.split("&"))
                .filter(field -> field.startsWith(name + "="))
                .map(field -> URLDecoder.decode(field.substring(name.length() + 1), StandardCharsets.UTF_8))
                .toList();
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new AssertionError(exception);
        }
    }

    private void discordUser(HttpExchange request) throws IOException {
        String authorization = request.getRequestHeaders().getFirst("Authorization");
        String prefix = "Bearer dashboard-user-";
        if (authorization != null && authorization.startsWith(prefix)) {
            String id = authorization.substring(prefix.length());
            if (id.matches("[0-9]+")) {
                respond(request, "{\"id\":\"" + id + "\",\"username\":\"person-" + id + "\"}");
                return;
            }
        }
        respond(request, "{\"bot\":true}");
    }

    private void storage(HttpExchange request) throws IOException {
        try (request) {
            var received = receive(request);
            storageRequests.add(received);
            var error = storageErrors.get(received.method());
            if (error == null && rejectVersionedRequests && received.query() != null
                    && received.query().startsWith("versionId=")) {
                error = new StorageError(501, "NotImplemented");
            }
            int status = statuses.getOrDefault("/attachments", 200);
            if (error != null) {
                request.getResponseHeaders().set("Content-Type", "application/xml");
                send(request, "<Error><Code>" + error.code() + "</Code><Message>Raw provider detail</Message></Error>",
                        error.status());
                return;
            }
            if (status != 200) {
                send(request, "", status);
                return;
            }
            switch (received.method()) {
                case "PUT" -> {
                    storageObjects.put(received.path(), received.body());
                    if (versionId != null) request.getResponseHeaders().set("x-amz-version-id", versionId);
                    send(request, "", 200);
                }
                case "GET" -> {
                    String body = storageObjects.get(received.path());
                    if (body == null) {
                        send(request, "", 404);
                    } else {
                        send(request, downloadOverride == null ? body : downloadOverride, 200);
                    }
                }
                case "DELETE" -> {
                    storageObjects.remove(received.path());
                    send(request, "", 204);
                }
                default -> send(request, "", 405);
            }
        }
    }

    private static Received receive(HttpExchange request) throws IOException {
        return new Received(request.getRequestMethod(), request.getRequestHeaders().getFirst("Authorization"),
                new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                request.getRequestURI().getPath(), request.getRequestURI().getQuery());
    }

    private static void send(HttpExchange request, String bodyText, int status) throws IOException {
        byte[] body = bodyText.getBytes(StandardCharsets.UTF_8);
        request.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        request.getResponseBody().write(body);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public record Received(String method, String authorization, String body, String path, String query) {
    }

    public record ChatReceived(String authorization, String clientId, String body) {
    }

    public record ChatResponse(int status, String body, Map<String, String> headers) {
        public ChatResponse(int status, String body) {
            this(status, body, Map.of());
        }
    }

    private record StorageError(int status, String code) {
    }

    private record TwitchCodeFixture(String accessToken, String refreshToken, long expiresIn,
                                     List<String> scopes, int status) {
    }

    private record TwitchTokenFixture(String clientId, String userId, String login, List<String> scopes,
                                      long expiresIn, int status) {
    }

    private record TwitchRefreshFixture(String accessToken, String refreshToken, long expiresIn,
                                        List<String> scopes, int status) {
    }
}
