package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.installation.ProviderTestServer.ChatResponse;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchChatSender;
import com.github.lucasskywalker64.twitch.TwitchChatSender.SendResult;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class TwitchChatModesHttpTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String TWITCH_CLIENT_ID = "twitch-client";
    private static final String TWITCH_CLIENT_SECRET = "twitch-secret";
    private static final List<String> STREAMER_SCOPES = TwitchCapability.primaryStreamerScopes();
    private static final List<String> CHAT_SCOPES = TwitchCapability.chatScopes();
    private static final List<String> COMBINED_SCOPES = TwitchCapability.combinedStreamerAndChatScopes();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;
    private final TestClock clock = new TestClock();
    private final RecordingChatHook chatHook = new RecordingChatHook();

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        providers = new ProviderTestServer();
        providers.guildOwners.put("111", "101");
        chatHook.reset();
        clock.reset();
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    /**
     * Regression fixture for the legacy SQLite {@code token_data(user_id INTEGER PRIMARY KEY, streamer BOOLEAN)}
     * collision: authorizing the same Twitch identity ({@code 5001}) as both primary streamer and chat sender
     * must share one {@code twitch_grant} row, preserve streamer scopes across reauth, survive restart, and
     * retain the grant when chat is detached locally.
     */
    @Test
    void streamerAsChatSharesSingleGrantWithoutCollisionReauthorizesWithUnionScopesAndSurvivesRestart() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001-s1", "refresh-5001-s1", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-chat-5001-wrong-id", "access-5009", "refresh-5009", 14400,
                TWITCH_CLIENT_ID, "5009", "other_user", COMBINED_SCOPES);
        providers.registerTwitchCode("code-chat-5001-missing-chat", "access-5001-nochat", "refresh-5001-nochat", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-chat-5001-ok", "access-5001-both", "refresh-5001-both", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES);
        providers.registerTwitchCode("code-reauth-5001-v2", "access-5001-both-v2", "refresh-5001-both-v2", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one_v2", COMBINED_SCOPES);
        providers.registerTwitchCode("code-reauth-5001-streamer-only", "access-5001-so", "refresh-5001-so", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one_v2", STREAMER_SCOPES);

        UUID accountId;
        UUID streamerBindingId;
        UUID chatAssignmentId;
        UUID sharedGrantId;
        try (var app = startApp(20)) {
            configureInstallation(app);
            var userA = signIn(app, "101");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);
            accountId = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '101'", UUID.class);

            // Cannot configure chat before linking an active primary streamer.
            var beforeLink = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/streamer"), Map.of());
            assertEquals(409, beforeLink.statusCode());
            assertEquals("no_active_streamer", JSON.readTree(beforeLink.body()).path("code").asText());

            // Link primary streamer 5001.
            streamerBindingId = linkAndConfirm(app, userA, "link", "code-streamer-5001");

            // Selecting streamer chat requests union scopes and validates exact streamer ID + scopes.
            String badIdAuth = startTwitchFlow(app, userA, "chat/streamer");
            String requestedScopes = parameter(badIdAuth, "scope");
            for (String scope : COMBINED_SCOPES) {
                assertTrue(requestedScopes.contains(scope), () -> "Missing expected scope " + scope);
            }
            assertTrue(location(userA.get(app.publicUri(twitchCallback(badIdAuth, "code-chat-5001-wrong-id"))))
                    .contains("twitch=chat_streamer_mismatch"));

            String missingScopeAuth = startTwitchFlow(app, userA, "chat/streamer");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(missingScopeAuth, "code-chat-5001-missing-chat"))))
                    .contains("twitch=chat_missing_scopes"));

            // Valid streamer-chat OAuth stages sender + channel for explicit confirmation and leaks no tokens.
            String okAuth = startTwitchFlow(app, userA, "chat/streamer");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(okAuth, "code-chat-5001-ok"))))
                    .contains("twitch=confirm"));
            var staged = userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
            assertEquals(200, staged.statusCode());
            assertFalse(staged.body().contains("access-5001-both"));
            assertFalse(staged.body().contains("refresh-5001-both"));
            var stagedJson = JSON.readTree(staged.body());
            assertEquals("CHAT_STREAMER", stagedJson.path("purpose").asText());
            assertEquals("STREAMER", stagedJson.path("chatMode").asText());
            assertEquals("5001", stagedJson.path("proposed").path("userId").asText());
            assertEquals("5001", stagedJson.path("channel").path("userId").asText());

            var confirmed = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", stagedJson.path("confirmation").asText()));
            assertEquals(200, confirmed.statusCode(), confirmed::body);
            assertFalse(confirmed.body().contains("access-5001-both"));
            assertFalse(confirmed.body().contains("refresh-5001-both"));
            var overview = JSON.readTree(confirmed.body());
            assertEquals("STREAMER", overview.path("chat").path("mode").asText());
            assertEquals("5001", overview.path("chat").path("userId").asText());
            assertEquals("5001", overview.path("chat").path("channelUserId").asText());
            assertFalse(overview.path("chat").path("reauthorizationRequired").asBoolean());
            chatAssignmentId = UUID.fromString(overview.path("chat").path("assignmentId").asText());

            // Exactly ONE twitch_grant row exists for (accountA, 5001), shared by streamer_link and chat_assignment.
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE account_id = ? AND twitch_user_id = '5001'",
                    Integer.class, accountId));
            UUID streamerGrantId = db.queryForObject(
                    "SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, streamerBindingId);
            UUID chatGrantId = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, chatAssignmentId);
            assertEquals(streamerGrantId, chatGrantId);
            sharedGrantId = streamerGrantId;

            // Sending works as 5001 into channel 5001.
            var sendResult = sender.sendForBinding(accountId, streamerBindingId, chatAssignmentId, "Hello chat!");
            var sent = assertInstanceOf(SendResult.Sent.class, sendResult);
            assertEquals("5001", sent.senderUserId());
            assertEquals("5001", sent.channelUserId());

            // Starting streamer chat again when already in STREAMER mode is rejected (use Reauthorize).
            var dupStart = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/streamer"), Map.of());
            assertEquals(409, dupStart.statusCode());
            assertEquals("already_streamer_chat", JSON.readTree(dupStart.body()).path("code").asText());

            // Reauthorizing from the primary streamer card while shared requests union scopes and rejects streamer-only.
            String streamerReauthBad = startTwitchFlow(app, userA, "reauthorize");
            assertTrue(parameter(streamerReauthBad, "scope").contains("user:write:chat"));
            assertTrue(location(userA.get(app.publicUri(twitchCallback(streamerReauthBad, "code-reauth-5001-streamer-only"))))
                    .contains("twitch=missing_scopes"));

            // Chat reauthorize rejects mismatched Twitch ID and missing scopes without touching the active assignment.
            String chatReauthWrongId = startTwitchFlow(app, userA, "chat/reauthorize");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(chatReauthWrongId, "code-chat-5001-wrong-id"))))
                    .contains("twitch=mismatched_reauth"));
            String chatReauthMissingChat = startTwitchFlow(app, userA, "chat/reauthorize");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(chatReauthMissingChat, "code-chat-5001-missing-chat"))))
                    .contains("twitch=chat_missing_scopes"));

            // Reauthorizing from the chat card commits directly on callback and updates both roles on the shared grant.
            String chatReauth = startTwitchFlow(app, userA, "chat/reauthorize");
            assertTrue(parameter(chatReauth, "scope").contains("channel:read:redemptions"));
            assertTrue(parameter(chatReauth, "scope").contains("user:write:chat"));
            assertTrue(location(userA.get(app.publicUri(twitchCallback(chatReauth, "code-reauth-5001-v2"))))
                    .contains("twitch=chat_reauthorized"));
            assertEquals(410, userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).statusCode());
            var afterReauth = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertEquals("streamer_one_v2", afterReauth.path("current").path("login").asText());
            assertEquals("streamer_one_v2", afterReauth.path("chat").path("login").asText());
            assertEquals(chatAssignmentId.toString(), afterReauth.path("chat").path("assignmentId").asText());
        }

        // Restart app and confirm shared assignment persists, sends, and local chat detach retains the streamer grant.
        try (var restarted = startApp(20)) {
            var userA = signIn(restarted, "101");
            var db = restarted.context.getBean(JdbcTemplate.class);
            var sender = restarted.context.getBean(TwitchChatSender.class);

            var overview = JSON.readTree(userA.get(restarted.publicUri("/dashboard/api/twitch")).body());
            assertEquals(chatAssignmentId.toString(), overview.path("chat").path("assignmentId").asText());
            assertEquals("STREAMER", overview.path("chat").path("mode").asText());
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountId, streamerBindingId, chatAssignmentId, "After restart"));

            // Detach chat locally: shared grant MUST remain for primary streamer; zero provider revokes.
            var detached = userA.postForm(restarted.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", chatAssignmentId.toString()));
            assertEquals(200, detached.statusCode(), detached::body);
            var afterDetach = JSON.readTree(detached.body());
            assertTrue(afterDetach.path("chat").isNull());
            assertEquals("ACTIVE", afterDetach.path("current").path("state").asText());
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, sharedGrantId));
            assertTrue(providers.twitchRevokeRequests().isEmpty());

            // After chat detach, primary streamer reauthorization no longer requests chat scope.
            String postDetachReauth = startTwitchFlow(restarted, userA, "reauthorize");
            assertFalse(parameter(postDetachReauth, "scope").contains("user:write:chat"));
            assertTrue(location(userA.get(restarted.publicUri(twitchCallback(postDetachReauth, "code-reauth-5001-streamer-only"))))
                    .contains("twitch=reauthorized"));
        }
    }

    @Test
    void privateChatIsolatesAccountsAllowsCrossRoleReuseSwitchesCleanlyAndIgnoresGuildOwnershipLoss() throws Exception {
        providers.registerTwitchCode("code-s-5001", "acc-s-5001", "ref-s-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", STREAMER_SCOPES);
        providers.registerTwitchCode("code-s-6001", "acc-s-6001", "ref-s-6001", 14400,
                TWITCH_CLIENT_ID, "6001", "bot_as_streamer", STREAMER_SCOPES);
        providers.registerTwitchCode("code-chat-5001-for-a", "acc-c-5001-a", "ref-c-5001-a", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", CHAT_SCOPES);
        providers.registerTwitchCode("code-chat-6001-for-a", "acc-c-6001-a", "ref-c-6001-a", 14400,
                TWITCH_CLIENT_ID, "6001", "bot_one", CHAT_SCOPES);
        providers.registerTwitchCode("code-chat-6002-for-a", "acc-c-6002-a", "ref-c-6002-a", 14400,
                TWITCH_CLIENT_ID, "6002", "bot_two", CHAT_SCOPES);
        providers.registerTwitchCode("code-chat-5001-for-b", "acc-c-5001-b", "ref-c-5001-b", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", CHAT_SCOPES);
        providers.registerTwitchCode("code-chat-5001-both-a", "acc-both-5001-a", "ref-both-5001-a", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);

        try (var app = startApp(20)) {
            configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "202");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '101'", UUID.class);
            UUID accountB = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '202'", UUID.class);

            // Enroll guild 111 for userA, link streamer 5001, then transfer guild ownership away to 999.
            db.update("INSERT INTO guild_claim (guild_id, account_id, state, application_id) VALUES ('111', ?, 'ACTIVE', 'test-client')",
                    accountA);
            UUID bindingA = linkAndConfirm(app, userA, "link", "code-s-5001");
            providers.guildOwners.put("111", "999");

            // Private chat rejects connected streamer's own ID (prevents scope downgrade on shared grant).
            String selfPrivate = startTwitchFlow(app, userA, "chat/private");
            assertEquals("user:write:chat", parameter(selfPrivate, "scope"));
            assertTrue(location(userA.get(app.publicUri(twitchCallback(selfPrivate, "code-chat-5001-for-a"))))
                    .contains("twitch=chat_same_as_streamer"));

            // UserA can still assign private chat 6001 even after losing guild ownership.
            UUID assignmentA1 = assignChatAndConfirm(app, userA, "chat/private", "code-chat-6001-for-a");
            UUID grant6001ForA = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignmentA1);
            assertEquals("6001", db.queryForObject(
                    "SELECT twitch_user_id FROM twitch_grant WHERE id = ?", String.class, grant6001ForA));

            // Assigning 6001 as private chat for Account A creates NO primary streamer link: Account B can claim 6001 as primary!
            UUID bindingB = linkAndConfirm(app, userB, "link", "code-s-6001");
            assertEquals("6001", db.queryForObject(
                    "SELECT twitch_user_id FROM streamer_link WHERE binding_id = ?", String.class, bindingB));

            // Cross-account isolation: userB cannot detach userA's chat assignment, nor consume userA's OAuth state/proof.
            var crossDetach = userB.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignmentA1.toString()));
            assertEquals(409, crossDetach.statusCode());
            assertEquals("not_found", JSON.readTree(crossDetach.body()).path("code").asText());
            String userAChatAuth = startTwitchFlow(app, userA, "chat/private");
            assertTrue(location(userB.get(app.publicUri(twitchCallback(userAChatAuth, "code-chat-6002-for-a"))))
                    .contains("twitch=expired"));
            assertTrue(location(userA.get(app.publicUri(twitchCallback(userAChatAuth, "code-chat-6002-for-a"))))
                    .contains("twitch=confirm"));
            String userAConfirmToken = JSON.readTree(
                    userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            assertEquals(410, userB.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", userAConfirmToken)).statusCode());
            assertEquals(204, userA.postForm(app.publicUri("/dashboard/api/twitch/discard"),
                    Map.of("confirmation", userAConfirmToken)).statusCode());

            // Account B can independently authorize 5001 (Account A's primary streamer) as Account B's private chat account.
            UUID assignmentB = assignChatAndConfirm(app, userB, "chat/private", "code-chat-5001-for-b");
            UUID grant5001ForA = db.queryForObject(
                    "SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, bindingA);
            UUID grant5001ForB = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignmentB);
            assertNotEquals(grant5001ForA, grant5001ForB);

            // Both integrations send to their own channels under their own grants, verified on transmitted Helix JSON + bearer token.
            providers.clearTwitchChatRequests();
            var sentA = assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountA, "from bot_one"));
            assertEquals("6001", sentA.senderUserId());
            assertEquals("5001", sentA.channelUserId());
            var sentB = assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountB, "from streamer_a"));
            assertEquals("5001", sentB.senderUserId());
            assertEquals("6001", sentB.channelUserId());

            var sentRequests = providers.twitchChatRequests();
            assertEquals(2, sentRequests.size());
            assertEquals("Bearer acc-c-6001-a", sentRequests.get(0).authorization());
            var reqA = JSON.readTree(sentRequests.get(0).body());
            assertEquals("5001", reqA.path("broadcaster_id").asText());
            assertEquals("6001", reqA.path("sender_id").asText());
            assertEquals("from bot_one", reqA.path("message").asText());
            assertEquals("Bearer acc-c-5001-b", sentRequests.get(1).authorization());
            var reqB = JSON.readTree(sentRequests.get(1).body());
            assertEquals("6001", reqB.path("broadcaster_id").asText());
            assertEquals("5001", reqB.path("sender_id").asText());
            assertEquals("from streamer_a", reqB.path("message").asText());

            // Replacing private chat with the SAME private chat ID is rejected.
            String samePrivate = startTwitchFlow(app, userA, "chat/private");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(samePrivate, "code-chat-6001-for-a"))))
                    .contains("twitch=chat_same_identity"));

            // Replacing private chat 6001 -> 6002 prunes 6001's unused grant locally and fences old assignmentId.
            UUID assignmentA2 = assignChatAndConfirm(app, userA, "chat/private", "code-chat-6002-for-a");
            assertNotEquals(assignmentA1, assignmentA2);
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, grant6001ForA));
            assertInstanceOf(SendResult.StaleAssignment.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA1, "stale assignment"));
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA2, "fresh assignment"));

            // Account B's streamer_link for 6001 and chat_assignment for 5001 are completely unaffected.
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountB, "still working"));

            // Switching Account A from PRIVATE (6002) -> STREAMER (5001) prunes 6002 grant and shares 5001 grant.
            UUID grant6002ForA = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignmentA2);
            UUID assignmentA3 = assignChatAndConfirm(app, userA, "chat/streamer", "code-chat-5001-both-a");
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, grant6002ForA));
            assertEquals(grant5001ForA, db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignmentA3));
            assertTrue(providers.twitchRevokeRequests().isEmpty());
        }
    }

    @Test
    void primaryStreamerReplacementAndDetachClearChatAssignmentAndFenceStaleChannelSends() throws Exception {
        providers.registerTwitchCode("code-s-5001", "acc-s-5001", "ref-s-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_old", STREAMER_SCOPES);
        providers.registerTwitchCode("code-s-5002", "acc-s-5002", "ref-s-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_new", STREAMER_SCOPES);
        providers.registerTwitchCode("code-chat-6001", "acc-c-6001", "ref-c-6001", 14400,
                TWITCH_CLIENT_ID, "6001", "private_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-chat-5002-both", "acc-both-5002", "ref-both-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_new", COMBINED_SCOPES);

        try (var app = startApp(20)) {
            configureInstallation(app);
            var userA = signIn(app, "101");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);
            UUID accountA = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '101'", UUID.class);

            UUID binding1 = linkAndConfirm(app, userA, "link", "code-s-5001");
            UUID assignment1 = assignChatAndConfirm(app, userA, "chat/private", "code-chat-6001");
            UUID privateGrantId = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignment1);

            // Stage a chat switch in a second session against binding1, then replace primary streamer in session 1
            // so the second session's live confirmation reaches ChatAssignments.commitAssignment -> 409 streamer_changed.
            var userASecondSession = signIn(app, "101");
            String stagedBeforeReplace = startTwitchFlow(app, userASecondSession, "chat/streamer");
            providers.registerTwitchCode("code-chat-5001-both", "acc-both-5001", "ref-both-5001", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_old", COMBINED_SCOPES);
            assertTrue(location(userASecondSession.get(app.publicUri(twitchCallback(stagedBeforeReplace, "code-chat-5001-both"))))
                    .contains("twitch=confirm"));
            String staleChatConfirm = JSON.readTree(
                    userASecondSession.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();

            // Replace primary streamer 5001 -> 5002 from session 1.
            UUID binding2 = linkAndConfirm(app, userA, "replace", "code-s-5002");
            assertNotEquals(binding1, binding2);

            // Chat assignment from binding1 was cleared by StreamerLifecycleHook and its private grant pruned.
            var overview = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertEquals("5002", overview.path("current").path("userId").asText());
            assertTrue(overview.path("chat").isNull());
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, privateGrantId));
            assertTrue(chatHook.cleared.stream().anyMatch(b -> b.assignmentId().equals(assignment1)));

            // Stale binding/assignment cannot send to the old channel, and session 2's stale confirmation gets 409 streamer_changed.
            assertInstanceOf(SendResult.StaleAssignment.class,
                    sender.sendForBinding(accountA, binding1, assignment1, "stale message"));
            var paused = assertInstanceOf(SendResult.Paused.class,
                    sender.sendForAccount(accountA, "unconfigured message"));
            assertEquals("NO_CHAT_ASSIGNMENT", paused.reason());
            var staleConfirmResp = userASecondSession.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", staleChatConfirm));
            assertEquals(409, staleConfirmResp.statusCode(), staleConfirmResp::body);
            assertEquals("streamer_changed", JSON.readTree(staleConfirmResp.body()).path("code").asText());

            // Detaching chat preserves an unrelated staged primary streamer REPLACE confirmation.
            UUID assignment2 = assignChatAndConfirm(app, userA, "chat/streamer", "code-chat-5002-both");
            providers.registerTwitchCode("code-s-5003", "acc-s-5003", "ref-s-5003", 14400,
                    TWITCH_CLIENT_ID, "5003", "streamer_third", STREAMER_SCOPES);
            String stagedStreamerReplace = startTwitchFlow(app, userA, "replace");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(stagedStreamerReplace, "code-s-5003"))))
                    .contains("twitch=confirm"));
            var detachChatPreservesStreamerProof = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignment2.toString()));
            assertEquals(200, detachChatPreservesStreamerProof.statusCode(), detachChatPreservesStreamerProof::body);
            assertTrue(JSON.readTree(detachChatPreservesStreamerProof.body()).path("hasPendingConfirmation").asBoolean());
            var preservedProof = userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
            assertEquals(200, preservedProof.statusCode());
            assertEquals("REPLACE", JSON.readTree(preservedProof.body()).path("purpose").asText());
            assertEquals(204, userA.postForm(app.publicUri("/dashboard/api/twitch/discard"),
                    Map.of("confirmation", JSON.readTree(preservedProof.body()).path("confirmation").asText())).statusCode());

            // Re-assign STREAMER chat on 5002, stage a chat switch, then detach primary streamer 5002:
            // streamer detach MUST clear staged chat proof, chat assignment, and shared grant.
            UUID assignment3 = assignChatAndConfirm(app, userA, "chat/streamer", "code-chat-5002-both");
            String stagedBeforeDetach = startTwitchFlow(app, userA, "chat/private");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(stagedBeforeDetach, "code-chat-6001"))))
                    .contains("twitch=confirm"));
            UUID sharedGrant2 = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE assignment_id = ?", UUID.class, assignment3);
            var detachRes = userA.postForm(app.publicUri("/dashboard/api/twitch/detach"),
                    Map.of("bindingId", binding2.toString()));
            assertEquals(200, detachRes.statusCode(), detachRes::body);
            var afterDetach = JSON.readTree(detachRes.body());
            assertTrue(afterDetach.path("current").isNull());
            assertTrue(afterDetach.path("chat").isNull());
            assertFalse(afterDetach.path("hasPendingConfirmation").asBoolean());
            assertEquals(410, userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).statusCode());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM chat_assignment", Integer.class));
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, sharedGrant2));
            assertTrue(providers.twitchRevokeRequests().isEmpty());
        }
    }

    @Test
    void coordinatesConcurrentRefreshOnceEnforcesPerIdentityRateLimitsAndIsolatesSendFailures() throws Exception {
        providers.registerTwitchCode("code-s-5001", "acc-5001-old", "ref-5001-v1", 1800,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-both-5001", "acc-5001-old", "ref-5001-v1", 1800,
                TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s-5002", "acc-5002", "ref-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        providers.registerTwitchCode("code-s-5003", "acc-5003", "ref-5003", 14400,
                TWITCH_CLIENT_ID, "5003", "streamer_three", STREAMER_SCOPES);
        providers.registerTwitchCode("code-c-7001-b", "acc-7001-b", "ref-7001-b", 14400,
                TWITCH_CLIENT_ID, "7001", "shared_identity_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-c-7001-c", "acc-7001-c", "ref-7001-c", 14400,
                TWITCH_CLIENT_ID, "7001", "shared_identity_bot", CHAT_SCOPES);

        try (var app = startApp(2)) {
            configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "202");
            var userC = signIn(app, "303");
            var db = app.context.getBean(JdbcTemplate.class);
            var grants = app.context.getBean(TwitchGrants.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '101'", UUID.class);
            UUID accountB = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '202'", UUID.class);
            UUID accountC = db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = '303'", UUID.class);

            UUID bindingA = linkAndConfirm(app, userA, "link", "code-s-5001");
            assignChatAndConfirm(app, userA, "chat/streamer", "code-both-5001");
            UUID grantA = db.queryForObject(
                    "SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, bindingA);

            linkAndConfirm(app, userB, "link", "code-s-5002");
            assignChatAndConfirm(app, userB, "chat/private", "code-c-7001-b");

            linkAndConfirm(app, userC, "link", "code-s-5003");
            assignChatAndConfirm(app, userC, "chat/private", "code-c-7001-c");

            // 1. Concurrent refresh on shared grant persists rotated refresh token exactly once.
            clock.advance(Duration.ofMinutes(20)); // Within 15m refresh buffer of 30m token.
            var refreshCalls = new AtomicInteger();
            providers.onTwitchRefresh = refreshCalls::incrementAndGet;
            providers.registerTwitchRefresh("ref-5001-v1", "acc-5001-v2", "ref-5001-v2", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES, 200);

            var pool = Executors.newFixedThreadPool(4);
            try {
                var ready = new CountDownLatch(4);
                var go = new CountDownLatch(1);
                List<Callable<String>> tasks = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    tasks.add(() -> {
                        ready.countDown();
                        go.await();
                        var res = assertInstanceOf(TokenResult.Available.class, grants.accessToken(grantA));
                        return res.accessToken();
                    });
                }
                var futures = tasks.stream().map(pool::submit).toList();
                ready.await();
                go.countDown();
                for (var future : futures) {
                    assertEquals("acc-5001-v2", future.get());
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, refreshCalls.get());
            assertEquals("ref-5001-v2", db.queryForObject(
                    "SELECT refresh_token FROM twitch_grant WHERE id = ?", String.class, grantA));

            // 2. Per-identity rate limit (limit=2/30s) is shared across Account B and Account C using sender ID 7001,
            // while Account A (sender ID 5001) is unaffected.
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountB, "msg-1"));
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountC, "msg-2"));
            assertInstanceOf(SendResult.RateLimited.class, sender.sendForAccount(accountB, "msg-3-blocked"));
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountA, "other-sender-ok"));
            clock.advance(Duration.ofSeconds(31));
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountB, "recovered"));

            // 3. Channel-level drop (200 is_sent=false) and 403 return Rejected without marking grant revoked.
            providers.twitchChatHandler = _ -> new ChatResponse(200,
                    "{\"data\":[{\"message_id\":\"\",\"is_sent\":false,\"drop_reason\":{\"code\":\"msg_banned\",\"message\":\"Banned in channel\"}}]}");
            var dropped = assertInstanceOf(SendResult.Rejected.class, sender.sendForAccount(accountB, "dropped"));
            assertEquals("msg_banned", dropped.code());

            providers.twitchChatHandler = _ -> new ChatResponse(403,
                    "{\"status\":403,\"message\":\"Sender not allowed\"}");
            clock.advance(Duration.ofSeconds(31));
            var forbidden = assertInstanceOf(SendResult.Rejected.class, sender.sendForAccount(accountB, "forbidden"));
            assertEquals("FORBIDDEN", forbidden.code());
            assertEquals("ACTIVE", db.queryForObject(
                    "SELECT status FROM twitch_grant WHERE account_id = ? AND twitch_user_id = '7001'",
                    String.class, accountB));

            // 4. HTTP 429 records cooldown for 7001 only, leaving 5001 unaffected; malformed data/[null] and huge headers do not throw.
            clock.advance(Duration.ofSeconds(31));
            providers.twitchChatHandler = _ -> new ChatResponse(200, "{\"data\":[null]}");
            assertInstanceOf(SendResult.TemporarilyUnavailable.class, sender.sendForAccount(accountB, "null-item"));

            clock.advance(Duration.ofSeconds(31));
            providers.twitchChatHandler = req -> req.body().contains("\"sender_id\":\"7001\"")
                    ? new ChatResponse(429, "{\"status\":429,\"message\":\"Too Many Requests\"}",
                            Map.of("Retry-After", "15", "Ratelimit-Reset", "99999999999999999999"))
                    : null;
            var limited = assertInstanceOf(SendResult.RateLimited.class, sender.sendForAccount(accountB, "hit-429"));
            assertEquals(Duration.ofSeconds(15), limited.retryAfter());
            assertInstanceOf(SendResult.RateLimited.class, sender.sendForAccount(accountC, "cooldown-7001"));
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountA, "5001-unaffected"));

            // 5. HTTP 401 on cached token triggers one single-flight refresh and retries successfully.
            providers.twitchChatHandler = null;
            clock.advance(Duration.ofSeconds(31));
            providers.updateTwitchValidation("acc-5001-v2", TWITCH_CLIENT_ID, "5001", "streamer_one",
                    COMBINED_SCOPES, 14400, 401);
            providers.registerTwitchRefresh("ref-5001-v2", "acc-5001-v3", "ref-5001-v3", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES, 200);
            refreshCalls.set(0);
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountA, "retry-after-401"));
            assertEquals(1, refreshCalls.get());
            assertEquals("ref-5001-v3", db.queryForObject(
                    "SELECT refresh_token FROM twitch_grant WHERE id = ?", String.class, grantA));

            // 6. Second HTTP 401 after refresh reconciles via /oauth2/validate:
            // (a) validate=200 with chat scope -> grant stays ACTIVE, returns TemporarilyUnavailable.
            clock.advance(Duration.ofSeconds(31));
            providers.updateTwitchValidation("acc-5001-v3", TWITCH_CLIENT_ID, "5001", "streamer_one",
                    COMBINED_SCOPES, 14400, 401);
            providers.registerTwitchRefresh("ref-5001-v3", "acc-5001-v4", "ref-5001-v4", 600,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES, 200);
            providers.twitchChatHandler = req -> req.body().contains("\"sender_id\":\"5001\"")
                    ? new ChatResponse(401, "{\"status\":401,\"message\":\"transient helix 401\"}")
                    : null;
            assertInstanceOf(SendResult.TemporarilyUnavailable.class, sender.sendForAccount(accountA, "transient-401"));
            assertEquals("ACTIVE", db.queryForObject(
                    "SELECT status FROM twitch_grant WHERE id = ?", String.class, grantA));

            // forceRefresh reuses newer short-lived valid token (10m < 15m buffer) without double-refreshing.
            refreshCalls.set(0);
            var reused = assertInstanceOf(TokenResult.Available.class, grants.forceRefresh(grantA, "acc-5001-v3"));
            assertEquals("acc-5001-v4", reused.accessToken());
            assertEquals(0, refreshCalls.get());

            // (b) 401 -> refresh -> 401 where validate=200 missing user:write:chat updates scopes and marks MISSING_SCOPES.
            db.update("UPDATE twitch_grant SET expires_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(clock.instant().plusSeconds(14400)), grantA);
            providers.registerTwitchRefresh("ref-5001-v4", "acc-5001-v5", "ref-5001-v5", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES, 200);
            providers.updateTwitchValidation("acc-5001-v5", TWITCH_CLIENT_ID, "5001", "streamer_one",
                    STREAMER_SCOPES, 14400, 200);
            clock.advance(Duration.ofSeconds(31));
            var missingScope = assertInstanceOf(SendResult.ReauthorizationRequired.class,
                    sender.sendForAccount(accountA, "missing-chat-scope"));
            assertEquals("MISSING_SCOPES", missingScope.reason());
            assertTrue(JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("chat").path("reauthorizationRequired").asBoolean());

            // Restore chat scope on grantA, then test (c) 401 -> refresh -> 401 where validate=401 persists REAUTHORIZATION_REQUIRED.
            db.update("UPDATE twitch_grant SET scopes = ?, access_token = 'acc-5001-v5b', refresh_token = 'ref-5001-v5b', version = version + 1 WHERE id = ?",
                    TwitchCapability.formatScopes(COMBINED_SCOPES), grantA);
            providers.registerTwitchRefresh("ref-5001-v5b", "acc-5001-v6", "ref-5001-v6", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", COMBINED_SCOPES, 200);
            providers.updateTwitchValidation("acc-5001-v6", TWITCH_CLIENT_ID, "5001", "streamer_one",
                    COMBINED_SCOPES, 14400, 401);
            clock.advance(Duration.ofSeconds(31));
            var second401Revoked = assertInstanceOf(SendResult.ReauthorizationRequired.class,
                    sender.sendForAccount(accountA, "revoked-on-validate"));
            assertEquals("REVOKED", second401Revoked.reason());
            assertEquals("REAUTHORIZATION_REQUIRED", db.queryForObject(
                    "SELECT status FROM twitch_grant WHERE id = ?", String.class, grantA));
            var overviewA = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertTrue(overviewA.path("current").path("reauthorizationRequired").asBoolean());
            assertTrue(overviewA.path("chat").path("reauthorizationRequired").asBoolean());

            // Account B remains completely unaffected by Account A's failures.
            providers.twitchChatHandler = null;
            assertInstanceOf(SendResult.Sent.class, sender.sendForAccount(accountB, "still-healthy"));

            // 7. Disabling Twitch mid-refresh persists rotated refresh token and returns Paused(TWITCH_DISABLED).
            UUID grantB = db.queryForObject(
                    "SELECT grant_id FROM chat_assignment WHERE account_id = ?", UUID.class, accountB);
            db.update("UPDATE twitch_grant SET expires_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(clock.instant().plusSeconds(60)), grantB);
            providers.registerTwitchRefresh("ref-7001-b", "acc-7001-b-v2", "ref-7001-b-v2", 14400,
                    TWITCH_CLIENT_ID, "7001", "shared_identity_bot", CHAT_SCOPES, 200);
            providers.onTwitchRefresh = () -> db.update(
                    "UPDATE installation_configuration SET twitch_enabled = false, twitch_oauth_revision = twitch_oauth_revision + 1 WHERE id = 1");
            var paused = assertInstanceOf(TokenResult.Paused.class, grants.accessToken(grantB));
            assertEquals("TWITCH_DISABLED", paused.reason());
            assertEquals("ref-7001-b-v2", db.queryForObject(
                    "SELECT refresh_token FROM twitch_grant WHERE id = ?", String.class, grantB));
            providers.onTwitchRefresh = () -> {};
        }
    }

    private UUID linkAndConfirm(RunningApp app, Client user, String action, String code) throws Exception {
        String auth = startTwitchFlow(app, user, action);
        var cb = user.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"), () -> "Unexpected callback redirect: " + location(cb));
        String token = JSON.readTree(user.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                .path("confirmation").asText();
        var confirmed = user.postForm(app.publicUri("/dashboard/api/twitch/confirm"), Map.of("confirmation", token));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
        return UUID.fromString(JSON.readTree(confirmed.body()).path("current").path("bindingId").asText());
    }

    private UUID assignChatAndConfirm(RunningApp app, Client user, String action, String code) throws Exception {
        String auth = startTwitchFlow(app, user, action);
        var cb = user.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"), () -> "Unexpected callback redirect: " + location(cb));
        String token = JSON.readTree(user.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                .path("confirmation").asText();
        var confirmed = user.postForm(app.publicUri("/dashboard/api/twitch/confirm"), Map.of("confirmation", token));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
        return UUID.fromString(JSON.readTree(confirmed.body()).path("chat").path("assignmentId").asText());
    }

    private String startTwitchFlow(RunningApp app, Client user, String action) throws Exception {
        var res = user.postForm(app.publicUri("/dashboard/api/twitch/" + action), Map.of());
        assertEquals(200, res.statusCode(), res::body);
        return JSON.readTree(res.body()).path("authorizeUrl").asText();
    }

    private void configureInstallation(RunningApp app) throws Exception {
        var admin = new Client();
        var session = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body());
        admin.csrf = session.path("csrfToken").asText();
        assertEquals(204, admin.postForm(app.adminUri("/admin/api/claim"),
                Map.of("username", "admin", "password", PASSWORD)).statusCode());
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/deployment"),
                Map.of("publicUrl", app.publicOrigin())).statusCode());
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/providers"), Map.of(
                "discord", Map.of("botEnabled", true, "botToken", Map.of("action", "REPLACE", "value", BOT_TOKEN),
                        "oauthEnabled", true, "clientId", "test-client",
                        "clientSecret", Map.of("action", "REPLACE", "value", "discord-secret")),
                "twitch", Map.of("enabled", true, "clientId", TWITCH_CLIENT_ID,
                        "clientSecret", Map.of("action", "REPLACE", "value", TWITCH_CLIENT_SECRET))
        )).statusCode());
        assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/storage"),
                Map.of("enabled", false, "endpoint", "", "bucket", "", "region", "",
                        "accessKey", Map.of("action", "KEEP"), "secretKey", Map.of("action", "KEEP"))).statusCode());
    }

    private Client signIn(RunningApp app, String discordUserId) throws Exception {
        var user = new Client();
        user.csrf = JSON.readTree(user.get(app.publicUri("/dashboard/api/session")).body()).path("csrfToken").asText();
        var authLocation = location(user.postForm(app.publicUri("/dashboard/api/sign-in"), Map.of()));
        providers.expectDiscordChallenge(discordUserId, parameter(authLocation, "code_challenge"));
        var cb = user.get(app.publicUri("/dashboard/oauth/discord/callback?state="
                + parameter(authLocation, "state") + "&code=" + discordUserId));
        assertEquals("/dashboard/", location(cb));
        user.csrf = JSON.readTree(user.get(app.publicUri("/dashboard/api/session")).body()).path("csrfToken").asText();
        return user;
    }

    private RunningApp startApp(int chatRateLimitMessages) {
        var app = new SpringApplication(DiscordBotApplication.class);
        app.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            providers.register(generic);
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            generic.registerBean("testChatLifecycleHook", ChatLifecycleHook.class, () -> chatHook);
            generic.registerBean("testDiscordGatewayFactory", DiscordGatewayFactory.class,
                    () -> (_, _) -> {
                        var jda = mock(JDA.class);
                        when(jda.getStatus()).thenReturn(JDA.Status.CONNECTED);
                        var builder = mock(JDABuilder.class, RETURNS_SELF);
                        when(builder.build()).thenReturn(jda);
                        return builder;
                    }, bean -> bean.setPrimary(true));
        });
        var context = app.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--installation.admin.address=127.0.0.1",
                "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--dashboard.twitch.api-base=" + providers.endpoint() + "/twitch",
                "--dashboard.twitch.helix-base=" + providers.endpoint() + "/twitch/helix",
                "--dashboard.twitch.chat-rate-limit-messages=" + chatRateLimitMessages,
                "--dashboard.twitch.validate-initial-delay-ms=3600000",
                "--dashboard.twitch.progress-interval-ms=600000");
        var web = (WebServerApplicationContext) context;
        var tomcat = (TomcatWebServer) web.getWebServer();
        Connector[] connectors = tomcat.getTomcat().getService().findConnectors();
        int publicPort = web.getWebServer().getPort();
        int adminPort = Arrays.stream(connectors).mapToInt(Connector::getLocalPort)
                .filter(port -> port != publicPort).findFirst().orElseThrow();
        return new RunningApp(context, publicPort, adminPort);
    }

    private static String location(HttpResponse<String> response) {
        assertTrue(response.statusCode() == 302 || response.statusCode() == 303,
                () -> response.statusCode() + " " + response.body());
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static String parameter(String target, String name) {
        return Arrays.stream(URI.create(target).getRawQuery().split("&"))
                .filter(part -> part.startsWith(name + "=")).findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }

    private static String twitchCallback(String authorization, String code) {
        return "/dashboard/oauth/twitch/callback?state=" + parameter(authorization, "state") + "&code=" + code;
    }

    private record RunningApp(ConfigurableApplicationContext context, int publicPort, int adminPort) implements AutoCloseable {
        String publicOrigin() {
            return "http://127.0.0.1:" + publicPort;
        }

        URI publicUri(String path) {
            return URI.create(publicOrigin() + path);
        }

        URI adminUri(String path) {
            return URI.create("http://127.0.0.1:" + adminPort + path);
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private static final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private String csrf = "";

        HttpResponse<String> get(URI uri) throws Exception {
            return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postForm(URI uri, Map<String, String> fields) throws Exception {
            String encoded = fields.entrySet().stream()
                    .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            return http.send(HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(encoded)).build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(URI uri, Object body) throws Exception {
            return http.send(HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static final class RecordingChatHook implements ChatLifecycleHook {
        final List<ChatBinding> cleared = new CopyOnWriteArrayList<>();
        final List<ChatBinding> assigned = new CopyOnWriteArrayList<>();

        void reset() {
            cleared.clear();
            assigned.clear();
        }

        @Override
        public void onCleared(ChatBinding previous) {
            cleared.add(previous);
        }

        @Override
        public void onAssigned(ChatBinding current) {
            assigned.add(current);
        }
    }

    private static final class TestClock extends Clock {
        private volatile Instant current = Instant.parse("2026-12-19T12:00:00Z");

        void reset() {
            current = Instant.parse("2026-12-19T12:00:00Z");
        }

        void advance(Duration duration) {
            current = current.plus(duration);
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
            return current;
        }
    }
}
