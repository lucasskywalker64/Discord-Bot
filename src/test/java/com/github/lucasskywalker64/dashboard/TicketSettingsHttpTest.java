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
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class TicketSettingsHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "333";
    private static final String OWNER_A = "101";
    private static final String OWNER_B = "202";
    private static final String CAT_1 = "4001";
    private static final String CAT_2 = "4002";
    private static final String TEXT_1 = "6001";
    private static final String TEXT_2 = "6002";
    private static final String ROLE_1 = "5001";
    private static final String ROLE_MANAGED = "5099";
    private static final String FOREIGN_CAT = "4999";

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
                  {"id":"4002","guild_id":"111","type":4,"name":"Support B","position":2},
                  {"id":"4001","guild_id":"111","type":4,"name":"Support A","position":1},
                  {"id":"6001","guild_id":"111","type":0,"name":"ticket-logs","position":1},
                  {"id":"6002","guild_id":"111","type":0,"name":"support-panel","position":2},
                  {"id":"9001","guild_id":"111","type":2,"name":"Lobby Voice","position":0},
                  {"id":"4999","guild_id":"333","type":4,"name":"Foreign Cat","position":0}
                ]
                """);
        providers.guildRoles.put(GUILD_A, """
                [
                  {"id":"111","name":"@everyone","position":0,"managed":false},
                  {"id":"5099","name":"Bot Role","position":5,"managed":true},
                  {"id":"5001","name":"Support Team","position":3,"managed":false}
                ]
                """);
        providers.guildEmojis.put(GUILD_A, """
                [
                  {"id":"777001","name":"ticket_wave","animated":false,"available":true},
                  {"id":"777002","name":"unavailable_emote","animated":false,"available":false}
                ]
                """);
        providers.guildChannels.put(GUILD_B, """
                [{"id":"4999","guild_id":"333","type":4,"name":"Foreign Cat","position":0}]
                """);
        providers.guildRoles.put(GUILD_B, """
                [{"id":"333","name":"@everyone","position":0,"managed":false}]
                """);
    }

    @AfterEach
    void tearDown() {
        if (providers != null) providers.close();
    }

    @Test
    void browserSetupUpdatePanelAndDiscordUpdateSharePersistedConfigurationAndRejectInvalidResources() throws Exception {
        var gateway = mockGateway();
        try (var application = startApplication(gateway.factory());
             var admin = new Browser(adminPort(webServer(application)));
             var ownerA = new Browser(webServer(application).getPort());
             var ownerB = new Browser(ownerA.port);
             var anonymous = new Browser(ownerA.port)) {
            saveDiscordOAuth(admin, ownerA.port);
            var listener = awaitListener(application, gateway);
            var jdaGuildA = jdaGuild(GUILD_A, OWNER_A);
            listener.onEvent(new GuildJoinEvent(gateway.jda(), 1, jdaGuildA));

            ownerA.signInAs(OWNER_A);
            String enrollmentA = enrollGuild(ownerA, GUILD_A);

            providers.discovery = "[{\"id\":\"333\",\"name\":\"Second\",\"owner\":true}]";
            ownerB.signInAs(OWNER_B);
            enrollGuild(ownerB, GUILD_B);

            // Unauthenticated, admin listener, missing CSRF, and cross-account requests rejected.
            assertEquals(401, anonymous.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets").statusCode());
            assertEquals(404, admin.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets").statusCode());
            assertEquals(403, ownerB.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets").statusCode());
            assertEquals(403, ownerA.postJsonWithoutCsrf("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/setup",
                    "{\"enrollment\":\"" + enrollmentA + "\"}").statusCode());

            // GET returns unconfigured state + filtered categories, text channels, and assignable roles (no @everyone/managed).
            var initial = ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets");
            assertEquals(200, initial.statusCode());
            var initBody = JSON.readTree(initial.body());
            assertFalse(initBody.path("configured").asBoolean());
            assertEquals(2, initBody.path("categories").size());
            assertEquals(CAT_1, initBody.path("categories").get(0).path("id").asString());
            assertEquals(2, initBody.path("textChannels").size());
            assertEquals(1, initBody.path("roles").size());
            assertEquals(ROLE_1, initBody.path("roles").get(0).path("id").asString());
            assertEquals(1, initBody.path("emojis").size());
            assertEquals("777001", initBody.path("emojis").get(0).path("id").asString());
            assertEquals("ticket_wave", initBody.path("emojis").get(0).path("name").asString());

            // Advance past 10-minute recent-auth window; ticket settings do not require 428.
            clock.advance(Duration.ofMinutes(15));

            // Foreign category and managed/@everyone role rejected with 400.
            assertEquals(400, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/setup",
                    """
                    {"enrollment":"%s","categoryId":"%s","supportRoleId":"%s","logChannelId":"%s"}
                    """.formatted(enrollmentA, FOREIGN_CAT, ROLE_1, TEXT_1)).statusCode());
            assertEquals(400, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/setup",
                    """
                    {"enrollment":"%s","categoryId":"%s","supportRoleId":"%s","logChannelId":"%s"}
                    """.formatted(enrollmentA, CAT_1, ROLE_MANAGED, TEXT_1)).statusCode());
            assertEquals(400, ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/setup",
                    """
                    {"enrollment":"%s","categoryId":"%s","supportRoleId":"%s","logChannelId":"%s"}
                    """.formatted(enrollmentA, CAT_1, GUILD_A, TEXT_1)).statusCode());

            // Browser initial setup creating all 3 defaults via Discord REST.
            var setupResp = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/setup",
                    """
                    {"enrollment":"%s","maxOpenTicketsPerUser":4,"autoCloseAfterHours":48,"introMessage":"Custom intro"}
                    """.formatted(enrollmentA));
            assertEquals(200, setupResp.statusCode(), setupResp::body);
            var setupBody = JSON.readTree(setupResp.body());
            assertTrue(setupBody.path("configured").asBoolean());
            assertEquals(4, setupBody.path("configuration").path("maxOpenTicketsPerUser").asInt());
            assertEquals(48, setupBody.path("configuration").path("autoCloseAfterHours").asInt());
            assertEquals("Custom intro", setupBody.path("configuration").path("introMessage").asString());
            assertFalse(setupBody.path("categoryMissing").asBoolean());
            assertFalse(setupBody.path("supportRoleMissing").asBoolean());
            assertFalse(setupBody.path("logChannelMissing").asBoolean());
            assertEquals(3, providers.discordMutations().size());
            // Verify default category creation grants explicit access to the bot user ID (not application ID).
            String categoryBody = providers.discordMutations().get(1).body();
            assertTrue(categoryBody.contains("\"id\":\"test-bot-user\""), categoryBody);
            assertFalse(categoryBody.contains("\"id\":\"test-client\""), categoryBody);
            assertTrue(categoryBody.contains("\"allow\":\"117776\""), categoryBody);
            assertEquals(1, setupBody.path("configuration").path("version").asInt());

            // Browser PUT updates to existing guild resources + custom panel text.
            var putResp = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets",
                    """
                    {"enrollment":"%s","version":1,"categoryId":"%s","supportRoleId":"%s","logChannelId":"%s",
                     "maxOpenTicketsPerUser":5,"autoCloseAfterHours":24,
                     "introMessage":"Updated intro","panelTitle":"Support Desk","panelDescription":"Click below."}
                    """.formatted(enrollmentA, CAT_1, ROLE_1, TEXT_1));
            assertEquals(200, putResp.statusCode(), putResp::body);
            assertEquals(2, JSON.readTree(putResp.body()).path("configuration").path("version").asInt());

            // Browser POST /panel posts embed + createTicket button to Discord text channel.
            providers.clearDiscordMutations();
            var panelResp = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/panel",
                    """
                    {"enrollment":"%s","channelId":"%s"}
                    """.formatted(enrollmentA, TEXT_2));
            assertEquals(200, panelResp.statusCode(), panelResp::body);
            assertEquals(1, providers.discordMutations().size());
            String panelBody = providers.discordMutations().getFirst().body();
            assertTrue(panelBody.contains("Support Desk"), panelBody);
            assertTrue(panelBody.contains("createTicket"), panelBody);

            // Discord /ticket-admin update changes max-open-tickets-per-user and increments version to 3.
            var maxOpt = mock(OptionMapping.class);
            when(maxOpt.getName()).thenReturn("max-open-tickets-per-user");
            when(maxOpt.getAsInt()).thenReturn(7);
            String discordReply = invokeDiscordUpdate(gateway.jda(), listener, jdaGuildA, OWNER_A, List.of(maxOpt));
            assertTrue(discordReply.contains("Max active: 7"), discordReply);

            var afterDiscord = JSON.readTree(ownerA.getJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets").body());
            assertEquals(7, afterDiscord.path("configuration").path("maxOpenTicketsPerUser").asInt());
            assertEquals(3, afterDiscord.path("configuration").path("version").asInt());
            assertEquals(CAT_1, afterDiscord.path("configuration").path("categoryId").asString());
            assertEquals("Support Desk", afterDiscord.path("configuration").path("panelTitle").asString());

            // Stale browser PUT with version 2 (loaded before Discord admin's update) -> 409 stale_settings.
            var staleSettingsPut = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets",
                    """
                    {"enrollment":"%s","version":2,"categoryId":"%s","supportRoleId":"%s","logChannelId":"%s",
                     "maxOpenTicketsPerUser":5,"autoCloseAfterHours":24}
                    """.formatted(enrollmentA, CAT_1, ROLE_1, TEXT_1));
            assertEquals(409, staleSettingsPut.statusCode());
            assertEquals("stale_settings", JSON.readTree(staleSettingsPut.body()).path("code").asString());

            // Stale enrollment -> 409 stale_enrollment.
            var stalePut = ownerA.putJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets",
                    """
                    {"enrollment":"%s","version":3,"categoryId":"%s","supportRoleId":"%s","logChannelId":"%s",
                     "maxOpenTicketsPerUser":5,"autoCloseAfterHours":24}
                    """.formatted(java.util.UUID.randomUUID(), CAT_1, ROLE_1, TEXT_1));
            assertEquals(409, stalePut.statusCode());
            assertEquals("stale_enrollment", JSON.readTree(stalePut.body()).path("code").asString());

            // Missing permission posting panel -> 409 discord_permission_denied.
            providers.status("/discord/channels/" + TEXT_2 + "/messages", 403);
            var deniedPanel = ownerA.postJson("/dashboard/api/guilds/" + GUILD_A + "/settings/tickets/panel",
                    """
                    {"enrollment":"%s","channelId":"%s"}
                    """.formatted(enrollmentA, TEXT_2));
            assertEquals(409, deniedPanel.statusCode());
            assertEquals("discord_permission_denied", JSON.readTree(deniedPanel.body()).path("code").asString());

            // Guild detachment revokes transient CREATING ticket reservations, reverts pre-retention CLOSING tickets,
            // marks post-retention CLOSING tickets CLOSED locally, and retains historical tickets/transcripts.
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.update("""
                    INSERT INTO ticket(id, guild_id, ticket_number, opener_id, channel_id, status, correlation_id,
                                       created_at, close_prior_status, close_transcript_retained)
                    VALUES (gen_random_uuid(), ?, 1, '8001', NULL, 'CREATING', gen_random_uuid(), now(), NULL, FALSE),
                           (gen_random_uuid(), ?, 2, '8001', '77002', 'OPEN', gen_random_uuid(), now(), NULL, FALSE),
                           (gen_random_uuid(), ?, 3, '8001', '77003', 'CLOSING', gen_random_uuid(), now(), 'PENDING', FALSE),
                           (gen_random_uuid(), ?, 4, '8001', '77004', 'CLOSING', gen_random_uuid(), now(), 'OPEN', TRUE)
                    """, GUILD_A, GUILD_A, GUILD_A, GUILD_A);
            ownerA.reauthenticateAs(OWNER_A);
            assertEquals(204, ownerA.postEmpty("/dashboard/api/guilds/detach?id=" + GUILD_A + "&enrollment=" + enrollmentA));
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ticket WHERE guild_id = ? AND status = 'CREATING'", Integer.class, GUILD_A));
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ticket WHERE guild_id = ? AND status = 'CLOSING'", Integer.class, GUILD_A));
            assertEquals("OPEN", jdbc.queryForObject(
                    "SELECT status FROM ticket WHERE guild_id = ? AND ticket_number = 2", String.class, GUILD_A));
            assertEquals("PENDING", jdbc.queryForObject(
                    "SELECT status FROM ticket WHERE guild_id = ? AND ticket_number = 3", String.class, GUILD_A));
            assertEquals("CLOSED", jdbc.queryForObject(
                    "SELECT status FROM ticket WHERE guild_id = ? AND ticket_number = 4", String.class, GUILD_A));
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
        assertEquals(200, admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"http://127.0.0.1:" + publicPort + "\"}").statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/providers", """
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"%s"},
                "oauthEnabled":true,"clientId":"test-client","clientSecret":{"action":"REPLACE","value":"test-secret"}},
                "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """.formatted(BOT_TOKEN)).statusCode());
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

    private static String invokeDiscordUpdate(JDA jda, EventListener listener, Guild guild, String actor,
                                              List<OptionMapping> options) throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("ticket-admin");
        when(interaction.getSubcommandName()).thenReturn("update");
        var user = mock(User.class);
        when(user.getId()).thenReturn(actor);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(actor);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(true);
        when(interaction.getMember()).thenReturn(member);
        when(interaction.getOptions()).thenReturn(options);

        var result = new CompletableFuture<String>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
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

    private static Guild jdaGuild(String id, String ownerId) {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(id);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(ownerId));
        when(guild.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
        var cat = mock(Category.class);
        when(cat.getId()).thenReturn(CAT_1);
        when(cat.getName()).thenReturn("Support A");
        var text = mock(TextChannel.class);
        when(text.getId()).thenReturn(TEXT_1);
        when(text.getName()).thenReturn("ticket-logs");
        var role = mock(Role.class);
        when(role.getId()).thenReturn(ROLE_1);
        when(role.getName()).thenReturn("Support Team");
        when(guild.getCategoryById(CAT_1)).thenReturn(cat);
        when(guild.getTextChannelById(TEXT_1)).thenReturn(text);
        when(guild.getRoleById(ROLE_1)).thenReturn(role);
        when(guild.getCategories()).thenReturn(List.of(cat));
        when(guild.getTextChannels()).thenReturn(List.of(text));
        when(guild.getRoles()).thenReturn(List.of(role));
        return guild;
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
            oauthFlow("/dashboard/api/sign-in", discordUserId);
        }

        void reauthenticateAs(String discordUserId) throws Exception {
            oauthFlow("/dashboard/api/reauthenticate", discordUserId);
        }

        private void oauthFlow(String startPath, String discordUserId) throws Exception {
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

        HttpResponse<String> postJsonWithoutCsrf(String path, String json) throws Exception {
            var request = HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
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
        private Instant now = Instant.parse("2026-12-21T00:00:00Z");

        void advance(Duration delta) { now = now.plus(delta); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
