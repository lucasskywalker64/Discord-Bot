package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.commands.general.MemberCountWorker;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.installation.InstallationConfiguration.DiscordUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SecretUpdate;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionState;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class MemberCountIntegrationTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String GUILD_A = "100000000000000011";
    private static final String GUILD_B = "100000000000000022";
    private static final String OWNER_A = "300000000000000011";
    private static final String OWNER_B = "300000000000000022";
    private static final String CHANNEL_A = "200000000000000011";
    private static final String CHANNEL_B = "200000000000000022";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private final TestClock clock = new TestClock();
    private ProviderTestServer providers;

    @BeforeEach
    void resetDatabase() throws Exception {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
        providers = new ProviderTestServer();
        providers.guildOwners.put(GUILD_A, OWNER_A);
        providers.guildOwners.put(GUILD_B, OWNER_B);
        providers.guildChannels.put(GUILD_A, """
                [{"id":"200000000000000011","guild_id":"100000000000000011","type":2,"name":"Stats A","position":0}]
                """);
        providers.guildChannels.put(GUILD_B, """
                [{"id":"200000000000000022","guild_id":"100000000000000022","type":2,"name":"Stats B","position":0}]
                """);
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void renamesTwoGuildsIndependentlyOnSetupHourlyAndAfterRestartWhileIsolatingFailures() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 10);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");
        var guildB = new FakeGuild(GUILD_B, OWNER_B, 25);
        var channelB = guildB.addVoiceChannel(CHANNEL_B, "Stats B");

        try (var app = startHeadlessApp(Map.of(GUILD_A, guildA, GUILD_B, guildB), true)) {
            var worker = app.getBean(MemberCountWorker.class);
            var service = app.getBean(MemberCountService.class);

            // Guild A sets up at t=00:00 -> immediate rename to "Member count: 10"
            assertEquals("Member-count voice channel set to <#" + CHANNEL_A + ">.",
                    invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", channelA.union()));
            assertEquals(List.of("Member count: 10"), channelA.renames());
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, CHANNEL_A, false).state());
            assertEquals(10, service.status(GUILD_A, CHANNEL_A, false).lastMemberCount());

            // Guild B sets up at t=00:30 -> immediate rename to "Member count: 25"
            clock.advance(Duration.ofMinutes(30));
            assertEquals("Member-count voice channel set to <#" + CHANNEL_B + ">.",
                    invokeSlash(app.jda(), app.listener(), guildB.guild(), OWNER_B, "addmembercount", channelB.union()));
            assertEquals(List.of("Member count: 25"), channelB.renames());

            // t=00:59 -> neither guild is due yet
            guildA.setMemberCount(12);
            guildB.setMemberCount(30);
            clock.advance(Duration.ofMinutes(29));
            worker.sweepDueGuilds();
            assertEquals(List.of("Member count: 10"), channelA.renames());
            assertEquals(List.of("Member count: 25"), channelB.renames());

            // t=01:00 -> only Guild A is due
            clock.advance(Duration.ofMinutes(1));
            worker.sweepDueGuilds();
            assertEquals(List.of("Member count: 10", "Member count: 12"), channelA.renames());
            assertEquals(List.of("Member count: 25"), channelB.renames());

            // t=01:30 -> only Guild B is due
            clock.advance(Duration.ofMinutes(30));
            worker.sweepDueGuilds();
            assertEquals(List.of("Member count: 10", "Member count: 12"), channelA.renames());
            assertEquals(List.of("Member count: 25", "Member count: 30"), channelB.renames());

            // t=02:00 -> Guild A count unchanged -> skips redundant Discord rename call
            clock.advance(Duration.ofMinutes(30));
            worker.sweepDueGuilds();
            assertEquals(List.of("Member count: 10", "Member count: 12"), channelA.renames());
            assertEquals(clock.instant(), service.status(GUILD_A, CHANNEL_A, false).lastSyncedAt());

            // Guild A loses permission while Guild B remains healthy -> isolated failure
            channelA.setFailPermission(true);
            guildA.setMemberCount(14);
            guildB.setMemberCount(35);
            clock.advance(Duration.ofHours(1));
            worker.sweepDueGuilds();
            assertEquals(MemberCountStatus.State.MISSING_PERMISSION, service.status(GUILD_A, CHANNEL_A, false).state());
            assertEquals(List.of("Member count: 25", "Member count: 30", "Member count: 35"), channelB.renames());

            // Guild A channel disappears -> MISSING_CHANNEL recorded, setting retained, Guild B unaffected
            channelA.setFailPermission(false);
            guildA.removeVoiceChannel(CHANNEL_A);
            guildB.setMemberCount(36);
            clock.advance(Duration.ofHours(1));
            worker.sweepDueGuilds();
            assertEquals(MemberCountStatus.State.MISSING_CHANNEL, service.status(GUILD_A, CHANNEL_A).state());
            assertEquals(MemberCountStatus.State.MISSING_CHANNEL, service.status(GUILD_A, CHANNEL_A, true).state());
            assertEquals(List.of("Member count: 25", "Member count: 30", "Member count: 35", "Member count: 36"),
                    channelB.renames());
            assertEquals("Member-count voice channel: <#" + CHANNEL_A + ">.",
                    invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", null));
        }

        // Restart against the same PostgreSQL DB: restore Guild A's channel and verify automatic resume on startup
        var restartedA = new FakeGuild(GUILD_A, OWNER_A, 50);
        var restartedChannelA = restartedA.addVoiceChannel(CHANNEL_A, "Member count: 12");
        var restartedB = new FakeGuild(GUILD_B, OWNER_B, 70);
        var restartedChannelB = restartedB.addVoiceChannel(CHANNEL_B, "Member count: 36");

        try (var restarted = startHeadlessApp(Map.of(GUILD_A, restartedA, GUILD_B, restartedB), false)) {
            restarted.listener().onEvent(new GuildReadyEvent(restarted.jda(), 1, restartedA.guild()));
            restarted.listener().onEvent(new GuildReadyEvent(restarted.jda(), 2, restartedB.guild()));

            assertEquals("Member count: 50", restartedChannelA.awaitNextRename());
            assertEquals("Member count: 70", restartedChannelB.awaitNextRename());
            var service = restarted.getBean(MemberCountService.class);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline
                    && (service.status(GUILD_A, CHANNEL_A, false).state() != MemberCountStatus.State.ACTIVE
                    || service.status(GUILD_B, CHANNEL_B, false).state() != MemberCountStatus.State.ACTIVE)) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, CHANNEL_A, false).state());
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_B, CHANNEL_B, false).state());
        }
    }

    @Test
    void discordAndBrowserRemovalRetainChannelAndPreventStaleScheduledRenames() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 15);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");
        var guildB = new FakeGuild(GUILD_B, OWNER_B, 40);
        var channelB = guildB.addVoiceChannel(CHANNEL_B, "Stats B");

        try (var app = startWebApp(Map.of(GUILD_A, guildA, GUILD_B, guildB));
             var admin = new Browser(app.adminPort());
             var ownerA = new Browser(app.publicPort());
             var ownerB = new Browser(app.publicPort())) {
            saveDiscordOAuth(admin, app.publicPort());
            var listener = app.listener();
            listener.onEvent(new GuildReadyEvent(app.jda(), 1, guildA.guild()));
            listener.onEvent(new GuildReadyEvent(app.jda(), 2, guildB.guild()));

            providers.discovery = "[{\"id\":\"" + GUILD_A + "\",\"name\":\"Guild A\",\"owner\":true}]";
            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            providers.discovery = "[{\"id\":\"" + GUILD_B + "\",\"name\":\"Guild B\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            String enrollmentB = enrollGuild(ownerB, GUILD_B);

            // Set Guild A via browser PUT -> immediate rename + ACTIVE dashboard status
            var setA = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + CHANNEL_A + "\"}");
            assertEquals(200, setA.statusCode());
            JsonNode setABody = JSON.readTree(setA.body());
            assertEquals("ACTIVE", setABody.path("memberCountStatus").path("state").asString());
            assertEquals(15, setABody.path("memberCountStatus").path("lastMemberCount").asInt());
            assertEquals(List.of("Member count: 15"), channelA.renames());

            // Set Guild B via Discord -> immediate rename
            assertEquals("Member-count voice channel set to <#" + CHANNEL_B + ">.",
                    invokeSlash(app.jda(), listener, guildB.guild(), OWNER_B, "addmembercount", channelB.union()));
            assertEquals(List.of("Member count: 40"), channelB.renames());

            // Non-owner cannot remove Guild B's setting
            assertEquals("Only the current guild owner can read or change this setting.",
                    invokeSlash(app.jda(), listener, guildB.guild(), OWNER_A, "removemembercount", null));

            // Remove Guild B via Discord -> stops renames, retains Discord channel, idempotent second call
            assertEquals("Member-count voice channel removed. Renames stopped and <#" + CHANNEL_B + "> was kept.",
                    invokeSlash(app.jda(), listener, guildB.guild(), OWNER_B, "removemembercount", null));
            assertEquals("Member-count voice channel is not set.",
                    invokeSlash(app.jda(), listener, guildB.guild(), OWNER_B, "removemembercount", null));
            verify(channelB.voiceChannel(), never()).delete();

            // Simulate stale scheduled work: Guild A is due at t+1h, then browser removes Guild A before rename runs
            guildA.setMemberCount(99);
            guildB.setMemberCount(88);
            clock.advance(Duration.ofHours(1));
            var service = app.getBean(MemberCountService.class);
            AtomicBoolean browserCleared = new AtomicBoolean();
            service.sweepDueGuilds(id -> {
                if (GUILD_A.equals(id) && browserCleared.compareAndSet(false, true)) {
                    try {
                        var cleared = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                                "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":null}");
                        assertEquals(200, cleared.statusCode());
                        assertEquals("UNSET", JSON.readTree(cleared.body()).path("memberCountStatus").path("state").asString());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return app.getBean(MemberCountWorker.class).gatewayFor(id);
            });

            // Neither removed guild was renamed by the stale sweep, and both voice channels remain intact
            assertEquals(List.of("Member count: 15"), channelA.renames());
            assertEquals(List.of("Member count: 40"), channelB.renames());
            verify(channelA.voiceChannel(), never()).delete();
            verify(channelB.voiceChannel(), never()).delete();

            // Subsequent hourly sweeps do not rename either cleared guild
            clock.advance(Duration.ofHours(2));
            app.getBean(MemberCountWorker.class).sweepDueGuilds();
            assertEquals(List.of("Member count: 15"), channelA.renames());
            assertEquals(List.of("Member count: 40"), channelB.renames());
        }
    }

    @Test
    void guildDetachmentAndReplacementStopOldRenamesAndStartNewGuildUnset() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 15);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");
        var guildB = new FakeGuild(GUILD_B, OWNER_A, 45);
        var channelB = guildB.addVoiceChannel(CHANNEL_B, "Stats B");
        providers.guildOwners.put(GUILD_B, OWNER_A);
        providers.discovery = "[{\"id\":\"" + GUILD_A + "\",\"name\":\"Guild A\",\"owner\":true},"
                + "{\"id\":\"" + GUILD_B + "\",\"name\":\"Guild B\",\"owner\":true}]";

        try (var app = startWebApp(Map.of(GUILD_A, guildA, GUILD_B, guildB));
             var admin = new Browser(app.adminPort());
             var ownerA = new Browser(app.publicPort())) {
            saveDiscordOAuth(admin, app.publicPort());
            var listener = app.listener();
            listener.onEvent(new GuildReadyEvent(app.jda(), 1, guildA.guild()));
            listener.onEvent(new GuildReadyEvent(app.jda(), 2, guildB.guild()));

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            var setA = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + CHANNEL_A + "\"}");
            assertEquals(200, setA.statusCode());
            assertEquals(List.of("Member count: 15"), channelA.renames());

            // Detach Guild A and enroll Guild B (guild replacement)
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/detach?id=" + GUILD_A + "&enrollment=" + enrollmentA));
            guildA.setMemberCount(99);
            clock.advance(Duration.ofHours(2));
            app.getBean(MemberCountWorker.class).sweepDueGuilds();
            assertEquals(List.of("Member count: 15"), channelA.renames());
            verify(channelA.voiceChannel(), never()).delete();

            // Wait for GuildProgress to finish leaving Guild A, then re-authenticate and enroll replacement guild B
            awaitDetached(ownerA);
            ownerA.reauthenticateAs(OWNER_A);
            String enrollmentB = enrollGuild(ownerA, GUILD_B);
            var initialB = ownerA.getJson("/dashboard/api/guilds/" + GUILD_B + "/settings/general");
            assertEquals(200, initialB.statusCode());
            var bodyB = JSON.readTree(initialB.body());
            assertTrue(bodyB.path("memberCountChannelId").isNull());
            assertEquals("UNSET", bodyB.path("memberCountStatus").path("state").asString());

            // Selecting Channel B renames Guild B without touching detached Guild A
            var setB = ownerA.putJson("/dashboard/api/guilds/" + GUILD_B + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentB + "\",\"memberCountChannelId\":\"" + CHANNEL_B + "\"}");
            assertEquals(200, setB.statusCode());
            assertEquals("ACTIVE", JSON.readTree(setB.body()).path("memberCountStatus").path("state").asString());
            assertEquals(List.of("Member count: 45"), channelB.renames());
            assertEquals(List.of("Member count: 15"), channelA.renames());
        }
    }

    @Test
    void staleSweepSnapshotDoesNotClobberConcurrentChannelSwitch() throws Exception {
        String channelA2 = "200000000000000099";
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 15);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");
        var replacementChannel = guildA.addVoiceChannel(channelA2, "Stats A2");
        var guildB = new FakeGuild(GUILD_B, OWNER_B, 20);
        var channelB = guildB.addVoiceChannel(CHANNEL_B, "Stats B");

        try (var app = startHeadlessApp(Map.of(GUILD_A, guildA, GUILD_B, guildB), true)) {
            var service = app.getBean(MemberCountService.class);
            var worker = app.getBean(MemberCountWorker.class);

            assertEquals("Member-count voice channel set to <#" + CHANNEL_A + ">.",
                    invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", channelA.union()));
            assertEquals("Member-count voice channel set to <#" + CHANNEL_B + ">.",
                    invokeSlash(app.jda(), app.listener(), guildB.guild(), OWNER_B, "addmembercount", channelB.union()));
            assertEquals(List.of("Member count: 15"), channelA.renames());

            // Advance 1 hour so both guilds are in the sweep batch; when Guild A is looked up,
            // switch Guild A to channelA2 mid-sweep and verify the stale snapshot neither renames
            // CHANNEL_A nor overwrites channelA2's ACTIVE status with PENDING.
            guildA.setMemberCount(22);
            clock.advance(Duration.ofHours(1));
            AtomicBoolean switched = new AtomicBoolean();
            service.sweepDueGuilds(id -> {
                if (GUILD_A.equals(id) && switched.compareAndSet(false, true)) {
                    try {
                        String reply = invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A,
                                "addmembercount", replacementChannel.union());
                        assertEquals("Member-count voice channel set to <#" + channelA2 + ">.", reply);
                    } catch (Exception failure) {
                        throw new AssertionError("Concurrent channel switch failed", failure);
                    }
                }
                return worker.gatewayFor(id);
            });

            assertEquals(List.of("Member count: 15"), channelA.renames());
            assertEquals(List.of("Member count: 22"), replacementChannel.renames());
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, channelA2, false).state());
            assertEquals(22, service.status(GUILD_A, channelA2, false).lastMemberCount());

            // Delayed stale syncOnSave for old CHANNEL_A must not replace channelA2's slot,
            // must return PENDING (not channelA2's ACTIVE status), and must not stall future sweeps.
            var enrollmentA = app.getBean(com.github.lucasskywalker64.guild.ConfiguredGuilds.class).enrollment(GUILD_A);
            var staleStatus = service.syncOnSave(GUILD_A, enrollmentA, CHANNEL_A, worker.gatewayFor(GUILD_A));
            assertEquals(MemberCountStatus.State.PENDING, staleStatus.state());
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, channelA2, false).state());
            assertEquals(List.of("Member count: 15"), channelA.renames());

            // Delayed clearGuild after channelA2 is active must not erase channelA2's status.
            service.clearGuild(GUILD_A);
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, channelA2, false).state());
            assertEquals(22, service.status(GUILD_A, channelA2, false).lastMemberCount());

            // Future hourly sweep still updates channelA2 cleanly.
            guildA.setMemberCount(29);
            clock.advance(Duration.ofHours(1));
            worker.sweepDueGuilds();
            assertEquals(List.of("Member count: 22", "Member count: 29"), replacementChannel.renames());
            assertEquals(29, service.status(GUILD_A, channelA2, false).lastMemberCount());
        }
    }

    @Test
    void concurrentSweepSkipsGuildWhileSyncIsInFlight() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 33);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");

        try (var app = startHeadlessApp(Map.of(GUILD_A, guildA), true)) {
            var service = app.getBean(MemberCountService.class);
            var enrollmentA = app.getBean(com.github.lucasskywalker64.guild.ConfiguredGuilds.class).enrollment(GUILD_A);
            assertEquals("Member-count voice channel set to <#" + CHANNEL_A + ">.",
                    invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", channelA.union()));

            // Advance 1 hour and start a sync whose gateway pauses mid-rename while sweepDueGuilds runs concurrently.
            clock.advance(Duration.ofHours(1));
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var calls = new AtomicInteger();
            MemberCountVoiceChannelGateway blockingGateway = (_, _) -> {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return new MemberCountVoiceChannelGateway.RenameResult.Renamed(33);
            };
            var syncFuture = CompletableFuture.supplyAsync(() ->
                    service.syncOnSave(GUILD_A, enrollmentA, CHANNEL_A, blockingGateway));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            // Sweep runs while syncOnSave holds the guild's dispatch lock -> must skip without duplicate rename.
            service.sweepDueGuilds(_ -> blockingGateway);
            release.countDown();
            var result = syncFuture.get(5, TimeUnit.SECONDS);

            assertEquals(MemberCountStatus.State.ACTIVE, result.state());
            assertEquals(1, calls.get(), "Concurrent sweep must not invoke a duplicate rename while sync is in flight");
        }
    }

    @Test
    void keepsSavedSettingAndReportsWarningWhenImmediateRenameLacksPermission() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 18);
        var channelA = guildA.addVoiceChannel(CHANNEL_A, "Stats A");
        channelA.setFailPermission(true);

        try (var app = startHeadlessApp(Map.of(GUILD_A, guildA), true)) {
            String reply = invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", channelA.union());
            assertEquals("Member-count voice channel set to <#" + CHANNEL_A + ">. Warning: "
                    + MemberCountStatus.MISSING_PERMISSION_MESSAGE, reply);

            // Setting persisted and runtime status reports MISSING_PERMISSION
            var service = app.getBean(MemberCountService.class);
            assertEquals(MemberCountStatus.State.MISSING_PERMISSION, service.status(GUILD_A, CHANNEL_A, false).state());
            assertEquals("Member-count voice channel: <#" + CHANNEL_A + ">.",
                    invokeSlash(app.jda(), app.listener(), guildA.guild(), OWNER_A, "addmembercount", null));

            // Fixing permission recovers automatically on the next hourly sweep
            channelA.setFailPermission(false);
            clock.advance(Duration.ofHours(1));
            app.getBean(MemberCountWorker.class).sweepDueGuilds();
            assertEquals(List.of("Member count: 18"), channelA.renames());
            assertEquals(MemberCountStatus.State.ACTIVE, service.status(GUILD_A, CHANNEL_A, false).state());
        }
    }

    @Test
    void generalHelpUsesGuildSpecificRegisteredCommandIdsFromCommandRegistration() throws Exception {
        var guildA = new FakeGuild(GUILD_A, OWNER_A, 10);
        var guildB = new FakeGuild(GUILD_B, OWNER_B, 20);
        guildA.stubCommandRegistrationIds(Map.of("general", "910000000000000001", "reactionrole", "910000000000000007",
                "message", "910000000000000009", "ticket", "910000000000000002", "ticket-admin", "910000000000000003", "ticket-mod", "910000000000000004",
                "twitch", "910000000000000005", "youtube", "910000000000000006", "shoutout", "910000000000000008"));
        guildB.stubCommandRegistrationIds(Map.of("general", "920000000000000001", "reactionrole", "920000000000000007",
                "message", "920000000000000009", "ticket", "920000000000000002", "ticket-admin", "920000000000000003", "ticket-mod", "920000000000000004",
                "twitch", "920000000000000005", "youtube", "920000000000000006", "shoutout", "920000000000000008"));

        try (var app = startHeadlessApp(Map.of(GUILD_A, guildA, GUILD_B, guildB), true)) {
            app.listener().onEvent(new GuildReadyEvent(app.jda(), 1, guildA.guild()));
            app.listener().onEvent(new GuildReadyEvent(app.jda(), 2, guildB.guild()));

            List<MessageEmbed> embedsA = invokeHelp(app.jda(), app.listener(), guildA.guild(), OWNER_A);
            List<MessageEmbed> embedsB = invokeHelp(app.jda(), app.listener(), guildB.guild(), OWNER_B);

            String textA = flattenEmbeds(embedsA);
            String textB = flattenEmbeds(embedsB);

            assertTrue(textA.contains("</general help:910000000000000001>"), textA);
            assertTrue(textA.contains("</general removemembercount:910000000000000001>"), textA);
            assertTrue(textA.contains("</message create:910000000000000009>"), textA);
            assertTrue(textA.contains("</reactionrole add:910000000000000007>"), textA);
            assertTrue(textA.contains("</ticket create:910000000000000002>"), textA);
            assertTrue(textA.contains("</twitch add:910000000000000005>"), textA);
            assertTrue(textA.contains("</shoutout display:910000000000000008>"), textA);
            assertTrue(textA.contains("</youtube add:910000000000000006>"), textA);
            assertTrue(textB.contains("</general help:920000000000000001>"), textB);
            assertTrue(textB.contains("</message remove:920000000000000009>"), textB);
            assertTrue(textB.contains("</reactionrole add:920000000000000007>"), textB);
            assertTrue(textB.contains("</ticket create:920000000000000002>"), textB);
            assertTrue(textB.contains("</twitch add:920000000000000005>"), textB);
            assertTrue(textB.contains("</shoutout display:920000000000000008>"), textB);
            assertTrue(textB.contains("</youtube add:920000000000000006>"), textB);
            verify(guildA.guild(), never()).retrieveCommands();
            verify(guildB.guild(), never()).retrieveCommands();
        }
    }

    private static String flattenEmbeds(List<MessageEmbed> embeds) {
        return embeds.stream()
                .flatMap(embed -> embed.getFields().stream())
                .map(field -> field.getName() + "\n" + field.getValue())
                .collect(Collectors.joining("\n\n"));
    }

    private AppFixture startHeadlessApp(Map<String, FakeGuild> guilds, boolean seedGuilds) throws Exception {
        AppFixture fixture = startApp(guilds, false);
        if (seedGuilds) {
            seedGuilds(fixture.context);
            fixture.getBean(com.github.lucasskywalker64.guild.ConfiguredGuilds.class).refresh();
        }
        fixture.getBean(InstallationConfigurationService.class).updateDiscord(new DiscordUpdate(
                true, SecretUpdate.replace(BOT_TOKEN), false, null, SecretUpdate.keep()));
        fixture.listener();
        return fixture;
    }

    private AppFixture startWebApp(Map<String, FakeGuild> guilds) throws Exception {
        return startApp(guilds, true);
    }

    private AppFixture startApp(Map<String, FakeGuild> guilds, boolean webEnabled) throws Exception {
        var jda = mock(JDA.class);
        when(jda.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
        when(jda.getGuildById(anyString())).thenAnswer(call -> {
            FakeGuild found = guilds.get(call.getArgument(0));
            return found == null ? null : found.guild();
        });
        when(jda.getUnavailableGuilds()).thenReturn(java.util.Set.of());
        var builder = mock(JDABuilder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(jda);

        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var registry = (GenericApplicationContext) context;
            if (webEnabled) {
                providers.register(registry);
            }
            registry.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            registry.registerBean("testDiscordFactory", DiscordGatewayFactory.class,
                    () -> (_, _) -> builder, bean -> bean.setPrimary(true));
        });
        List<String> args = new ArrayList<>(List.of(
                "--discord.member-count.sweep-initial-delay-ms=3600000",
                "--discord.member-count.sweep-interval-ms=3600000",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF"));
        if (webEnabled) {
            args.addAll(List.of(
                    "--server.address=127.0.0.1",
                    "--server.port=0",
                    "--installation.admin.address=127.0.0.1",
                    "--installation.admin.port=0",
                    "--dashboard.discord.api-base=" + providers.endpoint() + "/discord"));
        } else {
            args.add("--spring.main.web-application-type=none");
        }
        var context = application.run(args.toArray(String[]::new));
        return new AppFixture(context, jda, null, builder);
    }

    private static EventListener awaitListener(ConfigurableApplicationContext context, JDA jda, JDABuilder builder) {
        verify(builder, timeout(5_000)).build();
        var completed = new CompletableFuture<Void>();
        context.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(builder).addEventListeners(captor.capture());
        var listener = (EventListener) captor.getValue();
        var ready = mock(ReadyEvent.class);
        when(ready.getState()).thenReturn(SessionState.READY);
        when(ready.getJDA()).thenReturn(jda);
        listener.onEvent(ready);
        return listener;
    }

    private static void seedGuilds(ConfigurableApplicationContext context) {
        var jdbc = context.getBean(JdbcTemplate.class);
        jdbc.update("INSERT INTO guild_configuration (guild_id) VALUES (?), (?)", GUILD_A, GUILD_B);
        jdbc.update("""
                WITH owners AS (
                    INSERT INTO dashboard_account(id, discord_id, discord_username)
                    VALUES (gen_random_uuid(), ?, 'Alice'), (gen_random_uuid(), ?, 'Bob') RETURNING *
                )
                INSERT INTO guild_claim(guild_id, account_id, state)
                SELECT CASE WHEN discord_id=? THEN ? ELSE ? END, id, 'ACTIVE' FROM owners
                """, OWNER_A, OWNER_B, OWNER_A, GUILD_A, GUILD_B);
    }

    private static String invokeSlash(JDA jda, EventListener listener, Guild guild, String actor,
                                      String subcommand, GuildChannelUnion channel) throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("general");
        when(interaction.getSubcommandName()).thenReturn(subcommand);
        var user = mock(User.class);
        when(user.getId()).thenReturn(actor);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(true);
        when(interaction.getMember()).thenReturn(member);
        if (channel != null) {
            var option = mock(OptionMapping.class);
            when(option.getName()).thenReturn("channel");
            when(option.getAsChannel()).thenReturn(channel);
            when(interaction.getOptions()).thenReturn(List.of(option));
        }
        var result = new CompletableFuture<String>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
        doAnswer(call -> { result.complete(call.getArgument(0)); return reply; }).when(reply).setContent(anyString());
        var hook = mock(InteractionHook.class);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);
        WebhookMessageEditAction<Message> response = mock();
        when(hook.editOriginal(anyString())).thenAnswer(call -> {
            String content = call.getArgument(0);
            when(response.submit()).thenAnswer(_ -> {
                result.complete(content);
                return CompletableFuture.completedFuture(null);
            });
            return response;
        });
        listener.onEvent(new SlashCommandInteractionEvent(jda, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static List<MessageEmbed> invokeHelp(JDA jda, EventListener listener, Guild guild, String actor)
            throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("general");
        when(interaction.getSubcommandName()).thenReturn("help");
        var user = mock(User.class);
        when(user.getId()).thenReturn(actor);
        when(interaction.getUser()).thenReturn(user);
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        var hook = mock(InteractionHook.class);
        when(interaction.deferReply()).thenReturn(reply);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);

        var result = new CompletableFuture<List<MessageEmbed>>();
        WebhookMessageEditAction<Message> edit = mock();
        when(hook.editOriginalEmbeds(anyCollection())).thenAnswer(call -> {
            Collection<? extends MessageEmbed> embeds = call.getArgument(0);
            when(edit.submit()).thenAnswer(_ -> {
                result.complete(List.copyOf(embeds));
                return CompletableFuture.completedFuture(null);
            });
            return edit;
        });

        listener.onEvent(new SlashCommandInteractionEvent(jda, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private void awaitDetached(Browser browser) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var response = browser.getJson("/dashboard/api/guilds");
            assertEquals(200, response.statusCode());
            if (JSON.readTree(response.body()).path("current").isNull()) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        assertTrue(JSON.readTree(browser.getJson("/dashboard/api/guilds").body()).path("current").isNull(),
                "Guild detachment did not complete within timeout");
    }

    private void saveDiscordOAuth(Browser admin, int publicPort) throws Exception {
        assertEquals(204, admin.postForm("/admin/api/claim",
                Map.of("username", "local-admin", "password", PASSWORD)).statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"http://127.0.0.1:" + publicPort + "\"}").statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/providers", """
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"%s"},
                "oauthEnabled":true,"clientId":"test-client","clientSecret":{"action":"REPLACE","value":"test-secret"}},
                "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """.formatted(BOT_TOKEN)).statusCode());
    }

    private String enrollGuild(Browser browser, String guildId) throws Exception {
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/prepare?id=" + guildId));
        var guilds = JSON.readTree(browser.getJson("/dashboard/api/guilds").body());
        String attempt = guilds.path("preparation").path("attempt").asString();
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/confirm?attempt=" + attempt));
        return JSON.readTree(browser.getJson("/dashboard/api/guilds").body()).path("current").path("enrollment").asString();
    }

    private static final class AppFixture implements AutoCloseable {
        private final ConfigurableApplicationContext context;
        private final JDA jda;
        private final JDABuilder builder;
        private EventListener listener;

        AppFixture(ConfigurableApplicationContext context, JDA jda, EventListener listener) {
            this(context, jda, listener, null);
        }

        AppFixture(ConfigurableApplicationContext context, JDA jda, EventListener listener, JDABuilder builder) {
            this.context = context;
            this.jda = jda;
            this.listener = listener;
            this.builder = builder;
        }

        <T> T getBean(Class<T> type) {
            return context.getBean(type);
        }

        JDA jda() {
            return jda;
        }

        EventListener listener() {
            if (listener == null) {
                listener = awaitListener(context, jda, builder);
            }
            return listener;
        }

        int publicPort() {
            return webServer().getPort();
        }

        int adminPort() {
            return Arrays.stream(webServer().getTomcat().getService().findConnectors())
                    .map(Connector::getLocalPort)
                    .filter(port -> port != publicPort())
                    .findFirst().orElseThrow();
        }

        private TomcatWebServer webServer() {
            return (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private static final class FakeGuild {
        private final Guild guild = mock(Guild.class);
        private final AtomicInteger memberCount;
        private final Map<String, FakeVoiceChannel> channels = new ConcurrentHashMap<>();

        FakeGuild(String id, String ownerId, int initialMembers) {
            this.memberCount = new AtomicInteger(initialMembers);
            when(guild.getId()).thenReturn(id);
            when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
            when(guild.getMemberCount()).thenAnswer(_ -> memberCount.get());
            when(guild.getVoiceChannelById(anyString())).thenAnswer(call -> {
                FakeVoiceChannel found = channels.get(call.getArgument(0));
                return found == null ? null : found.voiceChannel();
            });
            var updateAction = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(updateAction);
        }

        void stubCommandRegistrationIds(Map<String, String> ids) {
            var updateAction = mock(CommandListUpdateAction.class, RETURNS_SELF);
            List<Command> returned = ids.entrySet().stream().map(entry -> {
                var command = mock(Command.class);
                when(command.getName()).thenReturn(entry.getKey());
                when(command.getId()).thenReturn(entry.getValue());
                return command;
            }).toList();
            doAnswer(call -> {
                Consumer<List<Command>> onSuccess = call.getArgument(0);
                onSuccess.accept(returned);
                return null;
            }).when(updateAction).queue(any(), any());
            when(guild.updateCommands()).thenReturn(updateAction);
        }

        Guild guild() {
            return guild;
        }

        void setMemberCount(int count) {
            memberCount.set(count);
        }

        FakeVoiceChannel addVoiceChannel(String channelId, String initialName) {
            var fake = new FakeVoiceChannel(guild, channelId, initialName);
            channels.put(channelId, fake);
            return fake;
        }

        void removeVoiceChannel(String channelId) {
            channels.remove(channelId);
        }
    }

    private static final class FakeVoiceChannel {
        private final VoiceChannel voiceChannel = mock(VoiceChannel.class);
        private final GuildChannelUnion union = mock(GuildChannelUnion.class);
        private final AtomicReference<String> currentName;
        private final AtomicBoolean failPermission = new AtomicBoolean();
        private final List<String> renames = java.util.Collections.synchronizedList(new ArrayList<>());
        private final java.util.concurrent.BlockingQueue<String> renameEvents =
                new java.util.concurrent.LinkedBlockingQueue<>();

        FakeVoiceChannel(Guild guild, String channelId, String initialName) {
            this.currentName = new AtomicReference<>(initialName);
            when(voiceChannel.getId()).thenReturn(channelId);
            when(voiceChannel.getGuild()).thenReturn(guild);
            when(voiceChannel.getName()).thenAnswer(_ -> currentName.get());
            when(voiceChannel.getManager()).thenAnswer(_ -> {
                if (failPermission.get()) {
                    throw new InsufficientPermissionException(voiceChannel, Permission.MANAGE_CHANNEL);
                }
                var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
                AtomicReference<String> pendingName = new AtomicReference<>();
                when(manager.setName(anyString())).thenAnswer(call -> {
                    pendingName.set(call.getArgument(0));
                    return manager;
                });
                when(manager.submit()).thenAnswer(_ -> {
                    String next = pendingName.get();
                    if (next != null) {
                        currentName.set(next);
                        renames.add(next);
                        renameEvents.offer(next);
                    }
                    return CompletableFuture.completedFuture(null);
                });
                return manager;
            });

            when(union.getType()).thenReturn(ChannelType.VOICE);
            when(union.getGuild()).thenReturn(guild);
            when(union.getId()).thenReturn(channelId);
        }

        String awaitNextRename() throws InterruptedException {
            String value = renameEvents.poll(5, TimeUnit.SECONDS);
            assertTrue(value != null, "Expected a member-count rename within timeout");
            return value;
        }

        VoiceChannel voiceChannel() {
            return voiceChannel;
        }

        GuildChannelUnion union() {
            return union;
        }

        void setFailPermission(boolean fail) {
            failPermission.set(fail);
        }

        List<String> renames() {
            synchronized (renames) {
                return List.copyOf(renames);
            }
        }
    }

    private final class Browser implements AutoCloseable {
        final int port;
        private final HttpClient client;

        Browser(int port) {
            this.port = port;
            this.client = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        void signInAs(String discordUserId) throws Exception {
            completeOAuthFlow("/dashboard/api/sign-in", discordUserId);
        }

        void reauthenticateAs(String discordUserId) throws Exception {
            completeOAuthFlow("/dashboard/api/reauthenticate", discordUserId);
        }

        private void completeOAuthFlow(String startPath, String discordUserId) throws Exception {
            var start = postForm(startPath, Map.of());
            assertEquals(303, start.statusCode());
            String location = start.headers().firstValue("Location").orElseThrow();
            String query = URI.create(location).getRawQuery();
            String state = Arrays.stream(query.split("&"))
                    .filter(p -> p.startsWith("state="))
                    .map(p -> URLDecoder.decode(p.substring("state=".length()), StandardCharsets.UTF_8))
                    .findFirst().orElseThrow();
            String callback = "/dashboard/oauth/discord/callback?code=" + discordUserId + "&state="
                    + URLEncoder.encode(state, StandardCharsets.UTF_8);
            var finish = getJson(callback);
            assertEquals(303, finish.statusCode());
            assertEquals("/dashboard/", finish.headers().firstValue("Location").orElseThrow());
        }

        HttpResponse<String> getJson(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        }

        int postEmpty(String path) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
        }

        HttpResponse<String> postForm(String path, Map<String, String> fields) throws Exception {
            String form = fields.entrySet().stream()
                    .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                            + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(String path, String json) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf(path))
                    .POST(HttpRequest.BodyPublishers.ofString(json)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> putJson(String path, String json) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrf(path))
                    .PUT(HttpRequest.BodyPublishers.ofString(json)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        private String csrf(String path) throws Exception {
            String sessionPath = path.startsWith("/admin/") ? "/admin/api/session" : "/dashboard/api/session";
            JsonNode session = JSON.readTree(getJson(sessionPath).body());
            return session.path("csrfToken").asString();
        }

        private URI uri(String path) {
            return URI.create("http://127.0.0.1:" + port + path);
        }

        @Override
        public void close() {
            client.close();
        }
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-12-26T00:00:00Z");

        void advance(Duration delta) {
            now = now.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
