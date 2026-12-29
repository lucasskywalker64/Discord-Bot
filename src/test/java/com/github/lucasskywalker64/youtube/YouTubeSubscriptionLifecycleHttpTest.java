package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import org.apache.catalina.connector.Connector;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class YouTubeSubscriptionLifecycleHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String ONE = "UCaaaaaaaaaaaaaaaaaaaaaa";
    private static final String TWO = "UCbbbbbbbbbbbbbbbbbbbbbb";
    private static final String GUILD_A_PATH = "/dashboard/api/guilds/111/settings/youtube/notifications";
    private static final String GUILD_B_PATH = "/dashboard/api/guilds/222/settings/youtube/notifications";
    private static final String API_KEY = "isolated-youtube-lifecycle-key";
    private static final Instant START = Instant.parse("2026-11-20T19:00:00Z");

    @Test
    void renewsPreservesActiveLeaseOnFailureRecoversAfterRestartAndKeepsCutoff() throws Exception {
        var clock = new TestClock();
        var gateway = new FakeDiscord();
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine");
             var discord = new ProviderTestServer();
             var youtube = new FakeYouTube()) {
            postgres.start();
            seedDiscord(discord);

            int publicPort;
            int adminPort;
            String enrollmentA;
            HubRequest initialSub;

            try (var app = startApp(postgres, discord, youtube, clock, gateway, 0, 0, false)) {
                publicPort = publicPort(app);
                adminPort = adminPort(app);
                try (var admin = new Browser("http://127.0.0.1:" + adminPort);
                     var userA = new Browser("http://127.0.0.1:" + publicPort);
                     var anonymous = new Browser("http://127.0.0.1:" + publicPort)) {
                    configureInstallation(admin, userA.origin);
                    enrollmentA = userA.enroll("101", "111");
                    app.getBean(ConfiguredGuilds.class).membership("111", true);

                    // Admin YouTube health endpoint is isolated to the private listener and requires local admin auth.
                    assertEquals(404, anonymous.get("/admin/api/youtube/subscriptions").statusCode());
                    assertEquals(404, userA.get("/admin/api/youtube/subscriptions").statusCode());
                    assertEquals(404, userA.json("POST", "/admin/api/youtube/subscriptions/retry", Map.of()).statusCode());
                    try (var unauthAdmin = new Browser("http://127.0.0.1:" + adminPort)) {
                        assertEquals(401, unauthAdmin.get("/admin/api/youtube/subscriptions").statusCode());
                        assertEquals(401, unauthAdmin.json("POST", "/admin/api/youtube/subscriptions/retry", Map.of()).statusCode());
                    }
                    assertEquals(403, admin.rawPost("/admin/api/youtube/subscriptions/retry", "{}").statusCode());

                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@one", "601", "Upload", "501").statusCode());
                    var subscriptions = app.getBean(YouTubeSubscriptions.class);
                    subscriptions.requestPending();
                    initialSub = youtube.requests.getLast();
                    assertEquals("subscribe", initialSub.mode());
                    assertEquals(200, userA.confirmSubscribe(initialSub, 7200).statusCode());

                    // Unsolicited subscribe or unsubscribe challenges on an active subscription are rejected.
                    assertEquals(404, userA.confirmSubscribe(initialSub, 7200).statusCode());
                    assertEquals(404, userA.confirmUnsubscribe(initialSub).statusCode());

                    var healthActive = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals("HEALTHY", healthActive.path("status").asString());
                    assertEquals(1, healthActive.path("activeSubscriptions").asInt());
                    assertEquals(0, healthActive.path("failingSubscriptions").asInt());
                    assertFalse(healthActive.path("retryAvailable").asBoolean());

                    // 1 second before the 20% renewal window (7200 * 0.8 = 5760s): no renewal sent yet.
                    clock.set(START.plusSeconds(5759));
                    subscriptions.requestPending();
                    assertEquals(1, youtube.requests.size());

                    // Renewal still runs while Bot presence is absent so reinviting resumes automatically.
                    app.getBean(ConfiguredGuilds.class).membership("111", false);
                    // Entering the 20% renewal window with hub failing: active lease stays usable and guild UI stays ACTIVE.
                    clock.set(START.plusSeconds(5760));
                    youtube.subscribeStatus = 503;
                    subscriptions.requestPending();
                    app.getBean(ConfiguredGuilds.class).membership("111", true);
                    assertEquals(2, youtube.requests.size());
                    var renewReq = youtube.requests.getLast();
                    assertEquals("subscribe", renewReq.mode());
                    assertEquals(initialSub.callback(), renewReq.callback());
                    assertEquals(initialSub.topic(), renewReq.topic());

                    var guildDuringFailure = findFollow(userA.get(GUILD_A_PATH), ONE);
                    assertEquals("ACTIVE", guildDuringFailure.path("status").asString());
                    assertTrue(guildDuringFailure.path("problem").isNull());

                    var healthDegraded = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals("DEGRADED", healthDegraded.path("status").asString());
                    assertEquals(1, healthDegraded.path("failingSubscriptions").asInt());
                    assertTrue(healthDegraded.path("retryAvailable").asBoolean());

                    // Active lease still accepts and delivers webhooks while renewal is failing.
                    youtube.video("activevid01", ONE, "none", START.plusSeconds(10), null);
                    assertEquals(204, userA.feed(initialSub, ONE, "activevid01", initialSub.secret()).statusCode());
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(1, gateway.content("601").size());

                    // Admin "Retry now" triggers immediate retry without waiting out backoff, then hub denies renewal.
                    youtube.subscribeStatus = 202;
                    var retryResp = admin.json("POST", "/admin/api/youtube/subscriptions/retry", Map.of());
                    assertEquals(200, retryResp.statusCode(), retryResp::body);
                    assertEquals(3, youtube.requests.size());
                    assertEquals(204, userA.deny(initialSub).statusCode());

                    // Denial during renewal still preserves the unexpired lease and keeps guild status ACTIVE.
                    var guildAfterDeny = findFollow(userA.get(GUILD_A_PATH), ONE);
                    assertEquals("ACTIVE", guildAfterDeny.path("status").asString());
                    assertTrue(guildAfterDeny.path("problem").isNull());

                    // Queue an upcoming live stream before lease expiry; verify it still delivers after expiry (Q8).
                    youtube.video("queuedlive1", ONE, "upcoming", START.plusSeconds(10), START.plusSeconds(7300));
                    assertEquals(204, userA.feed(initialSub, ONE, "queuedlive1", initialSub.secret()).statusCode());
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(1, gateway.content("601").size());

                    // Advance past lease expiry (7200s): new webhooks rejected, guild sees FAILED with plain copy,
                    // while already-queued upcoming stream still announces when it goes live.
                    clock.set(START.plusSeconds(7300));
                    assertEquals(404, userA.feed(initialSub, ONE, "expiredvid1", initialSub.secret()).statusCode());
                    var guildExpired = findFollow(userA.get(GUILD_A_PATH), ONE);
                    assertEquals("FAILED", guildExpired.path("status").asString());
                    String problemText = guildExpired.path("problem").asString();
                    assertFalse(problemText.isBlank());
                    assertFalse(problemText.toLowerCase().contains("websub"));
                    assertFalse(problemText.toLowerCase().contains("lease"));

                    youtube.video("queuedlive1", ONE, "live", START.plusSeconds(10), START.plusSeconds(7300));
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(2, gateway.content("601").size());
                    assertTrue(gateway.content("601").getLast().contains("queuedlive1"));
                }
            }

            // Restart against the same PostgreSQL container and verify deterministic recovery + preserved upload cutoff.
            clock.set(START.plusSeconds(7500));
            try (var restarted = startApp(postgres, discord, youtube, clock, gateway, publicPort, adminPort, true)) {
                restarted.getBean(ConfiguredGuilds.class).membership("111", true);
                try (var admin = new Browser("http://127.0.0.1:" + adminPort);
                     var userA = new Browser("http://127.0.0.1:" + publicPort)) {
                    assertEquals(204, admin.postForm("/admin/api/login",
                            Map.of("username", "test-admin", "password", "isolated test passphrase")).statusCode());
                    userA.authenticate("/dashboard/api/sign-in", "101");

                    int beforeCount = youtube.requests.size();
                    restarted.getBean(YouTubeSubscriptions.class).requestPending();
                    assertEquals(beforeCount + 1, youtube.requests.size());
                    var recoveredReq = youtube.requests.getLast();
                    assertEquals(initialSub.callback(), recoveredReq.callback());
                    assertEquals(initialSub.topic(), recoveredReq.topic());

                    assertEquals(200, userA.confirmSubscribe(recoveredReq, 7200).statusCode());
                    var guildRecovered = findFollow(userA.get(GUILD_A_PATH), ONE);
                    assertEquals("ACTIVE", guildRecovered.path("status").asString());
                    assertTrue(guildRecovered.path("problem").isNull());

                    var healthRecovered = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals("HEALTHY", healthRecovered.path("status").asString());
                    assertEquals(1, healthRecovered.path("activeSubscriptions").asInt());
                    assertEquals(0, healthRecovered.path("failingSubscriptions").asInt());

                    // Upload published after initial verification (START) but before renewal (START + 7500s) MUST still announce,
                    // proving the Initial upload cutoff did not shift during renewal/expiry recovery.
                    restarted.getBean(ConfiguredGuilds.class).membership("111", true);
                    youtube.video("cutoffkeep1", ONE, "none", START.plusSeconds(60), null);
                    youtube.video("beforecut01", ONE, "none", START.minusSeconds(1), null);
                    assertEquals(204, userA.feed(recoveredReq, ONE, "cutoffkeep1", recoveredReq.secret()).statusCode());
                    assertEquals(204, userA.feed(recoveredReq, ONE, "beforecut01", recoveredReq.secret()).statusCode());
                    restarted.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(3, gateway.content("601").size());
                    assertTrue(gateway.content("601").getLast().contains("cutoffkeep1"));
                }
            }
        }
    }

    @Test
    void cleansUpOnRemovalDetachReplacementDisabledApiAndRetiresAfterOldLeaseAcrossRestart() throws Exception {
        var clock = new TestClock();
        var gateway = new FakeDiscord();
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine");
             var discord = new ProviderTestServer();
             var youtube = new FakeYouTube()) {
            postgres.start();
            seedDiscord(discord);
            discord.guildOwners.put("333", "101");
            discord.guildChannels.put("333", "[{\"id\":\"801\",\"guild_id\":\"333\",\"type\":0,\"name\":\"third\"}]");

            int publicPort;
            int adminPort;
            HubRequest replaceSub;

            try (var app = startApp(postgres, discord, youtube, clock, gateway, 0, 0, false)) {
                publicPort = publicPort(app);
                adminPort = adminPort(app);
                try (var admin = new Browser("http://127.0.0.1:" + adminPort);
                     var userA = new Browser("http://127.0.0.1:" + publicPort);
                     var userB = new Browser("http://127.0.0.1:" + publicPort)) {
                    configureInstallation(admin, userA.origin);
                    String enrollmentA = userA.enroll("101", "111");
                    discord.discovery = "[{\"id\":\"222\",\"name\":\"Second\",\"owner\":true}]";
                    String enrollmentB = userB.enroll("202", "222");
                    var routing = app.getBean(ConfiguredGuilds.class);
                    routing.membership("111", true);
                    routing.membership("222", true);

                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@one", "601", "A1", "501").statusCode());
                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@two", "602", "A2", null).statusCode());

                    var subscriptions = app.getBean(YouTubeSubscriptions.class);
                    subscriptions.requestPending();
                    var aOne = youtube.requests.stream().filter(r -> r.topic().endsWith(ONE)).findFirst().orElseThrow();
                    var aTwo = youtube.requests.stream().filter(r -> r.topic().endsWith(TWO)).findFirst().orElseThrow();

                    assertEquals(200, userB.add(GUILD_B_PATH, enrollmentB, "@one", "701", "B1", null).statusCode());
                    subscriptions.requestPending();
                    var bOne = youtube.requests.getLast();
                    assertEquals(aOne.topic(), bOne.topic());
                    assertNotEquals(aOne.callback(), bOne.callback());
                    assertEquals(200, userA.confirmSubscribe(aOne, 3600).statusCode());
                    assertEquals(200, userA.confirmSubscribe(aTwo, 3600).statusCode());
                    assertEquals(200, userB.confirmSubscribe(bOne, 3600).statusCode());

                    // Queue a video on aTwo, then remove @two: local delivery stops immediately, late callbacks rejected,
                    // hub unsubscribe retries on 503, and immediate re-add succeeds independently.
                    youtube.video("removedvid1", TWO, "none", START.plusSeconds(10), null);
                    assertEquals(204, userA.feed(aTwo, TWO, "removedvid1", aTwo.secret()).statusCode());
                    assertEquals(200, userA.json("DELETE", GUILD_A_PATH + "/" + TWO + "?enrollment=" + enrollmentA, null).statusCode());
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(0, gateway.content("602").size());
                    assertEquals(404, userA.feed(aTwo, TWO, "removedvid1", aTwo.secret()).statusCode());
                    assertEquals(404, userA.confirmSubscribe(aTwo, 3600).statusCode());

                    youtube.unsubscribeStatus = 503;
                    subscriptions.requestPending();
                    var unsubTwoFailed = youtube.requests.getLast();
                    assertEquals("unsubscribe", unsubTwoFailed.mode());
                    assertEquals(aTwo.callback(), unsubTwoFailed.callback());
                    assertEquals(aTwo.topic(), unsubTwoFailed.topic());

                    var healthCleanupFail = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals("DEGRADED", healthCleanupFail.path("status").asString());
                    assertEquals(1, healthCleanupFail.path("failingCleanups").asInt());
                    assertTrue(healthCleanupFail.path("retryAvailable").asBoolean());

                    // Immediate re-add of @two works while old aTwo unsubscribe cleanup is still retrying!
                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@two", "602", "A2 readded", null).statusCode());
                    youtube.unsubscribeStatus = 202;
                    clock.set(START.plusSeconds(10));
                    subscriptions.requestPending();
                    var aTwoReadded = youtube.requests.stream()
                            .filter(r -> "subscribe".equals(r.mode()) && r.topic().endsWith(TWO) && !r.callback().equals(aTwo.callback()))
                            .findFirst().orElseThrow();
                    assertEquals(200, userA.confirmSubscribe(aTwoReadded, 3600).statusCode());
                    assertEquals(200, userA.confirmUnsubscribe(aTwo).statusCode());
                    // Second unsubscribe on already-completed cleanup returns 404.
                    assertEquals(404, userA.confirmUnsubscribe(aTwo).statusCode());

                    // Guild detachment stops delivery immediately, schedules hub cleanup without affecting Guild B,
                    // blocks late challenges and restored browser sessions, and drains cleanup even when API key is cleared.
                    youtube.video("detachvid01", ONE, "none", START.plusSeconds(15), null);
                    assertEquals(204, userA.feed(aOne, ONE, "detachvid01", aOne.secret()).statusCode());
                    userA.authenticate("/dashboard/api/reauthenticate", "101");
                    assertEquals(204, userA.postForm("/dashboard/api/guilds/detach",
                            Map.of("id", "111", "enrollment", enrollmentA)).statusCode());

                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(0, gateway.content("601").size());
                    assertEquals(404, userA.confirmSubscribe(aOne, 3600).statusCode());
                    assertEquals(404, userA.feed(aOne, ONE, "detachvid01", aOne.secret()).statusCode());
                    // Restored browser session cannot reactivate or mutate detached guild's YouTube settings.
                    assertEquals(403, userA.add(GUILD_A_PATH, enrollmentA, "@one", "601", "Restore", null).statusCode());

                    // Guild B's subscription for the same channel is unaffected and keeps delivering.
                    assertEquals("ACTIVE", findFollow(userB.get(GUILD_B_PATH), ONE).path("status").asString());
                    assertEquals(204, userB.feed(bOne, ONE, "detachvid01", bOne.secret()).statusCode());
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(1, gateway.content("701").size());

                    // Clear YouTube API key (disable YouTube): Guild B shows DISABLED, while detached Guild A's
                    // queued hub cleanups STILL drain (Q7).
                    assertEquals(200, admin.json("POST", "/admin/api/configuration/youtube", Map.of("action", "CLEAR")).statusCode());
                    var bDisabled = findFollow(userB.get(GUILD_B_PATH), ONE);
                    assertEquals("DISABLED", bDisabled.path("status").asString());
                    assertTrue(bDisabled.path("problem").isNull());

                    subscriptions.requestPending();
                    assertTrue(youtube.requests.stream().anyMatch(r -> "unsubscribe".equals(r.mode()) && r.callback().equals(aOne.callback())));
                    assertTrue(youtube.requests.stream().anyMatch(r -> "unsubscribe".equals(r.mode()) && r.callback().equals(aTwoReadded.callback())));
                    assertEquals(200, userA.confirmUnsubscribe(aOne).statusCode());
                    assertEquals(200, userA.confirmUnsubscribe(aTwoReadded).statusCode());

                    // Re-enable YouTube, complete Guild A departure, re-enroll Guild A, add @two with short lease,
                    // then perform #88 Guild replacement (111 -> 333) and verify cleanup is scheduled and survives restart.
                    assertEquals(200, admin.json("POST", "/admin/api/configuration/youtube",
                            Map.of("action", "REPLACE", "value", API_KEY)).statusCode());
                    // Let GuildProgress finish leaving 111, then simulate re-inviting the bot so 101 can re-enroll 111 and replace it with 333.
                    invokeGuildProgress(app);
                    discord.guildOwners.put("111", "101");

                    discord.discovery = "[{\"id\":\"111\",\"name\":\"First\",\"owner\":true},{\"id\":\"333\",\"name\":\"Third\",\"owner\":true}]";
                    try (var userAReplace = new Browser("http://127.0.0.1:" + publicPort)) {
                        String secondEnrollmentA = userAReplace.enroll("101", "111");
                        routing.membership("111", true);
                        assertEquals(200, userAReplace.add(GUILD_A_PATH, secondEnrollmentA, "@two", "602", "Before replace", null).statusCode());
                        subscriptions.requestPending();
                        replaceSub = youtube.requests.stream()
                                .filter(r -> "subscribe".equals(r.mode()) && r.topic().endsWith(TWO)
                                        && !r.callback().equals(aTwo.callback()) && !r.callback().equals(aTwoReadded.callback()))
                                .findFirst().orElseThrow();
                        assertEquals(200, userAReplace.confirmSubscribe(replaceSub, 600).statusCode());

                        // Trigger #88 Guild replacement (111 -> 333): immediately stops 111's YouTube source and queues cleanup.
                        assertEquals(204, userAReplace.postForm("/dashboard/api/guilds/prepare", Map.of("id", "333")).statusCode());
                        String attempt = JSON.readTree(userAReplace.get("/dashboard/api/guilds").body())
                                .path("preparation").path("attempt").asString();
                        userAReplace.authenticate("/dashboard/api/reauthenticate", "101");
                        assertEquals(204, userAReplace.postForm("/dashboard/api/guilds/confirm", Map.of("attempt", attempt)).statusCode());
                        assertEquals(404, userAReplace.feed(replaceSub, TWO, "afterrep001", replaceSub.secret()).statusCode());
                    }
                }
            }

            // Restart while replacement cleanup is pending and hub never verifies unsubscribe:
            // cleanup retries, then retires automatically once old 600s lease expires.
            try (var restarted = startApp(postgres, discord, youtube, clock, gateway, publicPort, adminPort, true)) {
                try (var admin = new Browser("http://127.0.0.1:" + adminPort)) {
                    assertEquals(204, admin.postForm("/admin/api/login",
                            Map.of("username", "test-admin", "password", "isolated test passphrase")).statusCode());

                    var subscriptions = restarted.getBean(YouTubeSubscriptions.class);
                    subscriptions.requestPending();
                    assertTrue(youtube.requests.stream()
                            .anyMatch(r -> "unsubscribe".equals(r.mode()) && r.callback().equals(replaceSub.callback())));
                    var healthPending = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals(1, healthPending.path("pendingCleanups").asInt());

                    // Advance past the 600s lease expiry without confirming unsubscribe: cleanup retires cleanly.
                    clock.set(clock.instant().plusSeconds(601));
                    subscriptions.requestPending();
                    var healthRetired = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals(0, healthRetired.path("pendingCleanups").asInt());
                    assertEquals(0, healthRetired.path("failingCleanups").asInt());
                }
            }
        }
    }

    @Test
    void originChangeRotatesCallbacksPreservesInitialUploadCutoffAndCleansUpSupersededUrls() throws Exception {
        var clock = new TestClock();
        var gateway = new FakeDiscord();
        try (var postgres = new PostgreSQLContainer("postgres:17-alpine");
             var discord = new ProviderTestServer();
             var youtube = new FakeYouTube()) {
            postgres.start();
            seedDiscord(discord);

            int publicPort;
            int adminPort;
            HubRequest newOne;
            HubRequest newTwo;

            try (var app = startApp(postgres, discord, youtube, clock, gateway, 0, 0, false)) {
                publicPort = publicPort(app);
                adminPort = adminPort(app);
                String origin1 = "http://127.0.0.1:" + publicPort;
                String origin2 = "http://localhost:" + publicPort;

                try (var admin = new Browser("http://127.0.0.1:" + adminPort);
                     var userA = new Browser(origin1)) {
                    configureInstallation(admin, origin1);
                    String enrollmentA = userA.enroll("101", "111");
                    app.getBean(ConfiguredGuilds.class).membership("111", true);

                    // Add @one (will be verified at START) and @two (will be pending with requested_at != null, never verified).
                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@one", "601", "One", null).statusCode());
                    assertEquals(200, userA.add(GUILD_A_PATH, enrollmentA, "@two", "602", "Two", null).statusCode());
                    var subscriptions = app.getBean(YouTubeSubscriptions.class);
                    subscriptions.requestPending();
                    var oldOne = youtube.requests.stream().filter(r -> r.topic().endsWith(ONE)).findFirst().orElseThrow();
                    var oldTwo = youtube.requests.stream().filter(r -> r.topic().endsWith(TWO)).findFirst().orElseThrow();
                    assertEquals(200, userA.confirmSubscribe(oldOne, 7200).statusCode());

                    // Queue an upcoming stream on @one BEFORE origin change.
                    youtube.video("rebindlive1", ONE, "upcoming", START.plusSeconds(10), START.plusSeconds(600));
                    assertEquals(204, userA.feed(oldOne, ONE, "rebindlive1", oldOne.secret()).statusCode());
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(0, gateway.content("601").size());

                    // Change public base URL from origin1 -> origin2 at START + 600s.
                    clock.set(START.plusSeconds(600));
                    var updateUrl = admin.json("POST", "/admin/api/configuration/deployment", Map.of("publicUrl", origin2));
                    assertEquals(200, updateUrl.statusCode(), updateUrl::body);

                    // Superseded old callback immediately stops accepting webhooks and subscribe challenges.
                    assertEquals(404, userA.feed(oldOne, ONE, "stalevid001", oldOne.secret()).statusCode());
                    assertEquals(404, userA.confirmSubscribe(oldOne, 7200).statusCode());
                    assertEquals(404, userA.confirmSubscribe(oldTwo, 7200).statusCode());

                    // Guild dashboard shows both sources as Setting up (PENDING) with no error.
                    assertEquals("PENDING", findFollow(userA.get(GUILD_A_PATH), ONE).path("status").asString());
                    assertEquals("PENDING", findFollow(userA.get(GUILD_A_PATH), TWO).path("status").asString());

                    // Already-queued upcoming stream on @one STILL delivers during origin rebind (Q8).
                    youtube.video("rebindlive1", ONE, "live", START.plusSeconds(10), START.plusSeconds(600));
                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(1, gateway.content("601").size());
                    assertTrue(gateway.content("601").getLast().contains("rebindlive1"));

                    // Reconcile: unsubscribes both superseded old callbacks and subscribes rotated callbacks on origin2.
                    youtube.requests.clear();
                    subscriptions.requestPending();
                    assertTrue(youtube.requests.stream().anyMatch(r -> "unsubscribe".equals(r.mode()) && r.callback().equals(oldOne.callback())));
                    assertTrue(youtube.requests.stream().anyMatch(r -> "unsubscribe".equals(r.mode()) && r.callback().equals(oldTwo.callback())));
                    newOne = youtube.requests.stream().filter(r -> "subscribe".equals(r.mode()) && r.topic().endsWith(ONE)).findFirst().orElseThrow();
                    newTwo = youtube.requests.stream().filter(r -> "subscribe".equals(r.mode()) && r.topic().endsWith(TWO)).findFirst().orElseThrow();
                    assertTrue(newOne.callback().startsWith(origin2 + "/api/webhooks/youtube/"));
                    assertTrue(newTwo.callback().startsWith(origin2 + "/api/webhooks/youtube/"));
                    assertNotEquals(oldOne.callback().substring(oldOne.callback().lastIndexOf('/')),
                            newOne.callback().substring(newOne.callback().lastIndexOf('/')));
                    assertNotEquals(oldOne.secret(), newOne.secret());

                    // Complete old cleanups and verify new-origin callbacks.
                    assertEquals(200, userA.confirmUnsubscribe(oldOne).statusCode());
                    assertEquals(200, userA.confirmUnsubscribe(oldTwo).statusCode());
                    assertEquals(200, userA.confirmSubscribe(newOne, 7200).statusCode());
                    assertEquals(200, userA.confirmSubscribe(newTwo, 7200).statusCode());

                    // @one's Initial upload cutoff stayed at START (NOT shifted to START + 600s)!
                    youtube.video("midrebind01", ONE, "none", START.plusSeconds(30), null);
                    youtube.video("precutoff01", ONE, "none", START.minusSeconds(1), null);
                    assertEquals(204, userA.feed(newOne, ONE, "midrebind01", newOne.secret()).statusCode());
                    assertEquals(204, userA.feed(newOne, ONE, "precutoff01", newOne.secret()).statusCode());

                    // @two was never verified before origin change, so its Initial upload cutoff is START + 600s.
                    youtube.video("twobefore01", TWO, "none", START.plusSeconds(30), null);
                    youtube.video("twoafter001", TWO, "none", START.plusSeconds(601), null);
                    assertEquals(204, userA.feed(newTwo, TWO, "twobefore01", newTwo.secret()).statusCode());
                    assertEquals(204, userA.feed(newTwo, TWO, "twoafter001", newTwo.secret()).statusCode());

                    app.getBean(YouTubeDeliveryWorker.class).processDue();
                    assertEquals(2, gateway.content("601").size());
                    assertTrue(gateway.content("601").getLast().contains("midrebind01"));
                    assertEquals(1, gateway.content("602").size());
                    assertTrue(gateway.content("602").getLast().contains("twoafter001"));

                    var healthAfter = JSON.readTree(admin.get("/admin/api/youtube/subscriptions").body());
                    assertEquals("HEALTHY", healthAfter.path("status").asString());
                    assertEquals(2, healthAfter.path("activeSubscriptions").asInt());
                    assertEquals(0, healthAfter.path("pendingCleanups").asInt());
                }
            }

            // Restart after origin change: new-origin callbacks remain active and deliver normally.
            try (var restarted = startApp(postgres, discord, youtube, clock, gateway, publicPort, adminPort, true);
                 var client = new Browser("http://localhost:" + publicPort)) {
                restarted.getBean(ConfiguredGuilds.class).membership("111", true);
                youtube.video("afterboot01", ONE, "none", START.plusSeconds(605), null);
                assertEquals(204, client.feed(newOne, ONE, "afterboot01", newOne.secret()).statusCode());
                restarted.getBean(YouTubeDeliveryWorker.class).processDue();
                assertEquals(3, gateway.content("601").size());
                assertTrue(gateway.content("601").getLast().contains("afterboot01"));
            }
        }
    }

    private static void invokeGuildProgress(ConfigurableApplicationContext app) throws Exception {
        var progress = app.getBean("guildProgress");
        var resume = progress.getClass().getDeclaredMethod("resume");
        resume.setAccessible(true);
        resume.invoke(progress);
    }

    private static void seedDiscord(ProviderTestServer discord) {
        discord.guildOwners.putAll(Map.of("111", "101", "222", "202"));
        discord.guildChannels.put("111", """
                [{"id":"601","guild_id":"111","type":0,"name":"uploads"},
                 {"id":"602","guild_id":"111","type":5,"name":"streams"}]
                """);
        discord.guildChannels.put("222", "[{\"id\":\"701\",\"guild_id\":\"222\",\"type\":0,\"name\":\"second\"}]");
        discord.guildRoles.put("111", "[{\"id\":\"501\",\"name\":\"Viewers\",\"position\":1}]");
    }

    private static ConfigurableApplicationContext startApp(PostgreSQLContainer postgres, ProviderTestServer discord,
                                                           FakeYouTube youtube, TestClock clock, FakeDiscord gateway,
                                                           int publicPort, int adminPort, boolean waitForDiscord) throws InterruptedException {
        var jda = mock(JDA.class);
        var discordStarted = new CountDownLatch(1);
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            discord.register(generic);
            generic.registerBean("youtubeLifecycleClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            generic.registerBean("youtubeLifecycleDiscord", YouTubeDiscordGateway.class, () -> gateway, bean -> bean.setPrimary(true));
            generic.registerBean("youtubeLifecycleScheduler", ThreadPoolTaskScheduler.class,
                    TestScheduler::new, bean -> bean.setPrimary(true));
            generic.registerBean("youtubeLifecycleFactory", DiscordGatewayFactory.class, () -> (_, _) -> {
                var builder = mock(JDABuilder.class, RETURNS_SELF);
                when(builder.build()).thenAnswer(_ -> {
                    discordStarted.countDown();
                    return jda;
                });
                return builder;
            }, bean -> bean.setPrimary(true));
        });
        var context = application.run(
                "--server.port=" + publicPort,
                "--installation.admin.port=" + adminPort,
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--dashboard.discord.api-base=" + discord.endpoint() + "/discord",
                "--dashboard.discord.authorize-base=" + discord.endpoint() + "/discord",
                "--dashboard.youtube.api-base=" + youtube.origin(),
                "--dashboard.youtube.hub=" + youtube.origin() + "/hub");
        if (waitForDiscord) {
            assertTrue(discordStarted.await(10, TimeUnit.SECONDS), "DiscordLifecycle did not start after restart");
        }
        return context;
    }

    private static int publicPort(ConfigurableApplicationContext app) {
        return ((TomcatWebServer) ((WebServerApplicationContext) app).getWebServer()).getPort();
    }

    private static int adminPort(ConfigurableApplicationContext app) {
        var server = (TomcatWebServer) ((WebServerApplicationContext) app).getWebServer();
        return Arrays.stream(server.getTomcat().getService().findConnectors())
                .mapToInt(Connector::getLocalPort)
                .filter(port -> port != server.getPort())
                .findFirst()
                .orElseThrow();
    }

    private static void configureInstallation(Browser admin, String origin) throws Exception {
        assertEquals(204, admin.postForm("/admin/api/claim",
                Map.of("username", "test-admin", "password", "isolated test passphrase")).statusCode());
        assertEquals(200, admin.json("POST", "/admin/api/setup/deployment", Map.of("publicUrl", origin)).statusCode());
        assertEquals(200, admin.json("POST", "/admin/api/setup/providers", JSON.readTree("""
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"test-bot-token"},
                            "oauthEnabled":true,"clientId":"test-client","clientSecret":{"action":"REPLACE","value":"test-secret"}},
                 "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """)).statusCode());
        assertEquals(200, admin.json("POST", "/admin/api/setup/storage", JSON.readTree("""
                {"enabled":false,"endpoint":"","bucket":"","region":"us-east-1",
                 "accessKey":{"action":"KEEP"},"secretKey":{"action":"KEEP"}}
                """)).statusCode());
        var response = admin.json("POST", "/admin/api/configuration/youtube", Map.of("action", "REPLACE", "value", API_KEY));
        assertEquals(200, response.statusCode());
    }

    private static JsonNode findFollow(HttpResponse<String> response, String channel) {
        assertEquals(200, response.statusCode(), response.body());
        for (var item : JSON.readTree(response.body()).path("follows")) {
            if (channel.equals(item.path("channelId").asString())) return item;
        }
        throw new AssertionError("Missing source " + channel);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parameters(String encoded) {
        var fields = new LinkedHashMap<String, String>();
        if (encoded == null || encoded.isBlank()) return fields;
        for (var pair : encoded.split("&")) {
            var parts = pair.split("=", 2);
            fields.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "");
        }
        return fields;
    }

    private static final class Browser implements AutoCloseable {
        private final String origin;
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        Browser(String origin) {
            this.origin = origin;
        }

        String enroll(String actor, String guild) throws Exception {
            authenticate("/dashboard/api/sign-in", actor);
            assertEquals(204, postForm("/dashboard/api/guilds/prepare", Map.of("id", guild)).statusCode());
            String attempt = JSON.readTree(get("/dashboard/api/guilds").body())
                    .path("preparation").path("attempt").asString();
            assertEquals(204, postForm("/dashboard/api/guilds/confirm", Map.of("attempt", attempt)).statusCode());
            return JSON.readTree(get("/dashboard/api/guilds").body()).path("current").path("enrollment").asString();
        }

        void authenticate(String path, String actor) throws Exception {
            var signIn = postForm(path, Map.of());
            assertEquals(303, signIn.statusCode());
            String state = parameters(URI.create(signIn.headers().firstValue("Location").orElseThrow()).getRawQuery()).get("state");
            assertEquals(303, get("/dashboard/oauth/discord/callback?code=" + actor + "&state=" + encode(state)).statusCode());
        }

        HttpResponse<String> add(String path, String enrollment, String source, String destination,
                                 String message, @Nullable String role) throws Exception {
            var payload = new LinkedHashMap<String, Object>();
            payload.put("enrollment", enrollment);
            payload.put("source", source);
            payload.put("destinationId", destination);
            payload.put("message", message);
            payload.put("roleId", role);
            return json("POST", path, payload);
        }

        HttpResponse<String> get(String path) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(origin + path)).GET().build());
        }

        HttpResponse<String> postForm(String path, Map<String, String> fields) throws Exception {
            String form = fields.entrySet().stream()
                    .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                    .collect(Collectors.joining("&"));
            return request("POST", path, "application/x-www-form-urlencoded", form);
        }

        HttpResponse<String> json(String method, String path, @Nullable Object body) throws Exception {
            return request(method, path, "application/json", body == null ? "" : JSON.writeValueAsString(body));
        }

        HttpResponse<String> rawPost(String path, String body) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(origin + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build());
        }

        private HttpResponse<String> request(String method, String path, String type, String body) throws Exception {
            var session = get((path.startsWith("/admin/") ? "/admin/api" : "/dashboard/api") + "/session");
            String csrf = session.statusCode() == 200
                    ? JSON.readTree(session.body()).path("csrfToken").asString()
                    : "missing";
            return send(HttpRequest.newBuilder(URI.create(origin + path))
                    .header("X-CSRF-TOKEN", csrf)
                    .header("Content-Type", type)
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .build());
        }

        HttpResponse<String> confirmSubscribe(HubRequest sub, long leaseSeconds) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(sub.callback()
                    + "?hub.mode=subscribe&hub.challenge=sub_ok&hub.lease_seconds=" + leaseSeconds
                    + "&hub.topic=" + encode(sub.topic()))).GET().build());
        }

        HttpResponse<String> confirmUnsubscribe(HubRequest sub) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(sub.callback()
                    + "?hub.mode=unsubscribe&hub.challenge=unsub_ok&hub.topic=" + encode(sub.topic()))).GET().build());
        }

        HttpResponse<String> deny(HubRequest sub) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(sub.callback()
                    + "?hub.mode=denied&hub.topic=" + encode(sub.topic()) + "&hub.reason=rate_limited")).GET().build());
        }

        HttpResponse<String> feed(HubRequest sub, String channel, String videoId, @Nullable String key) throws Exception {
            String raw = """
                    <feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">
                      <link rel="self" href="%s"/><entry><yt:videoId>%s</yt:videoId><yt:channelId>%s</yt:channelId></entry>
                    </feed>
                    """.formatted(sub.topic(), videoId, channel);
            var mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec((key == null ? "" : key).getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] body = raw.getBytes(StandardCharsets.UTF_8);
            String signature = "sha1=" + HexFormat.of().formatHex(mac.doFinal(body));
            return send(HttpRequest.newBuilder(URI.create(sub.callback()))
                    .header("Content-Type", "application/atom+xml")
                    .header("X-Hub-Signature", signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build());
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }

        @Override public void close() { http.close(); }
    }

    private record HubRequest(String mode, String callback, String topic, @Nullable String secret) {}

    private static final class FakeYouTube implements AutoCloseable {
        final HttpServer server;
        final List<HubRequest> requests = new CopyOnWriteArrayList<>();
        final Map<String, Map<String, Object>> videos = new ConcurrentHashMap<>();
        volatile int subscribeStatus = 202;
        volatile int unsubscribeStatus = 202;

        FakeYouTube() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Thread::startVirtualThread);
            server.createContext("/channels", exchange -> {
                var params = parameters(exchange.getRequestURI().getRawQuery());
                String handle = params.get("forHandle");
                if ("@one".equals(handle) || ONE.equals(params.get("id"))) {
                    respond(exchange, Map.of("items", List.of(Map.of("id", ONE, "snippet", Map.of("customUrl", "@one")))));
                    return;
                }
                String id = params.getOrDefault("id", "@two".equals(handle) ? TWO : ONE);
                respond(exchange, Map.of("items", List.of(Map.of("id", id, "snippet", Map.of("customUrl", "@two")))));
            });
            server.createContext("/videos", exchange -> {
                var params = parameters(exchange.getRequestURI().getRawQuery());
                var ids = List.of(params.get("id").split(","));
                var selected = ids.stream().filter(videos::containsKey).map(videos::get).toList();
                respond(exchange, Map.of("items", selected));
            });
            server.createContext("/hub", exchange -> {
                try (exchange) {
                    var fields = parameters(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    String mode = fields.getOrDefault("hub.mode", "");
                    requests.add(new HubRequest(mode, fields.get("hub.callback"), fields.get("hub.topic"), fields.get("hub.secret")));
                    int status = switch (mode) {
                        case "subscribe" -> subscribeStatus;
                        case "unsubscribe" -> unsubscribeStatus;
                        default -> 400;
                    };
                    exchange.sendResponseHeaders(status, -1);
                }
            });
            server.start();
        }

        String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        void video(String id, String channel, String kind, Instant published, @Nullable Instant scheduled) {
            var record = new LinkedHashMap<String, Object>();
            record.put("id", id);
            record.put("snippet", Map.of("channelId", channel, "liveBroadcastContent", kind, "publishedAt", published.toString()));
            record.put("contentDetails", Map.of("duration", "PT42S"));
            record.put("status", Map.of("privacyStatus", "public"));
            if (scheduled != null) record.put("liveStreamingDetails", Map.of("scheduledStartTime", scheduled.toString()));
            videos.put(id, record);
        }

        private static void respond(HttpExchange exchange, Object body) throws IOException {
            try (exchange) {
                if (!API_KEY.equals(exchange.getRequestHeaders().getFirst("X-Goog-Api-Key"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] json = JSON.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
            }
        }

        @Override public void close() { server.stop(0); }
    }

    private static final class FakeDiscord implements YouTubeDiscordGateway {
        final List<Send> sends = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<SendResult> send(String guildId, String destination, String content, @Nullable String role) {
            sends.add(new Send(destination, content));
            return CompletableFuture.completedFuture(new SendResult.Sent("123456"));
        }

        List<String> content(String destination) {
            return sends.stream().filter(s -> s.destination().equals(destination)).map(Send::content).toList();
        }

        @Override
        public @Nullable String findRecent(String guildId, String destination, String url, Instant since) {
            return null;
        }
    }

    private record Send(String destination, String content) {}

    private static final class TestClock extends Clock {
        private volatile Instant now = START;
        void set(Instant value) { now = value; }
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    private static final class TestScheduler extends ThreadPoolTaskScheduler {
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) { return mock(ScheduledFuture.class); }
        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant start, Duration delay) { return mock(ScheduledFuture.class); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) { return mock(ScheduledFuture.class); }
        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant start, Duration period) { return mock(ScheduledFuture.class); }
    }
}
