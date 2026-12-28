package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationRepository;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.twitch.TwitchAppTokenClient;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementWorker;
import com.github.lucasskywalker64.twitch.announcement.TwitchStreamAnnouncementRepository;
import com.github.lucasskywalker64.twitch.eventsub.EventSubReconciler;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.SessionState;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class TwitchFollowedChannelsHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String ADMIN_A = "105";
    private static final String MEMBER_A = "109";
    private static final String OWNER_B = "202";
    private static final String TEXT_A = "6001";
    private static final String NEWS_A = "6002";
    private static final String TEXT_B = "7001";
    private static final String ROLE_A = "5001";
    private static final String ROLE_MANAGED = "5099";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;
    private final TestClock clock = new TestClock();
    private final FakeAnnouncementGateway announcementGateway = new FakeAnnouncementGateway();

    @BeforeEach
    void setUp() throws Exception {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        clock.reset();
        announcementGateway.reset();
        providers = new ProviderTestServer();
        providers.guildOwners.put(GUILD_A, OWNER_A);
        providers.guildOwners.put(GUILD_B, OWNER_B);
        providers.guildChannels.put(GUILD_A, """
                [
                  {"id":"6001","guild_id":"111","type":0,"name":"live-streams","position":1},
                  {"id":"6002","guild_id":"111","type":5,"name":"announcements","position":2},
                  {"id":"9001","guild_id":"111","type":2,"name":"Lobby Voice","position":3}
                ]
                """);
        providers.guildRoles.put(GUILD_A, """
                [
                  {"id":"111","name":"@everyone","position":0,"managed":false},
                  {"id":"5099","name":"Bot Role","position":5,"managed":true},
                  {"id":"5001","name":"Stream Alerts","position":3,"managed":false}
                ]
                """);
        providers.guildEmojis.put(GUILD_A, """
                [
                  {"id":"1058073651011928174","name":"catyep","animated":true,"available":true},
                  {"id":"1058073651011928175","name":"hype","animated":false,"available":true},
                  {"id":"1058073651011928176","name":"locked","animated":false,"available":false}
                ]
                """);
        providers.guildChannels.put(GUILD_B, """
                [
                  {"id":"7001","guild_id":"333","type":0,"name":"guild-b-live","position":1}
                ]
                """);
        providers.guildRoles.put(GUILD_B, """
                [
                  {"id":"333","name":"@everyone","position":0,"managed":false}
                ]
                """);

        registerTwitchUser("9001", "alpha_tv", "AlphaTV", "https://cdn.example/alpha.png");
        registerTwitchUser("9002", "beta_tv", "BetaTV", "https://cdn.example/beta.png");
        providers.twitchGamesById.put("g1", """
                {"id":"g1","name":"Elden Ring","box_art_url":"https://cdn.example/box-{width}x{height}.jpg"}
                """);
        providers.twitchStreamsByUserId.put("9001", """
                {"id":"stream-1","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                 "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Boss Rush",
                 "thumbnail_url":"https://cdn.example/live-{width}x{height}.jpg","started_at":"2026-12-27T12:00:00Z"}
                """);
        providers.twitchStreamsByUserId.put("9002", """
                {"id":"stream-b1","user_id":"9002","user_login":"beta_tv","user_name":"BetaTV",
                 "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Beta Co-op",
                 "thumbnail_url":"https://cdn.example/beta-{width}x{height}.jpg","started_at":"2026-12-27T12:00:00Z"}
                """);
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void browserAndDiscordCrudWorkWithoutPrimaryStreamerAndEnforceAuthAndRawHmac() throws Exception {
        var gateway = mockGateway();
        try (var app = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(app)));
             var ownerA = new Browser(webServer(app).getPort());
             var ownerB = new Browser(ownerA.port);
             var anonymous = new Browser(ownerA.port)) {
            saveInstallation(admin, ownerA.port);

            // Admin config exposes read-only EventSub webhook URL and never leaks the secret.
            var configResp = admin.getJson("/admin/api/configuration");
            assertEquals(200, configResp.statusCode());
            var configJson = JSON.readTree(configResp.body());
            assertEquals("http://127.0.0.1:" + ownerA.port + "/api/webhooks/twitch",
                    configJson.path("twitch").path("webhookUrl").asString());
            String secret = app.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
            assertNotNull(secret);
            assertFalse(configResp.body().contains(secret));

            var listener = awaitListener(app, gateway);
            var jdaGuildA = jdaGuild(GUILD_A, OWNER_A);
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuildA));

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);
            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            enrollGuild(ownerB, GUILD_B);

            // Auth, listener isolation, and CSRF enforcement.
            assertEquals(401, anonymous.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").statusCode());
            assertEquals(404, admin.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").statusCode());
            assertEquals(403, ownerB.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").statusCode());
            assertEquals(403, ownerA.postJsonWithoutCsrf(
                    "/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"username\":\"alpha_tv\",\"channelId\":\"6001\",\"message\":\"Live\"}").statusCode());

            // Verify unpaired account has no primary streamer link yet can load channels (text + news) and roles (including @everyone, excluding managed).
            var initial = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications");
            assertEquals(200, initial.statusCode());
            var initialJson = JSON.readTree(initial.body());
            assertTrue(initialJson.path("twitchEnabled").asBoolean());
            assertEquals(0, initialJson.path("follows").size());
            assertEquals(2, initialJson.path("channels").size());
            assertTrue(initialJson.path("channels").get(1).path("announcement").asBoolean());
            assertEquals(2, initialJson.path("roles").size());
            assertTrue(initialJson.path("roles").get(0).path("everyone").asBoolean());
            assertEquals(2, initialJson.path("emojis").size());
            assertEquals("catyep", initialJson.path("emojis").get(0).path("name").asString());
            assertTrue(initialJson.path("emojis").get(0).path("animated").asBoolean());
            assertEquals("hype", initialJson.path("emojis").get(1).path("name").asString());
            assertFalse(initialJson.path("emojis").get(1).path("animated").asBoolean());

            // Dashboard CSP permits Discord CDN custom emoji images while keeping script/default-src tight.
            var dashboardPage = ownerA.getJson("/dashboard/");
            String csp = dashboardPage.headers().firstValue("Content-Security-Policy").orElse("");
            assertTrue(csp.contains("img-src 'self' https://cdn.discordapp.com"), () -> "Unexpected CSP: " + csp);

            // Reject nonexistent Twitch user and managed role.
            assertEquals(400, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"username\":\"nobody_here\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Hi\"}").statusCode());
            assertEquals(400, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Hi\",\"roleId\":\"" + ROLE_MANAGED + "\"}").statusCode());

            // Browser adds alpha_tv targeting announcement channel with @everyone ping (no streamer pairing or user Twitch grant!).
            var added = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + NEWS_A + "\",\"message\":\"Alpha is live!\",\"roleId\":\"" + GUILD_A + "\"}");
            assertEquals(200, added.statusCode(), added::body);
            var addedJson = JSON.readTree(added.body());
            assertEquals(1, addedJson.path("follows").size());
            assertEquals("9001", addedJson.path("follows").get(0).path("twitchUserId").asString());
            assertEquals("PENDING", addedJson.path("follows").get(0).path("syncStatus").asString());

            // Reconciler creates stream.online and stream.offline subscriptions at Twitch.
            app.getBean(EventSubReconciler.class).reconcileNow();
            assertEquals(2, providers.remoteEventSubSubscriptions.size());

            // Webhook rejects invalid HMAC signature, mutated raw bytes, and expired timestamp BEFORE accepting.
            String verifyBody = """
                    { "challenge": "challenge-abc-123", "subscription": { "id": "sub-1", "type": "stream.online", "version": "1", "condition": { "broadcaster_user_id": "9001" } } }
                    """;
            var badSig = postWebhook(ownerA.port, "msg-bad-1", clock.instant(), "webhook_callback_verification",
                    verifyBody.getBytes(StandardCharsets.UTF_8), "wrong-secret");
            assertEquals(403, badSig.statusCode());

            var expired = postWebhook(ownerA.port, "msg-old-1", clock.instant().minus(Duration.ofMinutes(11)),
                    "webhook_callback_verification", verifyBody.getBytes(StandardCharsets.UTF_8), secret);
            assertEquals(403, expired.statusCode());

            // Valid raw-byte HMAC callback verification returns exact challenge and marks both subscriptions ENABLED.
            String mismatchedCbBody = """
                    {"challenge":"wrong-url","subscription":{"id":"sub-1","type":"stream.online","version":"1","condition":{"broadcaster_user_id":"9001"},"transport":{"method":"webhook","callback":"https://old.example.com/api/webhooks/twitch"}}}
                    """;
            assertEquals(403, postWebhook(ownerA.port, "msg-ver-mismatch", clock.instant(), "webhook_callback_verification",
                    mismatchedCbBody.getBytes(StandardCharsets.UTF_8), secret).statusCode());

            String undesiredCbBody = """
                    {"challenge":"undesired","subscription":{"id":"sub-999","type":"stream.online","version":"1","condition":{"broadcaster_user_id":"999999"}}}
                    """;
            assertEquals(403, postWebhook(ownerA.port, "msg-ver-undesired", clock.instant(), "webhook_callback_verification",
                    undesiredCbBody.getBytes(StandardCharsets.UTF_8), secret).statusCode());

            var verifyOnline = postWebhook(ownerA.port, "msg-ver-1", clock.instant(), "webhook_callback_verification",
                    verifyBody.getBytes(StandardCharsets.UTF_8), secret);
            assertEquals(200, verifyOnline.statusCode());
            assertEquals("challenge-abc-123", verifyOnline.body());

            String verifyOfflineBody = """
                    {"challenge":"challenge-off-456","subscription":{"id":"sub-2","type":"stream.offline","version":"1","condition":{"broadcaster_user_id":"9001"}}}
                    """;
            var verifyOffline = postWebhook(ownerA.port, "msg-ver-2", clock.instant(), "webhook_callback_verification",
                    verifyOfflineBody.getBytes(StandardCharsets.UTF_8), secret);
            assertEquals(200, verifyOffline.statusCode());
            assertEquals("challenge-off-456", verifyOffline.body());

            var activeList = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications");
            assertEquals("ACTIVE", JSON.readTree(activeList.body()).path("follows").get(0).path("syncStatus").asString());

            // Browser edit updates channel, message, and clears role; stale version rejected with 409.
            var edited = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications/9001",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"version\":1,\"channelId\":\"" + TEXT_A + "\",\"message\":\"Updated message\",\"roleId\":null}");
            assertEquals(200, edited.statusCode());
            assertEquals(2, JSON.readTree(edited.body()).path("follows").get(0).path("version").asInt());
            assertEquals(409, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications/9001",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"version\":1,\"channelId\":\"" + TEXT_A + "\",\"message\":\"Stale\",\"roleId\":null}").statusCode());

            // Discord slash commands: non-owner with Permission.ADMINISTRATOR (and NO dashboard account) can add, edit, list, remove; regular member rejected.
            String memberReply = invokeSlashCommand(listener, gateway.jda(), jdaGuildA, MEMBER_A, false,
                    "twitch", "add", Map.of("username", "beta_tv", "channel", TEXT_A, "message", "No perm"));
            assertTrue(memberReply.contains("Only the guild owner or a Discord administrator"));

            String adminAddReply = invokeSlashCommand(listener, gateway.jda(), jdaGuildA, ADMIN_A, true,
                    "twitch", "add", Map.of("username", "beta_tv", "channel", TEXT_A,
                            "message", "Beta live! <a:catyep:1058073651011928174>\\n\\nSecond line", "role", ROLE_A));
            assertTrue(adminAddReply.contains("beta_tv"));

            // Escaped \n from Discord slash commands is stored canonically as real newlines for dashboard display.
            var afterDiscordAdd = JSON.readTree(ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").body());
            var betaFollow = java.util.stream.StreamSupport.stream(afterDiscordAdd.path("follows").spliterator(), false)
                    .filter(f -> "9002".equals(f.path("twitchUserId").asString()))
                    .findFirst()
                    .orElseThrow();
            assertEquals("Beta live! <a:catyep:1058073651011928174>\n\nSecond line", betaFollow.path("message").asString());

            String adminEditReply = invokeSlashCommand(listener, gateway.jda(), jdaGuildA, ADMIN_A, true,
                    "twitch", "edit", Map.of("username", "beta_tv", "channel", NEWS_A, "clear-role", Boolean.TRUE));
            assertTrue(adminEditReply.contains("Updated Twitch notification"));

            MessageEmbed listEmbed = invokeSlashCommandEmbed(listener, gateway.jda(), jdaGuildA, ADMIN_A, true, "twitch", "list");
            assertEquals(2, listEmbed.getFields().size());

            String adminRemoveReply = invokeSlashCommand(listener, gateway.jda(), jdaGuildA, ADMIN_A, true,
                    "twitch", "remove", Map.of("username", "beta_tv"));
            assertTrue(adminRemoveReply.contains("Removed Twitch notification"));
        }
    }

    @Test
    void multiGuildAndMultiChannelDeliveryRetriesIndependentlyUpdatesVodAndIgnoresOlderOffline() throws Exception {
        var gateway = mockGateway();
        try (var app = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(app)));
             var ownerA = new Browser(webServer(app).getPort());
             var ownerB = new Browser(ownerA.port)) {
            saveInstallation(admin, ownerA.port);
            String secret = app.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
            var configuredGuilds = app.getBean(ConfiguredGuilds.class);
            var reconciler = app.getBean(EventSubReconciler.class);
            var worker = app.getBean(TwitchAnnouncementWorker.class);
            var repo = app.getBean(TwitchStreamAnnouncementRepository.class);

            ownerA.signInAs(OWNER_A);
            String enrollA = enrollGuild(ownerA, GUILD_A);
            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            String enrollB = enrollGuild(ownerB, GUILD_B);

            configuredGuilds.membership(GUILD_A, true);
            configuredGuilds.membership(GUILD_B, true);

            // Guild A follows alpha_tv + beta_tv; Guild B also follows alpha_tv.
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Alpha A!\",\"roleId\":\"" + ROLE_A + "\"}").statusCode());
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"beta_tv\",\"channelId\":\"" + NEWS_A + "\",\"message\":\"Beta A!\",\"roleId\":null}").statusCode());
            assertEquals(200, ownerB.postJson("/dashboard/api/guilds/" + GUILD_B + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollB + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_B + "\",\"message\":\"Alpha B!\",\"roleId\":\"" + GUILD_B + "\"}").statusCode());

            reconciler.reconcileNow();
            // Shared subscription for alpha_tv (2 subs) + beta_tv (2 subs) = 4 total (not 6!).
            assertEquals(4, providers.remoteEventSubSubscriptions.size());

            // Non-live rerun event is ignored.
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-rerun", "stream-rerun", "9001", "alpha_tv", "AlphaTV", "rerun", clock.instant()).statusCode());
            worker.processOnce();
            assertEquals(0, announcementGateway.liveSends.size());

            // Guild B fails transiently on first send attempt while Guild A succeeds.
            announcementGateway.failNextSendForGuild(GUILD_B, new TwitchAnnouncementDiscordGateway.SendResult.TransientFailure("Discord 503"));

            Instant s1Start = clock.instant();
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-live-1", "stream-1", "9001", "alpha_tv", "AlphaTV", "live", s1Start).statusCode());
            // Duplicate message ID is ignored.
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-live-1", "stream-1", "9001", "alpha_tv", "AlphaTV", "live", s1Start).statusCode());
            // Different message ID for same stream_id deduplicates by (guild, broadcaster, stream_id).
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-live-1-dup", "stream-1", "9001", "alpha_tv", "AlphaTV", "live", s1Start).statusCode());

            worker.processOnce();
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(0, announcementGateway.liveSendsForGuild(GUILD_B).size());

            // Advance past backoff: ONLY Guild B retries; Guild A is NOT re-sent!
            clock.advance(Duration.ofSeconds(10));
            worker.processOnce();
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_B).size());

            // Advance +5 minutes: delayed thumbnail refresh runs for both guilds.
            clock.advance(Duration.ofMinutes(5));
            worker.processOnce();
            assertEquals(1, announcementGateway.thumbnailRefreshesForGuild(GUILD_A).size());
            assertEquals(1, announcementGateway.thumbnailRefreshesForGuild(GUILD_B).size());

            // Offline event for stream-1 arrives.
            Instant s1Offline = clock.instant();
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-off-1", "9001", "alpha_tv", "AlphaTV", s1Offline).statusCode());

            // At +2m, Helix returns mismatched VOD (different stream_id) -> prior message kept intact!
            providers.twitchArchiveVideosByUserId.put("9001", """
                    {"id":"vod-old","stream_id":"stream-000","user_id":"9001","title":"Wrong VOD",
                     "url":"https://www.twitch.tv/videos/1","thumbnail_url":"https://cdn.example/v-%{width}x%{height}.jpg","duration":"1h0m"}
                    """);
            clock.advance(Duration.ofMinutes(2));
            worker.processOnce();
            assertEquals(0, announcementGateway.vodEdits.size());

            // At +5m, Helix returns matching archive VOD -> edits both guilds' live messages to Watch VOD!
            providers.twitchArchiveVideosByUserId.put("9001", """
                    {"id":"vod-1","stream_id":"stream-1","user_id":"9001","title":"Boss Rush VOD",
                     "url":"https://www.twitch.tv/videos/9001","thumbnail_url":"https://cdn.example/v1-%{width}x%{height}.jpg","duration":"2h15m"}
                    """);
            clock.advance(Duration.ofMinutes(3));
            worker.processOnce();
            assertEquals(1, announcementGateway.vodEditsForGuild(GUILD_A).size());
            assertEquals(1, announcementGateway.vodEditsForGuild(GUILD_B).size());
            assertEquals("https://www.twitch.tv/videos/9001", announcementGateway.vodEditsForGuild(GUILD_A).getFirst().payload().vodUrl());

            // Distinct stream-2 starts 20 minutes later (within 3 hours!) -> announces immediately!
            clock.advance(Duration.ofMinutes(20));
            Instant s2Start = clock.instant();
            providers.twitchStreamsByUserId.put("9001", """
                    {"id":"stream-2","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Second Stream",
                     "thumbnail_url":"https://cdn.example/live2-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(s2Start));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-live-2", "stream-2", "9001", "alpha_tv", "AlphaTV", "live", s2Start).statusCode());
            worker.processOnce();
            assertEquals(2, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(2, announcementGateway.liveSendsForGuild(GUILD_B).size());

            // Older offline event (timestamp BEFORE stream-2 started) does NOT affect stream-2!
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-off-stale", "9001", "alpha_tv", "AlphaTV", s2Start.minusSeconds(30)).statusCode());
            var stream2A = repo.findByGuild(GUILD_A).stream().filter(r -> "stream-2".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_LIVE, stream2A.state());

            // Second followed channel (beta_tv) in Guild A announces independently, then goes offline with NO VOD across +2m/+5m/+10m -> prior message left intact!
            Instant betaStart = clock.instant();
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-beta-1", "stream-b1", "9002", "beta_tv", "BetaTV", "live", betaStart).statusCode());
            worker.processOnce();
            assertEquals(3, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(2, announcementGateway.liveSendsForGuild(GUILD_B).size());

            // Edit beta_tv's follow destination while beta_tv is live -> offline VOD check still targets original channel/message, and missing VOD leaves live message intact.
            assertEquals(200, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications/9002",
                    "{\"enrollment\":\"" + enrollA + "\",\"version\":1,\"channelId\":\"" + TEXT_A + "\",\"message\":\"Edited beta\",\"roleId\":null}").statusCode());
            Instant betaOff = clock.instant().plusSeconds(60);
            clock.advance(Duration.ofSeconds(60));
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-beta-off", "9002", "beta_tv", "BetaTV", betaOff).statusCode());
            clock.advance(Duration.ofMinutes(2));
            worker.processOnce();
            clock.advance(Duration.ofMinutes(3));
            worker.processOnce();
            clock.advance(Duration.ofMinutes(5));
            worker.processOnce();
            // Still only 1 VOD edit in Guild A (from alpha_tv stream-1), beta_tv left intact and completed.
            assertEquals(1, announcementGateway.vodEditsForGuild(GUILD_A).size());
            var betaRec = repo.findByGuild(GUILD_A).stream().filter(r -> "stream-b1".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_COMPLETED, betaRec.state());
            assertEquals(NEWS_A, betaRec.channelId());

            // Bot presence absent skips new live events; existing unsent announcement past 30-min staleness window expires.
            configuredGuilds.membership(GUILD_B, false);
            clock.advance(Duration.ofMinutes(1));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-absent-1", "stream-absent", "9001", "alpha_tv", "AlphaTV", "live", clock.instant()).statusCode());
            assertTrue(repo.findByGuild(GUILD_B).stream().noneMatch(r -> "stream-absent".equals(r.streamId())));
            configuredGuilds.membership(GUILD_B, true);
        }
    }

    @Test
    void ambiguousSendReconcilesAndGuildDetachmentPreservesOtherGuildSubscription() throws Exception {
        var gateway = mockGateway();
        try (var app = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(app)));
             var ownerA = new Browser(webServer(app).getPort());
             var ownerB = new Browser(ownerA.port)) {
            saveInstallation(admin, ownerA.port);
            String secret = app.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
            var configuredGuilds = app.getBean(ConfiguredGuilds.class);
            var reconciler = app.getBean(EventSubReconciler.class);
            var worker = app.getBean(TwitchAnnouncementWorker.class);
            var repo = app.getBean(TwitchStreamAnnouncementRepository.class);

            ownerA.signInAs(OWNER_A);
            String enrollA = enrollGuild(ownerA, GUILD_A);
            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            String enrollB = enrollGuild(ownerB, GUILD_B);
            configuredGuilds.membership(GUILD_A, true);
            configuredGuilds.membership(GUILD_B, true);

            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Alpha A!\",\"roleId\":null}").statusCode());
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"beta_tv\",\"channelId\":\"" + NEWS_A + "\",\"message\":\"Beta A!\",\"roleId\":null}").statusCode());
            assertEquals(200, ownerB.postJson("/dashboard/api/guilds/" + GUILD_B + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollB + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_B + "\",\"message\":\"Alpha B!\",\"roleId\":null}").statusCode());

            reconciler.reconcileNow();
            assertEquals(4, providers.remoteEventSubSubscriptions.size());

            // Case 1: Ambiguous send on Guild A -> reconciliation finds existing message and adopts it without re-sending!
            // Case 2: Ambiguous send on Guild B -> Read Message History denied (403) -> stops as UNVERIFIED (at-most-once)!
            announcementGateway.failNextSendForGuild(GUILD_A, new TwitchAnnouncementDiscordGateway.SendResult.AmbiguousFailure("Socket timeout"));
            announcementGateway.reconcileResults.put(GUILD_A, new TwitchAnnouncementDiscordGateway.ReconcileResult.Found("recovered-msg-a"));
            announcementGateway.failNextSendForGuild(GUILD_B, new TwitchAnnouncementDiscordGateway.SendResult.AmbiguousFailure("Socket timeout"));
            announcementGateway.reconcileResults.put(GUILD_B, new TwitchAnnouncementDiscordGateway.ReconcileResult.HistoryUnreadable());

            providers.twitchStreamsByUserId.put("9001", """
                    {"id":"stream-ambig","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Boss Rush",
                     "thumbnail_url":"https://cdn.example/live-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(clock.instant()));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-ambig-1", "stream-ambig", "9001", "alpha_tv", "AlphaTV", "live", clock.instant()).statusCode());
            worker.processOnce();
            clock.advance(Duration.ofSeconds(10));
            worker.processOnce();

            var recA = repo.findByGuild(GUILD_A).stream().filter(r -> "stream-ambig".equals(r.streamId())).findFirst().orElseThrow();
            var recB = repo.findByGuild(GUILD_B).stream().filter(r -> "stream-ambig".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_LIVE, recA.state());
            assertEquals("recovered-msg-a", recA.discordMessageId());
            assertEquals(TwitchStreamAnnouncementRepository.STATE_UNVERIFIED, recB.state());
            assertEquals(0, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(0, announcementGateway.liveSendsForGuild(GUILD_B).size());

            // Detach Guild A: cancels Guild A's follows & pending work, deletes beta_tv's EventSub subs, preserves alpha_tv's subs for Guild B!
            var detachResp = ownerA.postForm("/dashboard/api/guilds/detach", Map.of("id", GUILD_A, "enrollment", enrollA));
            assertEquals(204, detachResp.statusCode());
            reconciler.reconcileNow();

            // alpha_tv's 2 EventSub subscriptions remain; beta_tv's 2 were deleted!
            assertEquals(2, providers.remoteEventSubSubscriptions.size());
            assertTrue(providers.remoteEventSubSubscriptions.values().stream().allMatch(s -> s.contains("\"9001\"")));

            var cancelledA = repo.findByGuild(GUILD_A).stream().filter(r -> "stream-ambig".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_CANCELLED, cancelledA.state());

            // New live event after Guild A detachment announces ONLY to Guild B, never Guild A.
            clock.advance(Duration.ofMinutes(1));
            providers.twitchStreamsByUserId.put("9001", """
                    {"id":"stream-after","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Post Detach",
                     "thumbnail_url":"https://cdn.example/live-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(clock.instant()));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-post-detach", "stream-after", "9001", "alpha_tv", "AlphaTV", "live", clock.instant()).statusCode());
            worker.processOnce();
            assertEquals(0, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_B).size());
        }
    }

    @Test
    void delayedWorkSurvivesRestartAndReconcilerHandlesRevocationAndUrlChange() throws Exception {
        String secret;
        var gateway1 = mockGateway();
        try (var app1 = startApplication(gateway1.factory());
             var admin = new Browser(adminPort(webServer(app1)));
             var ownerA = new Browser(webServer(app1).getPort())) {
            saveInstallation(admin, ownerA.port);
            secret = app1.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
            var configuredGuilds = app1.getBean(ConfiguredGuilds.class);
            var reconciler = app1.getBean(EventSubReconciler.class);
            var worker = app1.getBean(TwitchAnnouncementWorker.class);

            ownerA.signInAs(OWNER_A);
            String enrollA = enrollGuild(ownerA, GUILD_A);
            configuredGuilds.membership(GUILD_A, true);

            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Restart test\",\"roleId\":null}").statusCode());
            reconciler.reconcileNow();
            assertEquals(2, providers.remoteEventSubSubscriptions.size());

            // Simulate EventSub revocation webhook -> reconciler recreates subscription cleanly.
            String revokeBody = """
                    {"subscription":{"id":"sub-1","status":"notification_failures_exceeded","type":"stream.online","version":"1","condition":{"broadcaster_user_id":"9001"}}}
                    """;
            assertEquals(204, postWebhook(ownerA.port, "msg-revoke-1", clock.instant(), "revocation",
                    revokeBody.getBytes(StandardCharsets.UTF_8), secret).statusCode());
            reconciler.reconcileNow();
            assertEquals(3, providers.remoteEventSubSubscriptions.size());

            // Enqueue live stream and send it, leaving 5m thumbnail refresh pending across restart!
            providers.twitchStreamsByUserId.put("9001", """
                    {"id":"stream-restart","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Restart Stream",
                     "thumbnail_url":"https://cdn.example/live-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(clock.instant()));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-restart-1", "stream-restart", "9001", "alpha_tv", "AlphaTV", "live", clock.instant()).statusCode());
            worker.processOnce();
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());

            // Also enqueue a second channel where offline arrives BEFORE send completes -> cancelled, never sent!
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"beta_tv\",\"channelId\":\"" + NEWS_A + "\",\"message\":\"Beta\",\"roleId\":null}").statusCode());
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-beta-cancel-1", "stream-beta-cancel", "9002", "beta_tv", "BetaTV", "live", clock.instant()).statusCode());
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-beta-cancel-off", "9002", "beta_tv", "BetaTV", clock.instant().plusSeconds(5)).statusCode());
        }

        // Restart the application against the SAME PostgreSQL database!
        var gateway2 = mockGateway();
        try (var app2 = startApplication(gateway2.factory())) {
            app2.getBean(ConfiguredGuilds.class).membership(GUILD_A, true);
            var worker2 = app2.getBean(TwitchAnnouncementWorker.class);
            var repo2 = app2.getBean(TwitchStreamAnnouncementRepository.class);

            // Pending 5m thumbnail refresh survived restart and fires after advancing clock!
            clock.advance(Duration.ofMinutes(5));
            worker2.processOnce();
            assertEquals(1, announcementGateway.thumbnailRefreshesForGuild(GUILD_A).size());
            // Cancelled beta_tv live announcement was NOT sent after restart.
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());
            var betaCancelled = repo2.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-beta-cancel".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_CANCELLED, betaCancelled.state());

            // Stale unsent announcement past 30-min staleness window expires instead of sending late!
            int port2 = webServer(app2).getPort();
            Instant staleStart = clock.instant();
            assertEquals(204, sendStreamOnline(port2, secret, "msg-stale-1", "stream-stale", "9002", "beta_tv", "BetaTV", "live", staleStart).statusCode());
            clock.advance(Duration.ofMinutes(31));
            worker2.processOnce();
            var staleRec = repo2.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-stale".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_EXPIRED, staleRec.state());
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());

            // Crash mid-send (send_attempt_started_at recorded, send_ambiguous = false) reconciles via history on restart!
            Instant crashStart = clock.instant();
            assertEquals(204, sendStreamOnline(port2, secret, "msg-crash-1", "stream-crash", "9001", "alpha_tv", "AlphaTV", "live", crashStart).statusCode());
            var jdbc = app2.getBean(JdbcTemplate.class);
            jdbc.update("""
                    UPDATE twitch_stream_announcement
                    SET stream_title = 'Boss Rush', send_attempt_started_at = ?, lease_until = NULL
                    WHERE guild_id = ? AND stream_id = 'stream-crash'
                    """, java.sql.Timestamp.from(crashStart), GUILD_A);
            announcementGateway.reconcileResults.put(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.ReconcileResult.Found("crash-recovered-msg"));
            worker2.processOnce();
            var crashRec = repo2.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-crash".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_LIVE, crashRec.state());
            assertEquals("crash-recovered-msg", crashRec.discordMessageId());
            assertEquals(1, announcementGateway.liveSendsForGuild(GUILD_A).size());

            // Helix go-live stream metadata lag -> retries 3 times then falls back to EventSub channel details!
            providers.twitchStreamsByUserId.remove("9002");
            Instant lagStart = clock.instant();
            assertEquals(204, sendStreamOnline(port2, secret, "msg-lag-1", "stream-lag", "9002", "beta_tv", "BetaTV", "live", lagStart).statusCode());
            for (int attempt = 0; attempt < 3; attempt++) {
                worker2.processOnce();
                clock.advance(Duration.ofSeconds(20));
            }
            assertEquals(2, announcementGateway.liveSendsForGuild(GUILD_A).size());
            assertEquals("BetaTV is live on Twitch!",
                    announcementGateway.liveSendsForGuild(GUILD_A).getLast().payload().streamTitle());

            // Runtime publicUrl change triggers EventSub reconciler to replace old-URL subscriptions with new-URL ones!
            var reconciler2 = app2.getBean(EventSubReconciler.class);
            var admin2 = new Browser(adminPort(webServer(app2)));
            admin2.signInAdmin();
            String newPublicUrl = "https://bot-rotated.example.com";
            assertEquals(200, admin2.postJson("/admin/api/configuration/deployment",
                    "{\"publicUrl\":\"" + newPublicUrl + "\"}").statusCode());
            reconciler2.reconcileNow();
            assertTrue(providers.remoteEventSubSubscriptions.values().stream()
                    .anyMatch(s -> s.contains(newPublicUrl + "/api/webhooks/twitch")));
        }
    }

    @Test
    void handlesEdgeCasesForReconciliationOrderingVodMatchingTokenErrorsAndWildcards() throws Exception {
        registerTwitchUser("9003", "alphaxtv", "AlphaXTV", "https://cdn.example/alphax.png");
        var gateway = mockGateway();
        try (var app = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(app)));
             var ownerA = new Browser(webServer(app).getPort())) {
            saveInstallation(admin, ownerA.port);
            String secret = app.getBean(InstallationConfigurationService.class).twitchEventSubSettings().webhookSecret();
            var configuredGuilds = app.getBean(ConfiguredGuilds.class);
            var subRepo = app.getBean(EventSubSubscriptionRepository.class);
            var notifRepo = app.getBean(TwitchNotificationRepository.class);
            var announceRepo = app.getBean(TwitchStreamAnnouncementRepository.class);
            var reconciler = app.getBean(EventSubReconciler.class);
            var worker = app.getBean(TwitchAnnouncementWorker.class);

            ownerA.signInAs(OWNER_A);
            String enrollA = enrollGuild(ownerA, GUILD_A);
            configuredGuilds.membership(GUILD_A, true);

            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Alpha\",\"roleId\":null}").statusCode());
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"alphaxtv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"AlphaX\",\"roleId\":null}").statusCode());
            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"beta_tv\",\"channelId\":\"" + NEWS_A + "\",\"message\":\"Beta\",\"roleId\":null}").statusCode());

            // 1. Autocomplete escapes LIKE wildcard '_' literally.
            assertEquals(List.of("alpha_tv"), notifRepo.findLoginsByGuildPrefix(GUILD_A, "alpha_", 25));

            // 2. Reconcile subscriptions, verify, then confirm stale revocation for an older subscription ID does NOT revoke the active one.
            reconciler.reconcileNow();
            var alphaSub = subRepo.findByBroadcasterIds(List.of("9001")).stream()
                    .filter(s -> "stream.online".equals(s.subscriptionType()))
                    .findFirst().orElseThrow();
            assertNotNull(alphaSub.remoteSubscriptionId());
            subRepo.markVerified(alphaSub.remoteSubscriptionId(), "stream.online",
                    Map.of("broadcaster_user_id", "9001"), "twitch-client",
                    "http://127.0.0.1:" + ownerA.port + "/api/webhooks/twitch", clock.instant());

            subRepo.markRevoked("sub-stale-old-id", "stream.online",
                    Map.of("broadcaster_user_id", "9001"), "authorization_revoked", clock.instant());
            var afterStaleRevoke = subRepo.findByBroadcasterIds(List.of("9001")).stream()
                    .filter(s -> "stream.online".equals(s.subscriptionType()))
                    .findFirst().orElseThrow();
            assertEquals(EventSubSubscriptionRepository.STATE_ENABLED, afterStaleRevoke.state());

            // 3. Guarded recordFailure does not overwrite desired=TRUE row with DELETING.
            subRepo.recordFailure(alphaSub.id(), false, EventSubSubscriptionRepository.STATE_DELETING,
                    "stale delete error", 1, clock.instant().plusSeconds(30), clock.instant());
            var afterGuardedFail = subRepo.findByBroadcasterIds(List.of("9001")).stream()
                    .filter(s -> "stream.online".equals(s.subscriptionType()))
                    .findFirst().orElseThrow();
            assertEquals(EventSubSubscriptionRepository.STATE_ENABLED, afterGuardedFail.state());

            // 4. Offline arriving while send_ambiguous=TRUE keeps reconciliation alive and transitions Found -> OFFLINE_PENDING,
            //    and VOD lookup with first=10 matches stream-amb-vod even when a newer stream's VOD is result #1.
            Instant ambStart = clock.instant();
            providers.twitchStreamsByUserId.put("9001", """
                    {"id":"stream-amb-vod","user_id":"9001","user_login":"alpha_tv","user_name":"AlphaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Ambiguous Stream",
                     "thumbnail_url":"https://cdn.example/live-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(ambStart));
            announcementGateway.failNextSendForGuild(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.SendResult.AmbiguousFailure("Socket reset"));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-amb-vod-on", "stream-amb-vod",
                    "9001", "alpha_tv", "AlphaTV", "live", ambStart).statusCode());
            worker.processOnce();

            clock.advance(Duration.ofSeconds(2));
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-amb-vod-off",
                    "9001", "alpha_tv", "AlphaTV", clock.instant()).statusCode());
            var stillPending = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-vod".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_PENDING_SEND, stillPending.state());
            assertNotNull(stillPending.offlineAt());

            // Reconcile finds the posted message -> transitions straight to OFFLINE_PENDING.
            announcementGateway.reconcileResults.put(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.ReconcileResult.Found("msg-recovered-vod"));
            clock.advance(Duration.ofSeconds(10));
            worker.processOnce();
            var offlinePending = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-vod".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_OFFLINE_PENDING, offlinePending.state());

            // Newer stream VOD is #1, prior stream-amb-vod VOD is #2 -> still matches stream-amb-vod!
            providers.twitchArchiveVideosByUserId.put("9001", """
                    {"id":"vod-newer","stream_id":"stream-newer-2","user_id":"9001","title":"Newer Stream VOD",
                     "url":"https://www.twitch.tv/videos/2222","thumbnail_url":"https://cdn.example/v2-%{width}x%{height}.jpg","duration":"10m"},
                    {"id":"vod-target","stream_id":"stream-amb-vod","user_id":"9001","title":"Target Stream VOD",
                     "url":"https://www.twitch.tv/videos/1111","thumbnail_url":"https://cdn.example/v1-%{width}x%{height}.jpg","duration":"1h5m"}
                    """);
            clock.advance(Duration.ofMinutes(2));
            worker.processOnce();
            assertEquals(1, announcementGateway.vodEditsForGuild(GUILD_A).size());
            assertEquals("https://www.twitch.tv/videos/1111",
                    announcementGateway.vodEditsForGuild(GUILD_A).getFirst().payload().vodUrl());

            // 5. Delayed older stream.online is rejected when a newer stream already exists.
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-older-online", "stream-much-older",
                    "9001", "alpha_tv", "AlphaTV", "live", ambStart.minusSeconds(60)).statusCode());
            assertTrue(announceRepo.findByGuild(GUILD_A).stream().noneMatch(r -> "stream-much-older".equals(r.streamId())));

            // 6. Offline-before-online suppresses delayed stream.online for the ended stream, then allows a later stream.
            Instant betaOfflineAt = clock.instant().plusSeconds(30);
            clock.advance(Duration.ofSeconds(30));
            assertEquals(204, sendStreamOffline(ownerA.port, secret, "msg-beta-early-off",
                    "9002", "beta_tv", "BetaTV", betaOfflineAt).statusCode());
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-beta-late-on", "stream-beta-ended",
                    "9002", "beta_tv", "BetaTV", "live", betaOfflineAt.minusSeconds(10)).statusCode());
            assertTrue(announceRepo.findByGuild(GUILD_A).stream().noneMatch(r -> "stream-beta-ended".equals(r.streamId())));

            // 7. Ambiguous reconcile transient failures persist failure count and cap at UNVERIFIED.
            clock.advance(Duration.ofSeconds(10));
            Instant retryStart = clock.instant();
            providers.twitchStreamsByUserId.put("9002", """
                    {"id":"stream-amb-cap","user_id":"9002","user_login":"beta_tv","user_name":"BetaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Cap Stream",
                     "thumbnail_url":"https://cdn.example/beta-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(retryStart));
            announcementGateway.failNextSendForGuild(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.SendResult.AmbiguousFailure("Timeout"));
            announcementGateway.reconcileResults.put(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.ReconcileResult.TransientFailure("Discord 502"));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-amb-cap-on", "stream-amb-cap",
                    "9002", "beta_tv", "BetaTV", "live", retryStart).statusCode());
            worker.processOnce(); // Initial send -> send_ambiguous = true, failures = 0
            for (int attempt = 1; attempt <= 8; attempt++) {
                clock.advance(Duration.ofMinutes(6));
                worker.processOnce();
                var cur = announceRepo.findByGuild(GUILD_A).stream()
                        .filter(r -> "stream-amb-cap".equals(r.streamId())).findFirst().orElseThrow();
                if (TwitchStreamAnnouncementRepository.STATE_UNVERIFIED.equals(cur.state())) {
                    break;
                }
                assertEquals(attempt, cur.failures());
            }
            var capped = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-cap".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_UNVERIFIED, capped.state());

            // 7b. Repeated AmbiguousFailure + ReconcileResult.NotFound preserves prior failures, backs off, and caps at EXPIRED.
            clock.advance(Duration.ofMinutes(1));
            Instant loopStart = clock.instant();
            providers.twitchStreamsByUserId.put("9002", """
                    {"id":"stream-amb-loop","user_id":"9002","user_login":"beta_tv","user_name":"BetaTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Ambiguous Loop Stream",
                     "thumbnail_url":"https://cdn.example/beta-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(loopStart));
            announcementGateway.reconcileResults.put(GUILD_A, new TwitchAnnouncementDiscordGateway.ReconcileResult.NotFound());
            // Start with 1 TransientFailure (failures -> 1), then repeated AmbiguousFailure + NotFound should increment 2..8 -> EXPIRED.
            announcementGateway.failNextSendForGuild(GUILD_A,
                    new TwitchAnnouncementDiscordGateway.SendResult.TransientFailure("Initial 503"));
            for (int i = 0; i < 8; i++) {
                announcementGateway.failNextSendForGuild(GUILD_A,
                        new TwitchAnnouncementDiscordGateway.SendResult.AmbiguousFailure("Repeated timeout"));
            }
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-amb-loop-on", "stream-amb-loop",
                    "9002", "beta_tv", "BetaTV", "live", loopStart).statusCode());
            worker.processOnce(); // TransientFailure -> failures = 1
            var afterInitialTransient = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-loop".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(1, afterInitialTransient.failures());

            // Next attempt hits AmbiguousFailure -> failures must stay 1 (not reset to 0!).
            clock.advance(Duration.ofSeconds(10));
            worker.processOnce();
            var afterFirstAmbiguous = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-loop".equals(r.streamId())).findFirst().orElseThrow();
            assertTrue(afterFirstAmbiguous.sendAmbiguous());
            assertEquals(1, afterFirstAmbiguous.failures());

            // Subsequent NotFound reconciles increment failures with backoff and cap at EXPIRED well before 30m.
            for (int step = 0; step < 10; step++) {
                clock.advance(Duration.ofSeconds(6));
                worker.processOnce(); // NotFound -> retryPendingSend increments failures with backoff
                var afterReconcile = announceRepo.findByGuild(GUILD_A).stream()
                        .filter(r -> "stream-amb-loop".equals(r.streamId())).findFirst().orElseThrow();
                if (TwitchStreamAnnouncementRepository.STATE_EXPIRED.equals(afterReconcile.state())) {
                    break;
                }
                assertFalse(afterReconcile.sendAmbiguous());
                assertEquals(step + 2, afterReconcile.failures());
                clock.advance(Duration.ofSeconds((2L << afterReconcile.failures()) + 1));
                worker.processOnce(); // Next send -> AmbiguousFailure preserves failures
            }
            var expiredLoop = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-amb-loop".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_EXPIRED, expiredLoop.state());
            assertTrue(clock.instant().isBefore(loopStart.plus(Duration.ofMinutes(15))));

            // 8. Enrichment cancels a delayed pending stream when Helix reports a strictly newer live stream.
            clock.advance(Duration.ofMinutes(1));
            Instant staleStreamStart = clock.instant();
            providers.twitchStreamsByUserId.put("9003", """
                    {"id":"stream-x-newer","user_id":"9003","user_login":"alphaxtv","user_name":"AlphaXTV",
                     "game_id":"g1","game_name":"Elden Ring","type":"live","title":"Newer Live",
                     "thumbnail_url":"https://cdn.example/x-{width}x{height}.jpg","started_at":"%s"}
                    """.formatted(staleStreamStart.plusSeconds(30)));
            assertEquals(204, sendStreamOnline(ownerA.port, secret, "msg-x-old-on", "stream-x-old",
                    "9003", "alphaxtv", "AlphaXTV", "live", staleStreamStart).statusCode());
            worker.processOnce();
            var cancelledByNewer = announceRepo.findByGuild(GUILD_A).stream()
                    .filter(r -> "stream-x-old".equals(r.streamId())).findFirst().orElseThrow();
            assertEquals(TwitchStreamAnnouncementRepository.STATE_CANCELLED, cancelledByNewer.state());

            // 9. /oauth2/token HTTP 400 returns 503 twitch_unavailable instead of 400 twitch_user_not_found.
            app.getBean(TwitchAppTokenClient.class).invalidate("twitch-client",
                    app.getBean(InstallationConfigurationService.class).twitchEventSubSettings().revision());
            providers.status("/twitch/oauth2/token", 400);
            var tokenErrorResp = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollA + "\",\"username\":\"gamma_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Hi\"}");
            assertEquals(503, tokenErrorResp.statusCode());
            assertEquals("twitch_unavailable", JSON.readTree(tokenErrorResp.body()).path("code").asString());
        }
    }

    private void registerTwitchUser(String id, String login, String displayName, String profileImage) {
        String json = "{\"id\":\"" + id + "\",\"login\":\"" + login + "\",\"display_name\":\"" + displayName
                + "\",\"profile_image_url\":\"" + profileImage + "\"}";
        providers.twitchUsersByLogin.put(login.toLowerCase(), json);
        providers.twitchUsersById.put(id, json);
    }

    private HttpResponse<String> sendStreamOnline(int port, String secret, String msgId, String streamId,
                                                  String broadcasterId, String login, String name, String type,
                                                  Instant startedAt) throws Exception {
        String body = """
                {
                  "subscription": {
                    "id": "sub-1",
                    "type": "stream.online",
                    "version": "1",
                    "condition": {"broadcaster_user_id": "%s"}
                  },
                  "event": {
                    "id": "%s",
                    "broadcaster_user_id": "%s",
                    "broadcaster_user_login": "%s",
                    "broadcaster_user_name": "%s",
                    "type": "%s",
                    "started_at": "%s"
                  }
                }
                """.formatted(broadcasterId, streamId, broadcasterId, login, name, type, startedAt);
        return postWebhook(port, msgId, startedAt, "notification", body.getBytes(StandardCharsets.UTF_8), secret);
    }

    private HttpResponse<String> sendStreamOffline(int port, String secret, String msgId,
                                                   String broadcasterId, String login, String name,
                                                   Instant offlineAt) throws Exception {
        String body = """
                {
                  "subscription": {
                    "id": "sub-2",
                    "type": "stream.offline",
                    "version": "1",
                    "condition": {"broadcaster_user_id": "%s"}
                  },
                  "event": {
                    "broadcaster_user_id": "%s",
                    "broadcaster_user_login": "%s",
                    "broadcaster_user_name": "%s"
                  }
                }
                """.formatted(broadcasterId, broadcasterId, login, name);
        return postWebhook(port, msgId, offlineAt, "notification", body.getBytes(StandardCharsets.UTF_8), secret);
    }

    private HttpResponse<String> postWebhook(int port, String msgId, Instant timestamp, String msgType,
                                             byte[] rawBody, String secret) throws Exception {
        String ts = timestamp.toString();
        String sig = EventSubSignatureVerifier.computeSignature(msgId, ts, rawBody, secret);
        var client = HttpClient.newHttpClient();
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/webhooks/twitch"))
                .header("Content-Type", "application/json")
                .header(EventSubSignatureVerifier.HEADER_MESSAGE_ID, msgId)
                .header(EventSubSignatureVerifier.HEADER_MESSAGE_TIMESTAMP, ts)
                .header(EventSubSignatureVerifier.HEADER_MESSAGE_SIGNATURE, sig)
                .header(EventSubSignatureVerifier.HEADER_MESSAGE_TYPE, msgType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void reconcilerRejectsNonHttpsOrNonStandardPortLocallyAndSanitizesTwitchErrors() throws Exception {
        var gateway = mockGateway();
        try (var app = startApplication(gateway.factory(), true);
             var admin = new Browser(adminPort(webServer(app)));
             var ownerA = new Browser(webServer(app).getPort())) {
            saveInstallation(admin, ownerA.port);
            app.getBean(ConfiguredGuilds.class).membership(GUILD_A, true);
            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            assertEquals(200, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"username\":\"alpha_tv\",\"channelId\":\"" + TEXT_A + "\",\"message\":\"Alpha live\"}").statusCode());

            var reconciler = app.getBean(EventSubReconciler.class);
            reconciler.reconcileNow();
            assertTrue(providers.twitchEventSubRequests.isEmpty());

            var failedLocal = JSON.readTree(ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").body());
            assertEquals("FAILED", failedLocal.path("follows").get(0).path("syncStatus").asString());
            assertEquals(EventSubReconciler.INVALID_CALLBACK_MESSAGE,
                    failedLocal.path("follows").get(0).path("syncError").asString());

            // Subsequent ticks stay backed off with zero calls to Twitch until publicUrl changes.
            reconciler.reconcileNow();
            assertTrue(providers.twitchEventSubRequests.isEmpty());

            // HTTPS on a non-standard port is also blocked locally without calling Twitch.
            assertEquals(200, admin.postJson("/admin/api/configuration/deployment",
                    "{\"publicUrl\":\"https://bot.example.com:8443\"}").statusCode());
            reconciler.reconcileNow();
            assertTrue(providers.twitchEventSubRequests.isEmpty());
            var failedPort = JSON.readTree(ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").body());
            assertEquals("FAILED", failedPort.path("follows").get(0).path("syncStatus").asString());
            assertEquals(EventSubReconciler.INVALID_CALLBACK_MESSAGE,
                    failedPort.path("follows").get(0).path("syncError").asString());

            // Valid HTTPS on port 443 resets backoff automatically; raw 400 error body from Twitch is sanitized.
            providers.status("/twitch/helix/eventsub/subscriptions", 400);
            assertEquals(200, admin.postJson("/admin/api/configuration/deployment",
                    "{\"publicUrl\":\"https://bot.example.com\"}").statusCode());
            reconciler.reconcileNow();
            assertFalse(providers.twitchEventSubRequests.isEmpty());

            var failedRemote = JSON.readTree(ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/twitch/notifications").body());
            assertEquals("FAILED", failedRemote.path("follows").get(0).path("syncStatus").asString());
            String remoteError = failedRemote.path("follows").get(0).path("syncError").asString();
            assertFalse(remoteError.contains("override"));
            assertTrue(remoteError.contains("Twitch rejected the EventSub subscription request"));

            // Once Twitch accepts the request, subscriptions reconcile cleanly after backoff.
            providers.status("/twitch/helix/eventsub/subscriptions", 200);
            clock.advance(Duration.ofMinutes(20));
            reconciler.reconcileNow();
            assertEquals(2, providers.remoteEventSubSubscriptions.size());
        }
    }

    private ConfigurableApplicationContext startApplication(DiscordGatewayFactory factory) {
        return startApplication(factory, false);
    }

    private ConfigurableApplicationContext startApplication(DiscordGatewayFactory factory,
                                                            boolean requireHttpsCallback) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var generic = (GenericApplicationContext) context;
            generic.registerBean("testDiscordGatewayFactory", DiscordGatewayFactory.class, () -> factory,
                    bean -> bean.setPrimary(true));
            generic.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            generic.registerBean("testAnnouncementGateway", TwitchAnnouncementDiscordGateway.class,
                    () -> announcementGateway, bean -> bean.setPrimary(true));
            providers.register(generic);
            // Prevent @Scheduled background ticks from racing with deterministic test assertions.
            generic.registerBean("testTaskScheduler", ThreadPoolTaskScheduler.class, NoOpTaskScheduler::new,
                    bean -> bean.setPrimary(true));
        });
        return application.run(
                "--server.port=0",
                "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--dashboard.discord.authorize-base=" + providers.endpoint() + "/discord",
                "--dashboard.twitch.api-base=" + providers.endpoint() + "/twitch",
                "--dashboard.twitch.authorize-base=" + providers.endpoint() + "/twitch",
                "--dashboard.twitch.helix-base=" + providers.endpoint() + "/twitch/helix",
                "--dashboard.twitch.eventsub.require-https-callback=" + requireHttpsCallback,
                "--spring.task.scheduling.enabled=false");
    }

    private void saveInstallation(Browser admin, int publicPort) throws Exception {
        admin.claim();
        assertEquals(200, admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"http://127.0.0.1:" + publicPort + "\"}").statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/providers", """
                {
                  "discord": {
                    "botEnabled": true,
                    "botToken": {"action": "REPLACE", "value": "test-bot-token"},
                    "oauthEnabled": true,
                    "clientId": "test-client",
                    "clientSecret": {"action": "REPLACE", "value": "test-secret"}
                  },
                  "twitch": {
                    "enabled": true,
                    "clientId": "twitch-client",
                    "clientSecret": {"action": "REPLACE", "value": "twitch-secret"}
                  }
                }
                """).statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/storage", """
                {
                  "enabled": false,
                  "endpoint": "",
                  "bucket": "",
                  "region": "auto",
                  "accessKey": {"action": "KEEP"},
                  "secretKey": {"action": "KEEP"}
                }
                """).statusCode());
    }

    private String enrollGuild(Browser owner, String guildId) throws Exception {
        assertEquals(204, owner.postForm("/dashboard/api/guilds/prepare", Map.of("id", guildId)).statusCode());
        var summary = JSON.readTree(owner.getJson("/dashboard/api/guilds").body());
        String attempt = summary.path("preparation").path("attempt").asString();
        assertEquals(204, owner.postForm("/dashboard/api/guilds/confirm", Map.of("attempt", attempt)).statusCode());
        var after = JSON.readTree(owner.getJson("/dashboard/api/guilds").body());
        return after.path("current").path("enrollment").asString();
    }

    private static MockGateway mockGateway() {
        var jda = mock(JDA.class);
        var listener = new CompletableFuture<EventListener>();
        DiscordGatewayFactory factory = (_, _) -> {
            var builder = mock(JDABuilder.class, RETURNS_SELF);
            when(builder.addEventListeners(any())).thenAnswer(invocation -> {
                listener.complete((EventListener) invocation.getArgument(0));
                return builder;
            });
            when(builder.build()).thenReturn(jda);
            return builder;
        };
        return new MockGateway(jda, factory, listener);
    }

    private static EventListener awaitListener(ConfigurableApplicationContext app, MockGateway gateway) throws Exception {
        return gateway.listener().get(10, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static Guild jdaGuild(String guildId, String ownerId) {
        var guild = mock(Guild.class);
        var text = mock(TextChannel.class);
        var news = mock(NewsChannel.class);
        var everyone = mock(Role.class);
        var roleA = mock(Role.class);
        var update = mock(CommandListUpdateAction.class, RETURNS_SELF);
        when(guild.getId()).thenReturn(guildId);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
        when(guild.getTextChannelById(TEXT_A)).thenReturn(text);
        when(guild.getNewsChannelById(NEWS_A)).thenReturn(news);
        when(guild.getTextChannels()).thenReturn(List.of(text));
        when(guild.getNewsChannels()).thenReturn(List.of(news));
        when(guild.getPublicRole()).thenReturn(everyone);
        when(guild.getRoleById(ROLE_A)).thenReturn(roleA);
        when(guild.getRoles()).thenReturn(List.of(everyone, roleA));
        when(guild.updateCommands()).thenReturn(update);

        when(text.getId()).thenReturn(TEXT_A);
        when(text.getName()).thenReturn("live-streams");
        when(text.getPositionRaw()).thenReturn(1);
        when(text.getGuild()).thenReturn(guild);
        when(news.getId()).thenReturn(NEWS_A);
        when(news.getName()).thenReturn("announcements");
        when(news.getPositionRaw()).thenReturn(2);
        when(news.getGuild()).thenReturn(guild);
        when(everyone.getId()).thenReturn(guildId);
        when(everyone.getName()).thenReturn("@everyone");
        when(everyone.isPublicRole()).thenReturn(true);
        when(everyone.isManaged()).thenReturn(false);
        when(everyone.getGuild()).thenReturn(guild);
        when(roleA.getId()).thenReturn(ROLE_A);
        when(roleA.getName()).thenReturn("Stream Alerts");
        when(roleA.getPositionRaw()).thenReturn(3);
        when(roleA.isPublicRole()).thenReturn(false);
        when(roleA.isManaged()).thenReturn(false);
        when(roleA.getGuild()).thenReturn(guild);
        return guild;
    }

    @SuppressWarnings("unchecked")
    private static String invokeSlashCommand(EventListener listener, JDA jda, Guild guild, String userId,
                                             boolean isAdmin, String root, String sub, Map<String, Object> options) {
        var hook = mock(InteractionHook.class);
        var defer = mock(ReplyCallbackAction.class, RETURNS_SELF);
        var edit = mock(WebhookMessageEditAction.class);
        when(defer.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(edit);
        when(edit.submit()).thenReturn(CompletableFuture.completedFuture(null));
        var event = mockSlashEvent(jda, guild, userId, isAdmin, root, sub, options, defer);

        listener.onEvent(event);
        var captor = ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(captor.capture());
        return captor.getValue();
    }

    @SuppressWarnings("unchecked")
    private static MessageEmbed invokeSlashCommandEmbed(EventListener listener, JDA jda, Guild guild, String userId,
                                                        boolean isAdmin, String root, String sub) {
        var hook = mock(InteractionHook.class);
        var defer = mock(ReplyCallbackAction.class, RETURNS_SELF);
        var edit = mock(WebhookMessageEditAction.class);
        when(defer.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginalEmbeds(any(MessageEmbed.class))).thenReturn(edit);
        when(edit.submit()).thenReturn(CompletableFuture.completedFuture(null));
        var event = mockSlashEvent(jda, guild, userId, isAdmin, root, sub, Map.of(), defer);

        listener.onEvent(event);
        var captor = ArgumentCaptor.forClass(MessageEmbed.class);
        verify(hook, timeout(5000)).editOriginalEmbeds(captor.capture());
        return captor.getValue();
    }

    private static SlashCommandInteractionEvent mockSlashEvent(JDA jda, Guild guild, String userId, boolean isAdmin,
                                                               String root, String sub, Map<String, Object> options,
                                                               ReplyCallbackAction defer) {
        var interaction = mock(SlashCommandInteraction.class);
        var user = mock(User.class);
        var member = mock(Member.class);
        when(user.getId()).thenReturn(userId);
        when(member.getId()).thenReturn(userId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(isAdmin);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getUser()).thenReturn(user);
        when(interaction.getMember()).thenReturn(member);
        when(interaction.getName()).thenReturn(root);
        when(interaction.getSubcommandName()).thenReturn(sub);
        when(interaction.getFullCommandName()).thenReturn(root + " " + sub);
        when(interaction.deferReply()).thenReturn(defer);
        when(interaction.deferReply(true)).thenReturn(defer);
        List<OptionMapping> mappedOptions = new ArrayList<>();
        for (var entry : options.entrySet()) {
            var opt = mock(OptionMapping.class);
            when(opt.getName()).thenReturn(entry.getKey());
            Object val = entry.getValue();
            if ("channel".equals(entry.getKey())) {
                var union = mock(GuildChannelUnion.class);
                when(union.getId()).thenReturn((String) val);
                when(union.getGuild()).thenReturn(guild);
                when(opt.getAsChannel()).thenReturn(union);
            } else if ("role".equals(entry.getKey())) {
                var role = mock(Role.class);
                when(role.getId()).thenReturn((String) val);
                when(role.getGuild()).thenReturn(guild);
                when(opt.getAsRole()).thenReturn(role);
            } else if (val instanceof Boolean b) {
                when(opt.getAsBoolean()).thenReturn(b);
            } else {
                when(opt.getAsString()).thenReturn(String.valueOf(val));
            }
            when(interaction.getOption(entry.getKey())).thenReturn(opt);
            mappedOptions.add(opt);
        }
        when(interaction.getOptions()).thenReturn(mappedOptions);
        when(interaction.getOptionsByName(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return mappedOptions.stream().filter(o -> name.equals(o.getName())).toList();
        });
        return new SlashCommandInteractionEvent(jda, 1, interaction);
    }

    private static TomcatWebServer webServer(ConfigurableApplicationContext app) {
        return (TomcatWebServer) ((WebServerApplicationContext) app).getWebServer();
    }

    private static int adminPort(TomcatWebServer server) {
        return Arrays.stream(server.getTomcat().getService().findConnectors())
                .mapToInt(Connector::getLocalPort)
                .filter(p -> p != server.getPort())
                .findFirst()
                .orElseThrow();
    }

    private record MockGateway(JDA jda, DiscordGatewayFactory factory, CompletableFuture<EventListener> listener) {}

    private static final class FakeAnnouncementGateway implements TwitchAnnouncementDiscordGateway {
        final List<LiveSend> liveSends = new CopyOnWriteArrayList<>();
        final List<ThumbnailRefresh> thumbnailRefreshes = new CopyOnWriteArrayList<>();
        final List<VodEdit> vodEdits = new CopyOnWriteArrayList<>();
        final Map<String, Queue<SendResult>> scriptedSends = new ConcurrentHashMap<>();
        final Map<String, ReconcileResult> reconcileResults = new ConcurrentHashMap<>();
        private final AtomicInteger messageSeq = new AtomicInteger(1000);

        void reset() {
            liveSends.clear();
            thumbnailRefreshes.clear();
            vodEdits.clear();
            scriptedSends.clear();
            reconcileResults.clear();
        }

        void failNextSendForGuild(String guildId, SendResult result) {
            scriptedSends.computeIfAbsent(guildId, _ -> new ConcurrentLinkedQueue<>()).add(result);
        }

        List<LiveSend> liveSendsForGuild(String guildId) {
            return liveSends.stream().filter(s -> guildId.equals(s.guildId())).toList();
        }

        List<ThumbnailRefresh> thumbnailRefreshesForGuild(String guildId) {
            return thumbnailRefreshes.stream().filter(s -> guildId.equals(s.guildId())).toList();
        }

        List<VodEdit> vodEditsForGuild(String guildId) {
            return vodEdits.stream().filter(s -> guildId.equals(s.guildId())).toList();
        }

        @Override
        public SendResult sendLiveAnnouncement(String guildId, String channelId, LivePayload payload) {
            var queue = scriptedSends.get(guildId);
            if (queue != null) {
                var scripted = queue.poll();
                if (scripted != null) {
                    return scripted;
                }
            }
            String id = "msg-" + messageSeq.incrementAndGet();
            liveSends.add(new LiveSend(guildId, channelId, id, payload));
            return new SendResult.Sent(id);
        }

        @Override
        public ReconcileResult findRecentLiveAnnouncement(String guildId, String channelId, Instant since,
                                                          String watchStreamUrl, String expectedTitle) {
            return reconcileResults.getOrDefault(guildId, new ReconcileResult.NotFound());
        }

        @Override
        public EditResult refreshLiveThumbnail(String guildId, String channelId, String messageId, LivePayload payload) {
            thumbnailRefreshes.add(new ThumbnailRefresh(guildId, channelId, messageId, payload));
            return new EditResult.Edited();
        }

        @Override
        public EditResult updateOfflineVod(String guildId, String channelId, String messageId, OfflineVodPayload payload) {
            vodEdits.add(new VodEdit(guildId, channelId, messageId, payload));
            return new EditResult.Edited();
        }

        record LiveSend(String guildId, String channelId, String messageId, LivePayload payload) {}
        record ThumbnailRefresh(String guildId, String channelId, String messageId, LivePayload payload) {}
        record VodEdit(String guildId, String channelId, String messageId, OfflineVodPayload payload) {}
    }

    private static final class TestClock extends Clock {
        private static final Instant START = Instant.parse("2026-12-27T12:00:00Z");
        private volatile Instant now = START;

        void reset() { now = START; }
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class Browser implements AutoCloseable {
        final int port;
        final HttpClient client;

        Browser(int port) {
            this.port = port;
            this.client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        void claim() throws Exception {
            String csrf = adminCsrf();
            var resp = postFormWithCsrf("/admin/api/claim", Map.of("username", "admin", "password", PASSWORD), csrf);
            assertEquals(204, resp.statusCode());
        }

        void signInAdmin() throws Exception {
            String csrf = adminCsrf();
            var resp = postFormWithCsrf("/admin/api/login", Map.of("username", "admin", "password", PASSWORD), csrf);
            assertEquals(204, resp.statusCode());
        }

        void signInAs(String discordId) throws Exception {
            String csrf = dashboardCsrf();
            var signIn = postFormWithCsrf("/dashboard/api/sign-in", Map.of(), csrf);
            assertEquals(303, signIn.statusCode());
            URI authorize = URI.create(signIn.headers().firstValue("Location").orElseThrow());
            String state = queryParam(authorize.getRawQuery(), "state");
            var cb = getJson("/dashboard/oauth/discord/callback?code=" + discordId + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8));
            assertEquals(303, cb.statusCode());
        }

        String adminCsrf() throws Exception {
            var resp = getJson("/admin/api/session");
            return JSON.readTree(resp.body()).path("csrfToken").asString();
        }

        String dashboardCsrf() throws Exception {
            var resp = getJson("/dashboard/api/session");
            return JSON.readTree(resp.body()).path("csrfToken").asString();
        }

        HttpResponse<String> getJson(String path) throws Exception {
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(String path, String body) throws Exception {
            String csrf = path.startsWith("/admin/") ? adminCsrf() : dashboardCsrf();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJsonWithoutCsrf(String path, String body) throws Exception {
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> putJson(String path, String body) throws Exception {
            String csrf = path.startsWith("/admin/") ? adminCsrf() : dashboardCsrf();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf)
                    .PUT(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postForm(String path, Map<String, String> params) throws Exception {
            String csrf = path.startsWith("/admin/") ? adminCsrf() : dashboardCsrf();
            return postFormWithCsrf(path, params, csrf);
        }

        HttpResponse<String> postFormWithCsrf(String path, Map<String, String> params, String csrf) throws Exception {
            String encoded = params.entrySet().stream()
                    .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(encoded))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        private static String queryParam(String query, String name) {
            return Arrays.stream(query.split("&"))
                    .filter(p -> p.startsWith(name + "="))
                    .findFirst()
                    .map(p -> URLDecoder.decode(p.substring(name.length() + 1), StandardCharsets.UTF_8))
                    .orElseThrow();
        }

        @Override public void close() {}
    }

    private static final class NoOpTaskScheduler extends ThreadPoolTaskScheduler {
        private static final java.util.concurrent.ScheduledFuture<?> NOOP_FUTURE =
                new java.util.concurrent.ScheduledFuture<>() {
                    @Override public long getDelay(java.util.concurrent.TimeUnit unit) { return Long.MAX_VALUE; }
                    @Override public int compareTo(java.util.concurrent.Delayed other) { return 0; }
                    @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
                    @Override public boolean isCancelled() { return false; }
                    @Override public boolean isDone() { return false; }
                    @Override public Object get() { return null; }
                    @Override public Object get(long timeout, java.util.concurrent.TimeUnit unit) { return null; }
                };

        @Override
        public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return NOOP_FUTURE;
        }

        @Override
        public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return NOOP_FUTURE;
        }

        @Override
        public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return NOOP_FUTURE;
        }

        @Override
        public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return NOOP_FUTURE;
        }
    }
}
