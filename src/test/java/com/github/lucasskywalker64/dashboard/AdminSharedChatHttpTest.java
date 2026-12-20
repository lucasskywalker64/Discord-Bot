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
class AdminSharedChatHttpTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String TWITCH_CLIENT_ID = "twitch-client";
    private static final String TWITCH_CLIENT_SECRET = "twitch-secret";
    private static final List<String> STREAMER_SCOPES = TwitchCapability.primaryStreamerScopes();
    private static final List<String> CHAT_SCOPES = TwitchCapability.chatScopes();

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
        providers.guildOwners.put("222", "102");
        providers.guildOwners.put("333", "103");
        chatHook.reset();
        clock.reset();
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void twoConsumersSendOneDetachesChannelRejectionIsolatedAndSharedGrantPersistsWithoutRevocation() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-9001", "access-9001-streamer", "refresh-9001-streamer", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", STREAMER_SCOPES);
        providers.registerTwitchCode("code-shared-missing-scope", "access-shared-bad", "refresh-shared-bad", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", List.of("channel:read:redemptions"));
        providers.registerTwitchCode("code-shared-9001", "access-shared-9001", "refresh-shared-9001", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);

        try (var app = startApp(20)) {
            var admin = configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "102");
            var userC = signIn(app, "103");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = accountId(db, "101");
            UUID accountB = accountId(db, "102");
            UUID accountC = accountId(db, "103");

            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            UUID bindingB = linkAndConfirm(app, userB, "code-streamer-5002");
            UUID bindingC = linkAndConfirm(app, userC, "code-streamer-9001");

            // Before provisioning, shared chat is unconfigured and cannot be selected.
            var beforeView = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertFalse(beforeView.path("sharedChat").path("configured").asBoolean());
            assertFalse(beforeView.path("sharedChat").path("available").asBoolean());
            var selectBefore = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"),
                    Map.of("expectedUserId", "9001", "expectedStreamerBindingId", bindingA.toString()));
            assertEquals(409, selectBefore.statusCode());
            assertEquals("shared_not_configured", JSON.readTree(selectBefore.body()).path("code").asText());

            // Admin provision rejects missing CHAT_SEND scope.
            var badFlow = completeAdminSharedOAuth(app, admin, "provision", "code-shared-missing-scope");
            assertEquals("REJECTED", badFlow.path("flow").path("status").asText());
            assertEquals("CHAT_MISSING_SCOPES", badFlow.path("flow").path("errorCode").asText());

            // Admin provision stages verified identity without leaking tokens.
            var stagedResponse = completeAdminSharedOAuth(app, admin, "provision", "code-shared-9001");
            String stagedBody = stagedResponse.toString();
            assertFalse(stagedBody.contains("access-shared-9001"));
            assertFalse(stagedBody.contains("refresh-shared-9001"));
            assertEquals("STAGED", stagedResponse.path("flow").path("status").asText());
            assertEquals("9001", stagedResponse.path("flow").path("proposedUserId").asText());
            assertEquals("shared_bot", stagedResponse.path("flow").path("proposedLogin").asText());

            var confirmed = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                    Map.of("confirmation", stagedResponse.path("flow").path("confirmation").asText()));
            assertEquals(200, confirmed.statusCode(), confirmed::body);
            assertFalse(confirmed.body().contains("access-shared-9001"));
            assertFalse(confirmed.body().contains("refresh-shared-9001"));
            var adminOverview = JSON.readTree(confirmed.body()).path("overview");
            assertTrue(adminOverview.path("configured").asBoolean());
            assertTrue(adminOverview.path("enabled").asBoolean());
            assertEquals("9001", adminOverview.path("userId").asText());
            assertEquals(0, adminOverview.path("consumerCount").asInt());

            // Provisioning creates one INSTALLATION grant and does not claim a primary streamer_link.
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND twitch_user_id = '9001'",
                    Integer.class));

            // User A and User B select the administrator-provided chat account; User C (whose streamer IS 9001) also can.
            UUID assignmentA = selectSharedChat(app, userA, bindingA, null, "9001");
            UUID assignmentB = selectSharedChat(app, userB, bindingB, null, "9001");
            UUID assignmentC = selectSharedChat(app, userC, bindingC, null, "9001");

            // Public overview never exposes tokens, grant IDs, admin username, or consumer count.
            var publicRawA = userA.get(app.publicUri("/dashboard/api/twitch")).body();
            assertFalse(publicRawA.contains("access-shared-9001"));
            assertFalse(publicRawA.contains("refresh-shared-9001"));
            assertFalse(publicRawA.contains("consumerCount"));
            assertFalse(publicRawA.contains("\"admin\""));
            var publicA = JSON.readTree(publicRawA);
            assertEquals("SHARED", publicA.path("chat").path("mode").asText());
            assertEquals("9001", publicA.path("chat").path("userId").asText());
            assertEquals("5001", publicA.path("chat").path("channelUserId").asText());
            assertFalse(publicA.path("chat").path("disabledByAdministrator").asBoolean());
            assertFalse(publicA.path("chat").path("reauthorizationRequired").asBoolean());

            // Still exactly ONE INSTALLATION grant (no per-guild credential duplication).
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION'", Integer.class));
            UUID grantA = db.queryForObject("SELECT grant_id FROM chat_assignment WHERE assignment_id = ?",
                    UUID.class, assignmentA);
            UUID grantB = db.queryForObject("SELECT grant_id FROM chat_assignment WHERE assignment_id = ?",
                    UUID.class, assignmentB);
            UUID grantC = db.queryForObject("SELECT grant_id FROM chat_assignment WHERE assignment_id = ?",
                    UUID.class, assignmentC);
            assertEquals(grantA, grantB);
            assertEquals(grantA, grantC);
            assertEquals(3, JSON.readTree(admin.get(app.adminUri("/admin/api/twitch/shared-chat")).body())
                    .path("overview").path("consumerCount").asInt());

            // Each consumer resolves its own destination channel while sending as 9001.
            var sentA = assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Hello A"));
            var sentB = assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Hello B"));
            var sentC = assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountC, bindingC, assignmentC, "Hello C"));
            assertEquals("9001", sentA.senderUserId());
            assertEquals("5001", sentA.channelUserId());
            assertEquals("9001", sentB.senderUserId());
            assertEquals("5002", sentB.channelUserId());
            assertEquals("9001", sentC.senderUserId());
            assertEquals("9001", sentC.channelUserId());

            // Channel-specific 403 and 200 is_sent=false rejections affect only channel 5001 and leave channel 5002 healthy.
            providers.twitchChatHandler = req -> req.body().contains("\"broadcaster_id\":\"5001\"")
                    ? new ChatResponse(403, "{\"message\":\"Sender is banned in channel\"}") : null;
            var rejectedA = assertInstanceOf(SendResult.Rejected.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Blocked in A"));
            assertEquals("FORBIDDEN", rejectedA.code());
            providers.twitchChatHandler = req -> req.body().contains("\"broadcaster_id\":\"5001\"")
                    ? new ChatResponse(200,
                            "{\"data\":[{\"message_id\":\"\",\"is_sent\":false,\"drop_reason\":{\"code\":\"msg_rejected\",\"message\":\"Channel blocked message\"}}]}")
                    : null;
            var droppedA = assertInstanceOf(SendResult.Rejected.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Dropped in A"));
            assertEquals("msg_rejected", droppedA.code());
            providers.twitchChatHandler = null;
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Still works in B"));

            // User A detaches locally; User B keeps sending and installation grant stays intact.
            var detachA = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignmentA.toString()));
            assertEquals(200, detachA.statusCode(), detachA::body);
            assertTrue(JSON.readTree(detachA.body()).path("chat").isNull());
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "B unaffected by A detach"));

            // Even when ALL consumers detach, the INSTALLATION grant is preserved and Twitch revoke is never called.
            assertEquals(200, userB.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignmentB.toString())).statusCode());
            assertEquals(200, userC.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignmentC.toString())).statusCode());
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND id = ?",
                    Integer.class, grantA));
            assertEquals(0, providers.twitchRevokeRequests().size());
        }
    }

    @Test
    void publicAndUnauthenticatedSessionsCannotAccessAdminControlsOrReauthorizeSharedGrant() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        providers.registerTwitchCode("code-shared-9001", "access-shared-9001", "refresh-shared-9001", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);

        try (var app = startApp(20)) {
            var admin = configureInstallation(app);
            var anon = new Client();
            var userA = signIn(app, "101");
            var userB = signIn(app, "102");

            // Public listener must return 404 for every /admin/api/twitch/shared-chat endpoint.
            assertEquals(404, anon.get(app.publicUri("/admin/api/twitch/shared-chat")).statusCode());
            assertEquals(404, userA.get(app.publicUri("/admin/api/twitch/shared-chat")).statusCode());
            assertEquals(404, userA.postJson(app.publicUri("/admin/api/twitch/shared-chat/provision"), Map.of()).statusCode());
            assertEquals(404, userA.postJson(app.publicUri("/admin/api/twitch/shared-chat/disable"),
                    Map.of("expectedUserId", "9001")).statusCode());
            assertEquals(404, userA.postJson(app.publicUri("/admin/api/twitch/shared-chat/remove"),
                    Map.of("expectedUserId", "9001")).statusCode());

            // Private listener rejects unauthenticated sessions.
            assertEquals(401, anon.get(app.adminUri("/admin/api/twitch/shared-chat")).statusCode());
            assertEquals(403, anon.postJson(app.adminUri("/admin/api/twitch/shared-chat/provision"), Map.of()).statusCode());

            // Provision shared chat and assign User A + User B.
            provisionSharedChat(app, admin, "code-shared-9001");
            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            UUID bindingB = linkAndConfirm(app, userB, "code-streamer-5002");

            // Selecting with wrong expectedUserId or stale streamerBindingId is rejected.
            var wrongExpected = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"),
                    Map.of("expectedUserId", "9999", "expectedStreamerBindingId", bindingA.toString()));
            assertEquals(409, wrongExpected.statusCode());
            assertEquals("shared_changed", JSON.readTree(wrongExpected.body()).path("code").asText());

            var wrongStreamer = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"),
                    Map.of("expectedUserId", "9001", "expectedStreamerBindingId", UUID.randomUUID().toString()));
            assertEquals(409, wrongStreamer.statusCode());
            assertEquals("streamer_changed", JSON.readTree(wrongStreamer.body()).path("code").asText());

            UUID assignmentA = selectSharedChat(app, userA, bindingA, null, "9001");
            UUID assignmentB = selectSharedChat(app, userB, bindingB, null, "9001");

            // Public user cannot invoke chat/reauthorize on an administrator-provided chat assignment.
            var reauthShared = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/reauthorize"), Map.of());
            assertEquals(403, reauthShared.statusCode());
            assertEquals("shared_reauth_forbidden", JSON.readTree(reauthShared.body()).path("code").asText());

            // Cross-account detach attempt cannot affect User B.
            var crossDetach = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/detach"),
                    Map.of("assignmentId", assignmentB.toString()));
            assertEquals(409, crossDetach.statusCode());
            assertEquals(assignmentA.toString(),
                    JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                            .path("chat").path("assignmentId").asText());
            assertEquals(assignmentB.toString(),
                    JSON.readTree(userB.get(app.publicUri("/dashboard/api/twitch")).body())
                            .path("chat").path("assignmentId").asText());
        }
    }

    @Test
    void disableEnableAndAdminReplacementRebindConsumersAndFenceStaleAssignments() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5003", "access-5003", "refresh-5003", 14400,
                TWITCH_CLIENT_ID, "5003", "streamer_three", STREAMER_SCOPES);
        providers.registerTwitchCode("code-shared-9001", "access-shared-9001", "refresh-shared-9001", 14400,
                TWITCH_CLIENT_ID, "9001", "old_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9001-dup", "access-shared-9001-dup", "refresh-shared-9001-dup", 14400,
                TWITCH_CLIENT_ID, "9001", "old_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9002", "access-shared-9002", "refresh-shared-9002", 14400,
                TWITCH_CLIENT_ID, "9002", "new_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9003", "access-shared-9003", "refresh-shared-9003", 14400,
                TWITCH_CLIENT_ID, "9003", "third_bot", CHAT_SCOPES);

        try (var app = startApp(20)) {
            var admin = configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "102");
            var userC = signIn(app, "103");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = accountId(db, "101");
            UUID accountB = accountId(db, "102");

            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            UUID bindingB = linkAndConfirm(app, userB, "code-streamer-5002");
            UUID bindingC = linkAndConfirm(app, userC, "code-streamer-5003");

            provisionSharedChat(app, admin, "code-shared-9001");
            UUID oldAssignmentA = selectSharedChat(app, userA, bindingA, null, "9001");
            UUID oldAssignmentB = selectSharedChat(app, userB, bindingB, null, "9001");

            // Soft disable pauses sending and blocks new selections while retaining the local grant.
            var disabled = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/disable"),
                    Map.of("expectedUserId", "9001"));
            assertEquals(200, disabled.statusCode(), disabled::body);
            assertFalse(JSON.readTree(disabled.body()).path("overview").path("enabled").asBoolean());

            var pausedA = assertInstanceOf(SendResult.Paused.class,
                    sender.sendForBinding(accountA, bindingA, oldAssignmentA, "Blocked while disabled"));
            assertEquals("SHARED_CHAT_DISABLED", pausedA.reason());
            assertTrue(JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("chat").path("disabledByAdministrator").asBoolean());
            var selectDisabled = userC.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"),
                    Map.of("expectedUserId", "9001", "expectedStreamerBindingId", bindingC.toString()));
            assertEquals(409, selectDisabled.statusCode());
            assertEquals("shared_disabled", JSON.readTree(selectDisabled.body()).path("code").asText());

            // Replacing while disabled keeps the shared account disabled until explicitly enabled.
            var replaceSame = completeAdminSharedOAuth(app, admin, "replace", "code-shared-9001-dup");
            assertEquals("REJECTED", replaceSame.path("flow").path("status").asText());
            assertEquals("SAME_IDENTITY", replaceSame.path("flow").path("errorCode").asText());

            chatHook.reset();
            var stagedReplace = completeAdminSharedOAuth(app, admin, "replace", "code-shared-9002");
            assertEquals("STAGED", stagedReplace.path("flow").path("status").asText());
            var confirmedReplace = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                    Map.of("confirmation", stagedReplace.path("flow").path("confirmation").asText()));
            assertEquals(200, confirmedReplace.statusCode(), confirmedReplace::body);
            var replacedOverview = JSON.readTree(confirmedReplace.body()).path("overview");
            assertEquals("9002", replacedOverview.path("userId").asText());
            assertFalse(replacedOverview.path("enabled").asBoolean());

            // Both consumers rebound to 9002 with freshly minted assignment IDs and lifecycle hooks fired.
            UUID newAssignmentA = UUID.fromString(JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("chat").path("assignmentId").asText());
            UUID newAssignmentB = UUID.fromString(JSON.readTree(userB.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("chat").path("assignmentId").asText());
            assertNotEquals(oldAssignmentA, newAssignmentA);
            assertNotEquals(oldAssignmentB, newAssignmentB);
            assertEquals(2, chatHook.cleared.size());
            assertEquals(2, chatHook.assigned.size());

            // Old INSTALLATION grant deleted locally without Twitch revocation.
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND twitch_user_id = '9001'",
                    Integer.class));
            assertEquals(0, providers.twitchRevokeRequests().size());

            // Re-enable and verify stale queued sends tagged with old assignment IDs are fenced as StaleAssignment.
            var enabled = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/enable"),
                    Map.of("expectedUserId", "9002"));
            assertEquals(200, enabled.statusCode(), enabled::body);
            int sendsBeforeStale = providers.twitchChatRequests().size();
            var staleA = assertInstanceOf(SendResult.StaleAssignment.class,
                    sender.sendForBinding(accountA, bindingA, oldAssignmentA, "Stale queued message"));
            assertEquals("CHAT_ASSIGNMENT_CHANGED", staleA.reason());
            assertEquals(sendsBeforeStale, providers.twitchChatRequests().size());

            // Fresh sends use new_bot (9002) to each consumer's channel.
            var sentA = assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountA, bindingA, newAssignmentA, "Hello from new bot A"));
            var sentB = assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, newAssignmentB, "Hello from new bot B"));
            assertEquals("9002", sentA.senderUserId());
            assertEquals("5001", sentA.channelUserId());
            assertEquals("9002", sentB.senderUserId());
            assertEquals("5002", sentB.channelUserId());

            // Replace while enabled keeps enabled=true.
            var stagedThird = completeAdminSharedOAuth(app, admin, "replace", "code-shared-9003");
            var confirmedThird = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                    Map.of("confirmation", stagedThird.path("flow").path("confirmation").asText()));
            assertEquals(200, confirmedThird.statusCode(), confirmedThird::body);
            assertTrue(JSON.readTree(confirmedThird.body()).path("overview").path("enabled").asBoolean());
            assertEquals("9003", JSON.readTree(confirmedThird.body()).path("overview").path("userId").asText());
        }
    }

    @Test
    void revocationPausesAllConsumersDirectReauthRestoresAndRemoveClearsConsumersWithNotice() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        providers.registerTwitchCode("code-shared-9001", "access-shared-v1", "refresh-shared-v1", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-wrong-id", "access-shared-9009", "refresh-shared-9009", 14400,
                TWITCH_CLIENT_ID, "9009", "wrong_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9001-reauth", "access-shared-v2", "refresh-shared-v2", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);

        try (var app = startApp(20)) {
            var admin = configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "102");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = accountId(db, "101");
            UUID accountB = accountId(db, "102");
            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            UUID bindingB = linkAndConfirm(app, userB, "code-streamer-5002");

            provisionSharedChat(app, admin, "code-shared-9001");
            UUID assignmentA = selectSharedChat(app, userA, bindingA, null, "9001");
            UUID assignmentB = selectSharedChat(app, userB, bindingB, null, "9001");

            // Provider revokes the shared token and rejects refresh permanently.
            providers.twitchChatHandler = req -> "Bearer access-shared-v1".equals(req.authorization())
                    ? new ChatResponse(401, "{\"message\":\"Invalid OAuth token\"}") : null;
            providers.updateTwitchValidation("access-shared-v1", TWITCH_CLIENT_ID, "9001", "shared_bot",
                    CHAT_SCOPES, 0, 401);
            providers.registerTwitchRefresh("refresh-shared-v1", "", "", 0,
                    TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES, 400);

            assertInstanceOf(SendResult.ReauthorizationRequired.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Fails on revoked"));
            assertInstanceOf(SendResult.ReauthorizationRequired.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Also paused"));

            // Both consumers and admin see reauthorizationRequired without leaking tokens or internal reason.
            var viewA = userA.get(app.publicUri("/dashboard/api/twitch")).body();
            assertFalse(viewA.contains("access-shared-v1"));
            assertTrue(JSON.readTree(viewA).path("chat").path("reauthorizationRequired").asBoolean());
            assertTrue(JSON.readTree(viewA).path("chat").path("reauthorizationReason").isNull());
            assertTrue(JSON.readTree(userB.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("chat").path("reauthorizationRequired").asBoolean());
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM shared_chat_audit WHERE actor_type = 'SYSTEM' AND action = 'GRANT_INVALIDATED'",
                    Integer.class));

            // Admin cannot re-enable a disabled unhealthy grant before reauthorizing.
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/disable"),
                    Map.of("expectedUserId", "9001")).statusCode());
            var enableUnhealthy = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/enable"),
                    Map.of("expectedUserId", "9001"));
            assertEquals(409, enableUnhealthy.statusCode());
            assertEquals("reauthorization_required", JSON.readTree(enableUnhealthy.body()).path("code").asText());

            // Mismatched reauthorize ID rejected; same-ID reauthorize commits directly on callback and keeps disabled=true.
            var wrongReauth = completeAdminSharedOAuth(app, admin, "reauthorize", "code-shared-wrong-id");
            assertEquals("REJECTED", wrongReauth.path("flow").path("status").asText());
            assertEquals("MISMATCHED_REAUTH", wrongReauth.path("flow").path("errorCode").asText());

            var okReauth = completeAdminSharedOAuth(app, admin, "reauthorize", "code-shared-9001-reauth");
            assertEquals("SUCCEEDED", okReauth.path("flow").path("status").asText());
            assertFalse(okReauth.path("overview").path("reauthorizationRequired").asBoolean());
            assertFalse(okReauth.path("overview").path("enabled").asBoolean());

            assertEquals(200, admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/enable"),
                    Map.of("expectedUserId", "9001")).statusCode());
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Restored A"));
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Restored B"));

            // Admin local Remove clears all SHARED consumers, deletes the local grant without Twitch revoke,
            // and surfaces the ADMIN_SHARED_REMOVED notice in the public dashboard.
            chatHook.reset();
            var removed = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/remove"),
                    Map.of("expectedUserId", "9001"));
            assertEquals(200, removed.statusCode(), removed::body);
            assertFalse(JSON.readTree(removed.body()).path("overview").path("configured").asBoolean());
            assertEquals(2, chatHook.cleared.size());
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION'", Integer.class));
            assertEquals(0, providers.twitchRevokeRequests().size());
            assertEquals(2, db.queryForObject(
                    "SELECT affected_consumers FROM shared_chat_audit WHERE action = 'REMOVE' ORDER BY id DESC LIMIT 1",
                    Integer.class));

            var afterRemoveA = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            var afterRemoveB = JSON.readTree(userB.get(app.publicUri("/dashboard/api/twitch")).body());
            assertTrue(afterRemoveA.path("chat").isNull());
            assertTrue(afterRemoveB.path("chat").isNull());
            assertEquals("ADMIN_SHARED_REMOVED", afterRemoveA.path("chatNotice").path("reason").asText());
            assertEquals("ADMIN_SHARED_REMOVED", afterRemoveB.path("chatNotice").path("reason").asText());

            assertInstanceOf(SendResult.StaleAssignment.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "After remove"));
        }
    }

    @Test
    void concurrentRefreshRotatesOnceAndAccountWideRateLimitRecovers() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-streamer-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", STREAMER_SCOPES);
        // Short expiresIn (60s) places token inside TwitchGrants' 15-minute refresh buffer immediately.
        providers.registerTwitchCode("code-shared-9001", "access-shared-expiring", "refresh-shared-r1", 60,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);
        providers.registerTwitchRefresh("refresh-shared-r1", "access-shared-rotated", "refresh-shared-r2", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES, 200);
        var refreshCount = new AtomicInteger();
        providers.onTwitchRefresh = refreshCount::incrementAndGet;

        try (var app = startApp(2)) {
            var admin = configureInstallation(app);
            var userA = signIn(app, "101");
            var userB = signIn(app, "102");
            var db = app.context.getBean(JdbcTemplate.class);
            var sender = app.context.getBean(TwitchChatSender.class);

            UUID accountA = accountId(db, "101");
            UUID accountB = accountId(db, "102");
            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            UUID bindingB = linkAndConfirm(app, userB, "code-streamer-5002");

            provisionSharedChat(app, admin, "code-shared-9001");
            UUID assignmentA = selectSharedChat(app, userA, bindingA, null, "9001");
            UUID assignmentB = selectSharedChat(app, userB, bindingB, null, "9001");

            // Concurrent sends from two accounts trigger exactly one single-flight refresh and rotate once.
            var startLatch = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                List<Callable<SendResult>> tasks = List.of(
                        () -> {
                            startLatch.await();
                            return sender.sendForBinding(accountA, bindingA, assignmentA, "Concurrent A");
                        },
                        () -> {
                            startLatch.await();
                            return sender.sendForBinding(accountB, bindingB, assignmentB, "Concurrent B");
                        }
                );
                var futures = new ArrayList<java.util.concurrent.Future<SendResult>>();
                for (var task : tasks) {
                    futures.add(pool.submit(task));
                }
                startLatch.countDown();
                for (var future : futures) {
                    assertInstanceOf(SendResult.Sent.class, future.get());
                }
            }

            assertEquals(1, refreshCount.get());
            assertEquals("refresh-shared-r2", db.queryForObject(
                    "SELECT refresh_token FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND twitch_user_id = '9001'",
                    String.class));

            // Account-wide 2 messages / 30s budget is exhausted across A + B.
            assertInstanceOf(SendResult.RateLimited.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Over account-wide limit"));

            // Advance past sliding window -> recovery works; then verify 429 cooldown and recovery.
            clock.advance(Duration.ofSeconds(31));
            providers.twitchChatHandler = req -> req.body().contains("\"broadcaster_id\":\"5001\"")
                    ? new ChatResponse(429, "{\"message\":\"Too many requests\"}", Map.of("Retry-After", "45"))
                    : null;
            var cooled = assertInstanceOf(SendResult.RateLimited.class,
                    sender.sendForBinding(accountA, bindingA, assignmentA, "Hits 429"));
            assertEquals(Duration.ofSeconds(45), cooled.retryAfter());
            providers.twitchChatHandler = null;

            // Cooldown applies account-wide to User B too.
            assertInstanceOf(SendResult.RateLimited.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Blocked by shared 429 cooldown"));

            clock.advance(Duration.ofSeconds(46));
            assertInstanceOf(SendResult.Sent.class,
                    sender.sendForBinding(accountB, bindingB, assignmentB, "Recovered after 429"));
        }
    }

    @Test
    void oauthBridgeInvalidationScheduledDisabledValidationPendingProofClearAndConcurrentProvision() throws Exception {
        providers.registerTwitchCode("code-streamer-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", STREAMER_SCOPES);
        providers.registerTwitchCode("code-private-6001", "access-6001", "refresh-6001", 14400,
                TWITCH_CLIENT_ID, "6001", "private_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9001", "access-shared-9001", "refresh-shared-9001", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9001-b", "access-shared-9001-b", "refresh-shared-9001-b", 14400,
                TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES);
        providers.registerTwitchCode("code-shared-9002", "access-shared-9002", "refresh-shared-9002", 14400,
                TWITCH_CLIENT_ID, "9002", "shared_bot_two", CHAT_SCOPES);

        try (var app = startApp(20)) {
            var admin1 = configureInstallation(app);
            var admin2 = signInAdmin(app);
            var userA = signIn(app, "101");
            var grants = app.context.getBean(TwitchGrants.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // 1. Admin OAuth flow expires after 5 minutes.
            var expiring = completeAdminSharedOAuth(app, admin1, "provision", "code-shared-9001");
            assertEquals("STAGED", expiring.path("flow").path("status").asText());
            String expiredToken = expiring.path("flow").path("confirmation").asText();
            clock.advance(Duration.ofMinutes(6));
            assertEquals("EXPIRED", JSON.readTree(admin1.get(app.adminUri("/admin/api/twitch/shared-chat")).body())
                    .path("flow").path("status").asText());
            assertEquals(410, admin1.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                    Map.of("confirmation", expiredToken)).statusCode());

            // 2. Truly concurrent PROVISION confirmations for the SAME Twitch user ID yield one 200 and one 409 (never 500).
            var staged1 = completeAdminSharedOAuth(app, admin1, "provision", "code-shared-9001");
            var staged2 = completeAdminSharedOAuth(app, admin2, "provision", "code-shared-9001-b");
            assertEquals("STAGED", staged1.path("flow").path("status").asText());
            assertEquals("STAGED", staged2.path("flow").path("status").asText());
            String conf1 = staged1.path("flow").path("confirmation").asText();
            String conf2 = staged2.path("flow").path("confirmation").asText();
            var startLatch = new CountDownLatch(1);
            List<HttpResponse<String>> confirmResponses;
            try (var pool = Executors.newFixedThreadPool(2)) {
                var f1 = pool.submit(() -> {
                    startLatch.await();
                    return admin1.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                            Map.of("confirmation", conf1));
                });
                var f2 = pool.submit(() -> {
                    startLatch.await();
                    return admin2.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                            Map.of("confirmation", conf2));
                });
                startLatch.countDown();
                confirmResponses = List.of(f1.get(), f2.get());
            }
            assertEquals(1, confirmResponses.stream().filter(r -> r.statusCode() == 200).count(),
                    () -> confirmResponses.stream().map(r -> r.statusCode() + ":" + r.body()).toList().toString());
            var conflict = confirmResponses.stream().filter(r -> r.statusCode() != 200).findFirst().orElseThrow();
            assertEquals(409, conflict.statusCode(), conflict::body);
            assertEquals("already_configured", JSON.readTree(conflict.body()).path("code").asText());
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_grant WHERE owner_type = 'INSTALLATION'", Integer.class));

            // 3. Selecting SHARED clears any stale pending public chat OAuth confirmation proof.
            UUID bindingA = linkAndConfirm(app, userA, "code-streamer-5001");
            var privateStart = userA.postForm(app.publicUri("/dashboard/api/twitch/chat/private"), Map.of());
            assertEquals(200, privateStart.statusCode(), privateStart::body);
            String privateAuth = JSON.readTree(privateStart.body()).path("authorizeUrl").asText();
            assertTrue(location(userA.get(app.publicUri(twitchCallback(privateAuth, "code-private-6001"))))
                    .contains("twitch=confirm"));
            assertTrue(JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("hasPendingConfirmation").asBoolean());

            selectSharedChat(app, userA, bindingA, null, "9001");
            assertFalse(JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("hasPendingConfirmation").asBoolean());
            assertEquals(410, userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).statusCode());

            // 4. Scheduled validation continues checking a disabled shared chat grant and audits SYSTEM invalidation.
            assertEquals(200, admin1.postJson(app.adminUri("/admin/api/twitch/shared-chat/disable"),
                    Map.of("expectedUserId", "9001")).statusCode());
            String activeAccess = db.queryForObject(
                    "SELECT access_token FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND twitch_user_id = '9001'",
                    String.class);
            String activeRefresh = db.queryForObject(
                    "SELECT refresh_token FROM twitch_grant WHERE owner_type = 'INSTALLATION' AND twitch_user_id = '9001'",
                    String.class);
            providers.updateTwitchValidation(activeAccess, TWITCH_CLIENT_ID, "9001", "shared_bot",
                    CHAT_SCOPES, 0, 401);
            providers.registerTwitchRefresh(activeRefresh, "", "", 0,
                    TWITCH_CLIENT_ID, "9001", "shared_bot", CHAT_SCOPES, 400);
            grants.validateActiveGrants();

            var adminAfterVal = JSON.readTree(admin1.get(app.adminUri("/admin/api/twitch/shared-chat")).body());
            assertTrue(adminAfterVal.path("overview").path("reauthorizationRequired").asBoolean());
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM shared_chat_audit WHERE actor_type = 'SYSTEM' AND action = 'GRANT_INVALIDATED'",
                    Integer.class));

            // 5. GET status restores an unconsumed launchUrl and hides it once consumed; settings rotation invalidates flow.
            var pendingReplace = admin1.postJson(app.adminUri("/admin/api/twitch/shared-chat/replace"), Map.of());
            assertEquals(200, pendingReplace.statusCode(), pendingReplace::body);
            String launchUrl = JSON.readTree(pendingReplace.body()).path("launchUrl").asText();
            assertEquals(launchUrl, JSON.readTree(admin1.get(app.adminUri("/admin/api/twitch/shared-chat")).body())
                    .path("launchUrl").asText());
            var launchedBrowser = new Client();
            String authorizeRedirect = location(launchedBrowser.get(URI.create(launchUrl)));
            assertTrue(JSON.readTree(admin1.get(app.adminUri("/admin/api/twitch/shared-chat")).body())
                    .path("launchUrl").isNull());

            // Rotating Twitch settings before callback expires the in-flight attempt even if Twitch rejects the code.
            assertEquals(200, admin1.postJson(app.adminUri("/admin/api/configuration/twitch"), Map.of(
                    "enabled", true,
                    "clientId", TWITCH_CLIENT_ID,
                    "clientSecret", Map.of("action", "REPLACE", "value", "rotated-twitch-secret"))).statusCode());
            assertEquals(410, launchedBrowser.get(app.publicUri(twitchCallback(authorizeRedirect, "invalid-code"))).statusCode());
            assertEquals("EXPIRED", JSON.readTree(admin1.get(app.adminUri("/admin/api/twitch/shared-chat")).body())
                    .path("flow").path("status").asText());

            // 6. Admin logout invalidates a pending admin shared-chat flow.
            var beforeLogout = admin2.postJson(app.adminUri("/admin/api/twitch/shared-chat/replace"), Map.of());
            assertEquals(200, beforeLogout.statusCode(), beforeLogout::body);
            String logoutLaunch = JSON.readTree(beforeLogout.body()).path("launchUrl").asText();
            assertEquals(204, admin2.postForm(app.adminUri("/admin/api/logout"), Map.of()).statusCode());
            assertEquals(410, new Client().get(URI.create(logoutLaunch)).statusCode());
        }
    }

    private Client signInAdmin(RunningApp app) throws Exception {
        var admin = new Client();
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
        assertEquals(204, admin.postForm(app.adminUri("/admin/api/login"),
                Map.of("username", "admin", "password", PASSWORD)).statusCode());
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
        return admin;
    }

    private void provisionSharedChat(RunningApp app, Client admin, String code) throws Exception {
        var staged = completeAdminSharedOAuth(app, admin, "provision", code);
        assertEquals("STAGED", staged.path("flow").path("status").asText(), staged::toString);
        var confirmed = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/confirm"),
                Map.of("confirmation", staged.path("flow").path("confirmation").asText()));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
    }

    private JsonNode completeAdminSharedOAuth(RunningApp app, Client admin, String action, String code) throws Exception {
        var started = admin.postJson(app.adminUri("/admin/api/twitch/shared-chat/" + action), Map.of());
        assertEquals(200, started.statusCode(), started::body);
        String launchUrl = JSON.readTree(started.body()).path("launchUrl").asText();

        var browser = new Client();
        var authorizeRedirect = location(browser.get(URI.create(launchUrl)));
        assertTrue(parameter(authorizeRedirect, "scope").contains("user:write:chat"));
        var callback = browser.get(app.publicUri(twitchCallback(authorizeRedirect, code)));
        assertEquals(200, callback.statusCode(), callback::body);
        assertFalse(callback.body().contains(String.valueOf(app.adminPort())));

        var status = admin.get(app.adminUri("/admin/api/twitch/shared-chat"));
        assertEquals(200, status.statusCode(), status::body);
        return JSON.readTree(status.body());
    }

    private UUID selectSharedChat(RunningApp app, Client user, UUID streamerBindingId,
                                  UUID previousAssignmentId, String expectedUserId) throws Exception {
        var params = new java.util.LinkedHashMap<String, String>();
        params.put("expectedUserId", expectedUserId);
        params.put("expectedStreamerBindingId", streamerBindingId.toString());
        if (previousAssignmentId != null) {
            params.put("expectedPreviousAssignmentId", previousAssignmentId.toString());
        }
        var res = user.postForm(app.publicUri("/dashboard/api/twitch/chat/shared"), params);
        assertEquals(200, res.statusCode(), res::body);
        return UUID.fromString(JSON.readTree(res.body()).path("chat").path("assignmentId").asText());
    }

    private UUID linkAndConfirm(RunningApp app, Client user, String code) throws Exception {
        var res = user.postForm(app.publicUri("/dashboard/api/twitch/link"), Map.of());
        assertEquals(200, res.statusCode(), res::body);
        String auth = JSON.readTree(res.body()).path("authorizeUrl").asText();
        var cb = user.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"));
        String token = JSON.readTree(user.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                .path("confirmation").asText();
        var confirmed = user.postForm(app.publicUri("/dashboard/api/twitch/confirm"), Map.of("confirmation", token));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
        return UUID.fromString(JSON.readTree(confirmed.body()).path("current").path("bindingId").asText());
    }

    private UUID accountId(JdbcTemplate db, String discordId) {
        return db.queryForObject("SELECT id FROM dashboard_account WHERE discord_id = ?", UUID.class, discordId);
    }

    private Client configureInstallation(RunningApp app) throws Exception {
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
        return admin;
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
        private volatile Instant current = Instant.parse("2026-12-20T12:00:00Z");

        void reset() {
            current = Instant.parse("2026-12-20T12:00:00Z");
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
