package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.twitch.StreamerBinding;
import com.github.lucasskywalker64.twitch.StreamerLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerLinks;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrantConsumer;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.events.session.SessionState;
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
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class TwitchPrimaryLinkingHttpTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String TWITCH_CLIENT_ID = "twitch-client";
    private static final String TWITCH_CLIENT_SECRET = "twitch-secret";
    private static final List<String> ALL_SCOPES = TwitchCapability.primaryStreamerScopes();

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;
    private final TestClock clock = new TestClock();
    private final RecordingLifecycleHook lifecycleHook = new RecordingLifecycleHook();
    private final Set<UUID> preservedGrants = ConcurrentHashMap.newKeySet();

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
        lifecycleHook.reset();
        preservedGrants.clear();
        clock.reset();
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void linksReauthorizesSurvivesRestartAndRejectsInvalidCallbacks() throws Exception {
        providers.registerTwitchCode("code-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchCode("code-missing-scope", "access-partial", "refresh-partial", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", List.of("channel:read:redemptions"));
        providers.registerTwitchCode("code-wrong-client", "access-wrong-app", "refresh-wrong-app", 14400,
                "other-twitch-app", "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchCode("code-reauth-5001", "access-5001-v2", "refresh-5001-v2", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one_renamed", ALL_SCOPES);
        providers.registerTwitchCode("code-wrong-reauth", "access-5009", "refresh-5009", 14400,
                TWITCH_CLIENT_ID, "5009", "other_streamer", ALL_SCOPES);

        UUID originalBindingId;
        try (var app = startApp()) {
            configureInstallation(app, true);
            var userA = signIn(app, "101");

            // Verify dashboard CSP keeps form-action tight (Twitch starts via fetch + location.assign).
            var dashboardPage = userA.get(app.publicUri("/dashboard/"));
            String csp = dashboardPage.headers().firstValue("Content-Security-Policy").orElse("");
            assertTrue(csp.contains("form-action 'self' https://discord.com"), () -> "Unexpected CSP: " + csp);

            // Missing scopes rejected before staging.
            String authPartial = startTwitchFlow(app, userA, "link");
            assertEquals("true", parameter(authPartial, "force_verify"));
            var partialCb = userA.get(app.publicUri(twitchCallback(authPartial, "code-missing-scope")));
            assertTrue(location(partialCb).contains("twitch=missing_scopes"));
            assertEquals(410, userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).statusCode());

            // Mismatched client_id rejected before staging.
            String authWrongApp = startTwitchFlow(app, userA, "link");
            var wrongAppCb = userA.get(app.publicUri(twitchCallback(authWrongApp, "code-wrong-client")));
            assertTrue(location(wrongAppCb).contains("twitch=rejected"));

            // Valid first link stages in memory, does not commit until confirmed, exposes no tokens.
            String authLink = startTwitchFlow(app, userA, "link");
            var linkCb = userA.get(app.publicUri(twitchCallback(authLink, "code-5001")));
            assertTrue(location(linkCb).contains("twitch=confirm"));
            // Replaying state fails.
            var replayCb = userA.get(app.publicUri(twitchCallback(authLink, "code-5001")));
            assertTrue(location(replayCb).contains("twitch=expired"));

            var beforeConfirm = userA.get(app.publicUri("/dashboard/api/twitch"));
            assertEquals(200, beforeConfirm.statusCode());
            assertTrue(JSON.readTree(beforeConfirm.body()).path("current").isNull());

            var staged = userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
            assertEquals(200, staged.statusCode());
            assertFalse(staged.body().contains("access-5001"));
            assertFalse(staged.body().contains("refresh-5001"));
            var stagedJson = JSON.readTree(staged.body());
            assertEquals("LINK", stagedJson.path("purpose").asText());
            assertEquals("5001", stagedJson.path("proposed").path("userId").asText());
            String confirmToken = stagedJson.path("confirmation").asText();

            var confirmed = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", confirmToken));
            assertEquals(200, confirmed.statusCode(), confirmed::body);
            assertFalse(confirmed.body().contains("access-5001"));
            assertFalse(confirmed.body().contains("refresh-5001"));
            var overview = JSON.readTree(confirmed.body());
            assertEquals("5001", overview.path("current").path("userId").asText());
            assertEquals("ACTIVE", overview.path("current").path("state").asText());
            assertFalse(overview.path("current").path("reauthorizationRequired").asBoolean());
            originalBindingId = UUID.fromString(overview.path("current").path("bindingId").asText());

            // Confirm replay returns 410 Gone.
            assertEquals(410, userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", confirmToken)).statusCode());

            // Mismatched reauthorization rejected; prior link stays intact.
            String authBadReauth = startTwitchFlow(app, userA, "reauthorize");
            var badReauthCb = userA.get(app.publicUri(twitchCallback(authBadReauth, "code-wrong-reauth")));
            assertTrue(location(badReauthCb).contains("twitch=mismatched_reauth"));

            // Valid same-ID reauthorization commits directly on callback, updates login/tokens, keeps bindingId.
            String authReauth = startTwitchFlow(app, userA, "reauthorize");
            var reauthCb = userA.get(app.publicUri(twitchCallback(authReauth, "code-reauth-5001")));
            assertTrue(location(reauthCb).contains("twitch=reauthorized"));
            assertEquals(410, userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).statusCode());
            var reauthedJson = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertEquals(originalBindingId.toString(), reauthedJson.path("current").path("bindingId").asText());
            assertEquals("streamer_one_renamed", reauthedJson.path("current").path("login").asText());
            assertTrue(lifecycleHook.deactivated.isEmpty());
        }

        // Restart application and verify primary Twitch link & admin overview persist.
        try (var restarted = startApp()) {
            var userA = signIn(restarted, "101");
            var overview = JSON.readTree(userA.get(restarted.publicUri("/dashboard/api/twitch")).body());
            assertEquals("5001", overview.path("current").path("userId").asText());
            assertEquals("streamer_one_renamed", overview.path("current").path("login").asText());
            assertEquals(originalBindingId.toString(), overview.path("current").path("bindingId").asText());

            var admin = loginAdmin(restarted);
            var accounts = JSON.readTree(admin.get(restarted.adminUri("/admin/api/accounts")).body());
            assertEquals("5001", accounts.path("accounts").get(0).path("primaryTwitchId").asText());
        }
    }

    @Test
    void preventsTwoAccountsRacingForOnePrimaryIdentity() throws Exception {
        providers.registerTwitchCode("code-race-a", "access-race-a", "refresh-race-a", 14400,
                TWITCH_CLIENT_ID, "5001", "shared_target", ALL_SCOPES);
        providers.registerTwitchCode("code-race-b", "access-race-b", "refresh-race-b", 14400,
                TWITCH_CLIENT_ID, "5001", "shared_target", ALL_SCOPES);

        try (var app = startApp()) {
            configureInstallation(app, true);
            var userA = signIn(app, "101");
            var userB = signIn(app, "202");

            // Both stage before either confirms.
            String authA = startTwitchFlow(app, userA, "link");
            String authB = startTwitchFlow(app, userB, "link");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(authA, "code-race-a")))).contains("twitch=confirm"));
            assertTrue(location(userB.get(app.publicUri(twitchCallback(authB, "code-race-b")))).contains("twitch=confirm"));

            String confirmA = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            String confirmB = JSON.readTree(userB.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();

            // Release both confirmations concurrently and verify exactly one wins (200) and one conflicts (409).
            var pool = Executors.newFixedThreadPool(2);
            HttpResponse<String> responseA;
            HttpResponse<String> responseB;
            try {
                var ready = new CountDownLatch(2);
                var go = new CountDownLatch(1);
                var futureA = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                            Map.of("confirmation", confirmA));
                });
                var futureB = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return userB.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                            Map.of("confirmation", confirmB));
                });
                ready.await();
                go.countDown();
                responseA = futureA.get();
                responseB = futureB.get();
            } finally {
                pool.shutdownNow();
            }

            List<Integer> statuses = List.of(responseA.statusCode(), responseB.statusCode()).stream().sorted().toList();
            assertEquals(List.of(200, 409), statuses);
            var loser = responseA.statusCode() == 409 ? responseA : responseB;
            assertEquals("occupied", JSON.readTree(loser.body()).path("code").asText());
            var winnerUser = responseA.statusCode() == 200 ? userA : userB;
            var loserUser = responseA.statusCode() == 200 ? userB : userA;
            assertEquals("5001", JSON.readTree(winnerUser.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("current").path("userId").asText());
            assertTrue(JSON.readTree(loserUser.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("current").isNull());
        }
    }

    @Test
    void replacesInOrderPreservesSharedGrantIgnoresStaleBindingAndHandlesTeardownFailure() throws Exception {
        providers.registerTwitchCode("code-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchCode("code-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", ALL_SCOPES);
        providers.registerTwitchCode("code-5003", "access-5003", "refresh-5003", 14400,
                TWITCH_CLIENT_ID, "5003", "streamer_three", ALL_SCOPES);

        try (var app = startApp()) {
            configureInstallation(app, true);
            var userA = signIn(app, "101");
            var userB = signIn(app, "202");
            var links = app.context.getBean(StreamerLinks.class);
            var db = app.context.getBean(JdbcTemplate.class);

            UUID binding1 = linkAndConfirm(app, userA, "link", "code-5001");
            UUID grant1 = db.queryForObject("SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, binding1);
            assertNotNull(grant1);
            // Simulate a chat role still referencing grant1.
            preservedGrants.add(grant1);

            // Replacing with same ID is rejected.
            String sameAuth = startTwitchFlow(app, userA, "replace");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(sameAuth, "code-5001"))))
                    .contains("twitch=same_identity"));

            // Valid replacement: deactivate(5001) runs strictly before activate(5002).
            lifecycleHook.events.clear();
            UUID binding2 = linkAndConfirm(app, userA, "replace", "code-5002");
            assertNotEquals(binding1, binding2);
            assertEquals(List.of("deactivate:5001", "activate:5002"), lifecycleHook.events);
            assertFalse(links.isCurrentBinding(binding1));
            assertTrue(links.isCurrentBinding(binding2));

            // Grant1 preserved because chat role still uses it; zero Twitch /oauth2/revoke calls.
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, grant1));
            assertTrue(providers.twitchRevokeRequests().isEmpty());
            // Historical identity and audit retain original streamer ID 5001.
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM twitch_identity WHERE twitch_user_id = '5001'", Integer.class));
            assertEquals(1, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_audit WHERE previous_twitch_user_id = '5001' AND twitch_user_id = '5002' AND action = 'REPLACE'",
                    Integer.class));
            // Discord session remains intact after Twitch replacement.
            assertEquals(200, userA.get(app.publicUri("/dashboard/api/account")).statusCode());

            // Failed teardown holds old in DEACTIVATING and reserves new in PENDING_ACTIVATION.
            lifecycleHook.failDeactivate.set(true);
            String auth3 = startTwitchFlow(app, userA, "replace");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(auth3, "code-5003")))).contains("twitch=confirm"));
            String confirm3 = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            var replacing = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", confirm3));
            assertEquals(200, replacing.statusCode());
            var mid = JSON.readTree(replacing.body());
            assertEquals("DEACTIVATING", mid.path("current").path("state").asText());
            assertEquals("TEARDOWN_FAILED", mid.path("current").path("problem").asText());
            assertEquals("PENDING_ACTIVATION", mid.path("pending").path("state").asText());
            assertEquals("5003", mid.path("pending").path("userId").asText());
            // Stale binding2 is immediately ignored while deactivating.
            assertFalse(links.isCurrentBinding(binding2));

            // User B cannot claim reserved 5003 while teardown is retrying.
            String authB3 = startTwitchFlow(app, userB, "link");
            assertTrue(location(userB.get(app.publicUri(twitchCallback(authB3, "code-5003")))).contains("twitch=occupied"));

            // Teardown recovers -> retry completes replacement to 5003 and removes unreferenced grant2.
            lifecycleHook.failDeactivate.set(false);
            var retried = userA.postForm(app.publicUri("/dashboard/api/twitch/retry"), Map.of());
            assertEquals(200, retried.statusCode());
            var done = JSON.readTree(retried.body());
            assertEquals("5003", done.path("current").path("userId").asText());
            assertEquals("ACTIVE", done.path("current").path("state").asText());
            assertTrue(done.path("pending").isNull());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE twitch_user_id = '5002'", Integer.class));

            // Abandoning a pending replacement releases the reservation and deletes its unreferenced staged grant while teardown finishes.
            providers.registerTwitchCode("code-5004", "access-5004", "refresh-5004", 14400,
                    TWITCH_CLIENT_ID, "5004", "streamer_four", ALL_SCOPES);
            lifecycleHook.failDeactivate.set(true);
            String auth4 = startTwitchFlow(app, userA, "replace");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(auth4, "code-5004")))).contains("twitch=confirm"));
            String confirm4 = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            var replaceConfirmResp = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", confirm4));
            assertEquals(200, replaceConfirmResp.statusCode());
            String pending4Id = JSON.readTree(replaceConfirmResp.body()).path("pending").path("bindingId").asText();
            // Stale bindingId on abandon returns 409 link_changed and keeps the pending reservation intact.
            var staleAbandon = userA.postForm(app.publicUri("/dashboard/api/twitch/abandon"),
                    Map.of("bindingId", UUID.randomUUID().toString()));
            assertEquals(409, staleAbandon.statusCode());
            assertEquals("link_changed", JSON.readTree(staleAbandon.body()).path("code").asText());
            assertEquals(pending4Id, JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("pending").path("bindingId").asText());
            var abandoned = userA.postForm(app.publicUri("/dashboard/api/twitch/abandon"),
                    Map.of("bindingId", pending4Id));
            assertEquals(200, abandoned.statusCode());
            var afterAbandon = JSON.readTree(abandoned.body());
            assertTrue(afterAbandon.path("pending").isNull());
            assertEquals("DEACTIVATING", afterAbandon.path("current").path("state").asText());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE twitch_user_id = '5004'", Integer.class));
            lifecycleHook.failDeactivate.set(false);
            var finishedDetach = userA.postForm(app.publicUri("/dashboard/api/twitch/retry"), Map.of());
            assertEquals(200, finishedDetach.statusCode());
            assertTrue(JSON.readTree(finishedDetach.body()).path("current").isNull());

            // Abandoning an ACTIVATING link routes through DEACTIVATING and runs hook.deactivate to clean up partial hooks.
            providers.registerTwitchCode("code-5005", "access-5005", "refresh-5005", 14400,
                    TWITCH_CLIENT_ID, "5005", "streamer_five", ALL_SCOPES);
            lifecycleHook.failActivate.set(true);
            String auth5 = startTwitchFlow(app, userA, "link");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(auth5, "code-5005")))).contains("twitch=confirm"));
            String confirm5 = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            var activatingResp = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", confirm5));
            assertEquals(200, activatingResp.statusCode());
            var activatingJson = JSON.readTree(activatingResp.body());
            assertEquals("ACTIVATING", activatingJson.path("pending").path("state").asText());
            String pending5Id = activatingJson.path("pending").path("bindingId").asText();
            lifecycleHook.events.clear();
            var abandonedActivating = userA.postForm(app.publicUri("/dashboard/api/twitch/abandon"),
                    Map.of("bindingId", pending5Id));
            assertEquals(200, abandonedActivating.statusCode());
            assertTrue(JSON.readTree(abandonedActivating.body()).path("current").isNull());
            assertTrue(JSON.readTree(abandonedActivating.body()).path("pending").isNull());
            assertEquals(List.of("deactivate:5005"), lifecycleHook.events);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE twitch_user_id = '5005'", Integer.class));
            lifecycleHook.failActivate.set(false);

            // Stale replacement confirmation from another session is rejected when the active binding changed.
            providers.registerTwitchCode("code-5006", "access-5006", "refresh-5006", 14400,
                    TWITCH_CLIENT_ID, "5006", "streamer_six", ALL_SCOPES);
            providers.registerTwitchCode("code-5007", "access-5007", "refresh-5007", 14400,
                    TWITCH_CLIENT_ID, "5007", "streamer_seven", ALL_SCOPES);
            providers.registerTwitchCode("code-5008", "access-5008", "refresh-5008", 14400,
                    TWITCH_CLIENT_ID, "5008", "streamer_eight", ALL_SCOPES);
            UUID bindingSix = linkAndConfirm(app, userA, "link", "code-5006");
            var userASecondSession = signIn(app, "101");
            String staleReplaceAuth = startTwitchFlow(app, userA, "replace");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(staleReplaceAuth, "code-5007")))).contains("twitch=confirm"));
            String staleReplaceConfirm = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();

            // Second session completes 5006 -> 5008 first.
            UUID bindingEight = linkAndConfirm(app, userASecondSession, "replace", "code-5008");
            assertNotEquals(bindingSix, bindingEight);

            // First session's stale replacement and stale detach targeting bindingSix must both return 409 without touching 5008.
            var staleConfirmResp = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", staleReplaceConfirm));
            assertEquals(409, staleConfirmResp.statusCode());
            assertEquals("link_changed", JSON.readTree(staleConfirmResp.body()).path("code").asText());
            var staleDetachResp = userA.postForm(app.publicUri("/dashboard/api/twitch/detach"),
                    Map.of("bindingId", bindingSix.toString()));
            assertEquals(409, staleDetachResp.statusCode());
            assertEquals("link_changed", JSON.readTree(staleDetachResp.body()).path("code").asText());
            assertEquals("5008", JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("current").path("userId").asText());

            // Savepoint test: an external FK referencing twitch_grant preserves the grant without aborting the detach transaction.
            UUID grantEight = db.queryForObject("SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, bindingEight);
            db.execute("CREATE TABLE test_external_grant_ref (grant_id UUID NOT NULL REFERENCES twitch_grant(id))");
            try {
                db.update("INSERT INTO test_external_grant_ref (grant_id) VALUES (?)", grantEight);
                var detachedWithFk = userASecondSession.postForm(app.publicUri("/dashboard/api/twitch/detach"),
                        Map.of("bindingId", bindingEight.toString()));
                assertEquals(200, detachedWithFk.statusCode(), detachedWithFk::body);
                assertTrue(JSON.readTree(detachedWithFk.body()).path("current").isNull());
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE id = ?", Integer.class, grantEight));
                assertEquals(1, db.queryForObject(
                        "SELECT COUNT(*) FROM twitch_audit WHERE binding_id = ? AND action = 'DEACTIVATE' AND outcome = 'COMPLETE'",
                        Integer.class, bindingEight));
            } finally {
                db.execute("DROP TABLE test_external_grant_ref");
            }
        }
    }

    @Test
    void enforcesGuildOwnershipOnPairingChangesWhileAllowingFormerOwnerReauthAndDetach() throws Exception {
        providers.registerTwitchCode("code-5001", "access-5001", "refresh-5001", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchCode("code-5001-reauth", "access-5001-b", "refresh-5001-b", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchCode("code-5002", "access-5002", "refresh-5002", 14400,
                TWITCH_CLIENT_ID, "5002", "streamer_two", ALL_SCOPES);

        try (var app = startApp()) {
            configureInstallation(app, true);
            var userA = signIn(app, "101");
            var db = app.context.getBean(JdbcTemplate.class);
            UUID accountId = UUID.fromString(
                    JSON.readTree(userA.get(app.publicUri("/dashboard/api/account")).body()).path("id").asText());
            db.update("INSERT INTO guild_claim (guild_id, account_id, state, application_id) VALUES ('111', ?, 'ACTIVE', 'test-client')",
                    accountId);

            // Owner A can link primary Twitch while owning guild 111.
            UUID bindingId = linkAndConfirm(app, userA, "link", "code-5001");

            // Ownership transfers to 202 on Discord.
            providers.guildOwners.put("111", "202");

            // Existing pairing remains ACTIVE.
            var afterTransfer = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body());
            assertEquals("5001", afterTransfer.path("current").path("userId").asText());
            assertEquals("ACTIVE", afterTransfer.path("current").path("state").asText());

            // Replacing to another streamer is blocked because userA no longer owns guild 111.
            var blockedReplace = userA.postForm(app.publicUri("/dashboard/api/twitch/replace"), Map.of());
            assertEquals(403, blockedReplace.statusCode());
            assertEquals("not_owner", JSON.readTree(blockedReplace.body()).path("code").asText());

            // Same-ID reauthorization is still allowed and commits directly on callback.
            String reauthAuth = startTwitchFlow(app, userA, "reauthorize");
            var reauthCb = userA.get(app.publicUri(twitchCallback(reauthAuth, "code-5001-reauth")));
            assertTrue(location(reauthCb).contains("twitch=reauthorized"));

            // Local detach is still allowed after losing guild ownership and deletes unused local grant without Twitch revoke.
            var detached = userA.postForm(app.publicUri("/dashboard/api/twitch/detach"),
                    Map.of("bindingId", bindingId.toString()));
            assertEquals(200, detached.statusCode());
            assertTrue(JSON.readTree(detached.body()).path("current").isNull());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_grant WHERE twitch_user_id = '5001'", Integer.class));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM twitch_identity WHERE twitch_user_id = '5001'", Integer.class));
            assertTrue(providers.twitchRevokeRequests().isEmpty());

            // Resumed ACTIVATING binding rechecks guild ownership: losing ownership routes through DEACTIVATING and reports lastCancellation.
            providers.guildOwners.put("111", "101");
            lifecycleHook.failActivate.set(true);
            String activatingAuth = startTwitchFlow(app, userA, "link");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(activatingAuth, "code-5002")))).contains("twitch=confirm"));
            String activatingConfirm = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            var activatingStart = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", activatingConfirm));
            assertEquals(200, activatingStart.statusCode());
            assertEquals("ACTIVATING", JSON.readTree(activatingStart.body()).path("pending").path("state").asText());

            // Guild ownership transfers before retry succeeds.
            providers.guildOwners.put("111", "202");
            lifecycleHook.failActivate.set(false);
            lifecycleHook.events.clear();
            var resumedAfterTransfer = userA.postForm(app.publicUri("/dashboard/api/twitch/retry"), Map.of());
            assertEquals(200, resumedAfterTransfer.statusCode());
            var cancelledJson = JSON.readTree(resumedAfterTransfer.body());
            assertTrue(cancelledJson.path("current").isNull());
            assertTrue(cancelledJson.path("pending").isNull());
            assertEquals("LINK", cancelledJson.path("lastCancellation").path("operation").asText());
            assertEquals("OWNERSHIP_LOST", cancelledJson.path("lastCancellation").path("reason").asText());
            assertEquals(List.of("deactivate:5002"), lifecycleHook.events);

            // Concurrent Discord login replacement during hook.activate invalidates stale approval and tears down hooks.
            providers.registerTwitchCode("code-5003", "access-5003", "refresh-5003", 14400,
                    TWITCH_CLIENT_ID, "5003", "streamer_three", ALL_SCOPES);
            providers.guildOwners.put("111", "101");
            var flippedToNonOwner = new AtomicBoolean();
            lifecycleHook.events.clear();
            lifecycleHook.onActivate = () -> {
                if (flippedToNonOwner.compareAndSet(false, true)) {
                    db.update("UPDATE dashboard_account SET discord_id = '202' WHERE discord_id = '101'");
                }
            };
            String staleApproveAuth = startTwitchFlow(app, userA, "link");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(staleApproveAuth, "code-5003")))).contains("twitch=confirm"));
            String staleApproveConfirm = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            var staleApproveResp = userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", staleApproveConfirm));
            lifecycleHook.onActivate = () -> {};
            assertEquals(200, staleApproveResp.statusCode());
            var staleApproveJson = JSON.readTree(staleApproveResp.body());
            assertTrue(staleApproveJson.path("current").isNull());
            assertTrue(staleApproveJson.path("pending").isNull());
            assertEquals("OWNERSHIP_LOST", staleApproveJson.path("lastCancellation").path("reason").asText());
            assertEquals(List.of("activate:5003", "deactivate:5003"), lifecycleHook.events);

            // Concurrent Discord login replacement to the new owner during guild lookup prevents stale denial cancellation.
            db.update("UPDATE dashboard_account SET discord_id = '101' WHERE discord_id = '202'");
            providers.registerTwitchCode("code-5004", "access-5004", "refresh-5004", 14400,
                    TWITCH_CLIENT_ID, "5004", "streamer_four", ALL_SCOPES);
            providers.guildOwners.put("111", "101");
            lifecycleHook.failActivate.set(true);
            String staleDenyAuth = startTwitchFlow(app, userA, "link");
            assertTrue(location(userA.get(app.publicUri(twitchCallback(staleDenyAuth, "code-5004")))).contains("twitch=confirm"));
            String staleDenyConfirm = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch/pending-confirmation")).body())
                    .path("confirmation").asText();
            assertEquals(200, userA.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                    Map.of("confirmation", staleDenyConfirm)).statusCode());
            providers.guildOwners.put("111", "303");
            lifecycleHook.failActivate.set(false);
            var flippedToOwner = new AtomicBoolean();
            providers.onGuildLookup = _ -> {
                if (flippedToOwner.compareAndSet(false, true)) {
                    db.update("UPDATE dashboard_account SET discord_id = '303' WHERE discord_id = '101'");
                }
            };
            var staleDenyRetry = userA.postForm(app.publicUri("/dashboard/api/twitch/retry"), Map.of());
            providers.onGuildLookup = _ -> {};
            assertEquals(200, staleDenyRetry.statusCode());
            var staleDenyJson = JSON.readTree(staleDenyRetry.body());
            assertEquals("ACTIVE", staleDenyJson.path("current").path("state").asText());
            assertEquals("5004", staleDenyJson.path("current").path("userId").asText());
            UUID active5004Binding = UUID.fromString(staleDenyJson.path("current").path("bindingId").asText());
            assertEquals(200, userA.postForm(app.publicUri("/dashboard/api/twitch/detach"),
                    Map.of("bindingId", active5004Binding.toString())).statusCode());
            db.update("UPDATE dashboard_account SET discord_id = '101' WHERE discord_id = '303'");

            // Bot absent on active enrolled guild blocks new pairing.
            providers.guildOwners.remove("111");
            var botAbsent = userA.postForm(app.publicUri("/dashboard/api/twitch/link"), Map.of());
            assertEquals(409, botAbsent.statusCode());
            assertEquals("bot_absent", JSON.readTree(botAbsent.body()).path("code").asText());
        }
    }

    @Test
    void coordinatesSingleFlightRefreshDetectsRevokedScopesAndClientChanges() throws Exception {
        providers.registerTwitchCode("code-5001", "access-1", "refresh-1", 1200,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES);
        providers.registerTwitchRefresh("refresh-1", "access-2", "refresh-2", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_one", ALL_SCOPES, 200);

        try (var app = startApp()) {
            configureInstallation(app, true);
            var userA = signIn(app, "101");
            var grants = app.context.getBean(TwitchGrants.class);
            var db = app.context.getBean(JdbcTemplate.class);

            UUID bindingId = linkAndConfirm(app, userA, "link", "code-5001");
            UUID grantId = db.queryForObject("SELECT grant_id FROM streamer_link WHERE binding_id = ?", UUID.class, bindingId);
            assertNotNull(grantId);

            // Advance within 15-minute refresh buffer and trigger 2 concurrent accessToken calls.
            clock.advance(Duration.ofMinutes(10));
            int beforeRefreshes = (int) providers.twitchTokenRequests().stream()
                    .filter(req -> req.body().contains("grant_type=refresh_token")).count();
            var pool = Executors.newFixedThreadPool(2);
            try {
                var ready = new CountDownLatch(2);
                var go = new CountDownLatch(1);
                Callable<TwitchGrants.TokenResult> task = () -> {
                    ready.countDown();
                    go.await();
                    return grants.accessToken(grantId);
                };
                var f1 = pool.submit(task);
                var f2 = pool.submit(task);
                ready.await();
                go.countDown();
                var r1 = assertInstanceOf(TwitchGrants.TokenResult.Available.class, f1.get());
                var r2 = assertInstanceOf(TwitchGrants.TokenResult.Available.class, f2.get());
                assertEquals("access-2", r1.accessToken());
                assertEquals("access-2", r2.accessToken());
            } finally {
                pool.shutdownNow();
            }
            int afterRefreshes = (int) providers.twitchTokenRequests().stream()
                    .filter(req -> req.body().contains("grant_type=refresh_token")).count();
            assertEquals(beforeRefreshes + 1, afterRefreshes);

            // Disabling Twitch and clearing Client ID on a healthy link pauses without falsely flagging CLIENT_CHANGED.
            var admin = loginAdmin(app);
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", false, "clientId", "",
                            "clientSecret", Map.of("action", "KEEP"))).statusCode());
            assertInstanceOf(TwitchGrants.TokenResult.Paused.class, grants.accessToken(grantId));
            var healthyPaused = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body()).path("current");
            assertEquals("5001", healthyPaused.path("userId").asText());
            assertFalse(healthyPaused.path("reauthorizationRequired").asBoolean());
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", true, "clientId", TWITCH_CLIENT_ID,
                            "clientSecret", Map.of("action", "KEEP"))).statusCode());

            // Scope shrinkage pauses only dependent capability.
            providers.updateTwitchValidation("access-2", TWITCH_CLIENT_ID, "5001", "streamer_one",
                    List.of("channel:read:redemptions", "channel:manage:vips", "moderation:read"), 12000, 200);
            grants.validateActiveGrants();
            var partialView = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body()).path("current");
            assertTrue(partialView.path("reauthorizationRequired").asBoolean());
            Map<String, Boolean> caps = new java.util.HashMap<>();
            partialView.path("capabilities").forEach(c -> caps.put(c.path("id").asText(), c.path("ready").asBoolean()));
            assertTrue(caps.get("CHANNEL_POINT_REDEMPTIONS"));
            assertTrue(caps.get("VIP_MANAGEMENT"));
            assertFalse(caps.get("RAID_SHOUTOUTS"));

            // Explicit empty scope array on refresh clears stale scopes immediately.
            providers.registerTwitchRefresh("refresh-2", "access-3", "refresh-3", 14400,
                    TWITCH_CLIENT_ID, "5001", "streamer_one", List.of(), 200);
            clock.advance(Duration.ofHours(4));
            var emptyScopeRefreshed = assertInstanceOf(TwitchGrants.TokenResult.Available.class,
                    grants.accessToken(grantId));
            assertTrue(emptyScopeRefreshed.scopes().isEmpty());
            var emptyScopeView = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body()).path("current");
            assertTrue(emptyScopeView.path("reauthorizationRequired").asBoolean());
            emptyScopeView.path("capabilities").forEach(c -> assertFalse(c.path("ready").asBoolean()));

            // Shared task scheduler has dedicated threads so grant sweeps do not stall progress retries.
            assertTrue(app.context.getBean(ThreadPoolTaskScheduler.class).getPoolSize() >= 3);

            // Settings revision bump during a failing refresh prevents stale invalidation of a healthy grant.
            providers.updateTwitchValidation("access-3", TWITCH_CLIENT_ID, "5001", "streamer_one", List.of(), 0, 401);
            providers.registerTwitchRefresh("refresh-3", "", "", 0, TWITCH_CLIENT_ID, "5001", "streamer_one", List.of(), 400);
            var bumpedRevision = new AtomicBoolean();
            providers.onTwitchRefresh = () -> {
                if (bumpedRevision.compareAndSet(false, true)) {
                    db.update("UPDATE installation_configuration SET twitch_oauth_revision = twitch_oauth_revision + 1 WHERE id = 1");
                }
            };
            grants.validateActiveGrants();
            providers.onTwitchRefresh = () -> {};
            assertEquals("ACTIVE", db.queryForObject("SELECT status FROM twitch_grant WHERE id = ?", String.class, grantId));

            // Provider revocation (401 validate + 400 refresh) marks grant REAUTHORIZATION_REQUIRED while keeping link.
            providers.updateTwitchValidation("access-3", TWITCH_CLIENT_ID, "5001", "streamer_one", List.of(), 0, 401);
            providers.registerTwitchRefresh("refresh-3", "", "", 0, TWITCH_CLIENT_ID, "5001", "streamer_one", List.of(), 400);
            grants.validateActiveGrants();
            var revokedResult = assertInstanceOf(TwitchGrants.TokenResult.ReauthorizationRequired.class,
                    grants.accessToken(grantId));
            assertEquals("REVOKED", revokedResult.reason());
            var revokedView = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body()).path("current");
            assertEquals("5001", revokedView.path("userId").asText());
            assertTrue(revokedView.path("reauthorizationRequired").asBoolean());
            assertEquals("REVOKED", revokedView.path("reauthorizationReason").asText());

            // Disabling Twitch and clearing Client ID pauses without deleting link or falsely flagging CLIENT_CHANGED.
            var disabled = admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", false, "clientId", "",
                            "clientSecret", Map.of("action", "KEEP")));
            assertEquals(200, disabled.statusCode());
            assertInstanceOf(TwitchGrants.TokenResult.Paused.class, grants.accessToken(grantId));
            var pausedView = JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body()).path("current");
            assertEquals("5001", pausedView.path("userId").asText());
            assertNotEquals("CLIENT_CHANGED", pausedView.path("reauthorizationReason").asText());

            // Switching twitch_client_id marks existing grant REAUTHORIZATION_REQUIRED (CLIENT_CHANGED).
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", true, "clientId", "different-twitch-client",
                            "clientSecret", Map.of("action", "KEEP"))).statusCode());
            var clientChanged = assertInstanceOf(TwitchGrants.TokenResult.ReauthorizationRequired.class,
                    grants.accessToken(grantId));
            assertEquals("CLIENT_CHANGED", clientChanged.reason());
            assertEquals("CLIENT_CHANGED", JSON.readTree(userA.get(app.publicUri("/dashboard/api/twitch")).body())
                    .path("current").path("reauthorizationReason").asText());
        }
    }

    @Test
    void verifiesAdminTwitchAuthorizationTestPersistenceClearingAndIsolation() throws Exception {
        try (var app = startApp()) {
            configureInstallation(app, false);
            var admin = loginAdmin(app);

            // Enabling Twitch without publicUrl fails with error beside twitch.callbackUrl.
            var noPublicUrl = admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", true, "clientId", TWITCH_CLIENT_ID,
                            "clientSecret", Map.of("action", "REPLACE", "value", TWITCH_CLIENT_SECRET)));
            assertEquals(400, noPublicUrl.statusCode());
            assertTrue(JSON.readTree(noPublicUrl.body()).path("errors").has("twitch.callbackUrl"));

            // Configure publicUrl + Twitch.
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/configuration/deployment"),
                    Map.of("publicUrl", app.publicOrigin())).statusCode());
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", true, "clientId", TWITCH_CLIENT_ID,
                            "clientSecret", Map.of("action", "REPLACE", "value", TWITCH_CLIENT_SECRET))).statusCode());

            // Provider rejection does not set verification.
            var rejectedTest = admin.postJson(app.adminUri("/admin/api/twitch-authorization-test"), Map.of());
            assertEquals(200, rejectedTest.statusCode());
            String rejectedLaunch = JSON.readTree(rejectedTest.body()).path("launchUrl").asText();
            var testBrowser = new Client();
            String rejectedAuth = location(testBrowser.get(URI.create(rejectedLaunch)));
            assertEquals("", parameter(rejectedAuth, "scope"));
            assertEquals("true", parameter(rejectedAuth, "force_verify"));
            var rejectedCb = testBrowser.get(app.publicUri(twitchCallback(rejectedAuth, "rejected")));
            assertEquals(200, rejectedCb.statusCode());
            assertEquals("REJECTED", JSON.readTree(
                    admin.get(app.adminUri("/admin/api/twitch-authorization-test")).body()).path("status").asText());
            assertTrue(twitchVerifiedAt(app, admin).isNull());

            // Successful test verifies Twitch without creating user session, account links, or persisted grants.
            var okTest = admin.postJson(app.adminUri("/admin/api/twitch-authorization-test"), Map.of());
            String okLaunch = JSON.readTree(okTest.body()).path("launchUrl").asText();
            String okAuth = location(testBrowser.get(URI.create(okLaunch)));
            var okCb = testBrowser.get(app.publicUri(twitchCallback(okAuth, "admin-ok-code")));
            assertEquals(200, okCb.statusCode());
            assertEquals("SUCCEEDED", JSON.readTree(
                    admin.get(app.adminUri("/admin/api/twitch-authorization-test")).body()).path("status").asText());
            assertFalse(twitchVerifiedAt(app, admin).isNull());
            // Replaying state returns 410 Gone.
            assertEquals(410, testBrowser.get(app.publicUri(twitchCallback(okAuth, "admin-ok-code"))).statusCode());
            // No dashboard session granted and no DB links/grants created.
            assertFalse(JSON.readTree(testBrowser.get(app.publicUri("/dashboard/api/session")).body())
                    .path("authenticated").asBoolean());
            var db = app.context.getBean(JdbcTemplate.class);
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM twitch_grant", Integer.class));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM streamer_link", Integer.class));
        }

        // Verification persists across restart, clears on settings change, and cannot be restored by old callback.
        try (var restarted = startApp()) {
            var admin = loginAdmin(restarted);
            assertFalse(twitchVerifiedAt(restarted, admin).isNull());

            // Start an in-flight test before changing clientSecret (rewrite origin to restarted ephemeral port).
            var staleTest = admin.postJson(restarted.adminUri("/admin/api/twitch-authorization-test"), Map.of());
            String staleLaunch = JSON.readTree(staleTest.body()).path("launchUrl").asText();
            var testBrowser = new Client();
            String staleAuth = location(testBrowser.get(restarted.publicUri(pathAndQuery(staleLaunch))));

            // Updating clientSecret clears twitch_oauth_verified_at.
            assertEquals(200, admin.postJson(restarted.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", true, "clientId", TWITCH_CLIENT_ID,
                            "clientSecret", Map.of("action", "REPLACE", "value", "rotated-secret"))).statusCode());
            assertTrue(twitchVerifiedAt(restarted, admin).isNull());

            // Old callback from prior revision is rejected (410) and cannot restore verification.
            assertEquals(410, testBrowser.get(restarted.publicUri(twitchCallback(staleAuth, "admin-ok-code"))).statusCode());
            assertTrue(twitchVerifiedAt(restarted, admin).isNull());

            // Re-verify, then change publicUrl -> verification clears.
            var secondTest = admin.postJson(restarted.adminUri("/admin/api/twitch-authorization-test"), Map.of());
            String secondLaunch = JSON.readTree(secondTest.body()).path("launchUrl").asText();
            String secondAuth = location(testBrowser.get(restarted.publicUri(pathAndQuery(secondLaunch))));
            assertEquals(200, testBrowser.get(restarted.publicUri(twitchCallback(secondAuth, "admin-ok-2"))).statusCode());
            assertFalse(twitchVerifiedAt(restarted, admin).isNull());

            assertEquals(200, admin.postJson(restarted.adminUri("/admin/api/configuration/deployment"),
                    Map.of("publicUrl", restarted.publicOrigin())).statusCode());
            assertTrue(twitchVerifiedAt(restarted, admin).isNull());

            // Re-verify on updated publicUrl, then disable Twitch -> verification clears.
            var thirdTest = admin.postJson(restarted.adminUri("/admin/api/twitch-authorization-test"), Map.of());
            String thirdLaunch = JSON.readTree(thirdTest.body()).path("launchUrl").asText();
            String thirdAuth = location(testBrowser.get(URI.create(thirdLaunch)));
            assertEquals(200, testBrowser.get(restarted.publicUri(twitchCallback(thirdAuth, "admin-ok-3"))).statusCode());
            assertFalse(twitchVerifiedAt(restarted, admin).isNull());

            assertEquals(200, admin.postJson(restarted.adminUri("/admin/api/configuration/twitch"),
                    Map.of("enabled", false, "clientId", TWITCH_CLIENT_ID,
                            "clientSecret", Map.of("action", "KEEP"))).statusCode());
            assertTrue(twitchVerifiedAt(restarted, admin).isNull());
        }
    }

    private UUID linkAndConfirm(RunningApp app, Client user, String action, String code) throws Exception {
        String auth = startTwitchFlow(app, user, action);
        var cb = user.get(app.publicUri(twitchCallback(auth, code)));
        assertTrue(location(cb).contains("twitch=confirm"), () -> "Unexpected callback redirect: " + location(cb));
        var staged = user.get(app.publicUri("/dashboard/api/twitch/pending-confirmation"));
        assertEquals(200, staged.statusCode(), staged::body);
        String confirmToken = JSON.readTree(staged.body()).path("confirmation").asText();
        var confirmed = user.postForm(app.publicUri("/dashboard/api/twitch/confirm"),
                Map.of("confirmation", confirmToken));
        assertEquals(200, confirmed.statusCode(), confirmed::body);
        return UUID.fromString(JSON.readTree(confirmed.body()).path("current").path("bindingId").asText());
    }

    private String startTwitchFlow(RunningApp app, Client user, String action) throws Exception {
        var response = user.postForm(app.publicUri("/dashboard/api/twitch/" + action), Map.of());
        assertEquals(200, response.statusCode(), () -> "Unexpected start response: " + response.body());
        String loc = JSON.readTree(response.body()).path("authorizeUrl").asText();
        assertTrue(loc.startsWith("https://id.twitch.tv/oauth2/authorize?"), () -> "Unexpected authorizeUrl: " + loc);
        return loc;
    }

    private JsonNode twitchVerifiedAt(RunningApp app, Client admin) throws Exception {
        var config = admin.get(app.adminUri("/admin/api/configuration"));
        assertEquals(200, config.statusCode());
        return JSON.readTree(config.body()).path("twitch").path("oauthVerifiedAt");
    }

    private void configureInstallation(RunningApp app, boolean withTwitch) throws Exception {
        var admin = new Client();
        var session = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body());
        admin.csrf = session.path("csrfToken").asText();
        assertEquals(204, admin.postForm(app.adminUri("/admin/api/claim"),
                Map.of("username", "admin", "password", PASSWORD)).statusCode());
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
        if (withTwitch) {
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
        } else {
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/deployment"),
                    Map.of("publicUrl", "")).statusCode());
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/providers"), Map.of(
                    "discord", Map.of("botEnabled", true, "botToken", Map.of("action", "REPLACE", "value", BOT_TOKEN),
                            "oauthEnabled", false, "clientId", "",
                            "clientSecret", Map.of("action", "KEEP")),
                    "twitch", Map.of("enabled", false, "clientId", "",
                            "clientSecret", Map.of("action", "KEEP"))
            )).statusCode());
            assertEquals(200, admin.postJson(app.adminUri("/admin/api/setup/storage"),
                    Map.of("enabled", false, "endpoint", "", "bucket", "", "region", "",
                            "accessKey", Map.of("action", "KEEP"), "secretKey", Map.of("action", "KEEP"))).statusCode());
        }
    }

    private Client loginAdmin(RunningApp app) throws Exception {
        var admin = new Client();
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
        assertEquals(204, admin.postForm(app.adminUri("/admin/api/login"),
                Map.of("username", "admin", "password", PASSWORD)).statusCode());
        admin.csrf = JSON.readTree(admin.get(app.adminUri("/admin/api/session")).body()).path("csrfToken").asText();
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

    private RunningApp startApp() {
        var app = new SpringApplication(DiscordBotApplication.class);
        app.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            providers.register(generic);
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            generic.registerBean("testLifecycleHook", StreamerLifecycleHook.class, () -> lifecycleHook);
            generic.registerBean("testGrantConsumer", TwitchGrantConsumer.class,
                    () -> preservedGrants::contains);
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

    private static String pathAndQuery(String url) {
        var uri = URI.create(url);
        return uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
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

    private static final class RecordingLifecycleHook implements StreamerLifecycleHook {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<StreamerBinding> deactivated = new CopyOnWriteArrayList<>();
        final AtomicBoolean failDeactivate = new AtomicBoolean(false);
        final AtomicBoolean failActivate = new AtomicBoolean(false);
        volatile Runnable onActivate = () -> {};

        void reset() {
            events.clear();
            deactivated.clear();
            failDeactivate.set(false);
            failActivate.set(false);
            onActivate = () -> {};
        }

        @Override
        public void deactivate(StreamerBinding binding) {
            if (failDeactivate.get()) {
                throw new IllegalStateException("Simulated teardown outage");
            }
            deactivated.add(binding);
            events.add("deactivate:" + binding.twitchUserId());
        }

        @Override
        public void activate(StreamerBinding binding) {
            if (failActivate.get()) {
                throw new IllegalStateException("Simulated activation outage");
            }
            events.add("activate:" + binding.twitchUserId());
            onActivate.run();
        }
    }

    private static final class TestClock extends Clock {
        private volatile Instant current = Instant.parse("2026-12-17T12:00:00Z");

        void reset() {
            current = Instant.parse("2026-12-17T12:00:00Z");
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
