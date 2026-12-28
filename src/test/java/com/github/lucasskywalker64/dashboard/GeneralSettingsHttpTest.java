package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class GeneralSettingsHttpTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String OWNER_B = "202";
    private static final String VOICE_1 = "9001";
    private static final String VOICE_2 = "9002";
    private static final String TEXT_1 = "9003";
    private static final String FOREIGN_VOICE = "9009";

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
        providers.guildOwners.put(GUILD_A, OWNER_A);
        providers.guildOwners.put(GUILD_B, OWNER_B);
        providers.guildChannels.put(GUILD_A, """
                [
                  {"id":"9002","guild_id":"111","type":2,"name":"Zeta Voice","position":2},
                  {"id":"9003","guild_id":"111","type":0,"name":"general-text"},
                  {"id":"9001","guild_id":"111","type":2,"name":"Alpha Voice","position":1},
                  {"id":"9004","guild_id":"111","type":13,"name":"Stage Room","position":null},
                  {"id":"9009","guild_id":"333","type":2,"name":"Foreign Voice","position":0}
                ]
                """);
        providers.guildChannels.put(GUILD_B, """
                [
                  {"id":"9009","guild_id":"333","type":2,"name":"Foreign Voice","position":0}
                ]
                """);
    }

    @AfterEach
    void tearDown() {
        if (providers != null) providers.close();
    }

    @Test
    void sharedOperationSynchronizesDiscordAndHttpAndPersistsAcrossRestart() throws Exception {
        var gateway = mockGateway();
        String enrollmentA;
        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort())) {
            saveDiscordOAuth(admin, ownerA.port);
            var listener = awaitListener(application, gateway);
            var jdaGuildA = jdaGuild(GUILD_A, OWNER_A);
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuildA));
            ownerA.signInAs(OWNER_A);
            enrollmentA = enrollGuild(ownerA, GUILD_A);

            // Unset via HTTP returns voice channels filtered to type=2 and sorted by position.
            var initial = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(200, initial.statusCode());
            var body = JSON.readTree(initial.body());
            assertEquals(GUILD_A, body.path("guildId").asString());
            assertEquals(enrollmentA, body.path("enrollment").asString());
            assertTrue(body.path("memberCountChannelId").isNull());
            assertFalse(body.path("memberCountChannelMissing").asBoolean());
            assertEquals("UNSET", body.path("memberCountStatus").path("state").asString());
            assertEquals(2, body.path("voiceChannels").size());
            assertEquals(VOICE_1, body.path("voiceChannels").get(0).path("id").asString());
            assertEquals("Alpha Voice", body.path("voiceChannels").get(0).path("name").asString());
            assertEquals(VOICE_2, body.path("voiceChannels").get(1).path("id").asString());

            // Advance past 10-minute recent-auth window; ordinary guild settings still work without 428.
            clock.advance(Duration.ofMinutes(15));

            // Set via HTTP -> readable via Discord.
            var setHttp = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_1 + "\"}");
            assertEquals(200, setHttp.statusCode());
            assertEquals(VOICE_1, JSON.readTree(setHttp.body()).path("memberCountChannelId").asString());

            assertEquals("Member-count voice channel: <#" + VOICE_1 + ">.",
                    invokeDiscord(gateway.jda(), listener, jdaGuildA, OWNER_A, null));

            // Replace via Discord -> readable via HTTP.
            assertEquals("Member-count voice channel set to <#" + VOICE_2 + ">.",
                    invokeDiscord(gateway.jda(), listener, jdaGuildA, OWNER_A, jdaChannel(jdaGuildA, VOICE_2)));
            var afterDiscord = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(200, afterDiscord.statusCode());
            var afterDiscordBody = JSON.readTree(afterDiscord.body());
            assertEquals(VOICE_2, afterDiscordBody.path("memberCountChannelId").asString());
            assertFalse(afterDiscordBody.path("memberCountChannelMissing").asBoolean());
            assertEquals("ACTIVE", afterDiscordBody.path("memberCountStatus").path("state").asString());
        }

        // Restart application and verify persistence from both Discord and HTTP.
        var restarted = mockGateway();
        try (var application = startApplication(restarted.factory());
             var ownerA = new Browser(webServer(application).getPort())) {
            var listener = awaitListener(application, restarted);
            ownerA.signInAs(OWNER_A);

            var readHttp = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(200, readHttp.statusCode());
            var body = JSON.readTree(readHttp.body());
            assertEquals(VOICE_2, body.path("memberCountChannelId").asString());
            assertFalse(body.path("memberCountChannelMissing").asBoolean());
            assertEquals("Member-count voice channel: <#" + VOICE_2 + ">.",
                    invokeDiscord(restarted.jda(), listener, jdaGuild(GUILD_A, OWNER_A), OWNER_A, null));

            // Clear via HTTP (optional omitted memberCountChannelId) -> unset on both HTTP and Discord.
            var cleared = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + body.path("enrollment").asString() + "\"}");
            assertEquals(200, cleared.statusCode());
            assertTrue(JSON.readTree(cleared.body()).path("memberCountChannelId").isNull());
            assertEquals("Member-count voice channel is not set.",
                    invokeDiscord(restarted.jda(), listener, jdaGuild(GUILD_A, OWNER_A), OWNER_A, null));
        }
    }

    @Test
    void rejectsUnauthorizedInvalidConflictingAndUnavailableRequestsWithoutWriting() throws Exception {
        var gateway = mockGateway();
        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort());
             var ownerB = new Browser(ownerA.port);
             var anonymous = new Browser(ownerA.port)) {
            saveDiscordOAuth(admin, ownerA.port);
            var listener = awaitListener(application, gateway);
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuild(GUILD_A, OWNER_A)));

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            enrollGuild(ownerB, GUILD_B);

            // Seed initial value on Guild A so every rejection below proves zero writes.
            assertEquals(200, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_1 + "\"}").statusCode());

            // Unauthenticated, missing CSRF on PUT, and private admin listener rejected.
            assertEquals(401, anonymous.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general").statusCode());
            assertEquals(403, ownerA.putJsonWithoutCsrf("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}").statusCode());
            assertEquals(404, admin.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general").statusCode());

            // Another account's guild -> 403 Forbidden (both read and write).
            var crossRead = ownerB.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(403, crossRead.statusCode());
            assertEquals("guild_not_enrolled", JSON.readTree(crossRead.body()).path("code").asString());
            var crossWrite = ownerB.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
            assertEquals(403, crossWrite.statusCode());

            // Malformed JSON, missing enrollment, blank channel, text channel, foreign channel, unknown channel -> 400.
            var malformed = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general", "{not-json");
            assertEquals(400, malformed.statusCode());
            assertEquals("invalid_request", JSON.readTree(malformed.body()).path("code").asString());
            assertEquals(400, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"memberCountChannelId\":\"" + VOICE_2 + "\"}").statusCode());
            assertEquals(400, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"   \"}").statusCode());
            assertEquals(400, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + TEXT_1 + "\"}").statusCode());
            assertEquals(400, ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + FOREIGN_VOICE + "\"}").statusCode());
            var invalid = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"999999\"}");
            assertEquals(400, invalid.statusCode());
            assertEquals("invalid_channel", JSON.readTree(invalid.body()).path("code").asString());

            // Stale enrollment -> 409 Conflict.
            var staleEnrollment = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + UUID.randomUUID() + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
            assertEquals(409, staleEnrollment.statusCode());
            assertEquals("stale_enrollment", JSON.readTree(staleEnrollment.body()).path("code").asString());

            // Ownership transferred -> 403 on HTTP and owner denial on Discord.
            providers.guildOwners.put(GUILD_A, OWNER_B);
            var transferredRead = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(403, transferredRead.statusCode());
            assertEquals("not_guild_owner", JSON.readTree(transferredRead.body()).path("code").asString());
            var transferredWrite = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
            assertEquals(403, transferredWrite.statusCode());
            assertEquals("Only the current guild owner can read or change this setting.",
                    invokeDiscord(gateway.jda(), listener, jdaGuild(GUILD_A, OWNER_B), OWNER_A, null));
            providers.guildOwners.put(GUILD_A, OWNER_A);

            // Deleted stored voice channel -> HTTP read succeeds with memberCountChannelMissing=true, Discord preserves #54 read.
            providers.guildChannels.put(GUILD_A,
                    "[{\"id\":\"9002\",\"guild_id\":\"111\",\"type\":2,\"name\":\"Zeta Voice\",\"position\":1}]");
            var missingChannel = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(200, missingChannel.statusCode());
            assertEquals(VOICE_1, JSON.readTree(missingChannel.body()).path("memberCountChannelId").asString());
            assertTrue(JSON.readTree(missingChannel.body()).path("memberCountChannelMissing").asBoolean());
            assertEquals("MISSING_CHANNEL", JSON.readTree(missingChannel.body()).path("memberCountStatus").path("state").asString());
            assertEquals("Member-count voice channel: <#" + VOICE_1 + ">.",
                    invokeDiscord(gateway.jda(), listener, jdaGuild(GUILD_A, OWNER_A), OWNER_A, null));

            // Bot absent -> 409 Conflict (bot_absent) for both read and write.
            providers.guildOwners.remove(GUILD_A);
            var absent = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(409, absent.statusCode());
            assertEquals("bot_absent", JSON.readTree(absent.body()).path("code").asString());
            var absentWrite = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
            assertEquals(409, absentWrite.statusCode());
            assertEquals("bot_absent", JSON.readTree(absentWrite.body()).path("code").asString());
            providers.guildOwners.put(GUILD_A, OWNER_A);

            // Discord REST failure -> 503 (discord_unavailable).
            providers.status("/discord/guilds/" + GUILD_A + "/channels", 503);
            var discordDown = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(503, discordDown.statusCode());
            assertEquals("discord_unavailable", JSON.readTree(discordDown.body()).path("code").asString());
            providers.status("/discord/guilds/" + GUILD_A + "/channels", 200);

            // Storage failure -> 503 (storage_unavailable) for both read and write.
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.execute("ALTER TABLE guild_configuration RENAME TO unavailable_configuration");
            try {
                var storageDown = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
                assertEquals(503, storageDown.statusCode());
                assertEquals("storage_unavailable", JSON.readTree(storageDown.body()).path("code").asString());
                var storageDownWrite = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                        "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
                assertEquals(503, storageDownWrite.statusCode());
                assertEquals("storage_unavailable", JSON.readTree(storageDownWrite.body()).path("code").asString());
            } finally {
                jdbc.execute("ALTER TABLE unavailable_configuration RENAME TO guild_configuration");
            }

            // Storage failure during installation-settings lookup inside directory.inspect -> 503 (storage_unavailable).
            String existingCsrf = ownerA.csrfToken("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            jdbc.execute("ALTER TABLE installation_configuration RENAME TO unavailable_installation_configuration");
            try {
                var installDown = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
                assertEquals(503, installDown.statusCode());
                assertEquals("storage_unavailable", JSON.readTree(installDown.body()).path("code").asString());
                var installDownWrite = ownerA.putJsonWithCsrf("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                        "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}",
                        existingCsrf);
                assertEquals(503, installDownWrite.statusCode());
                assertEquals("storage_unavailable", JSON.readTree(installDownWrite.body()).path("code").asString());
            } finally {
                jdbc.execute("ALTER TABLE unavailable_installation_configuration RENAME TO installation_configuration");
            }

            // Stored value stayed VOICE_1 throughout every rejected attempt.
            assertEquals("Member-count voice channel: <#" + VOICE_1 + ">.",
                    invokeDiscord(gateway.jda(), listener, jdaGuild(GUILD_A, OWNER_A), OWNER_A, null));

            // Guild in LEAVING state -> 409 Conflict (guild_not_active) for both read and write.
            providers.failLeave = true;
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/detach?id=" + GUILD_A + "&enrollment=" + enrollmentA));
            var leavingRead = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general");
            assertEquals(409, leavingRead.statusCode());
            assertEquals("guild_not_active", JSON.readTree(leavingRead.body()).path("code").asString());
            var leavingWrite = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/general",
                    "{\"enrollment\":\"" + enrollmentA + "\",\"memberCountChannelId\":\"" + VOICE_2 + "\"}");
            assertEquals(409, leavingWrite.statusCode());
            assertEquals("guild_not_active", JSON.readTree(leavingWrite.body()).path("code").asString());

            // Mid-flight session revocation -> 401 stale_session; subsequent request rejected by security filter with 401.
            providers.onGuildLookup = _ -> jdbc.update("DELETE FROM dashboard_session WHERE account_id=("
                    + "SELECT id FROM dashboard_account WHERE discord_id=?)", OWNER_B);
            var revokedMidFlight = ownerB.getJson("/dashboard/api/guilds/" + GUILD_B + "/settings/general");
            providers.onGuildLookup = _ -> {};
            assertEquals(401, revokedMidFlight.statusCode());
            assertEquals("stale_session", JSON.readTree(revokedMidFlight.body()).path("code").asString());
            assertEquals(401, ownerB.getJson("/dashboard/api/guilds/" + GUILD_B + "/settings/general").statusCode());
        }
    }

    private String enrollGuild(Browser browser, String guildId) throws Exception {
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/prepare?id=" + guildId));
        var guilds = JSON.readTree(browser.getJson("/dashboard/api/guilds").body());
        String attempt = guilds.path("preparation").path("attempt").asString();
        assertEquals(204, browser.postEmpty("/dashboard/api/guilds/confirm?attempt=" + attempt));
        return JSON.readTree(browser.getJson("/dashboard/api/guilds").body()).path("current").path("enrollment").asString();
    }

    private void saveDiscordOAuth(Browser admin, int publicPort) throws Exception {
        assertEquals(204, admin.postForm("/admin/api/claim",
                Map.of("username", "local-admin", "password", PASSWORD)).statusCode());
        var deployment = admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"http://127.0.0.1:" + publicPort + "\"}");
        assertEquals(200, deployment.statusCode(), deployment::body);
        var saved = admin.postJson("/admin/api/setup/providers", """
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"%s"},
                "oauthEnabled":true,"clientId":"test-client","clientSecret":{"action":"REPLACE","value":"test-secret"}},
                "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """.formatted(BOT_TOKEN));
        assertEquals(200, saved.statusCode(), saved::body);
    }

    private ConfigurableApplicationContext startApplication(DiscordGatewayFactory gatewayFactory) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var registry = (GenericApplicationContext) context;
            providers.register(registry);
            registry.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            registry.registerBean("testDiscordFactory", DiscordGatewayFactory.class, () -> gatewayFactory,
                    bean -> bean.setPrimary(true));
        });
        return application.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--installation.admin.address=127.0.0.1",
                "--installation.admin.port=0",
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
    }

    private static GatewayFixture mockGateway() throws InterruptedException {
        var jda = mock(JDA.class);
        when(jda.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
        var builder = mock(JDABuilder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(jda);
        return new GatewayFixture(jda, builder, (_, _) -> builder);
    }

    private static EventListener awaitListener(ConfigurableApplicationContext application, GatewayFixture gateway) {
        verify(gateway.builder(), timeout(5_000)).build();
        var completed = new CompletableFuture<Void>();
        application.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        var captor = ArgumentCaptor.forClass(Object.class);
        verify(gateway.builder()).addEventListeners(captor.capture());
        var listener = (EventListener) captor.getValue();
        var ready = mock(ReadyEvent.class);
        when(ready.getState()).thenReturn(SessionState.READY);
        when(ready.getJDA()).thenReturn(gateway.jda());
        when(gateway.jda().getGuildById(anyString())).thenAnswer(call -> {
            var installed = mock(Guild.class);
            when(installed.getId()).thenReturn(call.getArgument(0));
            when(installed.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
            return installed;
        });
        listener.onEvent(ready);
        return listener;
    }

    private static String invokeDiscord(JDA jda, EventListener listener, Guild guild, String actor,
                                        GuildChannelUnion channel) throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("general");
        when(interaction.getSubcommandName()).thenReturn("addmembercount");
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
        doAnswer(call -> { result.complete(call.getArgument(0)); return reply; })
                .when(reply).setContent(anyString());
        var hook = mock(InteractionHook.class);
        var acknowledged = CompletableFuture.completedFuture(hook);
        when(reply.submit()).thenReturn(acknowledged);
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

    private static Guild jdaGuild(String id, String ownerId) {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(id);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
        when(guild.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
        return guild;
    }

    private static GuildChannelUnion jdaChannel(Guild guild, String id) {
        var channel = mock(GuildChannelUnion.class);
        when(channel.getType()).thenReturn(ChannelType.VOICE);
        when(channel.getGuild()).thenReturn(guild);
        when(channel.getId()).thenReturn(id);
        var voiceChannel = mock(VoiceChannel.class);
        var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
        when(voiceChannel.getManager()).thenReturn(manager);
        when(manager.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(guild.getVoiceChannelById(id)).thenReturn(voiceChannel);
        return channel;
    }

    private static TomcatWebServer webServer(ConfigurableApplicationContext context) {
        return (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
    }

    private static int adminPort(TomcatWebServer server) {
        return Arrays.stream(server.getTomcat().getService().findConnectors())
                .map(Connector::getLocalPort)
                .filter(port -> port != server.getPort())
                .findFirst().orElseThrow();
    }

    private record GatewayFixture(JDA jda, JDABuilder builder, DiscordGatewayFactory factory) {}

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
            var start = postForm("/dashboard/api/sign-in", Map.of());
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
            return putJsonWithCsrf(path, json, csrf(path));
        }

        HttpResponse<String> putJsonWithCsrf(String path, String json, String csrfToken) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrfToken)
                    .PUT(HttpRequest.BodyPublishers.ofString(json)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        String csrfToken(String path) throws Exception {
            return csrf(path);
        }

        HttpResponse<String> putJsonWithoutCsrf(String path, String json) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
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
        private Instant now = Instant.parse("2026-12-13T00:00:00Z");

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
