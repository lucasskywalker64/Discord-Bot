package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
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
import java.util.UUID;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
class YouTubeAnnouncementsHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String ONE = "UCaaaaaaaaaaaaaaaaaaaaaa";
    private static final String TWO = "UCbbbbbbbbbbbbbbbbbbbbbb";
    private static final String A = "/dashboard/api/guilds/111/settings/youtube/notifications";
    private static final String B = "/dashboard/api/guilds/222/settings/youtube/notifications";
    private static final String API_KEY = "isolated-youtube-test-key";
    private static final Instant START = Instant.parse("2026-11-20T19:00:00Z");
    @Container static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void managesIndependentSourcesAndDeliversOnlyVerifiedVideosOnce() throws Exception {
        var clock = new TestClock();
        var gateway = new FakeDiscord();
        try (var discord = new ProviderTestServer(); var youtube = new FakeYouTube()) {
            discord.guildOwners.putAll(Map.of("111", "101", "222", "202"));
            discord.guildChannels.put("111", """
                    [{"id":"601","guild_id":"111","type":0,"name":"uploads"},
                     {"id":"602","guild_id":"111","type":5,"name":"streams"}]
                    """);
            discord.guildChannels.put("222", "[{\"id\":\"701\",\"guild_id\":\"222\",\"type\":0,\"name\":\"second\"}]");
            discord.guildRoles.put("111", "[{\"id\":\"501\",\"name\":\"Viewers\",\"position\":1}]");
            discord.guildEmojis.put("111", "[{\"id\":\"901\",\"name\":\"hype\",\"animated\":false}]");
            var jda = mock(JDA.class);
            var application = new SpringApplication(DiscordBotApplication.class);
            application.addInitializers(context -> {
                var generic = (GenericApplicationContext) context;
                discord.register(generic);
                generic.registerBean("youtubeTestClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
                generic.registerBean("youtubeTestDiscord", YouTubeDiscordGateway.class, () -> gateway, bean -> bean.setPrimary(true));
                generic.registerBean("youtubeTestScheduler", ThreadPoolTaskScheduler.class,
                        TestScheduler::new, bean -> bean.setPrimary(true));
                generic.registerBean("youtubeTestFactory", DiscordGatewayFactory.class, () -> (_, _) -> {
                    var builder = mock(JDABuilder.class, RETURNS_SELF);
                    when(builder.build()).thenReturn(jda);
                    return builder;
                }, bean -> bean.setPrimary(true));
            });
            try (var app = application.run("--server.port=0", "--installation.admin.port=0",
                    "--spring.datasource.url=" + postgres.getJdbcUrl(),
                    "--spring.datasource.username=" + postgres.getUsername(),
                    "--spring.datasource.password=" + postgres.getPassword(),
                    "--dashboard.discord.api-base=" + discord.endpoint() + "/discord",
                    "--dashboard.discord.authorize-base=" + discord.endpoint() + "/discord",
                    "--dashboard.youtube.api-base=" + youtube.origin(), "--dashboard.youtube.hub=" + youtube.origin() + "/hub")) {
                var server = (TomcatWebServer) ((WebServerApplicationContext) app).getWebServer();
                int adminPort = Arrays.stream(server.getTomcat().getService().findConnectors()).mapToInt(Connector::getLocalPort)
                        .filter(port -> port != server.getPort()).findFirst().orElseThrow();
                try (var admin = new Browser(adminPort); var a = new Browser(server.getPort());
                     var b = new Browser(server.getPort()); var anonymous = new Browser(server.getPort())) {
                    configureInstallation(admin, a.origin);
                    assertEquals(404, admin.get(A).statusCode());
                    assertEquals(401, anonymous.get(A).statusCode());
                    String enrollmentA = a.enroll("101", "111");
                    discord.discovery = "[{\"id\":\"222\",\"name\":\"Second\",\"owner\":true}]";
                    String enrollmentB = b.enroll("202", "222");
                    var routing = app.getBean(ConfiguredGuilds.class);
                    routing.membership("111", true);
                    routing.membership("222", true);
                    assertEquals(403, b.get(A).statusCode());
                    var missing = a.add(A, enrollmentA, "@missing", "601", "Missing", "501");
                    assertEquals(400, missing.statusCode());
                    assertEquals("unknown_youtube_channel", JSON.readTree(missing.body()).path("code").asString());
                    var escapedOverflow = a.add(A, enrollmentA, "@one", "601", "@here ".repeat(316), "111");
                    assertEquals(400, escapedOverflow.statusCode());
                    assertEquals("invalid_message", JSON.readTree(escapedOverflow.body()).path("code").asString());
                    assertEquals(400, a.add(A, enrollmentA, "@one", "701", "Wrong", "501").statusCode());
                    assertEquals(200, a.add(A, enrollmentA, "@one", "601", "New\\nupload", "501").statusCode());
                    assertEquals(409, a.add(A, enrollmentA, ONE, "602", "Duplicate", "501").statusCode());
                    assertEquals(409, a.add(A, enrollmentA, "one", "602", "Plain handle duplicate", "501").statusCode());
                    assertEquals(200, a.add(A, enrollmentA, "@two", "602", "Original", "111").statusCode());
                    var subscriptions = app.getBean(YouTubeSubscriptions.class);
                    subscriptions.requestPending();
                    assertEquals(2, youtube.requests.size());
                    var aOne = youtube.requests.stream().filter(s -> s.topic().endsWith(ONE)).findFirst().orElseThrow();
                    var aTwo = youtube.requests.stream().filter(s -> s.topic().endsWith(TWO)).findFirst().orElseThrow();
                    assertEquals(200, b.add(B, enrollmentB, "@one", "701", "Second guild", null).statusCode());
                    assertTrue(find(b.get(B), ONE).path("roleId").isNull());
                    var guildView = a.get(A);
                    assertEquals("PENDING", find(guildView, ONE).path("status").asString());
                    assertEquals("hype", JSON.readTree(guildView.body()).path("emojis").path(0).path("name").asString());

                    var registry = app.getBean(CommandRegistry.class);
                    var command = registry.definitions().stream().filter(c -> "youtube".equals(c.getName())).findFirst().orElseThrow();
                    assertEquals(DefaultMemberPermissions.DISABLED, ((SlashCommandData) command).getDefaultPermissions());
                    assertEquals("YouTube announcement settings saved.", discordEdit(registry, jda, UUID.fromString(enrollmentA)));
                    assertEquals("Edited in Discord", find(a.get(A), TWO).path("message").asString());
                    var invalid = a.json("PUT", A + "/" + TWO, Map.of("destinationId", "701", "version", 2,
                            "enrollment", enrollmentA, "message", "Wrong", "roleId", "111"));
                    assertEquals(400, invalid.statusCode());
                    assertEquals("Edited in Discord", find(a.get(A), TWO).path("message").asString());
                    var escapedEdit = a.json("PUT", A + "/" + TWO, Map.of("version", 2,
                            "enrollment", enrollmentA, "message", "@here ".repeat(316)));
                    assertEquals(400, escapedEdit.statusCode());
                    assertEquals("invalid_message", JSON.readTree(escapedEdit.body()).path("code").asString());
                    assertEquals("Edited in Discord", find(a.get(A), TWO).path("message").asString());
                    discord.guildOwners.put("111", "109");
                    assertEquals(403, a.get(A).statusCode());
                    discord.guildOwners.put("111", "101");

                    subscriptions.requestPending();
                    assertEquals(3, youtube.requests.size());
                    var bOne = youtube.requests.getLast();
                    assertEquals(aOne.topic(), bOne.topic());
                    assertNotEquals(aOne.callback(), bOne.callback());
                    assertNotEquals(aOne.secret(), bOne.secret());
                    assertEquals(404, a.confirm(aOne, aOne.topic().replace(ONE, TWO)).statusCode());
                    assertEquals(200, a.confirm(aOne, aOne.topic()).statusCode());
                    assertEquals("ACTIVE", find(a.get(A), ONE).path("status").asString());
                    assertEquals(404, a.feed(bOne, ONE, "upload00001", bOne.secret()).statusCode());
                    assertEquals("example_1", a.confirm(bOne, bOne.topic()).body());
                    assertEquals(200, a.confirm(aTwo, aTwo.topic()).statusCode());
                    assertFalse(a.get(A).body().contains(aOne.secret()));
                    assertFalse(a.get(A).body().contains(aOne.callback()));

                    var worker = app.getBean(YouTubeDeliveryWorker.class);
                    clock.set(START.plusSeconds(5));
                    youtube.video("upload00001", ONE, "none", START.plusSeconds(1), null);
                    youtube.video("upload00002", TWO, "none", START.plusSeconds(1), null);
                    youtube.video("oldvideo001", ONE, "none", START.minusSeconds(1), null);
                    youtube.video("wrongchan01", TWO, "none", START.plusSeconds(1), null);
                    assertEquals(403, a.feed(aOne, ONE, "upload00001", "wrong-key").statusCode());
                    assertEquals(400, a.feed(aOne, TWO, "upload00001", aOne.secret()).statusCode());
                    assertEquals(400, a.feed(aOne, ONE, "wrongchan01", aOne.secret()).statusCode());
                    assertEquals(204, a.feed(aOne, ONE, "oldvideo001", aOne.secret()).statusCode());
                    gateway.results.put("222", new YouTubeDiscordGateway.SendResult.Retry());
                    assertEquals(204, a.feed(aOne, ONE, "upload00001", aOne.secret()).statusCode());
                    assertEquals(204, a.feed(aOne, ONE, "upload00001", aOne.secret()).statusCode());
                    assertEquals(204, a.feed(bOne, ONE, "upload00001", bOne.secret()).statusCode());
                    assertEquals(204, a.feed(aTwo, TWO, "upload00002", aTwo.secret()).statusCode());
                    worker.processDue();
                    assertEquals(List.of("<@&501> New\nupload\nhttps://www.youtube.com/watch?v=upload00001"), gateway.content("601"));
                    assertEquals(List.of("@everyone Edited in Discord\nhttps://www.youtube.com/watch?v=upload00002"), gateway.content("602"));
                    assertEquals(1, gateway.content("701").size());
                    clock.set(START.plusSeconds(35));
                    worker.processDue();
                    assertEquals(2, gateway.content("701").size());
                    assertEquals(1, gateway.content("601").size());
                    youtube.video("rejectvid01", ONE, "none", START.plusSeconds(1), null);
                    gateway.results.put("222", new YouTubeDiscordGateway.SendResult.Rejected());
                    assertEquals(204, a.feed(bOne, ONE, "rejectvid01", bOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(3, gateway.content("701").size());
                    clock.set(START.plusSeconds(335));
                    worker.processDue();
                    assertEquals(4, gateway.content("701").size());

                    Instant original = START.plusSeconds(600);
                    Instant rescheduled = START.plusSeconds(1200);
                    youtube.video("livestream1", ONE, "upcoming", START.minusSeconds(50), original);
                    assertEquals(204, a.feed(aOne, ONE, "livestream1", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(1, gateway.content("601").size());
                    clock.set(original);
                    youtube.video("livestream1", ONE, "upcoming", START.minusSeconds(50), rescheduled);
                    worker.processDue();
                    assertEquals(1, gateway.content("601").size());
                    clock.set(rescheduled);
                    var inFlight = new VideoLookup();
                    youtube.pendingVideoLookups.put("livestream1", inFlight);
                    var concurrent = CompletableFuture.runAsync(worker::processDue);
                    try {
                        assertTrue(inFlight.entered().await(5, TimeUnit.SECONDS));
                        youtube.video("livestream1", ONE, "live", START.minusSeconds(50), rescheduled);
                        assertEquals(204, a.feed(aOne, ONE, "livestream1", aOne.secret()).statusCode());
                    } finally {
                        inFlight.resume().countDown();
                    }
                    worker.processDue();
                    concurrent.join();
                    assertEquals(2, gateway.content("601").size());
                    assertEquals("https://www.youtube.com/watch?v=livestream1", gateway.content("601").getLast());

                    Instant late = rescheduled.plusSeconds(60);
                    youtube.video("racecheck01", ONE, "upcoming", START, null);
                    assertEquals(204, a.feed(aOne, ONE, "racecheck01", aOne.secret()).statusCode());
                    var inFlightCheck = new VideoLookup();
                    youtube.pendingVideoLookups.put("racecheck01", inFlightCheck);
                    var concurrentCheck = CompletableFuture.runAsync(worker::processDue);
                    try {
                        assertTrue(inFlightCheck.entered().await(5, TimeUnit.SECONDS));
                        youtube.video("racecheck01", ONE, "live", START, null);
                        assertEquals(204, a.feed(aOne, ONE, "racecheck01", aOne.secret()).statusCode());
                    } finally {
                        inFlightCheck.resume().countDown();
                    }
                    concurrentCheck.join();
                    worker.processDue();
                    assertEquals(3, gateway.content("601").size());
                    assertEquals("<@&501> New\nupload\nhttps://www.youtube.com/watch?v=racecheck01", gateway.content("601").getLast());

                    youtube.video("reconcile01", ONE, "none", clock.instant(), null);
                    gateway.results.put("111", new YouTubeDiscordGateway.SendResult.Uncertain());
                    gateway.recentMessages.put("https://www.youtube.com/watch?v=reconcile01", "987654");
                    assertEquals(204, a.feed(aOne, ONE, "reconcile01", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(4, gateway.content("601").size());
                    assertEquals(List.of(new HistoryLookup("111", "601",
                            "https://www.youtube.com/watch?v=reconcile01", clock.instant())), gateway.lookups);
                    assertFalse(find(a.get(A), ONE).path("uncertainDelivery").asBoolean());
                    assertEquals(204, a.feed(aOne, ONE, "reconcile01", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(4, gateway.content("601").size());

                    youtube.video("latevideo01", ONE, "upcoming", START, late);
                    assertEquals(204, a.feed(aOne, ONE, "latevideo01", aOne.secret()).statusCode());
                    worker.processDue();
                    clock.set(late.plusSeconds(1801));
                    youtube.video("latevideo01", ONE, "live", START, late);
                    worker.processDue();
                    assertEquals(4, gateway.content("601").size());
                    gateway.results.put("111", new YouTubeDiscordGateway.SendResult.Uncertain());
                    assertEquals(204, a.feed(aOne, ONE, "latevideo01", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(new HistoryLookup("111", "601",
                            "https://www.youtube.com/watch?v=latevideo01", clock.instant()), gateway.lookups.getLast());
                    assertTrue(find(a.get(A), ONE).path("uncertainDelivery").asBoolean());
                    assertEquals(204, a.feed(aOne, ONE, "latevideo01", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(5, gateway.content("601").size());

                    assertEquals(200, a.json("DELETE", A + "/" + TWO + "?enrollment=" + enrollmentA, null).statusCode());
                    assertEquals(404, a.feed(aTwo, TWO, "upload00002", aTwo.secret()).statusCode());
                    var clearRole = a.json("PUT", A + "/" + ONE, Map.of("version", 1,
                            "enrollment", enrollmentA, "clearRole", true));
                    assertEquals(200, clearRole.statusCode(), clearRole::body);
                    assertTrue(find(clearRole, ONE).path("roleId").isNull());
                    youtube.video("norolevid01", ONE, "none", clock.instant(), null);
                    assertEquals(204, a.feed(aOne, ONE, "norolevid01", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(6, gateway.content("601").size());
                    assertEquals("New\nupload\nhttps://www.youtube.com/watch?v=norolevid01", gateway.content("601").getLast());
                    var clearMsg = a.json("PUT", A + "/" + ONE, Map.of("version", find(clearRole, ONE).path("version").asInt(),
                            "enrollment", enrollmentA, "message", ""));
                    assertEquals(200, clearMsg.statusCode(), clearMsg::body);
                    assertEquals("", find(clearMsg, ONE).path("message").asString());
                    youtube.video("nomsgvid001", ONE, "none", clock.instant(), null);
                    assertEquals(204, a.feed(aOne, ONE, "nomsgvid001", aOne.secret()).statusCode());
                    worker.processDue();
                    assertEquals(7, gateway.content("601").size());
                    assertEquals("https://www.youtube.com/watch?v=nomsgvid001", gateway.content("601").getLast());
                    assertEquals("ACTIVE", find(a.get(A), ONE).path("status").asString());
                    youtube.video("detachvideo", ONE, "none", clock.instant(), null);
                    assertEquals(204, a.feed(aOne, ONE, "detachvideo", aOne.secret()).statusCode());
                    a.authenticate("/dashboard/api/reauthenticate", "101");
                    assertEquals(204, a.postForm("/dashboard/api/guilds/detach", Map.of("id", "111", "enrollment", enrollmentA)).statusCode());
                    worker.processDue();
                    assertEquals(7, gateway.content("601").size());
                    assertEquals(404, a.confirm(aOne, aOne.topic()).statusCode());
                    assertEquals("ACTIVE", find(b.get(B), ONE).path("status").asString());
                }
            }
        }
    }

    private static void configureInstallation(Browser admin, String origin) throws Exception {
        assertEquals(204, admin.postForm("/admin/api/claim", Map.of("username", "test-admin", "password", "isolated test passphrase")).statusCode());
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
        assertTrue(JSON.readTree(response.body()).path("youtube").path("apiKeyConfigured").asBoolean());
        assertFalse(response.body().contains(API_KEY));
    }

    @SuppressWarnings("unchecked")
    private static String discordEdit(CommandRegistry registry, JDA jda, UUID enrollment) {
        var interaction = mock(SlashCommandInteraction.class);
        var guild = mock(Guild.class);
        var member = mock(Member.class);
        var user = mock(User.class);
        var role = mock(Role.class);
        var text = mock(TextChannel.class);
        when(guild.getId()).thenReturn("111");
        when(guild.getPublicRole()).thenReturn(role);
        when(guild.getTextChannels()).thenReturn(List.of(text));
        when(role.getId()).thenReturn("111");
        when(text.getId()).thenReturn("602");
        when(text.getName()).thenReturn("streams");
        when(user.getId()).thenReturn("109");
        when(member.getId()).thenReturn("109");
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(false);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getUser()).thenReturn(user);
        when(interaction.getMember()).thenReturn(member);
        when(interaction.getName()).thenReturn("youtube");
        when(interaction.getSubcommandName()).thenReturn("edit");
        var name = mock(OptionMapping.class);
        var message = mock(OptionMapping.class);
        when(name.getName()).thenReturn("name");
        when(message.getName()).thenReturn("message");
        when(name.getAsString()).thenReturn("@two");
        when(message.getAsString()).thenReturn("Edited in Discord");
        when(interaction.getOptions()).thenReturn(List.of(name, message));
        when(interaction.getOptionsByName("name")).thenReturn(List.of(name));
        when(interaction.getOptionsByName("message")).thenReturn(List.of(message));
        var defer = mock(ReplyCallbackAction.class, RETURNS_SELF);
        var hook = mock(InteractionHook.class);
        var edit = mock(WebhookMessageEditAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(defer);
        when(interaction.deferReply(true)).thenReturn(defer);
        when(defer.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(hook.editOriginal(anyString())).thenReturn(edit);
        when(edit.submit()).thenReturn(CompletableFuture.completedFuture(null));
        registry.dispatch(new SlashCommandInteractionEvent(jda, 1, interaction), enrollment);
        var reply = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(hook, timeout(5000)).editOriginal(reply.capture());
        return reply.getValue();
    }

    private static JsonNode find(HttpResponse<String> response, String channel) {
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
        for (var pair : encoded.split("&")) {
            var parts = pair.split("=", 2);
            fields.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static final class Browser implements AutoCloseable {
        private final String origin;
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

        Browser(int port) {
            origin = "http://127.0.0.1:" + port;
        }

        String enroll(String actor, String guild) throws Exception {
            authenticate("/dashboard/api/sign-in", actor);
            assertEquals(204, postForm("/dashboard/api/guilds/prepare", Map.of("id", guild)).statusCode());
            String attempt = JSON.readTree(get("/dashboard/api/guilds").body()).path("preparation").path("attempt").asString();
            assertEquals(204, postForm("/dashboard/api/guilds/confirm", Map.of("attempt", attempt)).statusCode());
            return JSON.readTree(get("/dashboard/api/guilds").body()).path("current").path("enrollment").asString();
        }

        void authenticate(String path, String actor) throws Exception {
            var signIn = postForm(path, Map.of());
            assertEquals(303, signIn.statusCode());
            String state = parameters(URI.create(signIn.headers().firstValue("Location").orElseThrow()).getRawQuery()).get("state");
            assertEquals(303, get("/dashboard/oauth/discord/callback?code=" + actor + "&state=" + encode(state)).statusCode());
        }

        HttpResponse<String> add(String path, String enrollment, String source, String destination, String message, String role) throws Exception {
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
            String form = fields.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
            return request("POST", path, "application/x-www-form-urlencoded", form);
        }

        HttpResponse<String> json(String method, String path, Object body) throws Exception {
            return request(method, path, "application/json", body == null ? "" : JSON.writeValueAsString(body));
        }

        private HttpResponse<String> request(String method, String path, String type, String body) throws Exception {
            var session = get((path.startsWith("/admin/") ? "/admin/api" : "/dashboard/api") + "/session");
            String csrf = JSON.readTree(session.body()).path("csrfToken").asString();
            return send(HttpRequest.newBuilder(URI.create(origin + path)).header("X-CSRF-TOKEN", csrf)
                    .header("Content-Type", type).method(method, HttpRequest.BodyPublishers.ofString(body)).build());
        }

        HttpResponse<String> confirm(Subscription sub, String topic) throws Exception {
            return send(HttpRequest.newBuilder(URI.create(sub.callback() + "?hub.mode=subscribe&hub.challenge=example_1"
                    + "&hub.lease_seconds=7200&hub.topic=" + encode(topic))).GET().build());
        }

        HttpResponse<String> feed(Subscription sub, String channel, String videoId, String key) throws Exception {
            String raw = """
                    <feed xmlns="http://www.w3.org/2005/Atom" xmlns:yt="http://www.youtube.com/xml/schemas/2015">
                      <link rel="self" href="%s"/><entry><yt:videoId>%s</yt:videoId><yt:channelId>%s</yt:channelId></entry>
                    </feed>
                    """.formatted(sub.topic(), videoId, channel);
            var mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] body = raw.getBytes(StandardCharsets.UTF_8);
            String signature = "sha1=" + HexFormat.of().formatHex(mac.doFinal(body));
            return send(HttpRequest.newBuilder(URI.create(sub.callback())).header("Content-Type", "application/atom+xml")
                    .header("X-Hub-Signature", signature).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
        }

        private HttpResponse<String> send(HttpRequest request) throws Exception {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }

        @Override public void close() { http.close(); }
    }

    private record Subscription(String callback, String topic, String secret) {}

    private record VideoLookup(CountDownLatch entered, CountDownLatch resume) {
        VideoLookup() { this(new CountDownLatch(1), new CountDownLatch(1)); }
    }

    private static final class FakeYouTube implements AutoCloseable {
        final HttpServer server;
        final List<Subscription> requests = new CopyOnWriteArrayList<>();
        final Map<String, Map<String, Object>> videos = new ConcurrentHashMap<>();
        final Map<String, VideoLookup> pendingVideoLookups = new ConcurrentHashMap<>();

        FakeYouTube() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(task -> Thread.startVirtualThread(task));
            server.createContext("/channels", exchange -> {
                var params = parameters(exchange.getRequestURI().getRawQuery());
                String handle = params.get("forHandle");
                if ("@missing".equals(handle)) {
                    respond(exchange, Map.of("pageInfo", Map.of("totalResults", 0, "resultsPerPage", 5)));
                    return;
                }
                if ("one".equals(handle) || "@one".equals(handle) || ONE.equals(params.get("id"))) {
                    respond(exchange, Map.of("items", List.of(Map.of("id", ONE, "snippet", Map.of("customUrl", "@one")))));
                    return;
                }
                String id = params.getOrDefault("id", "@two".equals(handle) ? TWO : ONE);
                respond(exchange, Map.of("items", List.of(Map.of("id", id))));
            });
            server.createContext("/videos", exchange -> {
                var params = parameters(exchange.getRequestURI().getRawQuery());
                var ids = List.of(params.get("id").split(","));
                var selected = ids.stream().filter(videos::containsKey).map(videos::get).toList();
                if (params.get("part").contains("liveStreamingDetails")) {
                    var pending = pendingVideoLookups.remove(ids.getFirst());
                    if (pending != null) {
                        pending.entered().countDown();
                        try {
                            if (!pending.resume().await(5, TimeUnit.SECONDS)) throw new IOException("Video check stalled");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                    }
                }
                respond(exchange, Map.of("items", selected));
            });
            server.createContext("/hub", exchange -> {
                try (exchange) {
                    var fields = parameters(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    requests.add(new Subscription(fields.get("hub.callback"), fields.get("hub.topic"), fields.get("hub.secret")));
                    exchange.sendResponseHeaders("subscribe".equals(fields.get("hub.mode")) ? 202 : 400, -1);
                }
            });
            server.start();
        }

        String origin() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        void video(String id, String channel, String kind, Instant published, Instant scheduled) {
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
        final Map<String, SendResult> results = new ConcurrentHashMap<>();
        final Map<String, String> recentMessages = new ConcurrentHashMap<>();
        final List<Send> sends = new CopyOnWriteArrayList<>();
        final List<HistoryLookup> lookups = new CopyOnWriteArrayList<>();

        @Override public CompletableFuture<SendResult> send(String guildId, String destination, String content, String role) {
            sends.add(new Send(destination, content));
            var result = results.remove(guildId);
            return CompletableFuture.completedFuture(result != null ? result : new SendResult.Sent("123456"));
        }

        List<String> content(String destination) {
            return sends.stream().filter(s -> s.destination().equals(destination)).map(Send::content).toList();
        }

        @Override public String findRecent(String guildId, String destination, String url, Instant since) {
            lookups.add(new HistoryLookup(guildId, destination, url, since));
            return recentMessages.remove(url);
        }
    }

    private record Send(String destination, String content) {}

    private record HistoryLookup(String guildId, String destination, String url, Instant since) {}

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
