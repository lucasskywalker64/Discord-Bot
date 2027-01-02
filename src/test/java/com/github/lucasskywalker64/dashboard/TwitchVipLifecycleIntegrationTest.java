package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.discord.DiscordListener;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.installation.ProviderTestServer.ChatResponse;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.checkin.CheckInConstants;
import com.github.lucasskywalker64.twitch.checkin.TwitchChatOutboxWorker;
import com.github.lucasskywalker64.twitch.checkin.TwitchRedemptionRepository;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipWorker;
import com.github.lucasskywalker64.twitch.eventsub.EventSubReconciler;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier;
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
import org.flywaydb.core.Flyway;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class TwitchVipLifecycleIntegrationTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated vip passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String TWITCH_CLIENT_ID = "twitch-client";
    private static final String TWITCH_CLIENT_SECRET = "twitch-secret";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String ADMIN_A = "105";
    private static final String OWNER_B = "202";
    private static final long LONG_TOKEN_TTL = Duration.ofDays(365).toSeconds();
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
    void grantExtendExpireExclusionsAndUnverifiableEligibilityRetry() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-ci","title":"Daily Check-In","cost":100,"is_enabled":true,"is_paused":false}
                """);
        providers.twitchVips("5001").add("u-perm-vip");
        providers.twitchModerators("5001").add("u-mod");

        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingA = linkAndConfirm(app, ownerA, "link", "code-s5001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001");
            app.context.getBean(EventSubReconciler.class).reconcileNow();

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-ci", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 2, "durationDays", 7)).statusCode());

            String secret = webhookSecret(app);
            var vipRepo = app.context.getBean(TwitchVipRepository.class);
            var vipWorker = app.context.getBean(TwitchVipWorker.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // 1. Redemption 1 -> ordinary count message, no VIP.
            sendRedemption(app, secret, "m1", "r1", "5001", "rew-ci", "Daily Check-In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertFalse(providers.twitchVips("5001").contains("u1"));
            assertTrue(vipRepo.findManagedVip("5001", "u1").isEmpty());
            assertTrue(lastChatBody().contains("@Alice has redeemed \\\"Daily Check-In\\\" 1 time!"));

            // 2. Redemption 2 (qualifying multiple!) -> grants VIP for 7 days and sends production VIP-earned message!
            Instant grantTime = clock.instant();
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "m2", "r2", "5001", "rew-ci", "Daily Check-In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u1"));
            var granted = vipRepo.findManagedVip("5001", "u1").orElseThrow();
            assertEquals(grantTime.plus(Duration.ofDays(7)), granted.expiresAt());
            assertEquals(1, providers.twitchChatRequests().size());
            assertTrue(lastChatBody().contains(
                    "@Alice has reached 2 Daily Check-In redeems and earned VIP for 7 days!"), lastChatBody());

            // 3. After 2 days, redemptions 3 & 4 -> extends from max(now, currentExpiry) = grantTime + 14d!
            clock.advance(Duration.ofDays(2));
            long postCallsBeforeExtend = countVipRequests("POST");
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "m3", "r3", "5001", "rew-ci", "Daily Check-In", "u1", "alice", "Alice");
            sendRedemption(app, secret, "m4", "r4", "5001", "rew-ci", "Daily Check-In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(postCallsBeforeExtend, countVipRequests("POST"));
            var extended = vipRepo.findManagedVip("5001", "u1").orElseThrow();
            assertEquals(grantTime.plus(Duration.ofDays(14)), extended.expiresAt());
            assertTrue(providers.twitchChatRequests().stream().anyMatch(c -> c.body().contains(
                    "@Alice has reached 4 Daily Check-In redeems and earned VIP for 7 days!")));

            // 4. Exclusions: broadcaster, moderator, and existing unmanaged VIP never receive/lose VIP.
            providers.clearTwitchChatRequests();
            for (int i = 1; i <= 2; i++) {
                sendRedemption(app, secret, "mb-" + i, "rb-" + i, "5001", "rew-ci", "Daily Check-In",
                        "5001", "streamer_a", "StreamerA");
                sendRedemption(app, secret, "mm-" + i, "rm-" + i, "5001", "rew-ci", "Daily Check-In",
                        "u-mod", "moduser", "ModUser");
                sendRedemption(app, secret, "mv-" + i, "rv-" + i, "5001", "rew-ci", "Daily Check-In",
                        "u-perm-vip", "permvip", "PermVip");
            }
            drainAll(vipWorker, outboxWorker, db);
            assertFalse(providers.twitchVips("5001").contains("5001"));
            assertFalse(providers.twitchVips("5001").contains("u-mod"));
            assertTrue(providers.twitchVips("5001").contains("u-perm-vip"));
            assertTrue(vipRepo.findManagedVip("5001", "5001").isEmpty());
            assertTrue(vipRepo.findManagedVip("5001", "u-mod").isEmpty());
            assertTrue(vipRepo.findManagedVip("5001", "u-perm-vip").isEmpty());
            assertTrue(providers.twitchChatRequests().stream()
                    .noneMatch(c -> c.body().contains("earned VIP")));

            // 5. Unverifiable eligibility (transient 503 on moderators check): sends ordinary reply once,
            //    retries automatically, and grants on recovery without duplicating chat reply!
            AtomicInteger modFailures = new AtomicInteger(0);
            providers.twitchModeratorsHandler = _ -> modFailures.incrementAndGet() == 1
                    ? new ChatResponse(503, "{\"status\":503,\"message\":\"down\"}")
                    : null;
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "mu-1", "ru-1", "5001", "rew-ci", "Daily Check-In", "u2", "bob", "Bob");
            sendRedemption(app, secret, "mu-2", "ru-2", "5001", "rew-ci", "Daily Check-In", "u2", "bob", "Bob");
            awaitTaskAttempts(db, "ru-2", 1);
            outboxWorker.processOnce();
            awaitPendingOutbox(db, 0);
            assertFalse(providers.twitchVips("5001").contains("u2"));
            assertEquals(2, providers.twitchChatRequests().size());
            assertTrue(providers.twitchChatRequests().stream()
                    .anyMatch(c -> c.body().contains("@Bob has redeemed \\\"Daily Check-In\\\" 2 times!")));

            // Dashboard surfaces pending retry state while waiting (re-sign-in after 2-day clock jump).
            ownerA = signIn(app, OWNER_A);
            JsonNode retryView = JSON.readTree(ownerA.get(app.publicUri(pathA)).body());
            assertEquals("RETRYING", retryView.path("vipStatus").path("status").asString());
            assertEquals(1, retryView.path("vipStatus").path("pendingGrantRetries").asInt());

            // Advance past backoff -> retry succeeds, grants VIP, does NOT send a duplicate chat reply!
            clock.advance(Duration.ofSeconds(10));
            vipWorker.processOnce();
            outboxWorker.processOnce();
            assertTrue(providers.twitchVips("5001").contains("u2"));
            assertTrue(vipRepo.findManagedVip("5001", "u2").isPresent());
            assertEquals(2, providers.twitchChatRequests().size());

            // 6. Advance to expiry of u1 (14 days from grantTime) -> u1 removed, unmanaged u-perm-vip untouched!
            clock.advance(Duration.ofDays(12));
            vipWorker.processOnce();
            assertFalse(providers.twitchVips("5001").contains("u1"));
            assertTrue(vipRepo.findManagedVip("5001", "u1").isEmpty());
            assertTrue(providers.twitchVips("5001").contains("u-perm-vip"));

            // 7. Overdue managed VIP extended BEFORE expiry runs -> extends from max(now, currentExpiry) = now + 7d!
            Instant overdueBase = clock.instant();
            sendRedemption(app, secret, "mov-1", "rov-1", "5001", "rew-ci", "Daily Check-In", "u3", "carol", "Carol");
            sendRedemption(app, secret, "mov-2", "rov-2", "5001", "rew-ci", "Daily Check-In", "u3", "carol", "Carol");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(overdueBase.plus(Duration.ofDays(7)),
                    vipRepo.findManagedVip("5001", "u3").orElseThrow().expiresAt());
            // Advance 10 days (3 days past expiry) without running expiry yet, then earn another qualifying threshold.
            clock.advance(Duration.ofDays(10));
            Instant extendWhileOverdueAt = clock.instant();
            sendRedemption(app, secret, "mov-3", "rov-3", "5001", "rew-ci", "Daily Check-In", "u3", "carol", "Carol");
            sendRedemption(app, secret, "mov-4", "rov-4", "5001", "rew-ci", "Daily Check-In", "u3", "carol", "Carol");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(extendWhileOverdueAt.plus(Duration.ofDays(7)),
                    vipRepo.findManagedVip("5001", "u3").orElseThrow().expiresAt());
            assertTrue(providers.twitchVips("5001").contains("u3"));
        }
    }

    @Test
    void retainedFirstCountsConfigEditsDisableRemoveSwitchManualRemovalAndDiscordControls() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-1","title":"Check In","cost":100,"is_enabled":true,"is_paused":false}
                """);

        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingA = linkAndConfirm(app, ownerA, "link", "code-s5001");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001");
            app.context.getBean(EventSubReconciler.class).reconcileNow();
            app.context.getBean(ConfiguredGuilds.class).membership(GUILD_A, true);

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            String secret = webhookSecret(app);
            var vipRepo = app.context.getBean(TwitchVipRepository.class);
            var vipWorker = app.context.getBean(TwitchVipWorker.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var db = app.context.getBean(JdbcTemplate.class);
            var listener = app.context.getBean(DiscordListener.class);

            // Browser permission, CSRF, provider-ID, and FIRST+vipEnabled validation checks:
            var ownerB = signIn(app, OWNER_B);
            assertEquals(403, ownerB.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-1", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 2, "durationDays", 5)).statusCode());
            assertEquals(403, ownerA.postJsonWithoutCsrf(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-1", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 2, "durationDays", 5)).statusCode());
            assertEquals(400, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-1", "mode", "FIRST", "vipEnabled", true)).statusCode());
            assertEquals(400, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-1", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 2, "durationDays", 5,
                    "broadcasterId", "5001")).statusCode());

            // 1. Add reward in FIRST mode and accumulate 9 redemptions -> no VIP.
            var addedFirst = ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-1", "mode", "FIRST"));
            assertEquals(200, addedFirst.statusCode(), addedFirst::body);
            int version = rewardVersion(JSON.readTree(addedFirst.body()), "rew-1");
            for (int i = 1; i <= 9; i++) {
                sendRedemption(app, secret, "mf-" + i, "rf-" + i, "5001", "rew-1", "Check In",
                        "u1", "alice", "Alice");
            }
            drainAll(vipWorker, outboxWorker, db);
            assertFalse(providers.twitchVips("5001").contains("u1"));

            // 2. Switch to CHECK_IN (threshold 10, duration 5 days) -> no retroactive award;
            //    redemption 10 triggers VIP using retained FIRST count!
            clock.advance(Duration.ofSeconds(1));
            var toCheckIn = ownerA.putJson(app.publicUri(pathA + "/rew-1"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA, "version", version,
                    "mode", "CHECK_IN", "vipEnabled", true, "requiredCount", 10, "durationDays", 5));
            assertEquals(200, toCheckIn.statusCode(), toCheckIn::body);
            version = rewardVersion(JSON.readTree(toCheckIn.body()), "rew-1");
            vipWorker.processOnce();
            assertFalse(providers.twitchVips("5001").contains("u1"));

            Instant firstGrantTime = clock.instant();
            sendRedemption(app, secret, "mc-10", "rc-10", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u1"));
            Instant originalExpiry = vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt();
            assertEquals(firstGrantTime.plus(Duration.ofDays(5)), originalExpiry);

            // 3. Edit threshold & duration -> existing earned expiration date is PRESERVED!
            var edited = ownerA.putJson(app.publicUri(pathA + "/rew-1"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA, "version", version,
                    "mode", "CHECK_IN", "vipEnabled", true, "requiredCount", 2, "durationDays", 20));
            assertEquals(200, edited.statusCode(), edited::body);
            version = rewardVersion(JSON.readTree(edited.body()), "rew-1");
            assertEquals(originalExpiry, vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt());

            // 4. Manual VIP removal detection: streamer manually removes u1 on Twitch on day 1.
            clock.advance(Duration.ofDays(1));
            providers.twitchVips("5001").remove("u1");
            // Non-qualifying redemption 11 must NOT restore VIP!
            sendRedemption(app, secret, "mc-11", "rc-11", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertFalse(providers.twitchVips("5001").contains("u1"));

            // Next qualifying multiple (12) detects manual removal, clears stale record, and awards FRESH 20-day VIP
            // from now (NOT originalExpiry + 20d)!
            Instant freshGrantTime = clock.instant();
            sendRedemption(app, secret, "mc-12", "rc-12", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u1"));
            Instant freshExpiry = vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt();
            assertEquals(freshGrantTime.plus(Duration.ofDays(20)), freshExpiry);

            // 5. Disable VIP via Discord /twitch checkin edit vip:false -> stops new awards/extensions
            //    while previously earned VIP still expires normally!
            ActionRow editRow = dispatchSlashComponents(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    "edit", "CHECK_IN", Boolean.FALSE);
            StringSelectMenu editMenu = (StringSelectMenu) editRow.getComponents().getFirst();
            Modal editModal = dispatchSelectModal(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    editMenu.getCustomId(), List.of("rew-1"));
            String editReply = dispatchModalDeferredReply(listener, GUILD_A, OWNER_A, ADMIN_A, true,
                    editModal.getId(), "2", "20");
            assertTrue(editReply.contains("VIP: disabled"), editReply);

            MessageEmbed listEmbed = dispatchSlashEmbed(listener, GUILD_A, OWNER_A, ADMIN_A, true, "list");
            assertTrue(listEmbed.getFields().getFirst().getValue().contains("VIP: Disabled"));

            // Qualifying redemptions 13 & 14 while VIP disabled -> ordinary count reply only, expiry unchanged!
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "mc-13", "rc-13", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            sendRedemption(app, secret, "mc-14", "rc-14", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(freshExpiry, vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt());
            assertTrue(providers.twitchChatRequests().stream().noneMatch(c -> c.body().contains("earned VIP")));

            // Switch reward to FIRST -> stops new awards/extensions, previously earned VIP still expires!
            ownerA = signIn(app, OWNER_A);
            version = rewardVersion(JSON.readTree(ownerA.get(app.publicUri(pathA)).body()), "rew-1");
            var backToFirst = ownerA.putJson(app.publicUri(pathA + "/rew-1"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA, "version", version,
                    "mode", "FIRST"));
            assertEquals(200, backToFirst.statusCode(), backToFirst::body);
            sendRedemption(app, secret, "mc-15", "rc-15", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            sendRedemption(app, secret, "mc-16", "rc-16", "5001", "rew-1", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(freshExpiry, vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt());

            // Remove reward completely -> previously earned VIP STILL expires at freshExpiry!
            version = rewardVersion(JSON.readTree(ownerA.get(app.publicUri(pathA)).body()), "rew-1");
            assertEquals(200, ownerA.delete(app.publicUri(pathA + "/rew-1?enrollment="
                    + enrollmentA + "&streamerBindingId=" + bindingA + "&version=" + version)).statusCode());
            clock.advance(Duration.ofDays(20));
            vipWorker.processOnce();
            assertFalse(providers.twitchVips("5001").contains("u1"));
            assertTrue(vipRepo.findManagedVip("5001", "u1").isEmpty());
        }
    }

    @Test
    void ambiguousGrantRecoveryRestartAndPermanentFailuresWithoutBacklog() throws Exception {
        providers.registerTwitchCode("code-s5001-initial", "access-v1", "refresh-v1", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s5001-full", "access-full-v1", "refresh-full-v1", 14400,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.registerTwitchRefresh("refresh-full-v1", "access-full-v2", "refresh-full-v2", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES, 200);
        providers.twitchCustomRewardsByBroadcasterId.put("5001", """
                {"id":"rew-ci","title":"Check In","cost":100,"is_enabled":true,"is_paused":false}
                """);

        String secret;
        Instant ambiguousGrantedAt;
        try (var app = startApp()) {
            configureInstallation(app);
            var ownerA = signIn(app, OWNER_A);
            String enrollmentA = enrollGuild(app, ownerA, GUILD_A);
            UUID bindingA = linkAndConfirm(app, ownerA, "link", "code-s5001-initial");
            assignChatAndConfirm(app, ownerA, "chat/streamer", "code-s5001-initial");
            app.context.getBean(EventSubReconciler.class).reconcileNow();

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-ci", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 1, "durationDays", 3)).statusCode());

            // 1. Simulate older/narrowed grant missing VIP_MANAGEMENT scopes -> surfaced in dashboard;
            //    grant fails cleanly without backlog while counting continues.
            var db = app.context.getBean(JdbcTemplate.class);
            db.update("""
                    UPDATE twitch_grant
                    SET scopes = 'channel:read:redemptions moderator:manage:shoutouts user:bot user:read:chat user:write:chat'
                    WHERE twitch_user_id = '5001'
                    """);
            JsonNode missingView = JSON.readTree(ownerA.get(app.publicUri(pathA)).body());
            assertFalse(missingView.path("streamer").path("vipManagementCapabilityReady").asBoolean());
            assertEquals("CAPABILITY_MISSING", missingView.path("vipStatus").path("status").asString());
            assertFalse(missingView.toString().contains("access-v1"));

            secret = webhookSecret(app);
            var vipWorker = app.context.getBean(TwitchVipWorker.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var redemptions = app.context.getBean(TwitchRedemptionRepository.class);

            sendRedemption(app, secret, "m-nocap", "r-nocap", "5001", "rew-ci", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(1, redemptions.findCount("5001", "rew-ci", "u1"));
            assertEquals("FAILED", db.queryForObject(
                    "SELECT state FROM twitch_vip_grant_task WHERE redemption_id = 'r-nocap'", String.class));
            assertFalse(providers.twitchVips("5001").contains("u1"));
            assertTrue(lastChatBody().contains("@Alice has redeemed \\\"Check In\\\" 1 time!"));

            // 2. Reauthorize with full scopes (including VIP_MANAGEMENT) -> capability ready!
            String reauthUrl = startTwitchFlow(app, ownerA, "reauthorize");
            assertEquals(303, ownerA.get(app.publicUri(twitchCallback(reauthUrl, "code-s5001-full"))).statusCode());
            JsonNode readyView = JSON.readTree(ownerA.get(app.publicUri(pathA)).body());
            assertTrue(readyView.path("streamer").path("vipManagementCapabilityReady").asBoolean());
            assertEquals("READY", readyView.path("vipStatus").path("status").asString());

            // 2b. Verify 401 token rejection triggers single-flight refresh and succeeds!
            providers.updateTwitchValidation("access-full-v1", TWITCH_CLIENT_ID, "5001", "streamer_a",
                    COMBINED_SCOPES, 0, 401);
            sendRedemption(app, secret, "m-ref", "r-ref", "5001", "rew-ci", "Check In", "u-ref", "ref", "Ref");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u-ref"));
            assertTrue(providers.twitchVipRequests.stream()
                    .anyMatch(r -> "Bearer access-full-v2".equals(r.authorization())));

            // 3. Exhausted VIP slots (422) -> reported in dashboard without credentials, skipped without backlog!
            providers.twitchVipHandler = req -> "POST".equals(req.method())
                    ? new ChatResponse(422, "{\"status\":422,\"message\":\"The broadcaster does not have any VIP slots available\"}")
                    : null;
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "m-full", "r-full", "5001", "rew-ci", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertEquals(2, redemptions.findCount("5001", "rew-ci", "u1"));
            assertEquals("FAILED", db.queryForObject(
                    "SELECT state FROM twitch_vip_grant_task WHERE redemption_id = 'r-full'", String.class));
            JsonNode fullView = JSON.readTree(ownerA.get(app.publicUri(pathA)).body());
            assertEquals("FAILED", fullView.path("vipStatus").path("status").asString());
            assertEquals("VIP_SLOTS_FULL", fullView.path("vipStatus").path("lastFailureCode").asString());
            assertFalse(fullView.toString().contains("access-full"));
            assertTrue(lastChatBody().contains("@Alice has redeemed \\\"Check In\\\" 2 times!"));

            // 4. Ambiguous/lost grant response: POST succeeds on Twitch (adds u2) AND returns 502!
            providers.twitchVipHandler = req -> {
                if ("POST".equals(req.method()) && req.query() != null && req.query().contains("user_id=u2")) {
                    providers.twitchVips("5001").add("u2");
                    return new ChatResponse(502, "{\"status\":502,\"message\":\"bad gateway\"}");
                }
                if ("POST".equals(req.method()) && req.query() != null && req.query().contains("user_id=u3")) {
                    // Lost response where Twitch did NOT grant VIP!
                    return new ChatResponse(502, "{\"status\":502,\"message\":\"bad gateway\"}");
                }
                return null;
            };
            ambiguousGrantedAt = clock.instant();
            providers.clearTwitchChatRequests();
            sendRedemption(app, secret, "m-amb1", "r-amb1", "5001", "rew-ci", "Check In", "u2", "bob", "Bob");
            sendRedemption(app, secret, "m-amb2", "r-amb2", "5001", "rew-ci", "Check In", "u3", "carol", "Carol");
            awaitTaskState(db, "r-amb1", "UNCERTAIN_GRANT");
            awaitTaskState(db, "r-amb2", "UNCERTAIN_GRANT");
            awaitTaskAttempts(db, "r-amb1", 1);
            awaitTaskAttempts(db, "r-amb2", 1);
            outboxWorker.processOnce();
            awaitPendingOutbox(db, 0);
            assertEquals(2, providers.twitchChatRequests().size());
            assertTrue(providers.twitchChatRequests().stream().noneMatch(c -> c.body().contains("earned VIP")));
        }

        // 5. Restart app against same PostgreSQL DB with Twitch healthy -> recovers both UNCERTAIN_GRANT tasks!
        providers.twitchVipHandler = null;
        clock.advance(Duration.ofSeconds(15));
        providers.clearTwitchChatRequests();
        try (var restarted = startApp()) {
            var vipRepo = restarted.context.getBean(TwitchVipRepository.class);
            var vipWorker = restarted.context.getBean(TwitchVipWorker.class);
            var outboxWorker = restarted.context.getBean(TwitchChatOutboxWorker.class);
            var db = restarted.context.getBean(JdbcTemplate.class);

            long postBeforeRecovery = countVipRequests("POST");
            vipWorker.processOnce();
            awaitPendingVipTasks(db, 0);
            outboxWorker.processOnce();
            awaitPendingOutbox(db, 0);

            // u2 was already VIP after verified precheck_not_vip=true -> assumed ownership WITHOUT duplicate POST!
            assertTrue(providers.twitchVips("5001").contains("u2"));
            var u2Managed = vipRepo.findManagedVip("5001", "u2").orElseThrow();
            assertEquals(ambiguousGrantedAt.plus(Duration.ofDays(3)), u2Managed.expiresAt());
            assertEquals("COMPLETED", db.queryForObject(
                    "SELECT state FROM twitch_vip_grant_task WHERE redemption_id = 'r-amb1'", String.class));

            // u3 was NOT VIP on follow-up -> retried POST once and granted!
            assertTrue(providers.twitchVips("5001").contains("u3"));
            assertTrue(vipRepo.findManagedVip("5001", "u3").isPresent());
            assertEquals(postBeforeRecovery + 1, countVipRequests("POST"));

            // Late retries NEVER duplicate chat announcements!
            assertEquals(0, providers.twitchChatRequests().size());

            // u2 expires cleanly after 3 days!
            clock.advance(Duration.ofDays(3));
            vipWorker.processOnce();
            assertFalse(providers.twitchVips("5001").contains("u2"));
            assertTrue(vipRepo.findManagedVip("5001", "u2").isEmpty());
        }
    }

    @Test
    void concurrentExpiryRacingExtensionTwoStreamerIsolationReplacementAndReconnection() throws Exception {
        providers.registerTwitchCode("code-s5001", "access-5001", "refresh-5001", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "5001", "streamer_a", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s6001", "access-6001", "refresh-6001", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "6001", "streamer_b", COMBINED_SCOPES);
        providers.registerTwitchCode("code-s7001", "access-7001", "refresh-7001", LONG_TOKEN_TTL,
                TWITCH_CLIENT_ID, "7001", "streamer_c", COMBINED_SCOPES);

        String rewardJson = """
                {"id":"rew-same","title":"Check In","cost":100,"is_enabled":true,"is_paused":false}
                """;
        providers.twitchCustomRewardsByBroadcasterId.put("5001", rewardJson);
        providers.twitchCustomRewardsByBroadcasterId.put("6001", rewardJson);
        providers.twitchCustomRewardsByBroadcasterId.put("7001", rewardJson);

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
            app.context.getBean(EventSubReconciler.class).reconcileNow();

            String pathA = "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/check-in";
            String pathB = "/dashboard/api/guilds/" + GUILD_B + "/settings/twitch/check-in";
            assertEquals(200, ownerA.postJson(app.publicUri(pathA), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA,
                    "rewardId", "rew-same", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 1, "durationDays", 5)).statusCode());
            assertEquals(200, ownerB.postJson(app.publicUri(pathB), Map.of(
                    "enrollment", enrollmentB, "streamerBindingId", bindingB,
                    "rewardId", "rew-same", "mode", "CHECK_IN",
                    "vipEnabled", true, "requiredCount", 1, "durationDays", 10)).statusCode());

            String secret = webhookSecret(app);
            var vipRepo = app.context.getBean(TwitchVipRepository.class);
            var vipWorker = app.context.getBean(TwitchVipWorker.class);
            var outboxWorker = app.context.getBean(TwitchChatOutboxWorker.class);
            var db = app.context.getBean(JdbcTemplate.class);

            // 1. Two-streamer isolation: same viewer u1 earns VIP on BOTH 5001 (5d) and 6001 (10d).
            sendRedemption(app, secret, "m-a1", "r-a1", "5001", "rew-same", "Check In", "u1", "alice", "Alice");
            sendRedemption(app, secret, "m-b1", "r-b1", "6001", "rew-same", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u1"));
            assertTrue(providers.twitchVips("6001").contains("u1"));

            // 2. Concurrent expiry racing extension on 5001:
            //    Advance to exact expiry (5d), claim expiry row, then extend via qualifying redemption
            //    BEFORE expireVip executes -> pre-removal recheck MUST preserve extension and skip DELETE!
            clock.advance(Duration.ofDays(5));
            var claimedForExpiry = vipRepo.claimDueExpirations(clock.instant(), clock.instant().plusSeconds(30), 10);
            assertEquals(1, claimedForExpiry.size());
            assertEquals("5001", claimedForExpiry.getFirst().broadcasterUserId());

            sendRedemption(app, secret, "m-a2", "r-a2", "5001", "rew-same", "Check In", "u1", "alice", "Alice");
            drainAll(vipWorker, outboxWorker, db);
            Instant extendedExpiry = vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt();
            assertEquals(clock.instant().plus(Duration.ofDays(5)), extendedExpiry);

            long deletesBefore = countVipRequests("DELETE");
            vipWorker.processOnce();
            // Even calling directly with the stale claimed snapshot must recheck DB and NOT delete!
            assertEquals(deletesBefore, countVipRequests("DELETE"));
            assertTrue(providers.twitchVips("5001").contains("u1"));
            assertEquals(extendedExpiry, vipRepo.findManagedVip("5001", "u1").orElseThrow().expiresAt());

            // 3. Also verify mid-flight DELETE racing a new redemption leaves viewer WITH VIP!
            sendRedemption(app, secret, "m-race1", "r-race1", "5001", "rew-same", "Check In", "u-race", "racer", "Racer");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u-race"));
            clock.advance(Duration.ofDays(5));
            // Also expires u1 on 5001 and 6001? Wait: u1 on 6001 expires at day 10 (now!), u1 on 5001 expires at day 10 (now!).
            // Let's block ONLY DELETE for u-race on 5001 to simulate mid-flight DELETE racing a redemption!
            var deleteStarted = new CountDownLatch(1);
            var releaseDelete = new CountDownLatch(1);
            var intercepted = new AtomicBoolean(false);
            providers.twitchVipHandler = req -> {
                if ("DELETE".equals(req.method()) && req.query() != null
                        && req.query().contains("broadcaster_id=5001") && req.query().contains("user_id=u-race")
                        && intercepted.compareAndSet(false, true)) {
                    deleteStarted.countDown();
                    try {
                        releaseDelete.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    providers.twitchVips("5001").remove("u-race");
                    return new ChatResponse(204, "");
                }
                return null;
            };
            var expiryFuture = CompletableFuture.runAsync(vipWorker::processOnce);
            assertTrue(deleteStarted.await(5, TimeUnit.SECONDS));
            sendRedemption(app, secret, "m-race2", "r-race2", "5001", "rew-same", "Check In", "u-race", "racer", "Racer");
            releaseDelete.countDown();
            expiryFuture.get(5, TimeUnit.SECONDS);
            providers.twitchVipHandler = null;
            // Advance 3s so deferred grant after REMOVING runs cleanly -> u-race gets fresh VIP!
            clock.advance(Duration.ofSeconds(3));
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").contains("u-race"));
            assertTrue(vipRepo.findManagedVip("5001", "u-race").isPresent());
            // Streamer B's u1 expired cleanly at day 10 while 5001's u1 also expired independently.
            assertFalse(providers.twitchVips("6001").contains("u1"));

            // 4. Prepare 3 managed VIPs on 5001 before replacing streamer 5001 -> 7001:
            //    - u-overdue: expires in 5 days (will be overdue on reconnect!)
            //    - u-absent: expires in 5 days (manually removed on Twitch while detached!)
            //    - u-future: expires in 30 days (still unexpired on reconnect!)
            providers.discovery = """
                    [{"id":"111","name":"Guild A","owner":true},{"id":"444","name":"Guild C","owner":true}]
                    """;
            providers.guildOwners.put("444", OWNER_A);
            ownerA = signIn(app, OWNER_A);
            sendRedemption(app, secret, "m-o", "r-o", "5001", "rew-same", "Check In", "u-overdue", "ov", "Overdue");
            sendRedemption(app, secret, "m-ab", "r-ab", "5001", "rew-same", "Check In", "u-absent", "ab", "Absent");
            drainAll(vipWorker, outboxWorker, db);
            int verA = rewardVersion(JSON.readTree(ownerA.get(app.publicUri(pathA)).body()), "rew-same");
            assertEquals(200, ownerA.putJson(app.publicUri(pathA + "/rew-same"), Map.of(
                    "enrollment", enrollmentA, "streamerBindingId", bindingA, "version", verA,
                    "mode", "CHECK_IN", "vipEnabled", true, "requiredCount", 1, "durationDays", 30)).statusCode());
            sendRedemption(app, secret, "m-f", "r-f", "5001", "rew-same", "Check In", "u-future", "fu", "Future");
            drainAll(vipWorker, outboxWorker, db);
            assertTrue(providers.twitchVips("5001").containsAll(List.of("u-overdue", "u-absent", "u-future")));

            // Replace Account A's primary streamer: 5001 -> 7001.
            linkAndConfirm(app, ownerA, "replace", "code-s7001");
            // Retained managed VIPs remain under 5001, NOT 7001!
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_managed_vip WHERE broadcaster_user_id = '7001'", Integer.class));
            assertTrue(db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_managed_vip WHERE broadcaster_user_id = '5001'", Integer.class) >= 3);

            // Switching Guild A -> Guild C never substitutes a new provider ID into 5001's expiry records.
            enrollGuild(app, ownerA, "444");
            var guildProgress = app.context.getBean(GuildProgress.class);
            guildProgress.resume();
            guildProgress.resume();
            assertEquals("444", JSON.readTree(ownerA.get(app.publicUri("/dashboard/api/guilds")).body())
                    .path("current").path("id").asString());
            assertEquals(0, db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_managed_vip WHERE broadcaster_user_id = '7001'", Integer.class));
            assertTrue(db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_managed_vip WHERE broadcaster_user_id = '5001'", Integer.class) >= 3);

            // Advance 10 days while 5001 is detached/replaced -> ZERO Twitch VIP calls for 5001 or 7001!
            providers.twitchVipRequests.clear();
            clock.advance(Duration.ofDays(10));
            vipWorker.processOnce();
            assertEquals(0, providers.twitchVipRequests.size());
            assertTrue(providers.twitchVips("5001").contains("u-overdue"));
            assertTrue(providers.twitchVips("5001").contains("u-future"));

            // Streamer 5001 manually removes u-absent while detached.
            providers.twitchVips("5001").remove("u-absent");

            // 5. Original streamer 5001 reconnects (re-sign-in after 10-day clock jump) -> IMMEDIATE reconciliation!
            ownerA = signIn(app, OWNER_A);
            linkAndConfirm(app, ownerA, "replace", "code-s5001");
            // Wait for afterCommit async reconciliation (or drive deterministically).
            awaitManagedVipCount(db, "5001", 1);
            vipWorker.processOnce();

            // u-overdue was removed immediately on Twitch and cleared from DB!
            assertFalse(providers.twitchVips("5001").contains("u-overdue"));
            assertTrue(vipRepo.findManagedVip("5001", "u-overdue").isEmpty());
            // u-absent was cleared from DB without restoring VIP and without calling DELETE!
            assertFalse(providers.twitchVips("5001").contains("u-absent"));
            assertTrue(vipRepo.findManagedVip("5001", "u-absent").isEmpty());
            assertTrue(providers.twitchVipRequests.stream().noneMatch(r ->
                    "DELETE".equals(r.method()) && r.query() != null && r.query().contains("user_id=u-absent")));
            // u-future remains VIP and expires cleanly 20 days later!
            assertTrue(providers.twitchVips("5001").contains("u-future"));
            assertTrue(vipRepo.findManagedVip("5001", "u-future").isPresent());
            clock.advance(Duration.ofDays(20));
            vipWorker.processOnce();
            assertFalse(providers.twitchVips("5001").contains("u-future"));
            assertTrue(vipRepo.findManagedVip("5001", "u-future").isEmpty());
        }
    }

    @Test
    void flywayV29ToV30UpgradePreservesExistingCheckInRewardsWithVipEnabledByDefault() throws Exception {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .target("29")
                .load()
                .migrate();

        try (var conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var stmt = conn.createStatement()) {
            Timestamp ts = Timestamp.from(Instant.parse("2026-12-01T00:00:00Z"));
            try (var ps = conn.prepareStatement(
                    "INSERT INTO twitch_identity (twitch_user_id, login, updated_at) VALUES (?, ?, ?)")) {
                ps.setString(1, "5001");
                ps.setString(2, "streamer_upgrade");
                ps.setTimestamp(3, ts);
                ps.executeUpdate();
            }
            stmt.execute("""
                    INSERT INTO twitch_checkin_reward (
                        broadcaster_user_id, reward_id, reward_title, mode, required_count, duration_days,
                        created_at, updated_at, mode_changed_at
                    ) VALUES
                        ('5001', 'rew-checkin', 'Old Check-In', 'CHECK_IN', 5, 7,
                         '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z'),
                        ('5001', 'rew-first', 'Old First', 'FIRST', NULL, NULL,
                         '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')
                    """);
        }

        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .load()
                .migrate();

        try (var conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var stmt = conn.createStatement()) {
            try (var rs = stmt.executeQuery(
                    "SELECT vip_enabled FROM twitch_checkin_reward WHERE reward_id = 'rew-checkin'")) {
                assertTrue(rs.next());
                assertTrue(rs.getBoolean(1));
            }
            try (var rs = stmt.executeQuery(
                    "SELECT vip_enabled FROM twitch_checkin_reward WHERE reward_id = 'rew-first'")) {
                assertTrue(rs.next());
                assertFalse(rs.getBoolean(1));
            }
            // Rollback compatibility: inserting without vip_enabled succeeds using column DEFAULT TRUE.
            stmt.execute("""
                    INSERT INTO twitch_checkin_reward (
                        broadcaster_user_id, reward_id, reward_title, mode, required_count, duration_days,
                        created_at, updated_at, mode_changed_at
                    ) VALUES (
                        '5001', 'rew-rollback', 'Legacy Insert', 'CHECK_IN', 3, 2,
                        '2026-12-02T00:00:00Z', '2026-12-02T00:00:00Z', '2026-12-02T00:00:00Z'
                    )
                    """);
            try (var rs = stmt.executeQuery(
                    "SELECT vip_enabled FROM twitch_checkin_reward WHERE reward_id = 'rew-rollback'")) {
                assertTrue(rs.next());
                assertTrue(rs.getBoolean(1));
            }
        }
    }

    // --- Helpers ---

    private String webhookSecret(RunningApp app) {
        return app.context.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
    }

    private String lastChatBody() {
        var list = providers.twitchChatRequests();
        assertFalse(list.isEmpty(), "Expected at least one Twitch chat request");
        return list.getLast().body();
    }

    private long countVipRequests(String method) {
        return providers.twitchVipRequests.stream().filter(r -> method.equals(r.method())).count();
    }

    private static void drainAll(TwitchVipWorker vipWorker, TwitchChatOutboxWorker outboxWorker, JdbcTemplate db)
            throws InterruptedException {
        vipWorker.processOnce();
        awaitPendingVipTasks(db, 0);
        outboxWorker.processOnce();
        awaitPendingOutbox(db, 0);
    }

    private static void awaitPendingVipTasks(JdbcTemplate db, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer count = -1;
        while (System.currentTimeMillis() < deadline) {
            count = db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_vip_grant_task WHERE state IN ('PENDING', 'UNCERTAIN_GRANT')",
                    Integer.class);
            if (count != null && count == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expected, count);
    }

    private static void awaitPendingOutbox(JdbcTemplate db, int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer count = -1;
        while (System.currentTimeMillis() < deadline) {
            count = db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_chat_outbox WHERE state = 'PENDING'", Integer.class);
            if (count != null && count == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expected, count);
    }

    private static void awaitTaskAttempts(JdbcTemplate db, String redemptionId, int minAttempts)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer attempts = 0;
        while (System.currentTimeMillis() < deadline) {
            attempts = db.queryForObject(
                    "SELECT attempts FROM twitch_vip_grant_task WHERE redemption_id = ?",
                    Integer.class, redemptionId);
            if (attempts != null && attempts >= minAttempts) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue(attempts != null && attempts >= minAttempts, "attempts=" + attempts);
    }

    private static void awaitTaskState(JdbcTemplate db, String redemptionId, String expectedState)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        String state = null;
        while (System.currentTimeMillis() < deadline) {
            state = db.queryForObject(
                    "SELECT state FROM twitch_vip_grant_task WHERE redemption_id = ?",
                    String.class, redemptionId);
            if (expectedState.equals(state)) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expectedState, state);
    }

    private static void awaitManagedVipCount(JdbcTemplate db, String broadcasterId, int expected)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        Integer count = -1;
        while (System.currentTimeMillis() < deadline) {
            count = db.queryForObject(
                    "SELECT COUNT(*) FROM twitch_managed_vip WHERE broadcaster_user_id = ?",
                    Integer.class, broadcasterId);
            if (count != null && count == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(expected, count);
    }

    private void sendRedemption(RunningApp app, String secret, String messageId, String redemptionId,
                                String broadcasterId, String rewardId, String rewardTitle,
                                String userId, String userLogin, String userName) throws Exception {
        var db = app.context.getBean(JdbcTemplate.class);
        String subId = db.query("""
                SELECT remote_subscription_id FROM twitch_eventsub_subscription
                WHERE subscription_type = ? AND broadcaster_user_id = ?
                LIMIT 1
                """, (rs, _) -> rs.getString(1), CheckInConstants.EVENT_REDEMPTION_ADD, broadcasterId)
                .stream().filter(id -> id != null && !id.isBlank()).findFirst().orElse("sub-1");
        String body = """
                {
                  "subscription": {
                    "id": "%s",
                    "status": "enabled",
                    "type": "%s",
                    "version": "1",
                    "condition": { "broadcaster_user_id": "%s" },
                    "transport": { "method": "webhook", "callback": "http://127.0.0.1:%d%s" }
                  },
                  "event": {
                    "id": "%s",
                    "broadcaster_user_id": "%s",
                    "broadcaster_user_login": "streamer",
                    "broadcaster_user_name": "Streamer",
                    "user_id": "%s",
                    "user_login": "%s",
                    "user_name": "%s",
                    "reward": { "id": "%s", "title": "%s", "cost": 100 },
                    "redeemed_at": "%s"
                  }
                }
                """.formatted(
                subId, CheckInConstants.EVENT_REDEMPTION_ADD, broadcasterId, app.publicPort,
                OAuthCallbackUrls.TWITCH_EVENTSUB_PATH, redemptionId, broadcasterId,
                userId, userLogin, userName, rewardId, rewardTitle, clock.instant());
        String timestamp = clock.instant().toString();
        try (var http = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(app.publicUri(OAuthCallbackUrls.TWITCH_EVENTSUB_PATH))
                    .header("Content-Type", "application/json")
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_ID, messageId)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TIMESTAMP, timestamp)
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_SIGNATURE, sign(secret, messageId + timestamp + body))
                    .header(EventSubSignatureVerifier.HEADER_MESSAGE_TYPE, "notification")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, response.statusCode(), response::body);
        }
    }

    private static String sign(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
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
                                                     String actorId, boolean isAdmin, String subcommand,
                                                     String mode, Boolean vip) {
        var event = mockSlashEvent(guildId, ownerId, actorId, isAdmin, subcommand);
        if (mode != null) {
            var option = mock(OptionMapping.class);
            when(option.getAsString()).thenReturn(mode);
            when(event.getOption("mode")).thenReturn(option);
        }
        if (vip != null) {
            var option = mock(OptionMapping.class);
            when(option.getAsBoolean()).thenReturn(vip);
            when(event.getOption("vip")).thenReturn(option);
        }
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        @SuppressWarnings("unchecked")
        WebhookMessageEditAction<net.dv8tion.jda.api.entities.Message> editAction =
                mock(WebhookMessageEditAction.class, RETURNS_SELF);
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

    private static Modal dispatchSelectModal(DiscordListener listener, String guildId, String ownerId,
                                             String actorId, boolean isAdmin, String componentId, List<String> values) {
        var event = mock(StringSelectInteractionEvent.class);
        var guild = mockGuild(guildId, ownerId);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actorId);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actorId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(event.getMember()).thenReturn(member);
        when(event.getComponentId()).thenReturn(componentId);
        when(event.getValues()).thenReturn(values);
        var modalAction = mock(ModalCallbackAction.class);
        when(event.replyModal(any(Modal.class))).thenReturn(modalAction);
        listener.onStringSelectInteraction(event);
        var captor = ArgumentCaptor.forClass(Modal.class);
        verify(event, timeout(2000)).replyModal(captor.capture());
        return captor.getValue();
    }

    private static String dispatchModalDeferredReply(DiscordListener listener, String guildId, String ownerId,
                                                     String actorId, boolean isAdmin, String modalId,
                                                     String requiredCount, String durationDays) {
        var event = mock(ModalInteractionEvent.class);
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
        when(event.getGuild()).thenReturn(guild);
        when(event.getUser()).thenReturn(user);
        when(event.getMember()).thenReturn(member);
        when(event.getModalId()).thenReturn(modalId);
        when(event.getValue(CheckInConstants.MODAL_REQUIRED_COUNT_INPUT_ID)).thenReturn(reqMapping);
        when(event.getValue(CheckInConstants.MODAL_DURATION_DAYS_INPUT_ID)).thenReturn(durMapping);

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

    private static Guild mockGuild(String guildId, String ownerId) {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(guildId);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
        return guild;
    }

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

        HttpResponse<String> postJsonWithoutCsrf(URI uri, Object payload) throws Exception {
            return http.send(HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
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
