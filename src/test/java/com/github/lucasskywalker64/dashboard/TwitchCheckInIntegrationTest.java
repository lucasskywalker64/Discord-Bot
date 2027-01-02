package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.discord.DiscordListener;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SecretUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.TwitchUpdate;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.installation.ProviderTestServer.ChatResponse;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.checkin.CheckInConstants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionLifecycle;
import com.github.lucasskywalker64.twitch.checkin.TwitchChatOutboxWorker;
import com.github.lucasskywalker64.twitch.checkin.TwitchRedemptionRepository;
import com.github.lucasskywalker64.twitch.checkin.TwitchRedemptionRepository.RankedCount;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipWorker;
import com.github.lucasskywalker64.twitch.eventsub.EventSubReconciler;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutLifecycle;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutWorker;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class TwitchCheckInIntegrationTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String TWITCH_CLIENT_ID = "twitch-client";
    private static final String TWITCH_CLIENT_SECRET = "twitch-secret";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String ADMIN_A = "105";
    private static final String MEMBER_A = "109";
    private static final String OWNER_B = "202";
    private static final List<String> STREAMER_SCOPES = TwitchCapability.primaryStreamerScopes();
    private static final List<String> CHAT_SCOPES = TwitchCapability.chatScopes();
    private static final List<String> COMBINED_SCOPES = TwitchCapability.combinedStreamerAndChatScopes();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;
    private final TestClock clock = new TestClock();

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        providers = new ProviderTestServer();
        providers.discovery = """
                [{"id":"111","name":"Guild A","owner":true},{"id":"333","name":"Guild B","owner":true}]
                """;
        providers.guildOwners.put(GUILD_A, OWNER_A);
        providers.guildOwners.put(GUILD_B, OWNER_B);
        clock.reset();
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void shoutoutsUseSelectedChatSenderAndShareRateLimitsAcrossStreamers() throws Exception {
        registerShoutoutStreamer("streamer-a", "5001");
        registerShoutoutStreamer("streamer-b", "6001");
        providers.registerTwitchCode("private-so", "access-private", "refresh-private", 14400,
                TWITCH_CLIENT_ID, "8001", "private_so", CHAT_SCOPES);
        providers.registerTwitchCode("shared-so", "access-shared", "refresh-shared", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_so", CHAT_SCOPES);

        try (var app = startApp()) {
            var admin = configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            var ownerB = signIn(app, OWNER_B);
            enrollGuild(app, ownerA, GUILD_A);
            enrollGuild(app, ownerB, GUILD_B);
            UUID a = linkAndConfirm(app, ownerA, "link", "streamer-a");
            UUID b = linkAndConfirm(app, ownerB, "link", "streamer-b");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "streamer-a");
            addShoutoutNames(app, ownerA, GUILD_A, "alice", "bob");
            addShoutoutNames(app, ownerB, GUILD_B, "alice", "bob");
            var subscriptionsA = verifyShoutoutSubscriptions(app, "5001");
            var subscriptionsB = verifyShoutoutSubscriptions(app, "6001");
            var worker = app.context.getBean(ShoutoutWorker.class);

            clock.advance(Duration.ofSeconds(1));
            providers.twitchStreamsByUserId.put("5001", JSON.writeValueAsString(Map.of("id", "stream-a1",
                    "user_id", "5001", "type", "live", "started_at", clock.instant().toString())));
            Instant bStartedAt = clock.instant();
            clock.advance(Duration.ofSeconds(15));
            app.context.getBean(ShoutoutLifecycle.class).initializeSessions();
            shoutoutWebhook(app, subscriptionsB.get("stream.online"), "late-go-live",
                    Map.of("broadcaster_user_id", "6001", "id", "stream-b1", "type", "live",
                            "started_at", bStartedAt.toString()), "notification", 204);
            chatEvent(app, subscriptionsA, "mirror", "5001", "alice", "6001");
            worker.processDue();
            assertEquals(0, providers.twitchChatRequests().size());

            chatEvent(app, subscriptionsA, "first", "5001", "Alice", "");
            chatEvent(app, subscriptionsA, "first", "5001", "Alice", "");
            chatEvent(app, subscriptionsA, "second-message", "5001", "alice", "");
            worker.processDue();
            assertEquals(1, providers.twitchChatRequests().size());
            assertChatShoutout(0, "5001", "5001", "!so alice");

            assignChatAndConfirm(app, ownerA, "chat/private", "private-so");
            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, subscriptionsA, "5001", "stream-a2");
            chatEvent(app, subscriptionsA, "next-stream", "5001", "alice", "");
            worker.processDue();
            assertChatShoutout(1, "5001", "8001", "!so alice");

            provisionSharedChat(app, admin, "shared-so");
            selectSharedShoutoutChat(app, ownerA, a);
            selectSharedShoutoutChat(app, ownerB, b);
            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, subscriptionsA, "5001", "stream-a3");
            Instant streamAStarted = clock.instant();
            providers.twitchChatHandler = _ -> new ChatResponse(429, "{}", Map.of("Retry-After", "5"));
            chatEvent(app, subscriptionsA, "shared-a", "5001", "alice", "");
            worker.processDue();
            assertChatShoutout(2, "5001", "9001", "!so alice");
            providers.twitchChatHandler = null;

            chatEvent(app, subscriptionsB, "shared-b", "6001", "alice", "");
            worker.processDue();
            assertEquals(3, providers.twitchChatRequests().size());
            clock.advance(Duration.ofSeconds(6));
            worker.processDue();
            assertEquals(5, providers.twitchChatRequests().size());
            var deliveryChannels = providers.twitchChatRequests().subList(3, 5).stream()
                    .map(request -> JSON.readTree(request.body()).path("broadcaster_id").asString())
                    .collect(Collectors.toSet());
            assertEquals(java.util.Set.of("5001", "6001"), deliveryChannels);

            providers.twitchChatHandler = _ -> new ChatResponse(429, "{}", Map.of("Retry-After", "5"));
            chatEvent(app, subscriptionsA, "pending-pause", "5001", "bob", "");
            worker.processDue();
            assertEquals(6, providers.twitchChatRequests().size());
            for (String action : List.of("disable", "enable")) {
                assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/" + action),
                        Map.of("expectedUserId", "9001")).statusCode());
            }
            providers.twitchChatHandler = null;
            clock.advance(Duration.ofSeconds(6));
            worker.processDue();
            assertEquals(6, providers.twitchChatRequests().size());

            // A claim committed after the pause trigger still carries the old generation.
            app.context.getBean(JdbcTemplate.class).update("""
                    UPDATE twitch_chat_shoutout SET due_at = ?, expires_at = ?
                    WHERE binding_id = ? AND chatter_login = 'bob'
                    """, Timestamp.from(clock.instant()), Timestamp.from(clock.instant().plusSeconds(10)), a);
            worker.processDue();
            assertEquals(6, providers.twitchChatRequests().size());

            var installation = app.context.getBean(InstallationConfigurationService.class);
            assertTrue(installation.updateTwitch(new TwitchUpdate(false, TWITCH_CLIENT_ID, SecretUpdate.keep()))
                    .errors().isEmpty());
            assertTrue(installation.updateTwitch(new TwitchUpdate(true, TWITCH_CLIENT_ID, SecretUpdate.keep()))
                    .errors().isEmpty());

            // B ended during the interruption. Chat must wait for the stream to be revalidated.
            chatEvent(app, subscriptionsB, "before-revalidation", "6001", "bob", "");
            worker.processDue();
            assertEquals(6, providers.twitchChatRequests().size());
            providers.twitchStreamsByUserId.put("5001", JSON.writeValueAsString(Map.of("id", "stream-a3",
                    "user_id", "5001", "type", "live", "started_at", streamAStarted.toString())));
            app.context.getBean(ShoutoutLifecycle.class).initializeSessions();
            chatEvent(app, subscriptionsB, "after-offline-confirmed", "6001", "bob", "");
            chatEvent(app, subscriptionsA, "same-live-stream", "5001", "alice", "");
            worker.processDue();
            assertEquals(6, providers.twitchChatRequests().size());

            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, subscriptionsB, "6001", "stream-b2");
            chatEvent(app, subscriptionsB, "new-session-after-revalidation", "6001", "bob", "");
            worker.processDue();
            assertChatShoutout(6, "6001", "9001", "!so bob");
        }
    }

    @Test
    void startupRecoversMissedStreamChangesAndCancelsRaidsFromThePreviousStream() throws Exception {
        registerShoutoutStreamer("restart-streamer", "5001");
        Map<String, JsonNode> subscriptions;
        try (var app = startApp()) {
            configureInstallation(app);
            var owner = signIn(app, OWNER_A);
            enrollGuild(app, owner, GUILD_A);
            linkAndConfirm(app, owner, "link", "restart-streamer");
            assignChatAndConfirm(app, owner, "chat/streamer", "restart-streamer");
            addShoutoutNames(app, owner, GUILD_A, "alice");
            subscriptions = verifyShoutoutSubscriptions(app, "5001");
            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, subscriptions, "5001", "before-restart");
            chatEvent(app, subscriptions, "chat-before-restart", "5001", "alice", "");
            raidEvent(app, subscriptions, "initial-raid", "5001", "999");
            app.context.getBean(ShoutoutWorker.class).processDue();
            assertEquals(1, providers.twitchChatRequests().size());
            assertEquals(1, providers.twitchShoutoutRequests.size());
            raidEvent(app, subscriptions, "queued-before-restart", "5001", "998");
            app.context.getBean(ShoutoutWorker.class).processDue();
        }
        clock.advance(Duration.ofMinutes(2));
        providers.twitchStreamsByUserId.put("5001", JSON.writeValueAsString(Map.of("id", "after-restart",
                "user_id", "5001", "type", "live", "started_at", clock.instant().toString())));
        try (var restarted = startApp()) {
            var worker = restarted.context.getBean(ShoutoutWorker.class);
            worker.processDue();
            assertEquals(1, providers.twitchShoutoutRequests.size());
            restarted.context.getBean(ShoutoutLifecycle.class).initializeSessions();
            chatEvent(restarted, subscriptions, "chat-after-restart", "5001", "alice", "");
            worker.processDue();
            assertEquals(1, providers.twitchShoutoutRequests.size());
            assertChatShoutout(1, "5001", "5001", "!so alice");
        }
    }

    @Test
    void raidsUseStreamerGrantAndReplacementCancelsOldShoutouts() throws Exception {
        registerShoutoutStreamer("first-streamer", "5001");
        registerShoutoutStreamer("replacement", "7001");
        providers.twitchUsersByLogin.put("streamer_5001", "{\"id\":\"5001\",\"login\":\"streamer_5001\"}");
        providers.guildChannels.put(GUILD_A, "[{\"id\":\"6001\",\"guild_id\":\"111\",\"type\":0,\"name\":\"live\"}]");
        try (var app = startApp()) {
            configureInstallation(app);
            var owner = signIn(app, OWNER_A);
            String enrollment = enrollGuild(app, owner, GUILD_A);
            var binding = linkAndConfirm(app, owner, "link", "first-streamer");
            assignChatAndConfirm(app, owner, "chat/streamer", "first-streamer");
            addShoutoutNames(app, owner, GUILD_A, "alice");
            var subscriptions = verifyShoutoutSubscriptions(app, "5001");
            var worker = app.context.getBean(ShoutoutWorker.class);
            String followsPath = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications";
            var follow = Map.of("enrollment", enrollment, "username", "streamer_5001", "channelId", "6001");
            assertEquals(200, owner.postJson(app.publicUri(followsPath), follow).statusCode());
            String onlineId = subscriptions.get("stream.online").path("id").asString();
            assertEquals(200, owner.delete(app.publicUri(followsPath + "/5001?enrollment=" + enrollment)).statusCode());
            app.context.getBean(EventSubReconciler.class).reconcileNow();
            assertTrue(providers.remoteEventSubSubscriptions.containsKey(onlineId));
            assertEquals(200, owner.postJson(app.publicUri(followsPath), follow).statusCode());
            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, subscriptions, "5001", "stream-a1");

            providers.twitchShoutoutHandler = _ -> new ChatResponse(429, "{}", Map.of(
                    "Ratelimit-Remaining", "7", "Ratelimit-Reset", Long.toString(clock.instant().plusSeconds(3).getEpochSecond())));
            raidEvent(app, subscriptions, "raid-1", "5001", "999");
            raidEvent(app, subscriptions, "raid-1", "5001", "999");
            worker.processDue();
            assertEquals(1, providers.twitchShoutoutRequests.size());
            var request = providers.twitchShoutoutRequests.getFirst();
            assertEquals("Bearer access-5001", request.authorization());
            assertEquals("from_broadcaster_id=5001&to_broadcaster_id=999&moderator_id=5001", request.query());

            clock.advance(Duration.ofSeconds(4));
            worker.processDue();
            assertEquals(1, providers.twitchShoutoutRequests.size());
            providers.twitchShoutoutHandler = _ -> new ChatResponse(429, "{}", Map.of("Retry-After", "5"));
            clock.advance(Duration.ofSeconds(116));
            worker.processDue();
            assertEquals(2, providers.twitchShoutoutRequests.size());

            providers.twitchShoutoutHandler = _ -> new ChatResponse(204, "");
            clock.advance(Duration.ofSeconds(4));
            worker.processDue();
            assertEquals(2, providers.twitchShoutoutRequests.size());
            clock.advance(Duration.ofSeconds(1));
            worker.processDue();
            assertEquals(3, providers.twitchShoutoutRequests.size());
            raidEvent(app, subscriptions, "same-target", "5001", "999");
            raidEvent(app, subscriptions, "other-target", "5001", "998");
            worker.processDue();
            assertEquals(3, providers.twitchShoutoutRequests.size());
            clock.advance(Duration.ofMinutes(2));
            worker.processDue();
            assertEquals(4, providers.twitchShoutoutRequests.size());
            assertTrue(providers.twitchShoutoutRequests.getLast().query().contains("to_broadcaster_id=998"));

            raidEvent(app, subscriptions, "cancel-revoked-grant", "5001", "994");
            worker.processDue();
            var db = app.context.getBean(JdbcTemplate.class);
            db.update("UPDATE twitch_grant SET status = 'REAUTHORIZATION_REQUIRED' WHERE twitch_user_id = '5001'");
            db.update("UPDATE twitch_grant SET status = 'ACTIVE' WHERE twitch_user_id = '5001'");
            clock.advance(Duration.ofMinutes(2));
            worker.processDue();
            assertEquals(4, providers.twitchShoutoutRequests.size());

            raidEvent(app, subscriptions, "cancel-offline", "5001", "997");
            clock.advance(Duration.ofSeconds(1));
            shoutoutWebhook(app, subscriptions.get("stream.offline"), "offline",
                    Map.of("broadcaster_user_id", "5001"), "notification", 204);
            clock.advance(Duration.ofMinutes(2));
            worker.processDue();
            assertEquals(4, providers.twitchShoutoutRequests.size());

            streamOnline(app, subscriptions, "5001", "stream-a2");
            raidEvent(app, subscriptions, "cancel-replacement", "5001", "996");
            chatEvent(app, subscriptions, "cancel-chat", "5001", "alice", "");
            linkAndConfirm(app, owner, "replace", "replacement");
            app.context.getBean(EventSubReconciler.class).reconcileNow();
            assertTrue(providers.remoteEventSubSubscriptions.containsKey(onlineId));
            worker.processDue();
            assertEquals(4, providers.twitchShoutoutRequests.size());
            assertEquals(0, providers.twitchChatRequests().size());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_shoutout_session WHERE binding_id = ?",
                    Integer.class, binding));

            String path = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/shoutouts";
            assertEquals("alice", JSON.readTree(owner.get(app.publicUri(path)).body()).path("names").get(0).asString());
            chatEvent(app, subscriptions, "old-chat", "5001", "alice", "");
            raidEvent(app, subscriptions, "old-raid", "5001", "995");
            worker.processDue();
            assertEquals(4, providers.twitchShoutoutRequests.size());
            assertEquals(0, providers.twitchChatRequests().size());

            assignChatAndConfirm(app, owner, "chat/streamer", "replacement");
            var replacedSubscriptions = verifyShoutoutSubscriptions(app, "7001");
            clock.advance(Duration.ofSeconds(1));
            streamOnline(app, replacedSubscriptions, "7001", "stream-c1");
            chatEvent(app, replacedSubscriptions, "new-chat", "7001", "alice", "");
            raidEvent(app, replacedSubscriptions, "new-raid", "7001", "999");
            worker.processDue();
            assertChatShoutout(0, "7001", "7001", "!so alice");
            assertEquals("Bearer access-7001", providers.twitchShoutoutRequests.getLast().authorization());
        }
    }

    @Test
    void shoutoutConfigurationRequiresGuildAuthorityAndRejectsDuplicateBatches() throws Exception {
        providers.registerTwitchCode("shoutout-link", "access-so", "refresh-so", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", STREAMER_SCOPES);

        try (var app = startApp()) {
            configureInstallation(app);
            var owner = signIn(app, OWNER_A);
            enrollGuild(app, owner, GUILD_A);
            linkAndConfirm(app, owner, "link", "shoutout-link");
            var configuredGuilds = app.context.getBean(ConfiguredGuilds.class);
            configuredGuilds.membership(GUILD_A, false);
            var other = signIn(app, OWNER_B);
            enrollGuild(app, other, GUILD_B);

            String path = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/shoutouts";
            assertEquals(403, other.get(app.publicUri(path)).statusCode());
            assertEquals(400, owner.get(app.publicUri(path + "?streamerId=5001")).statusCode());
            assertEquals(400, owner.postJson(app.publicUri(path + "/add"),
                    Map.of("names", List.of("Alice"), "streamerId", "5001")).statusCode());
            assertEquals(200, owner.postJson(app.publicUri(path + "/add"),
                    Map.of("names", List.of("Alice", "BOB"))).statusCode());
            assertEquals(409, owner.postJson(app.publicUri(path + "/add"),
                    Map.of("names", List.of("alice", "carol"))).statusCode());
            assertEquals(409, owner.postJson(app.publicUri(path + "/add"),
                    Map.of("names", List.of("carol", "CAROL"))).statusCode());
            assertEquals(400, owner.postJson(app.publicUri(path + "/removeall"),
                    Map.of("confirmed", false)).statusCode());
            var listed = JSON.readTree(owner.get(app.publicUri(path)).body()).path("names");
            assertEquals(List.of("alice", "bob"), JSON.convertValue(listed, new tools.jackson.core.type.TypeReference<List<String>>() {}));
            assertEquals(200, owner.postJson(app.publicUri(path + "/remove"),
                    Map.of("names", List.of("ALICE", "missing"))).statusCode());
            assertEquals("bob", JSON.readTree(owner.get(app.publicUri(path)).body()).path("names").get(0).asString());
            assertEquals(200, owner.postJson(app.publicUri(path + "/removeall"),
                    Map.of("confirmed", true)).statusCode());
            assertEquals(0, JSON.readTree(owner.get(app.publicUri(path)).body()).path("names").size());
            configuredGuilds.membership(GUILD_A, true);
            var listener = app.context.getBean(DiscordListener.class);
            assertTrue(shoutoutSlash(listener, MEMBER_A, false, "add", "alice", false).contains("permission"));
            assertEquals("Added shoutout names.", shoutoutSlash(listener, ADMIN_A, true, "add", "Alice;Bob", false));
            assertEquals("alice\nbob", shoutoutSlash(listener, ADMIN_A, true, "display", "", false));
            assertTrue(shoutoutSlash(listener, ADMIN_A, true, "removeall", "", false).contains("Confirm"));
            assertEquals("Removed matching shoutout names.", shoutoutSlash(listener, OWNER_A, false, "remove", "alice", false));
            assertEquals("bob", JSON.readTree(owner.get(app.publicUri(path)).body()).path("names").get(0).asString());
            assertEquals("Cleared the shoutout list.", shoutoutSlash(listener, ADMIN_A, true, "removeall", "", true));

            var db = app.context.getBean(JdbcTemplate.class);
            db.update("UPDATE twitch_grant SET scopes = replace(scopes, 'user:read:chat', '') WHERE twitch_user_id = '5001'");
            var legacyGrantState = JSON.readTree(owner.get(app.publicUri(path)).body());
            assertFalse(legacyGrantState.path("chatReadReady").asBoolean());
            assertTrue(legacyGrantState.path("raidShoutoutsReady").asBoolean());

        }
    }

    @Test
    void sharedConfigHttpAndDiscordEquivalenceValidationAndSecurity() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-daily","title":"Daily Check-In","cost":100,"is_enabled":true,"is_paused":false},
                {"id":"rew-bonus","title":"Bonus Check-In","cost":250,"is_enabled":true,"is_paused":false}
                """);

        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingIdA = linkAndConfirm(app, ownerA, "link", "code-s5001");

            // Enroll guild B for cross-guild hijacking test.
            var ownerB = signIn(app, OWNER_B);
            enrollGuild(app, ownerB, GUILD_B);

            var configuredGuilds = app.context.getBean(ConfiguredGuilds.class);
            configuredGuilds.membership(GUILD_A, true);
            configuredGuilds.membership(GUILD_B, true);
            var listener = app.context.getBean(DiscordListener.class);

            String basePath = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";

            // 1. Initial HTTP GET returns active streamer, available rewards, and empty configured list.
            var initialResp = ownerA.get(app.publicUri(basePath));
            assertEquals(200, initialResp.statusCode(), initialResp::body);
            JsonNode initialJson = JSON.readTree(initialResp.body());
            assertEquals("ACTIVE", initialJson.path("streamerState").asString());
            assertEquals("AVAILABLE", initialJson.path("catalogStatus").asString());
            assertEquals(2, initialJson.path("availableRewards").size());
            assertEquals(0, initialJson.path("configuredRewards").size());

            // 2. Reject client-supplied provider IDs on GET, POST, PUT, DELETE.
            assertEquals(400, ownerA.get(app.publicUri(basePath + "?broadcasterUserId=5001")).statusCode());
            var postWithProviderId = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA,
                    "rewardId", "rew-daily",
                    "requiredCount", 5,
                    "durationDays", 7,
                    "broadcasterId", "5001"));
            assertEquals(400, postWithProviderId.statusCode());
            assertEquals("client_provider_id_forbidden", JSON.readTree(postWithProviderId.body()).path("code").asString());

            var putWithProviderId = ownerA.putJson(app.publicUri(basePath + "/rew-daily"), Map.of(
                    "enrollment", enrollmentA,
                    "version", 1,
                    "requiredCount", 5,
                    "durationDays", 7,
                    "twitchUserId", "5001"));
            assertEquals(400, putWithProviderId.statusCode());
            assertEquals("client_provider_id_forbidden", JSON.readTree(putWithProviderId.body()).path("code").asString());

            assertEquals(400, ownerA.delete(app.publicUri(basePath + "/rew-daily?enrollment="
                    + enrollmentA + "&streamerBindingId=" + bindingIdA + "&version=1&streamerId=5001")).statusCode());

            // 3. Reject non-positive thresholds/durations and invalid rewards via HTTP.
            assertEquals(400, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-daily", "requiredCount", 0, "durationDays", 7)).statusCode());
            assertEquals(400, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-daily", "requiredCount", 5, "durationDays", -1)).statusCode());
            var invalidReward = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-nonexistent", "requiredCount", 5, "durationDays", 7));
            assertEquals(400, invalidReward.statusCode());
            assertEquals("invalid_reward", JSON.readTree(invalidReward.body()).path("code").asString());

            assertEquals(400, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-daily",
                    "mode", "FIRST", "guildId", GUILD_B)).statusCode());
            assertEquals(400, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-daily",
                    "mode", "FIRST", "requiredCount", 1)).statusCode());
            assertEquals(400, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "rewardId", "rew-daily",
                    "mode", "INVALID")).statusCode());
            var substitutedBinding = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", UUID.randomUUID(),
                    "rewardId", "rew-daily", "mode", "FIRST"));
            assertEquals(409, substitutedBinding.statusCode());
            assertEquals("streamer_changed", JSON.readTree(substitutedBinding.body()).path("code").asString());
            assertEquals(403, ownerB.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA,
                    "rewardId", "rew-daily", "mode", "FIRST")).statusCode());

            // 4. Add rew-daily via HTTP and verify Discord /twitch checkin list reflects it.
            var addedHttp = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA,
                    "streamerBindingId", bindingIdA.toString(),
                    "rewardId", "rew-daily",
                    "requiredCount", 5,
                    "durationDays", 7));
            assertEquals(200, addedHttp.statusCode(), addedHttp::body);
            assertEquals(1, JSON.readTree(addedHttp.body()).path("configuredRewards").size());

            // Unauthorized Discord member (not owner, not admin) is rejected.
            String memberReply = dispatchSlashReply(listener, GUILD_A, OWNER_A, MEMBER_A, false, "list");
            assertTrue(memberReply.contains("Only the guild owner or a Discord administrator"), memberReply);

            // Discord guild administrator (not owner) sees the HTTP-added reward in /twitch checkin list.
            MessageEmbed listEmbed = dispatchSlashEmbed(listener, GUILD_A, OWNER_A, ADMIN_A, true, "list");
            assertTrue(listEmbed.getFields().stream().anyMatch(f -> "Daily Check-In".equals(f.getName())
                    && f.getValue().contains("Threshold: 5 redemptions")
                    && f.getValue().contains("VIP duration: 7 days")));

            // 5. Discord admin runs /twitch checkin add -> select menu -> modal to add rew-bonus.
            ActionRow addRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "add");
            StringSelectMenu addMenu = (StringSelectMenu) addRow.getComponents().getFirst();
            assertEquals(1, addMenu.getOptions().size());
            assertEquals("rew-bonus", addMenu.getOptions().getFirst().getValue());

            // Cross-guild select submission is rejected and does NOT consume admin's prompt.
            String crossGuildSelect = dispatchSelectReply(listener, GUILD_B, OWNER_B, OWNER_B, true,
                    addMenu.getCustomId(), List.of("rew-bonus"));
            assertTrue(crossGuildSelect.contains("another guild"), crossGuildSelect);

            // Wrong actor in same guild is rejected and does NOT consume admin's prompt.
            String wrongActorSelect = dispatchSelectReply(listener, GUILD_A, OWNER_A, OWNER_A, true,
                    addMenu.getCustomId(), List.of("rew-bonus"));
            assertTrue(wrongActorSelect.contains("Only the user who started"), wrongActorSelect);

            // Original admin selects rew-bonus -> receives modal.
            Modal addModal = dispatchSelectModal(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    addMenu.getCustomId(), List.of("rew-bonus"));
            assertTrue(addModal.getId().startsWith(CheckInConstants.MODAL_CUSTOM_ID_PREFIX));

            // Cross-guild modal submission is rejected and does NOT consume modal.
            String crossGuildModal = dispatchModalReply(listener, GUILD_B, OWNER_B, OWNER_B, true,
                    addModal.getId(), "3", "14");
            assertTrue(crossGuildModal.contains("another guild"), crossGuildModal);

            // Wrong actor modal submission is rejected and does NOT consume modal.
            String wrongActorModal = dispatchModalReply(listener, GUILD_A, OWNER_A, OWNER_A, true,
                    addModal.getId(), "3", "14");
            assertTrue(wrongActorModal.contains("Only the user who started"), wrongActorModal);

            // Original admin submits modal -> succeeds and is visible via HTTP GET!
            String modalResult = dispatchModalDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    addModal.getId(), "3", "14");
            assertTrue(modalResult.contains("Bonus Check-In"), modalResult);
            assertTrue(modalResult.contains("threshold: 3 redemptions"), modalResult);

            // Duplicate submission of the same single-use modal is rejected.
            String dupModal = dispatchModalReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    addModal.getId(), "3", "14");
            assertTrue(dupModal.contains("expired"), dupModal);

            // Verify HTTP GET now sees both rewards (HTTP/Discord equivalence).
            JsonNode afterDiscordAdd = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals(2, afterDiscordAdd.path("configuredRewards").size());
            int oldBonusVersion = rewardVersion(afterDiscordAdd, "rew-bonus");
            int dailyVersion = rewardVersion(afterDiscordAdd, "rew-daily");

            // 5b. Post-transfer authorization (ADR 0001 / #51): if Discord ownership transfers away from
            // enrolled OWNER_A without detach/release, neither the new owner nor a guild admin can manage rewards.
            String transferredOwnerList = dispatchSlashReply(listener, GUILD_A, OWNER_B, OWNER_B, true, "list");
            assertTrue(transferredOwnerList.contains("Guild ownership changed"), transferredOwnerList);
            String transferredAdminRemove = dispatchSlashReply(listener, GUILD_A, OWNER_B, ADMIN_A, true, "remove");
            assertTrue(transferredAdminRemove.contains("Guild ownership changed"), transferredAdminRemove);

            // 6. Non-positive modal submission is rejected on edit.
            ActionRow editRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "edit");
            StringSelectMenu editMenu = (StringSelectMenu) editRow.getComponents().getFirst();
            Modal badEditModal = dispatchSelectModal(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    editMenu.getCustomId(), List.of("rew-bonus"));
            String badEditReply = dispatchModalReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    badEditModal.getId(), "0", "14");
            assertTrue(badEditReply.contains("positive whole number"), badEditReply);

            // Valid edit via Discord modal updates version and values.
            Modal editModal = dispatchSelectModal(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    editMenu.getCustomId(), List.of("rew-bonus"));
            String editReply = dispatchModalDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    editModal.getId(), "10", "30");
            assertTrue(editReply.contains("threshold: 10 redemptions"), editReply);
            assertTrue(editReply.contains("VIP duration: 30 days"), editReply);

            // Stale version edit via HTTP returns 409 conflict.
            var staleEdit = ownerA.putJson(app.publicUri(basePath + "/rew-bonus"), Map.of(
                    "enrollment", enrollmentA,
                    "streamerBindingId", bindingIdA.toString(),
                    "version", oldBonusVersion,
                    "requiredCount", 8,
                    "durationDays", 15));
            assertEquals(409, staleEdit.statusCode());
            assertEquals("stale_settings", JSON.readTree(staleEdit.body()).path("code").asString());

            // The current version succeeds.
            int bonusVersion = rewardVersion(JSON.readTree(ownerA.get(app.publicUri(basePath)).body()), "rew-bonus");
            var okEdit = ownerA.putJson(app.publicUri(basePath + "/rew-bonus"), Map.of(
                    "enrollment", enrollmentA,
                    "streamerBindingId", bindingIdA.toString(),
                    "version", bonusVersion,
                    "requiredCount", 8,
                    "durationDays", 15));
            assertEquals(200, okEdit.statusCode(), okEdit::body);

            // 7. Remove rew-bonus via Discord select menu and rew-daily via HTTP DELETE.
            ActionRow removeRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "remove");
            StringSelectMenu removeMenu = (StringSelectMenu) removeRow.getComponents().getFirst();
            String removeReply = dispatchSelectDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    removeMenu.getCustomId(), List.of("rew-bonus"));
            assertTrue(removeReply.contains("Removed tracked reward"), removeReply);

            var deletedHttp = ownerA.delete(app.publicUri(basePath + "/rew-daily?enrollment="
                    + enrollmentA + "&streamerBindingId=" + bindingIdA + "&version=" + dailyVersion));
            assertEquals(200, deletedHttp.statusCode(), deletedHttp::body);
            assertEquals(0, JSON.readTree(deletedHttp.body()).path("configuredRewards").size());

            ActionRow firstRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "add", "FIRST");
            StringSelectMenu firstMenu = (StringSelectMenu) firstRow.getComponents().getFirst();
            String injectedSelection = dispatchSelectReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    firstMenu.getCustomId(), List.of("another-streamers-reward"));
            assertTrue(injectedSelection.contains("selection is no longer valid"), injectedSelection);
            String revokedAdmin = dispatchSelectReply(listener, GUILD_A, OWNER_A, ADMIN_A, false,
                    firstMenu.getCustomId(), List.of("rew-daily"));
            assertTrue(revokedAdmin.contains("Only the guild owner or a Discord administrator"), revokedAdmin);
            String firstReply = dispatchSelectDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    firstMenu.getCustomId(), List.of("rew-daily"));
            assertTrue(firstReply.startsWith("Setup complete! Added leaderboard tracking for this reward."), firstReply);
            JsonNode first = JSON.readTree(ownerA.get(app.publicUri(basePath)).body()).path("configuredRewards").get(0);
            assertEquals("FIRST", first.path("mode").asString());
            assertTrue(first.path("requiredCount").isNull());
            assertTrue(first.path("durationDays").isNull());

            int firstVersion = first.path("version").asInt();
            assertEquals(409, ownerA.delete(app.publicUri(basePath + "/rew-daily?enrollment="
                    + enrollmentA + "&streamerBindingId=" + bindingIdA + "&version=" + dailyVersion)).statusCode());

            ActionRow staleModeRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "edit", "FIRST");
            StringSelectMenu staleModeMenu = (StringSelectMenu) staleModeRow.getComponents().getFirst();
            var changedToCheckIn = ownerA.putJson(app.publicUri(basePath + "/rew-daily"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingIdA, "version", firstVersion,
                    "mode", "CHECK_IN", "requiredCount", 4, "durationDays", 8));
            assertEquals(200, changedToCheckIn.statusCode(), changedToCheckIn::body);
            String staleModeReply = dispatchSelectDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    staleModeMenu.getCustomId(), List.of("rew-daily"));
            assertTrue(staleModeReply.contains("changed"), staleModeReply);
            ActionRow switchRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true, "edit", "FIRST");
            StringSelectMenu switchMenu = (StringSelectMenu) switchRow.getComponents().getFirst();
            String switchReply = dispatchSelectDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    switchMenu.getCustomId(), List.of("rew-daily"));
            assertTrue(switchReply.contains("FIRST / Leaderboard"), switchReply);
            JsonNode switched = JSON.readTree(ownerA.get(app.publicUri(basePath)).body()).path("configuredRewards").get(0);
            assertEquals("FIRST", switched.path("mode").asString());
            assertTrue(switched.path("requiredCount").isNull());
            assertTrue(switched.path("durationDays").isNull());
        }
    }

    @Test
    void helixEdgeCasesNonAffiliateDeletedRewardReauthAndTokenRefresh() throws Exception {
        providers.registerTwitchCode("code-s5002", "access-5002-v1", "refresh-5002-v1", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_edge", STREAMER_SCOPES);
        providers.registerTwitchRefresh("refresh-5002-v1", "access-5002-v2", "refresh-5002-v2", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_edge", STREAMER_SCOPES, 200);
        providers.twitchCustomRewardsByBroadcasterId.put("5002", """
                {"id":"rew-1","title":"Check-In One","cost":50,"is_enabled":true,"is_paused":false},
                {"id":"rew-2","title":"Check-In Two","cost":50,"is_enabled":true,"is_paused":false}
                """);

        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingId = linkAndConfirm(app, ownerA, "link", "code-s5002");

            var configuredGuilds = app.context.getBean(ConfiguredGuilds.class);
            configuredGuilds.membership(GUILD_A, true);
            var listener = app.context.getBean(DiscordListener.class);
            String basePath = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";

            // Add rew-1 initially.
            assertEquals(200, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId.toString(),
                    "rewardId", "rew-1", "requiredCount", 5, "durationDays", 7)).statusCode());

            // 1. Deleted Twitch reward is flagged missingOnTwitch=true and remains editable/removable.
            providers.twitchCustomRewardsByBroadcasterId.put("5002", """
                    {"id":"rew-2","title":"Check-In Two","cost":50,"is_enabled":true,"is_paused":false}
                    """);
            JsonNode deletedView = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals("AVAILABLE", deletedView.path("catalogStatus").asString());
            assertEquals(1, deletedView.path("configuredRewards").size());
            assertTrue(deletedView.path("configuredRewards").get(0).path("missingOnTwitch").asBoolean());
            assertEquals(200, ownerA.putJson(app.publicUri(basePath + "/rew-1"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId,
                    "version", rewardVersion(deletedView, "rew-1"), "requiredCount", 6, "durationDays", 10)).statusCode());

            // 2. Non-Affiliate 403 surfaces cleanly on GET, POST, and Discord /twitch checkin add.
            providers.twitchCustomRewardsStatusByBroadcasterId.put("5002", 403);
            JsonNode nonAffGet = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals("NOT_AFFILIATE", nonAffGet.path("catalogStatus").asString());
            assertEquals(1, nonAffGet.path("configuredRewards").size());
            var nonAffPost = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId, "rewardId", "rew-2", "requiredCount", 5, "durationDays", 7));
            assertEquals(409, nonAffPost.statusCode());
            assertEquals("not_affiliate", JSON.readTree(nonAffPost.body()).path("code").asString());
            String discordNonAff = dispatchSlashReply(listener, GUILD_A, OWNER_A, OWNER_A, true, "add");
            assertTrue(discordNonAff.contains("Affiliates and Partners"), discordNonAff);

            // 3. Token 401 triggers single-flight refresh and succeeds automatically.
            providers.twitchCustomRewardsStatusByBroadcasterId.remove("5002");
            providers.updateTwitchValidation("access-5002-v1", TWITCH_CLIENT_ID, "5002", "streamer_edge",
                    STREAMER_SCOPES, 0, 401);
            JsonNode refreshedGet = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals("AVAILABLE", refreshedGet.path("catalogStatus").asString());
            assertEquals(1, refreshedGet.path("availableRewards").size());

            // 4. Permanent grant revocation / missing capability surfaces REAUTHORIZATION_REQUIRED.
            providers.updateTwitchValidation("access-5002-v2", TWITCH_CLIENT_ID, "5002", "streamer_edge",
                    List.of(), 0, 401);
            providers.registerTwitchRefresh("refresh-5002-v2", "", "", 0, TWITCH_CLIENT_ID, "5002",
                    "streamer_edge", List.of(), 400);
            JsonNode reauthGet = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals("REAUTHORIZATION_REQUIRED", reauthGet.path("catalogStatus").asString());
            var reauthPost = ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId, "rewardId", "rew-2", "requiredCount", 5, "durationDays", 7));
            assertEquals(409, reauthPost.statusCode());
            assertEquals("reauthorization_required", JSON.readTree(reauthPost.body()).path("code").asString());
        }
    }

    @Test
    void redemptionCountingDeduplicationOutboxRetriesChatModesAndRestartPersistence() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES);
        providers.registerTwitchCode("code-priv8001", "access-8001", "refresh-8001", 14400,
                TWITCH_CLIENT_ID, "8001", "private_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared9001", "access-9001", "refresh-9001", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-checkin","title":"Daily Check-In","cost":100,"is_enabled":true,"is_paused":false}
                """);

        String webhookSecret;
        String enrollmentA;
        UUID bindingId;
        try (var app = startApp()) {
            var admin = configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            bindingId = linkAndConfirm(app, ownerA, "link", "code-s5001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001");

            // EventSub subscription reconciled for channel.channel_points_custom_reward_redemption.add.
            app.context.getBean(EventSubReconciler.class).reconcileNow();
            assertTrue(providers.remoteEventSubSubscriptions.values().stream()
                    .anyMatch(s -> s.contains(CheckInConstants.EVENT_REDEMPTION_ADD)
                            && s.contains("\"broadcaster_user_id\":\"5001\"")));

            String basePath = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId.toString(),
                    "rewardId", "rew-checkin", "mode", "FIRST")).statusCode());

            webhookSecret = app.context.getBean(InstallationConfigurationService.class)
                    .twitchEventSubSettings().webhookSecret();
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var redemptions = app.context.getBean(TwitchRedemptionRepository.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // 1. First redemption -> count = 1, singular "1 time!" sent via STREAMER chat.
            sendRedemptionWebhook(app, webhookSecret, "msg-1", "red-1", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            outboxWorker.processOnce();
            awaitChatCount(1);
            assertEquals(1, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertTrue(providers.twitchChatRequests().getFirst().body()
                    .contains("@Alice has redeemed \\\"Daily Check-In\\\" 1 time!"));

            // 2. Duplicate delivery with SAME message ID -> ignored.
            sendRedemptionWebhook(app, webhookSecret, "msg-1", "red-1", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            outboxWorker.processOnce();
            assertEquals(1, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals(1, providers.twitchChatRequests().size());

            // 3. Duplicate delivery with DIFFERENT message ID (beyond 24h EventSub window) -> permanently deduplicated!
            sendRedemptionWebhook(app, webhookSecret, "msg-1-dup", "red-1", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            outboxWorker.processOnce();
            assertEquals(1, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals(1, providers.twitchChatRequests().size());

            // 4. Second redemption immediately (no daily/per-stream gate) with transient 503 then 429 retry!
            AtomicInteger chatFailCounter = new AtomicInteger(0);
            providers.twitchChatHandler = _ -> {
                int call = chatFailCounter.incrementAndGet();
                if (call == 1) {
                    return new ChatResponse(503, "{\"status\":503,\"message\":\"temporarily unavailable\"}");
                }
                if (call == 2) {
                    return new ChatResponse(429, "{\"status\":429,\"message\":\"rate limited\"}",
                            Map.of("Retry-After", "5"));
                }
                return null; // Fall back to default success handler.
            };
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-2", "red-2", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxAttempts(db, "red-2", 1);
            assertEquals(2, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals("PENDING", db.queryForObject(
                    "SELECT state FROM twitch_chat_outbox WHERE redemption_id = 'red-2'", String.class));
            // Advance clock past first transient backoff (4s) -> hits 429.
            clock.advance(Duration.ofSeconds(10));
            outboxWorker.processOnce();
            awaitOutboxAttempts(db, "red-2", 2);
            assertEquals(2, redemptions.findCount("5001", "rew-checkin", "u1"));
            // Advance clock past Retry-After (5s) -> succeeds!
            clock.advance(Duration.ofSeconds(10));
            outboxWorker.processOnce();
            awaitOutboxState(db, "red-2", "SENT");
            assertEquals(3, providers.twitchChatRequests().size());
            assertEquals(2, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertTrue(providers.twitchChatRequests().getLast().body()
                    .contains("@Alice has redeemed \\\"Daily Check-In\\\" 2 times!"));

            // 4b. Outbox entry that stays rate-limited past the 5-minute TTL expires cleanly without late send.
            providers.twitchChatHandler = _ -> new ChatResponse(503, "{\"status\":503,\"message\":\"down\"}");
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-2-exp", "red-2-exp", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxAttempts(db, "red-2-exp", 1);
            assertEquals(3, redemptions.findCount("5001", "rew-checkin", "u1"));
            clock.advance(Duration.ofMinutes(6));
            outboxWorker.processOnce();
            awaitOutboxState(db, "red-2-exp", "EXPIRED");
            assertEquals(1, providers.twitchChatRequests().size());
            providers.twitchChatHandler = null;

            // 5. Switch to PRIVATE chat mode and verify chat sends through private bot (8001).
            assignChatAndConfirm(app, ownerA, "chat/private", "code-priv8001");
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-3", "red-3", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxState(db, "red-3", "SENT");
            assertEquals(4, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertTrue(providers.twitchChatRequests().getFirst().body().contains("\"sender_id\":\"8001\""));

            // 6. Provision SHARED (admin-provided) chat, select it, send works; disabling pauses & cancels outbox!
            provisionSharedChat(app, admin, "code-shared9001");
            JsonNode twitchOverview = JSON.readTree(ownerA.get(app.publicUri("/dashboard/api/twitch")).body());
            String currentChatId = twitchOverview.path("chat").path("assignmentId").asString();
            assertEquals(200, ownerA.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"), Map.of(
                    "expectedUserId", "9001",
                    "expectedStreamerBindingId", bindingId.toString(),
                    "expectedPreviousAssignmentId", currentChatId)).statusCode());

            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-4", "red-4", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxState(db, "red-4", "SENT");
            assertEquals(5, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertTrue(providers.twitchChatRequests().getFirst().body().contains("\"sender_id\":\"9001\""));

            // Admin disables shared chat -> GET surfaces DISABLED_BY_ADMIN and outbox cancels cleanly while count increments.
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/disable"),
                    Map.of("expectedUserId", "9001")).statusCode());
            JsonNode pausedView = JSON.readTree(ownerA.get(app.publicUri(basePath)).body());
            assertEquals("DISABLED_BY_ADMIN", pausedView.path("chatStatus").asString());
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-5", "red-5", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxState(db, "red-5", "CANCELLED");
            assertEquals(6, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals(0, providers.twitchChatRequests().size());

            // Re-enable shared chat for restart persistence check.
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/enable"),
                    Map.of("expectedUserId", "9001")).statusCode());
        }

        // 7. Restart application against same Postgres DB -> counts, configs, and dedup survive!
        try (var restarted = startApp()) {
            var ownerA = signIn(restarted, OWNER_A);
            var outboxWorker = restarted.context.getBean(TwitchChatOutboxWorker.class);
            var redemptions = restarted.context.getBean(TwitchRedemptionRepository.class);
            var db = restarted.context.getBean(JdbcTemplate.class);
            String basePath = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";

            JsonNode afterRestart = JSON.readTree(ownerA.get(restarted.publicUri(basePath)).body());
            assertEquals(1, afterRestart.path("configuredRewards").size());
            assertEquals("FIRST", afterRestart.path("configuredRewards").get(0).path("mode").asString());
            assertEquals(6, redemptions.findCount("5001", "rew-checkin", "u1"));

            // Replaying pre-restart redemption ID with new EventSub message ID is STILL deduplicated.
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(restarted, webhookSecret, "msg-r1", "red-1", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            outboxWorker.processOnce();
            assertEquals(6, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals(0, providers.twitchChatRequests().size());

            // New redemption after restart increments 6 -> 7.
            sendRedemptionWebhook(restarted, webhookSecret, "msg-6", "red-6", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            awaitOutboxState(db, "red-6", "SENT");
            assertEquals(7, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertTrue(providers.twitchChatRequests().getFirst().body()
                    .contains("@Alice has redeemed \\\"Daily Check-In\\\" 7 times!"));

            // 8. Removing FIRST tracking stops future counting while retaining historical count (7).
            assertEquals(200, ownerA.delete(restarted.publicUri(basePath + "/rew-checkin?enrollment="
                    + enrollmentA + "&streamerBindingId=" + bindingId + "&version="
                    + rewardVersion(afterRestart, "rew-checkin"))).statusCode());
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(restarted, webhookSecret, "msg-7", "red-7", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            outboxWorker.processOnce();
            assertEquals(7, redemptions.findCount("5001", "rew-checkin", "u1"));
            assertEquals(0, providers.twitchChatRequests().size());

            clock.advance(Duration.ofSeconds(1));
            String rewardPath = basePath + "/rew-checkin";
            var readded = ownerA.postJson(restarted.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId, "rewardId", "rew-checkin",
                    "mode", "CHECK_IN", "requiredCount", 2, "durationDays", 5));
            assertEquals(200, readded.statusCode(), readded::body);
            int checkInVersion = rewardVersion(JSON.readTree(readded.body()), "rew-checkin");
            assertEquals(List.of(new RankedCount("u1", 7)), redemptions.findRanking("5001", "rew-checkin", 10));

            sendRedemptionWebhook(restarted, webhookSecret, "msg-8", "red-8", "5001", "rew-checkin",
                    "Daily Check-In", "u1", "alice", "Alice");
            sendRedemptionWebhook(restarted, webhookSecret, "msg-9", "red-9", "5001", "rew-checkin",
                    "Daily Check-In", "u2", "bob", "Bob");
            assertEquals(List.of(new RankedCount("u1", 8), new RankedCount("u2", 1)),
                    redemptions.findRanking("5001", "rew-checkin", 10));

            var switched = ownerA.putJson(restarted.publicUri(rewardPath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId,
                    "version", checkInVersion, "mode", "FIRST"));
            assertEquals(200, switched.statusCode(), switched::body);
            var duplicateAdd = ownerA.postJson(restarted.publicUri(basePath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId, "rewardId", "rew-checkin",
                    "mode", "CHECK_IN", "requiredCount", 1, "durationDays", 1));
            assertEquals(409, duplicateAdd.statusCode(), duplicateAdd::body);
            int firstVersion = rewardVersion(JSON.readTree(switched.body()), "rew-checkin");
            var backToCheckIn = ownerA.putJson(restarted.publicUri(rewardPath), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingId, "version", firstVersion,
                    "mode", "CHECK_IN", "requiredCount", 2, "durationDays", 5));
            assertEquals(200, backToCheckIn.statusCode(), backToCheckIn::body);
            sendRedemptionWebhook(restarted, webhookSecret, "msg-r9", "red-9", "5001", "rew-checkin",
                    "Daily Check-In", "u2", "bob", "Bob");
            assertEquals(List.of(new RankedCount("u1", 8), new RankedCount("u2", 1)),
                    redemptions.findRanking("5001", "rew-checkin", 10));
        }
    }

    @Test
    void twoStreamerIsolationAndPrimaryReplacementRetainsHistoryCancelsOutboxAndIgnoresStaleEvents() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s6001", "access-6001", "refresh-6001", 14400,
                TWITCH_CLIENT_ID, "6001", "streamer_b", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s7001", "access-7001", "refresh-7001", 14400,
                TWITCH_CLIENT_ID, "7001", "streamer_c", COMBINED_SCOPES);

        // Both streamers have a custom reward with the SAME reward ID to verify strict broadcaster scoping!
        String sharedRewardJson = """
                {"id":"same-rew-id","title":"Check In","cost":100,"is_enabled":true,"is_paused":false}
                """;
        providers.twitchCustomRewardsByBroadcasterId.put("5001", sharedRewardJson);
        providers.twitchCustomRewardsByBroadcasterId.put("6001", sharedRewardJson);
        providers.twitchCustomRewardsByBroadcasterId.put("7001", sharedRewardJson);

        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            var ownerB = signIn(app, OWNER_B);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            String enrollmentB = enrollGuild(app, ownerB, GUILD_B);

            UUID bindingA = linkAndConfirm(app, ownerA, "link", "code-s5001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001");
            UUID bindingB = linkAndConfirm(app, ownerB, "link", "code-s6001");
            assignChatAndConfirm(app, ownerB, "chat/streamer", "code-s6001");

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            String pathB = "/dashboard/api/guilds/" + GUILD_B + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA.toString(),
                    "rewardId", "same-rew-id", "mode", "FIRST")).statusCode());
            assertEquals(200, ownerB.postJson(app.publicUri(pathB), Map.of(
                    "enrollment", enrollmentB, "streamerBindingId", bindingB.toString(),
                    "rewardId", "same-rew-id", "requiredCount", 10, "durationDays", 14)).statusCode());

            assertEquals("FIRST", JSON.readTree(ownerA.get(app.publicUri(pathA)).body())
                    .path("configuredRewards").get(0).path("mode").asString());
            assertEquals("CHECK_IN", JSON.readTree(ownerB.get(app.publicUri(pathB)).body())
                    .path("configuredRewards").get(0).path("mode").asString());

            String webhookSecret = app.context.getBean(InstallationConfigurationService.class)
                    .twitchEventSubSettings().webhookSecret();
            var reconciler = app.context.getBean(EventSubReconciler.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var redemptions = app.context.getBean(TwitchRedemptionRepository.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // Reconcile explicitly so each broadcaster receives its own remote subscription ID.
            reconciler.reconcileNow();
            String oldSubId5001 = db.queryForObject("""
                    SELECT remote_subscription_id FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND broadcaster_user_id = '5001'
                    """, String.class, CheckInConstants.EVENT_REDEMPTION_ADD);
            assertNotNull(oldSubId5001);

            // Same viewer (viewer-42) redeems on both streamers -> independent counts and chat targets.
            sendRedemptionWebhook(app, webhookSecret, "msg-a1", "red-a1", "5001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            sendRedemptionWebhook(app, webhookSecret, "msg-a2", "red-a2", "5001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            sendRedemptionWebhook(app, webhookSecret, "msg-b1", "red-b1", "6001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            outboxWorker.processOnce();
            awaitChatCount(3);
            assertEquals(2, redemptions.findCount("5001", "same-rew-id", "viewer-42"));
            assertEquals(1, redemptions.findCount("6001", "same-rew-id", "viewer-42"));

            // Queue a rate-limited outbox message for Streamer A (5001) so it stays PENDING before replacement.
            providers.twitchChatHandler = _ -> new ChatResponse(429,
                    "{\"status\":429,\"message\":\"rate limited\"}", Map.of("Retry-After", "60"));
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-a3", "red-a3", "5001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            awaitOutboxAttempts(db, "red-a3", 1);
            assertEquals(3, redemptions.findCount("5001", "same-rew-id", "viewer-42"));
            assertEquals("PENDING", db.queryForObject(
                    "SELECT state FROM twitch_chat_outbox WHERE redemption_id = 'red-a3'", String.class));
            providers.twitchChatHandler = null;

            // Replace Account A's primary streamer: 5001 -> 7001.
            UUID bindingC = linkAndConfirm(app, ownerA, "replace", "code-s7001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s7001");

            // 1. Queued outbox reply for replaced streamer 5001 was cancelled during teardown!
            assertEquals("CANCELLED", db.queryForObject(
                    "SELECT state FROM twitch_chat_outbox WHERE redemption_id = 'red-a3'", String.class));

            // The old subscription may already have been deleted by the background reconciler.
            assertEquals(Boolean.FALSE, db.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM twitch_eventsub_subscription
                        WHERE subscription_type = ? AND broadcaster_user_id = '5001' AND desired)
                    """, Boolean.class, CheckInConstants.EVENT_REDEMPTION_ADD));
            assertEquals(Boolean.TRUE, db.queryForObject("""
                    SELECT desired FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND broadcaster_user_id = '7001'
                    """, Boolean.class, CheckInConstants.EVENT_REDEMPTION_ADD));
            reconciler.reconcileNow();

            // 3. Historical totals and reward config remain retained under old streamer ID 5001.
            assertEquals(3, redemptions.findCount("5001", "same-rew-id", "viewer-42"));
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_checkin_reward WHERE broadcaster_user_id = '5001'", Integer.class));

            // 4. Stale EventSub callback for replaced streamer 5001 (using old subscription ID) is ignored.
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, oldSubId5001, "msg-a-stale", "red-a-stale", "5001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            outboxWorker.processOnce();
            assertEquals(3, redemptions.findCount("5001", "same-rew-id", "viewer-42"));
            assertEquals(0, redemptions.findCount("7001", "same-rew-id", "viewer-42"));
            assertEquals(0, providers.twitchChatRequests().size());

            // 5. New streamer 7001 starts clean and counts independently without affecting 5001 or 6001.
            JsonNode viewC = JSON.readTree(ownerA.get(app.publicUri(pathA)).body());
            assertEquals("7001", viewC.path("streamer").path("twitchUserId").asString());
            assertEquals(0, viewC.path("configuredRewards").size());
            assertEquals(409, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "same-rew-id", "mode", "FIRST")).statusCode());
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingC.toString(),
                    "rewardId", "same-rew-id", "requiredCount", 4, "durationDays", 5)).statusCode());

            sendRedemptionWebhook(app, webhookSecret, "msg-c1", "red-c1", "7001", "same-rew-id",
                    "Check In", "viewer-42", "bob", "Bob");
            outboxWorker.processOnce();
            awaitChatCount(1);
            assertEquals(1, redemptions.findCount("7001", "same-rew-id", "viewer-42"));
            assertEquals(3, redemptions.findCount("5001", "same-rew-id", "viewer-42"));
            assertEquals(1, redemptions.findCount("6001", "same-rew-id", "viewer-42"));
            assertTrue(providers.twitchChatRequests().getFirst().body().contains("\"broadcaster_id\":\"7001\""));

            // Ensure periodic lifecycle sync converges cleanly without altering active subscriptions.
            app.context.getBean(CheckInRedemptionLifecycle.class).reconcileDesiredSubscriptions();
            assertEquals(Boolean.TRUE, db.queryForObject("""
                    SELECT desired FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND broadcaster_user_id = '7001'
                    """, Boolean.class, CheckInConstants.EVENT_REDEMPTION_ADD));
        }
    }

    @Test
    void concurrentRedemptionsAndReauthorizationDoNotDeadlockAndClientChangeStopsOldCallbacks() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s5001-reauth", "access-5001-v2", "refresh-5001-v2", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-conc","title":"Check In","cost":100,"is_enabled":true,"is_paused":false}
                """);

        try (var app = startApp()) {
            var admin = configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingA = linkAndConfirm(app, ownerA, "link", "code-s5001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001");

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA.toString(),
                    "rewardId", "rew-conc", "requiredCount", 5, "durationDays", 7)).statusCode());

            String webhookSecret = app.context.getBean(InstallationConfigurationService.class)
                    .twitchEventSubSettings().webhookSecret();
            var reconciler = app.context.getBean(EventSubReconciler.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var redemptions = app.context.getBean(TwitchRedemptionRepository.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // Verify AFTER_COMMIT reauthorization listener commits inside REQUIRES_NEW immediately.
            db.update("""
                    UPDATE twitch_eventsub_subscription
                    SET desired = FALSE, state = 'DELETING'
                    WHERE subscription_type = ? AND broadcaster_user_id = '5001'
                    """, CheckInConstants.EVENT_REDEMPTION_ADD);
            String reauthUrl = startTwitchFlow(app, ownerA, "reauthorize");
            var reauthResp = ownerA.get(app.publicUri(twitchCallback(reauthUrl, "code-s5001-reauth")));
            assertEquals(303, reauthResp.statusCode(), () -> "Unexpected status " + reauthResp.statusCode());
            assertEquals(Boolean.TRUE, db.queryForObject("""
                    SELECT desired FROM twitch_eventsub_subscription
                    WHERE subscription_type = ? AND broadcaster_user_id = '5001'
                    """, Boolean.class, CheckInConstants.EVENT_REDEMPTION_ADD));
            reconciler.reconcileNow();

            // Hammer signed webhook deliveries concurrently with streamer reauthorizations; zero 500s / deadlocks.
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                Callable<Void> webhooks = () -> {
                    for (int i = 1; i <= 10; i++) {
                        sendRedemptionWebhook(app, webhookSecret, "msg-c-" + i, "red-c-" + i, "5001",
                                "rew-conc", "Check In", "u1", "alice", "Alice");
                    }
                    return null;
                };
                Callable<Void> reauths = () -> {
                    for (int i = 0; i < 6; i++) {
                        String authUrl = startTwitchFlow(app, ownerA, "reauthorize");
                        var cb = ownerA.get(app.publicUri(twitchCallback(authUrl, "code-s5001-reauth")));
                        assertEquals(303, cb.statusCode(), () -> "Unexpected status " + cb.statusCode() + " " + cb.body());
                        assertTrue(location(cb).contains("twitch=reauthorized"), () -> "Unexpected redirect: " + location(cb));
                    }
                    return null;
                };
                Future<Void> f1 = pool.submit(webhooks);
                Future<Void> f2 = pool.submit(reauths);
                f1.get();
                f2.get();
            }
            assertEquals(10, redemptions.findCount("5001", "rew-conc", "u1"));
            // Drain all async VIP grant tasks and 10 outbox deliveries before clearing mock chat requests.
            app.context.getBean(TwitchVipWorker.class).processOnce();
            awaitPendingVipTasks(db, 0);
            outboxWorker.processOnce();
            awaitPendingOutboxCount(db, 0);

            // Replacing the installation's Twitch client ID stops old-client redemption callbacks even with same webhook secret.
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/providers"), Map.of(
                    "discord", Map.of(
                            "botEnabled", true,
                            "botToken", Map.of("action", "KEEP"),
                            "oauthEnabled", true,
                            "clientId", "test-client",
                            "clientSecret", Map.of("action", "KEEP")),
                    "twitch", Map.of(
                            "enabled", true,
                            "clientId", "twitch-client-new",
                            "clientSecret", Map.of("action", "REPLACE", "value", "twitch-secret-new")))).statusCode());
            providers.clearTwitchChatRequests();
            sendRedemptionWebhook(app, webhookSecret, "msg-after-client-change", "red-after-client-change", "5001",
                    "rew-conc", "Check In", "u1", "alice", "Alice");
            assertEquals(10, redemptions.findCount("5001", "rew-conc", "u1"));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_chat_outbox WHERE redemption_id = 'red-after-client-change'",
                    Integer.class));
            assertEquals(0, providers.twitchChatRequests().size());
        }
    }

    // --- Discord interaction helpers ---

    private static String shoutoutSlash(DiscordListener listener, String actorId, boolean isAdmin,
                                        String command, String names, boolean confirmed) {
        var event = mockSlashEvent(GUILD_A, OWNER_A, actorId, isAdmin, command);
        when(event.getName()).thenReturn("shoutout");
        when(event.getSubcommandGroup()).thenReturn(null);
        when(event.getFullCommandName()).thenReturn("shoutout " + command);
        var option = mock(OptionMapping.class);
        when(option.getAsString()).thenReturn(names);
        when(option.getAsBoolean()).thenReturn(confirmed);
        if ("removeall".equals(command)) {
            when(event.getOption("confirm")).thenReturn(option);
        } else if ("add".equals(command) || "remove".equals(command)) {
            when(event.getOption("username")).thenReturn(option);
        }
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        var directReply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(event.reply(anyString())).thenReturn(directReply);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> edit = mock(WebhookMessageEditAction.class);
        when(hook.editOriginal(anyString())).thenReturn(edit);
        when(edit.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onSlashCommandInteraction(event);
        var reply = ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(reply.capture());
        return reply.getValue();
    }

    private static String dispatchSlashReply(DiscordListener listener, String guildId, String ownerId,
                                             String actorId, boolean isAdmin, String subcommand) {
        var event = mockSlashEvent(guildId, ownerId, actorId, isAdmin, subcommand);
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction = mock(WebhookMessageEditAction.class);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onSlashCommandInteraction(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(captor.capture());
        return captor.getValue();
    }

    private static MessageEmbed dispatchSlashEmbed(DiscordListener listener, String guildId, String ownerId,
                                                   String actorId, boolean isAdmin, String subcommand) {
        var event = mockSlashEvent(guildId, ownerId, actorId, isAdmin, subcommand);
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction = mock(WebhookMessageEditAction.class);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginalEmbeds(anyCollection())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onSlashCommandInteraction(event);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<MessageEmbed>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(hook, timeout(5000)).editOriginalEmbeds(captor.capture());
        return captor.getValue().iterator().next();
    }

    private static int rewardVersion(JsonNode view, String rewardId) {
        for (JsonNode reward : view.path("configuredRewards")) {
            if (rewardId.equals(reward.path("rewardId").asString())) {
                return reward.path("version").asInt();
            }
        }
        throw new AssertionError("Reward missing from settings: " + rewardId);
    }

    private static ActionRow dispatchSlashComponents(DiscordListener listener, String guildId, String ownerId,
                                                     String actorId, boolean isAdmin, String subcommand) {
        return dispatchSlashComponents(listener, guildId, ownerId, actorId, isAdmin, subcommand, null);
    }

    private static ActionRow dispatchSlashComponents(DiscordListener listener, String guildId, String ownerId,
                                                     String actorId, boolean isAdmin, String subcommand, String mode) {
        var event = mockSlashEvent(guildId, ownerId, actorId, isAdmin, subcommand);
        if (mode != null) {
            var option = mock(OptionMapping.class);
            when(option.getAsString()).thenReturn(mode);
            when(event.getOption("mode")).thenReturn(option);
        }
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction = mock(WebhookMessageEditAction.class, RETURNS_SELF);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onSlashCommandInteraction(event);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<net.dv8tion.jda.api.components.MessageTopLevelComponent>> captor =
                ArgumentCaptor.forClass(Collection.class);
        verify(editAction, timeout(5000)).setComponents(captor.capture());
        return (ActionRow) captor.getValue().iterator().next();
    }

    private static String dispatchSelectReply(DiscordListener listener, String guildId, String ownerId,
                                              String actorId, boolean isAdmin, String componentId, List<String> values) {
        var event = mockSelectEvent(guildId, ownerId, actorId, isAdmin, componentId, values);
        var replyAction = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(event.reply(anyString())).thenReturn(replyAction);
        listener.onStringSelectInteraction(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(event, timeout(2000)).reply(captor.capture());
        return captor.getValue();
    }

    private static Modal dispatchSelectModal(DiscordListener listener, String guildId, String ownerId,
                                             String actorId, boolean isAdmin, String componentId, List<String> values) {
        var event = mockSelectEvent(guildId, ownerId, actorId, isAdmin, componentId, values);
        var modalAction = mock(ModalCallbackAction.class);
        when(event.replyModal(any(Modal.class))).thenReturn(modalAction);
        listener.onStringSelectInteraction(event);
        var captor = ArgumentCaptor.forClass(Modal.class);
        verify(event, timeout(2000)).replyModal(captor.capture());
        return captor.getValue();
    }

    private static String dispatchSelectDeferredReply(DiscordListener listener, String guildId, String ownerId,
                                                      String actorId, boolean isAdmin, String componentId, List<String> values) {
        var event = mockSelectEvent(guildId, ownerId, actorId, isAdmin, componentId, values);
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction = mock(WebhookMessageEditAction.class);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onStringSelectInteraction(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(captor.capture());
        return captor.getValue();
    }

    private static String dispatchModalReply(DiscordListener listener, String guildId, String ownerId,
                                             String actorId, boolean isAdmin, String modalId,
                                             String requiredCount, String durationDays) {
        var event = mockModalEvent(guildId, ownerId, actorId, isAdmin, modalId, requiredCount, durationDays);
        var replyAction = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(event.reply(anyString())).thenReturn(replyAction);
        listener.onModalInteraction(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(event, timeout(2000)).reply(captor.capture());
        return captor.getValue();
    }

    private static String dispatchModalDeferredReply(DiscordListener listener, String guildId, String ownerId,
                                                     String actorId, boolean isAdmin, String modalId,
                                                     String requiredCount, String durationDays) {
        var event = mockModalEvent(guildId, ownerId, actorId, isAdmin, modalId, requiredCount, durationDays);
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction = mock(WebhookMessageEditAction.class);
        when(event.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));

        listener.onModalInteraction(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(captor.capture());
        return captor.getValue();
    }

    private static SlashCommandInteractionEvent mockSlashEvent(String guildId, String ownerId, String actorId,
                                                               boolean isAdmin, String subcommand) {
        var guild = mockGuild(guildId, ownerId);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);

        var event = mock(SlashCommandInteractionEvent.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(event.getMember()).thenReturn(member);
        when(event.getName()).thenReturn("twitch");
        when(event.getSubcommandGroup()).thenReturn("checkin");
        when(event.getSubcommandName()).thenReturn(subcommand);
        when(event.getFullCommandName()).thenReturn("twitch checkin " + subcommand);
        return event;
    }

    private static StringSelectInteractionEvent mockSelectEvent(String guildId, String ownerId, String actorId,
                                                                boolean isAdmin, String componentId, List<String> values) {
        var guild = mockGuild(guildId, ownerId);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);

        var event = mock(StringSelectInteractionEvent.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(event.getMember()).thenReturn(member);
        when(event.getComponentId()).thenReturn(componentId);
        when(event.getValues()).thenReturn(values);
        return event;
    }

    private static ModalInteractionEvent mockModalEvent(String guildId, String ownerId, String actorId,
                                                        boolean isAdmin, String modalId,
                                                        String requiredCount, String durationDays) {
        var guild = mockGuild(guildId, ownerId);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);
        var reqMapping = mock(ModalMapping.class);
        when(reqMapping.getAsString()).thenReturn(requiredCount);
        var durMapping = mock(ModalMapping.class);
        when(durMapping.getAsString()).thenReturn(durationDays);

        var event = mock(ModalInteractionEvent.class);
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(event.getMember()).thenReturn(member);
        when(event.getModalId()).thenReturn(modalId);
        when(event.getValue(CheckInConstants.MODAL_REQUIRED_COUNT_INPUT_ID)).thenReturn(reqMapping);
        when(event.getValue(CheckInConstants.MODAL_DURATION_DAYS_INPUT_ID)).thenReturn(durMapping);
        return event;
    }

    private static Guild mockGuild(String guildId, String ownerId) {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(guildId);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
        return guild;
    }

    // --- EventSub webhook helper ---

    private void sendRedemptionWebhook(RunningApp app, String secret, String messageId, String redemptionId,
                                       String broadcasterId, String rewardId, String rewardTitle,
                                       String userId, String userLogin, String userName) throws Exception {
        var db = app.context.getBean(JdbcTemplate.class);
        String storedSubId = db.query("""
                SELECT remote_subscription_id FROM twitch_eventsub_subscription
                WHERE subscription_type = ? AND broadcaster_user_id = ?
                LIMIT 1
                """, (rs, _) -> rs.getString(1), CheckInConstants.EVENT_REDEMPTION_ADD, broadcasterId)
                .stream().filter(id -> id != null && !id.isBlank()).findFirst().orElse("sub-1");
        sendRedemptionWebhook(app, secret, storedSubId, messageId, redemptionId, broadcasterId, rewardId,
                rewardTitle, userId, userLogin, userName);
    }

    private void sendRedemptionWebhook(RunningApp app, String secret, String subscriptionId,
                                       String messageId, String redemptionId,
                                       String broadcasterId, String rewardId, String rewardTitle,
                                       String userId, String userLogin, String userName) throws Exception {
        String body = """
                {
                  "subscription": {
                    "id": "%s",
                    "status": "enabled",
                    "type": "channel.channel_points_custom_reward_redemption.add",
                    "version": "1",
                    "condition": { "broadcaster_user_id": "%s" },
                    "transport": { "method": "webhook", "callback": "https://example.com%s" },
                    "created_at": "%s"
                  },
                  "event": {
                    "id": "%s",
                    "broadcaster_user_id": "%s",
                    "broadcaster_user_login": "broadcaster_%s",
                    "broadcaster_user_name": "Broadcaster_%s",
                    "user_id": "%s",
                    "user_login": "%s",
                    "user_name": "%s",
                    "status": "unfulfilled",
                    "reward": { "id": "%s", "title": "%s", "cost": 100, "prompt": "" },
                    "redeemed_at": "%s"
                  }
                }
                """.formatted(
                subscriptionId, broadcasterId, OAuthCallbackUrls.TWITCH_EVENTSUB_PATH, clock.instant(),
                redemptionId, broadcasterId, broadcasterId, broadcasterId,
                userId, userLogin, userName, rewardId, rewardTitle, clock.instant());

        String timestamp = clock.instant().toString();
        String sig = sign(secret, messageId + timestamp + body);
        var http = HttpClient.newHttpClient();
        try {
            var request = HttpRequest.newBuilder(app.publicUri(OAuthCallbackUrls.TWITCH_EVENTSUB_PATH))
                    .header("Content-Type", "application/json")
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_ID, messageId)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TIMESTAMP, timestamp)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_SIGNATURE, sig)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TYPE, "notification")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, response.statusCode(), response::body);
        } finally {
            http.close();
        }
    }

    private void registerShoutoutStreamer(String code, String userId) {
        providers.registerTwitchCode(code, "access-" + userId, "refresh-" + userId, 14400,
                TWITCH_CLIENT_ID, userId, "streamer_" + userId, COMBINED_SCOPES);
    }

    private void addShoutoutNames(RunningApp app, Browser owner, String guildId, String... names) throws Exception {
        var response = owner.postJson(app.publicUri("/dashboard/api/guilds/" + guildId + "/settings/twitch/shoutouts/add"),
                Map.of("names", List.of(names)));
        assertEquals(200, response.statusCode(), response::body);
    }

    private void selectSharedShoutoutChat(RunningApp app, Browser owner, UUID binding) throws Exception {
        var twitch = JSON.readTree(owner.get(app.publicUri("/dashboard/api/twitch")).body());
        String current = twitch.path("chat").path("assignmentId").asString("");
        var expected = new java.util.HashMap<>(Map.of(
                "expectedUserId", "9001", "expectedStreamerBindingId", binding.toString()));
        if (!current.isEmpty()) {
            expected.put("expectedPreviousAssignmentId", current);
        }
        var response = owner.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"), expected);
        assertEquals(200, response.statusCode(), response::body);
    }

    private Map<String, JsonNode> verifyShoutoutSubscriptions(RunningApp app, String id) throws Exception {
        app.context.getBean(ShoutoutLifecycle.class).reconcileSubscriptions();
        var reconciler = app.context.getBean(EventSubReconciler.class);
        var all = new java.util.HashMap<String, JsonNode>();
        for (int attempt = 0; attempt < 30 && all.size() < 4; attempt++) {
            reconciler.reconcileNow();
            for (String remote : providers.remoteEventSubSubscriptions.values()) {
                var node = JSON.readTree(remote);
                String type = node.path("type").asString();
                if (List.of("stream.online", "stream.offline", "channel.chat.message", "channel.raid").contains(type)
                        && id.equals(node.path("condition").path("channel.raid".equals(type)
                                ? "to_broadcaster_user_id" : "broadcaster_user_id").asString())) {
                    all.put(type, node);
                }
            }
            if (all.size() < 4) {
                Thread.sleep(25);
            }
        }
        assertEquals(4, all.size());
        assertEquals(id, all.get("channel.chat.message").path("condition").path("user_id").asString());
        for (var entry : all.entrySet()) {
            shoutoutWebhook(app, entry.getValue(), "verify-" + id + "-" + entry.getKey(),
                    Map.of(), "webhook_callback_verification", 200);
        }
        return all;
    }

    private void streamOnline(RunningApp app, Map<String, JsonNode> subscriptions, String broadcaster, String stream)
            throws Exception {
        shoutoutWebhook(app, subscriptions.get("stream.online"), "online-" + stream,
                Map.of("broadcaster_user_id", broadcaster, "id", stream, "type", "live",
                        "started_at", clock.instant().toString()), "notification", 204);
    }

    private void chatEvent(RunningApp app, Map<String, JsonNode> subscriptions,
                           String messageId, String broadcaster, String login, String source) throws Exception {
        shoutoutWebhook(app, subscriptions.get("channel.chat.message"), messageId,
                Map.of("broadcaster_user_id", broadcaster, "chatter_user_login", login, "chatter_user_id", "123",
                        "source_broadcaster_user_id", source), "notification", 204);
    }

    private void raidEvent(RunningApp app, Map<String, JsonNode> subscriptions,
                           String messageId, String broadcaster, String raider) throws Exception {
        shoutoutWebhook(app, subscriptions.get("channel.raid"), messageId,
                Map.of("to_broadcaster_user_id", broadcaster, "from_broadcaster_user_id", raider), "notification", 204);
    }

    private void shoutoutWebhook(RunningApp app, JsonNode subscription, String messageId, Map<String, String> event,
                                 String type, int expectedStatus) throws Exception {
        String secret = app.context.getBean(InstallationConfigurationService.class)
                .twitchEventSubSettings().webhookSecret();
        String body = JSON.writeValueAsString(Map.of("subscription", subscription, "event", event,
                "challenge", "test-challenge"));
        String timestamp = clock.instant().toString();
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(app.publicUri(OAuthCallbackUrls.TWITCH_EVENTSUB_PATH))
                    .header("Content-Type", "application/json")
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_ID, messageId)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TIMESTAMP, timestamp)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_SIGNATURE, sign(secret, messageId + timestamp + body))
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TYPE, type)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(expectedStatus, response.statusCode(), response::body);
        }
    }

    private void assertChatShoutout(int index, String broadcaster, String sender, String message) {
        var request = JSON.readTree(providers.twitchChatRequests().get(index).body());
        assertEquals(broadcaster, request.path("broadcaster_id").asString());
        assertEquals(sender, request.path("sender_id").asString());
        assertEquals(message, request.path("message").asString());
    }

    private static String sign(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }

    private void awaitChatCount(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (providers.twitchChatRequests().size() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(expected, providers.twitchChatRequests().size());
    }

    private static void awaitOutboxAttempts(JdbcTemplate db, String redemptionId, int expectedAttempts)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer attempts = 0;
        while (System.currentTimeMillis() < deadline) {
            attempts = db.queryForObject(
                    "SELECT attempts FROM twitch_chat_outbox WHERE redemption_id = ?",
                    Integer.class, redemptionId);
            if (attempts != null && attempts >= expectedAttempts) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expectedAttempts, attempts);
    }

    private static void awaitPendingOutboxCount(JdbcTemplate db, int expectedPending) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer count = -1;
        while (System.currentTimeMillis() < deadline) {
            count = db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_chat_outbox WHERE state = 'PENDING'", Integer.class);
            if (count != null && count == expectedPending) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expectedPending, count);
    }

    private static void awaitPendingVipTasks(JdbcTemplate db, int expectedPending) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer count = -1;
        while (System.currentTimeMillis() < deadline) {
            count = db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_vip_grant_task WHERE state IN ('PENDING', 'UNCERTAIN_GRANT')",
                    Integer.class);
            if (count != null && count == expectedPending) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expectedPending, count);
    }

    private static void awaitOutboxState(JdbcTemplate db, String redemptionId, String expectedState)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        String state = null;
        while (System.currentTimeMillis() < deadline) {
            state = db.queryForObject(
                    "SELECT state FROM twitch_chat_outbox WHERE redemption_id = ?",
                    String.class, redemptionId);
            if (expectedState.equals(state)) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expectedState, state);
    }

    // --- App / OAuth setup helpers ---

    private RunningApp startApp() {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> providers.register((GenericApplicationContext) context));
        application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                "testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true)));
        application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                "testGatewayFactory", DiscordGatewayFactory.class,
                () -> (_, _) -> {
                    var builder = mock(JDABuilder.class, RETURNS_SELF);
                    var jda = mock(JDA.class);
                    when(builder.build()).thenReturn(jda);
                    return builder;
                }, bean -> bean.setPrimary(true)));

        var context = application.run(
                "--server.port=0",
                "--installation.admin.port=0",
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--dashboard.twitch.api-base=" + providers.endpoint() + "/twitch",
                "--dashboard.twitch.helix-base=" + providers.endpoint() + "/twitch/helix",
                "--dashboard.twitch.eventsub.require-https-callback=false",
                "--dashboard.twitch.validate-initial-delay-ms=3600000",
                "--dashboard.twitch.progress-interval-ms=3600000",
                "--dashboard.twitch.chat-outbox-interval-ms=3600000",
                "--dashboard.twitch.vip-worker-interval-ms=3600000",
                "--dashboard.twitch.redemption-sub-sync-interval-ms=3600000",
                "--dashboard.twitch.shoutout-sub-sync-interval-ms=3600000",
                "--dashboard.twitch.shoutout-session-sync-interval-ms=3600000",
                "--dashboard.twitch.shoutout-delivery-interval-ms=3600000",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");

        var server = (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
        int publicPort = server.getPort();
        int adminPort = Arrays.stream(server.getTomcat().getService().findConnectors())
                .mapToInt(Connector::getLocalPort)
                .filter(port -> port != publicPort)
                .findFirst().orElseThrow();
        return new RunningApp(context, publicPort, adminPort);
    }

    private Browser configureInstallation(RunningApp app) throws Exception {
        var admin = new Browser();
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asString();
        assertEquals(204, admin.postForm(app.adminUri("/admin/api/claim"),
                Map.of("username", "admin", "password", PASSWORD)).statusCode());
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asString();
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/deployment"),
                Map.of("publicUrl", "http://127.0.0.1:" + app.publicPort)).statusCode());
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/providers"), Map.of(
                "discord", Map.of(
                        "botEnabled", true,
                        "botToken", Map.of("action", "REPLACE", "value", BOT_TOKEN),
                        "oauthEnabled", true,
                        "clientId", "test-client",
                        "clientSecret", Map.of("action", "REPLACE", "value", "test-secret")),
                "twitch", Map.of(
                        "enabled", true,
                        "clientId", TWITCH_CLIENT_ID,
                        "clientSecret", Map.of("action", "REPLACE", "value", TWITCH_CLIENT_SECRET)))).statusCode());
        return admin;
    }

    private Browser signIn(RunningApp app, String discordId) throws Exception {
        var browser = new Browser();
        browser.csrf = JSON.readTree(browser.get(app.publicUri("/dashboard/api/session")).body())
                .path("csrfToken").asString();
        var start = browser.postForm(app.publicUri("/dashboard/api/sign-in"), Map.of());
        assertEquals(303, start.statusCode());
        String state = parameter(location(start), "state");
        var callback = browser.get(app.publicUri(OAuthCallbackUrls.DISCORD_PATH
                + "?code=" + discordId + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8)));
        assertEquals(303, callback.statusCode());
        browser.csrf = JSON.readTree(browser.get(app.publicUri("/dashboard/api/session")).body())
                .path("csrfToken").asString();
        return browser;
    }

    private String enrollGuild(RunningApp app, Browser browser, String guildId) throws Exception {
        assertEquals(204, browser.postForm(app.publicUri("/dashboard/api/guilds/prepare?id=" + guildId),
                Map.of()).statusCode());
        String attempt = JSON.readTree(browser.get(app.publicUri("/dashboard/api/guilds")).body())
                .path("preparation").path("attempt").asString();
        assertEquals(204, browser.postForm(app.publicUri("/dashboard/api/guilds/confirm?attempt=" + attempt),
                Map.of()).statusCode());
        return JSON.readTree(browser.get(app.publicUri("/dashboard/api/guilds")).body())
                .path("current").path("enrollment").asString();
    }

    private UUID linkAndConfirm(RunningApp app, Browser browser, String action, String code) throws Exception {
        String auth = startTwitchFlow(app, browser, action);
        var cb = browser.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"), () -> "Unexpected redirect: " + location(cb));
        var staged = browser.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
        assertEquals(200, staged.statusCode(), staged::body);
        String confirmation = JSON.readTree(staged.body()).path("confirmation").asString();
        var confirmed = browser.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                Map.of("confirmation", confirmation));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
        JsonNode overview = JSON.readTree(confirmed.body());
        assertEquals("ACTIVE", overview.path("current").path("state").asString());
        return UUID.fromString(overview.path("current").path("bindingId").asString());
    }

    private void assignChatAndConfirm(RunningApp app, Browser browser, String action, String code) throws Exception {
        String auth = startTwitchFlow(app, browser, action);
        var cb = browser.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"), () -> "Unexpected redirect: " + location(cb));
        var staged = browser.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
        assertEquals(200, staged.statusCode(), staged::body);
        String confirmation = JSON.readTree(staged.body()).path("confirmation").asString();
        var confirmed = browser.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                Map.of("confirmation", confirmation));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
    }

    private void provisionSharedChat(RunningApp app, Browser admin, String code) throws Exception {
        var started = admin.postForm(app.adminUri("/admin/api/twitch/shared-chat/provision"), Map.of());
        assertEquals(200, started.statusCode(), started::body);
        String launchUrl = JSON.readTree(started.body()).path("launchUrl").asString();
        var bridge = new Browser();
        var launched = bridge.get(URI.create(launchUrl));
        assertEquals(303, launched.statusCode());
        var cb = bridge.get(app.publicUri(twitchCallback(location(launched), code)));
        assertEquals(200, cb.statusCode(), cb::body);
        var status = admin.get(app.adminUri("/admin/api/twitch/shared-chat"));
        String confirmation = JSON.readTree(status.body()).path("flow").path("confirmation").asString();
        assertFalse(confirmation.isBlank());
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                Map.of("confirmation", confirmation)).statusCode());
    }

    private String startTwitchFlow(RunningApp app, Browser browser, String action) throws Exception {
        var resp = browser.postForm(app.publicUri("/dashboard/api/twitch/" + action), Map.of());
        assertEquals(200, resp.statusCode(), resp::body);
        return JSON.readTree(resp.body()).path("authorizeUrl").asString();
    }

    private static String twitchCallback(String authorizeUrl, String code) {
        String state = parameter(authorizeUrl, "state");
        return OAuthCallbackUrls.TWITCH_PATH + "?code=" + code
                + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8);
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElse("");
    }

    private static String parameter(String url, String name) {
        String query = URI.create(url).getRawQuery();
        return Arrays.stream(query.split("&"))
                .filter(part -> part.startsWith(name + "="))
                .findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }

    private record RunningApp(ConfigurableApplicationContext context, int publicPort, int adminPort)
            implements AutoCloseable {
        URI publicUri(String path) {
            return URI.create("http://127.0.0.1:" + publicPort + path);
        }

        URI adminUri(String path) {
            return URI.create("http://127.0.0.1:" + adminPort + path);
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private static final class Browser {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private String csrf = "";

        HttpResponse<String> get(URI uri) throws Exception {
            return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postForm(URI uri, Map<String, String> form) throws Exception {
            String encoded = form.entrySet().stream()
                    .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            var builder = HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(encoded));
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(URI uri, Object payload) throws Exception {
            return http.send(HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> putJson(URI uri, Object payload) throws Exception {
            return http.send(HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf)
                    .PUT(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> delete(URI uri) throws Exception {
            return http.send(HttpRequest.newBuilder(uri)
                    .header("X-CSRF-TOKEN", csrf)
                    .DELETE()
                    .build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static final class TestClock extends Clock {
        private static final Instant START = Instant.parse("2026-12-30T12:00:00Z");
        private volatile Instant now = START;

        void reset() {
            now = START;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
