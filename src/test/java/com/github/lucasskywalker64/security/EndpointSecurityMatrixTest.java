package com.github.lucasskywalker64.security;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.installation.ProviderTestServer;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Self-enforcing endpoint authorization, listener isolation, CSRF, IDOR, and error-redaction matrix.
 * Fails automatically whenever a Spring MVC controller route is added or removed without explicit
 * security classification in {@link #SECURITY_MANIFEST}.
 */
@Testcontainers
class EndpointSecurityMatrixTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String ADMIN_PASSWORD = "isolated-matrix-passphrase";
    private static final String BOT_TOKEN = "test-bot-token";
    private static final String GUILD_ID = "111";
    private static final String RANDOM_UUID = "751970d8-677c-4c79-a274-9cfd4824d07b";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private ProviderTestServer providers;

    enum Listener { ADMIN, PUBLIC }

    enum Access {
        ANONYMOUS,
        LOCAL_ADMIN,
        DASHBOARD_USER,
        GUILD_OWNER,
        TRANSCRIPT_READER,
        WEBHOOK_SIGNED
    }

    enum Csrf { NOT_APPLICABLE, REQUIRED, EXEMPT_WEBHOOK }

    record RouteKey(String method, String pattern) implements Comparable<RouteKey> {
        @Override
        public int compareTo(RouteKey other) {
            int cmp = pattern.compareTo(other.pattern);
            return cmp != 0 ? cmp : method.compareTo(other.method);
        }

        @Override
        public String toString() {
            return method + " " + pattern;
        }
    }

    record Policy(Listener listener, Access access, Csrf csrf) {}

    private static final Map<RouteKey, Policy> SECURITY_MANIFEST = buildManifest();

    private static Map<RouteKey, Policy> buildManifest() {
        var m = new LinkedHashMap<RouteKey, Policy>();
        // Admin listener - anonymous / claim bootstrap
        put(m, "GET", "/admin/api/session", Listener.ADMIN, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/claim", Listener.ADMIN, Access.ANONYMOUS, Csrf.REQUIRED);

        // Admin listener - authenticated local admin
        put(m, "POST", "/admin/api/password", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/configuration", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/setup/providers", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/setup/deployment", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/setup/storage", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/discord", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/twitch", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/youtube", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/deployment", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/storage", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/configuration/discord/retry", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/accounts", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "GET", "/admin/api/accounts/releases", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/accounts/releases/{id}", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/accounts/{id}/recovery-link", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/accounts/{id}/revoke-recovery-link", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/discord-authorization-test", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/discord-authorization-test", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/twitch-authorization-test", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/twitch-authorization-test", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/twitch/shared-chat", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/twitch/shared-chat/provision", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/replace", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/reauthorize", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/confirm", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/discard", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/disable", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/enable", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "POST", "/admin/api/twitch/shared-chat/remove", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);
        put(m, "GET", "/admin/api/youtube/subscriptions", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/admin/api/youtube/subscriptions/retry", Listener.ADMIN, Access.LOCAL_ADMIN, Csrf.REQUIRED);

        // Public dashboard - anonymous / OAuth / recovery entrypoints
        put(m, "GET", "/dashboard/api/session", Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/sign-in", Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/recovery", Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/recover", Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/confirm-recovery", Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/discard-recovery", Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "GET", OAuthCallbackUrls.DISCORD_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "GET", OAuthCallbackUrls.TWITCH_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);

        // Public dashboard - authenticated dashboard user
        put(m, "GET", "/dashboard/api/account", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/recovery-code", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/reauthenticate", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/replace-discord", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/replacement", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/confirm-replacement", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/discard-replacement", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/logout", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/refresh", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/request-release", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/prove-release", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/retry", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/prepare", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/cancel", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/confirm", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/abandon", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/reconfirm", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/detach", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/twitch", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/twitch/link", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/reauthorize", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/replace", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/chat/streamer", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/chat/private", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/chat/reauthorize", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/chat/shared", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/chat/detach", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/twitch/pending-confirmation", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/twitch/confirm", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/discard", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/detach", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/abandon", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/twitch/retry", Listener.PUBLIC, Access.DASHBOARD_USER, Csrf.REQUIRED);

        // Public dashboard - guild-scoped settings (requires guild ownership)
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/general", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "PUT", "/dashboard/api/guilds/{guildId}/settings/general", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/messages", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/messages", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/messages/{channelId}/{messageId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "PATCH", "/dashboard/api/guilds/{guildId}/settings/messages/{channelId}/{messageId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "DELETE", "/dashboard/api/guilds/{guildId}/settings/messages/{channelId}/{messageId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/reaction-roles", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/reaction-roles", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "DELETE", "/dashboard/api/guilds/{guildId}/settings/reaction-roles/{roleId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/tickets", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/tickets/setup", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "PUT", "/dashboard/api/guilds/{guildId}/settings/tickets", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/tickets/panel", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/twitch/notifications", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/twitch/notifications", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "PUT", "/dashboard/api/guilds/{guildId}/settings/twitch/notifications/{twitchUserId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "DELETE", "/dashboard/api/guilds/{guildId}/settings/twitch/notifications/{twitchUserId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/twitch/shoutouts", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/twitch/shoutouts/add", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/twitch/shoutouts/remove", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/twitch/shoutouts/removeall", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/twitch/check-in", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/twitch/check-in", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "PUT", "/dashboard/api/guilds/{guildId}/settings/twitch/check-in/{rewardId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "DELETE", "/dashboard/api/guilds/{guildId}/settings/twitch/check-in/{rewardId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "GET", "/dashboard/api/guilds/{guildId}/settings/youtube/notifications", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.NOT_APPLICABLE);
        put(m, "POST", "/dashboard/api/guilds/{guildId}/settings/youtube/notifications", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "PUT", "/dashboard/api/guilds/{guildId}/settings/youtube/notifications/{channelId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);
        put(m, "DELETE", "/dashboard/api/guilds/{guildId}/settings/youtube/notifications/{channelId}", Listener.PUBLIC, Access.GUILD_OWNER, Csrf.REQUIRED);

        // Public transcripts surface
        put(m, "GET", TranscriptUrls.SIGN_IN_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", TranscriptUrls.AUTH_START_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "GET", OAuthCallbackUrls.TRANSCRIPT_DISCORD_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", TranscriptUrls.LOGOUT_PATH, Listener.PUBLIC, Access.ANONYMOUS, Csrf.REQUIRED);
        put(m, "GET", TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}", Listener.PUBLIC, Access.TRANSCRIPT_READER, Csrf.NOT_APPLICABLE);
        put(m, "GET", TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}/attachments", Listener.PUBLIC, Access.TRANSCRIPT_READER, Csrf.NOT_APPLICABLE);
        put(m, "GET", TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}/attachments/{attachmentId}", Listener.PUBLIC, Access.TRANSCRIPT_READER, Csrf.NOT_APPLICABLE);

        // External webhooks (HMAC-verified, CSRF-exempt)
        put(m, "POST", OAuthCallbackUrls.TWITCH_EVENTSUB_PATH, Listener.PUBLIC, Access.WEBHOOK_SIGNED, Csrf.EXEMPT_WEBHOOK);
        put(m, "GET", OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH + "/{callbackId}", Listener.PUBLIC, Access.ANONYMOUS, Csrf.NOT_APPLICABLE);
        put(m, "POST", OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH + "/{callbackId}", Listener.PUBLIC, Access.WEBHOOK_SIGNED, Csrf.EXEMPT_WEBHOOK);

        return Map.copyOf(m);
    }

    private static void put(Map<RouteKey, Policy> map, String method, String pattern,
                            Listener listener, Access access, Csrf csrf) {
        map.put(new RouteKey(method, pattern), new Policy(listener, access, csrf));
    }

    @BeforeEach
    void startProviders() throws Exception {
        providers = new ProviderTestServer();
    }

    @AfterEach
    void stopProviders() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void everyRegisteredRouteIsClassifiedAndEnforcedForListenersAuthCsrfIdorAndRedaction() throws Exception {
        try (var app = startApplication()) {
            var server = (TomcatWebServer) ((WebServerApplicationContext) app).getWebServer();
            int publicPort = server.getPort();
            int adminPort = Arrays.stream(server.getTomcat().getService().findConnectors())
                    .mapToInt(Connector::getLocalPort)
                    .filter(port -> port != publicPort)
                    .findFirst().orElseThrow();

            // 1. Exhaustiveness check: fail loud on any unclassified or stale Spring controller route.
            Set<RouteKey> discovered = discoverApplicationRoutes(app);
            Set<RouteKey> unclassified = new TreeSet<>(discovered);
            unclassified.removeAll(SECURITY_MANIFEST.keySet());
            Set<RouteKey> stale = new TreeSet<>(SECURITY_MANIFEST.keySet());
            stale.removeAll(discovered);
            assertTrue(unclassified.isEmpty(),
                    "Unclassified Spring routes found (add them to SECURITY_MANIFEST): " + unclassified);
            assertTrue(stale.isEmpty(),
                    "Stale routes in SECURITY_MANIFEST no longer exist: " + stale);

            // 2. Claim admin and enable Discord OAuth so dashboard/transcript surfaces are active.
            var adminClient = new Client(adminPort);
            var anonAdminClient = new Client(adminPort);
            var anonPublicClient = new Client(publicPort);
            var ownerClient = new Client(publicPort);
            var intruderClient = new Client(publicPort);
            try {
                claimAndConfigureDiscord(adminClient, publicPort);
                String adminCsrf = adminCsrf(anonAdminClient);
                String publicCsrf = dashboardCsrf(anonPublicClient);

                // Sign in owner (101, owns guild 111) and intruder (202, does not own guild 111).
                signInDashboard(ownerClient, "101");
                providers.guildOwners.put(GUILD_ID, "101");
                assertEquals(204, ownerClient.send("POST", "/dashboard/api/guilds/prepare?id=" + GUILD_ID,
                        dashboardCsrf(ownerClient), null).statusCode());
                JsonNode guildsJson = JSON.readTree(ownerClient.get("/dashboard/api/guilds").body());
                String attempt = guildsJson.path("preparation").path("attempt").asString();
                assertEquals(204, ownerClient.send("POST", "/dashboard/api/guilds/confirm?attempt=" + attempt,
                        dashboardCsrf(ownerClient), null).statusCode());
                String enrollment = JSON.readTree(ownerClient.get("/dashboard/api/guilds").body())
                        .path("current").path("enrollment").asString();

                signInDashboard(intruderClient, "202");

                // 3. Probe every route in the manifest.
                for (var entry : SECURITY_MANIFEST.entrySet()) {
                    RouteKey route = entry.getKey();
                    Policy policy = entry.getValue();
                    String path = materializePath(route.pattern());

                    // 3a. Listener isolation (wrong listener must return 404 even with spoofed proxy headers).
                    int wrongPort = policy.listener() == Listener.ADMIN ? publicPort : adminPort;
                    var wrongListenerReq = HttpRequest.newBuilder(uri(wrongPort, path))
                            .header("X-Forwarded-Port", String.valueOf(policy.listener() == Listener.ADMIN ? adminPort : publicPort))
                            .header("X-Forwarded-Host", "127.0.0.1:" + (policy.listener() == Listener.ADMIN ? adminPort : publicPort))
                            .method(route.method(), bodyFor(route.method()))
                            .build();
                    var wrongListenerResp = anonPublicClient.raw(wrongListenerReq);
                    assertEquals(404, wrongListenerResp.statusCode(),
                            "Listener isolation failed for " + route + " on wrong port");

                    // 3b. Unauthenticated access must be denied for protected routes.
                    int targetPort = policy.listener() == Listener.ADMIN ? adminPort : publicPort;
                    if (policy.access() == Access.LOCAL_ADMIN) {
                        var resp = anonAdminClient.send(route.method(), path,
                                policy.csrf() == Csrf.REQUIRED ? adminCsrf : null,
                                jsonBodyIfMutation(route.method()));
                        assertEquals(401, resp.statusCode(),
                                "Unauthenticated LOCAL_ADMIN route must return 401: " + route);
                    } else if (policy.access() == Access.DASHBOARD_USER || policy.access() == Access.GUILD_OWNER) {
                        var resp = anonPublicClient.send(route.method(), path,
                                policy.csrf() == Csrf.REQUIRED ? publicCsrf : null,
                                jsonBodyIfMutation(route.method()));
                        assertEquals(401, resp.statusCode(),
                                "Unauthenticated dashboard route must return 401: " + route);
                    } else if (policy.access() == Access.WEBHOOK_SIGNED) {
                        var resp = anonPublicClient.send(route.method(), path, null, "{}");
                        assertTrue(resp.statusCode() == 403 || resp.statusCode() == 404,
                                "Unsigned webhook must return 403/404 for " + route + ", got " + resp.statusCode());
                    } else if (policy.access() == Access.TRANSCRIPT_READER) {
                        var resp = anonPublicClient.send(route.method(), path, null, null);
                        if (route.pattern().endsWith("/attachments")) {
                            assertEquals(401, resp.statusCode(),
                                    "Unauthenticated transcript attachments JSON route must return 401: " + route);
                        } else {
                            assertEquals(302, resp.statusCode(),
                                    "Unauthenticated transcript browser route must redirect to sign-in: " + route);
                            assertTrue(resp.headers().firstValue("Location").orElse("")
                                    .startsWith(TranscriptUrls.SIGN_IN_PATH),
                                    "Transcript redirect must target sign-in: " + route);
                        }
                    }

                    // 3c. CSRF rejection (missing and invalid token must return 403 for browser mutations).
                    if (policy.csrf() == Csrf.REQUIRED) {
                        Client actor = switch (policy.access()) {
                            case LOCAL_ADMIN -> adminClient;
                            case DASHBOARD_USER, GUILD_OWNER -> ownerClient;
                            default -> targetPort == adminPort ? anonAdminClient : anonPublicClient;
                        };
                        var missingCsrf = actor.send(route.method(), path, null, jsonBodyIfMutation(route.method()));
                        assertEquals(403, missingCsrf.statusCode(),
                                "Missing CSRF token must return 403: " + route);
                        var bogusCsrf = actor.send(route.method(), path, "bogus-csrf-token",
                                jsonBodyIfMutation(route.method()));
                        assertEquals(403, bogusCsrf.statusCode(),
                                "Invalid CSRF token must return 403: " + route);
                    }

                    // 3d. Cross-guild IDOR check: authenticated non-owner intruder must never access guild 111.
                    if (policy.access() == Access.GUILD_OWNER) {
                        boolean needsEnrollment = route.method().equals("DELETE")
                                || ("GET".equals(route.method()) && path.contains("/settings/messages/"));
                        String idorPath = path + (needsEnrollment ? "?enrollment=" + enrollment : "");
                        String body = switch (route.method()) {
                            case "POST", "PUT" -> "{\"enrollment\":\"" + enrollment + "\",\"version\":1,"
                                    + "\"categoryId\":\"1\",\"supportRoleId\":\"2\",\"logChannelId\":\"3\","
                                    + "\"maxOpenTicketsPerUser\":1,\"autoCloseAfterHours\":24,"
                                    + "\"username\":\"streamer\",\"channelId\":\"4\",\"source\":\"UC1234567890123456789012\","
                                    + "\"destinationId\":\"4\",\"messageInput\":\"5\",\"roleId\":\"2\",\"emoji\":\"👍\","
                                    + "\"rewardId\":\"reward-1\",\"requiredCount\":5,\"durationDays\":7}";
                            default -> null;
                        };
                        if (path.contains("/settings/messages") && Set.of("POST", "PATCH").contains(route.method())) {
                            body = "{\"enrollment\":\"" + enrollment
                                    + "\",\"channelId\":\"4\",\"embed\":false,\"message\":\"Test message\"}";
                        }
                        if ("POST".equals(route.method()) && path.contains("/shoutouts/")) {
                            body = path.endsWith("/removeall") ? "{\"confirmed\":true}" : "{\"names\":[\"streamer\"]}";
                        }
                        if (path.contains("/settings/twitch/check-in")) {
                            if ("DELETE".equals(route.method())) {
                                idorPath += "&streamerBindingId=" + RANDOM_UUID + "&version=1";
                            } else if (Set.of("POST", "PUT").contains(route.method())) {
                                String selector = "POST".equals(route.method()) ? ",\"rewardId\":\"reward-1\"" : ",\"version\":1";
                                body = "{\"enrollment\":\"" + enrollment + "\",\"streamerBindingId\":\"" + RANDOM_UUID
                                        + "\",\"mode\":\"FIRST\"" + selector + "}";
                            }
                        }
                        var resp = intruderClient.send(route.method(), idorPath, dashboardCsrf(intruderClient), body);
                        assertTrue(resp.statusCode() == 403 || resp.statusCode() == 404 || resp.statusCode() == 409,
                                "Cross-guild IDOR check failed for " + route + ": got " + resp.statusCode()
                                        + " body=" + resp.body());
                    }
                }

                // Guild lifecycle IDOR checks targeting owner's enrolled guild 111.
                assertEquals(409, intruderClient.send("POST", "/dashboard/api/guilds/prepare?id=" + GUILD_ID,
                        dashboardCsrf(intruderClient), null).statusCode());
                assertEquals(403, intruderClient.send("POST",
                        "/dashboard/api/guilds/detach?id=" + GUILD_ID + "&enrollment=" + enrollment,
                        dashboardCsrf(intruderClient), null).statusCode());

                // 4. Error redaction & CSP security headers.
                var adminPage = adminClient.get("/admin/");
                assertTrue(adminPage.headers().firstValue("Content-Security-Policy").orElse("")
                        .contains("frame-ancestors 'none'"));
                var dashboardPage = anonPublicClient.get("/dashboard/");
                assertTrue(dashboardPage.headers().firstValue("Content-Security-Policy").orElse("")
                        .contains("frame-ancestors 'none'"));

                List<HttpResponse<String>> errorSamples = List.of(
                        adminClient.send("POST", "/admin/api/configuration/deployment",
                                adminCsrf(adminClient), "{not-valid-json"),
                        ownerClient.send("PUT", "/dashboard/api/guilds/" + GUILD_ID + "/settings/general",
                                dashboardCsrf(ownerClient), "{not-valid-json"),
                        anonAdminClient.get("/admin/api/configuration"),
                        ownerClient.send("POST", "/dashboard/api/logout", null, null));
                for (var resp : errorSamples) {
                    assertTrue(resp.statusCode() >= 400 && resp.statusCode() < 500,
                            "Expected 4xx error sample, got " + resp.statusCode());
                    String body = resp.body();
                    assertFalse(body.contains("at com.github."), "Leaked stack trace: " + body);
                    assertFalse(body.contains("PSQLException"), "Leaked SQL error: " + body);
                    assertFalse(body.contains(BOT_TOKEN), "Leaked bot token: " + body);
                    assertFalse(body.contains(ADMIN_PASSWORD), "Leaked admin password: " + body);
                }
            } finally {
                adminClient.close();
                anonAdminClient.close();
                anonPublicClient.close();
                ownerClient.close();
                intruderClient.close();
            }
        }
    }

    private static Set<RouteKey> discoverApplicationRoutes(ConfigurableApplicationContext app) {
        var mapping = app.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        Set<RouteKey> routes = new LinkedHashSet<>();
        mapping.getHandlerMethods().forEach((info, handler) -> {
            String pkg = handler.getBeanType().getPackageName();
            if (!pkg.startsWith("com.github.lucasskywalker64")) {
                return;
            }
            Set<String> patterns = info.getPatternValues();
            Set<String> methods = info.getMethodsCondition().getMethods().stream()
                    .map(Enum::name)
                    .collect(java.util.stream.Collectors.toSet());
            if (methods.isEmpty()) {
                methods = Set.of(
                        HttpMethod.GET.name(),
                        HttpMethod.POST.name(),
                        HttpMethod.PUT.name(),
                        HttpMethod.DELETE.name(),
                        HttpMethod.PATCH.name());
            }
            for (String pattern : patterns) {
                for (String method : methods) {
                    routes.add(new RouteKey(method, pattern));
                }
            }
        });
        return routes;
    }

    private static String materializePath(String pattern) {
        return pattern
                .replace("{guildId}", GUILD_ID)
                .replace("{ticketNumber}", "1")
                .replace("{attachmentId}", "123456789012345678")
                .replace("{id}", RANDOM_UUID)
                .replace("{callbackId}", RANDOM_UUID)
                .replace("{twitchUserId}", "99999")
                .replace("{rewardId}", "reward-1")
                .replace("{messageId}", "700001")
                .replace("{channelId}", pattern.contains("/settings/messages/") ? "800001" : "UC1234567890123456789012")
                .replace("{roleId}", "2");
    }

    private static HttpRequest.BodyPublisher bodyFor(String method) {
        return switch (method) {
            case "POST", "PUT", "PATCH" -> HttpRequest.BodyPublishers.ofString("{}");
            default -> HttpRequest.BodyPublishers.noBody();
        };
    }

    private static String jsonBodyIfMutation(String method) {
        return switch (method) {
            case "POST", "PUT", "PATCH" -> "{}";
            default -> null;
        };
    }

    private ConfigurableApplicationContext startApplication() {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> providers.register((GenericApplicationContext) context));
        application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                "matrixClock", Clock.class,
                () -> Clock.fixed(Instant.parse("2026-12-30T12:00:00Z"), ZoneOffset.UTC),
                bean -> bean.setPrimary(true)));
        application.addInitializers(context -> ((GenericApplicationContext) context).registerBean(
                "matrixGatewayFactory", DiscordGatewayFactory.class,
                () -> (_, _) -> { throw new IllegalArgumentException("Provider unavailable"); }));
        return application.run(
                "--server.port=0",
                "--installation.admin.port=0",
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
    }

    private void claimAndConfigureDiscord(Client admin, int publicPort) throws Exception {
        String claimBody = "username=matrix-admin&password=" + URLEncoder.encode(ADMIN_PASSWORD, StandardCharsets.UTF_8);
        assertEquals(204, admin.sendForm("/admin/api/claim", claimBody, adminCsrf(admin)).statusCode());
        String deployBody = JSON.writeValueAsString(Map.of("publicUrl", "http://127.0.0.1:" + publicPort));
        assertEquals(200, admin.send("POST", "/admin/api/setup/deployment", adminCsrf(admin), deployBody).statusCode());
        String providersBody = JSON.writeValueAsString(Map.of(
                "discord", Map.of(
                        "botEnabled", true,
                        "botToken", Map.of("action", "REPLACE", "value", BOT_TOKEN),
                        "oauthEnabled", true,
                        "clientId", "test-client",
                        "clientSecret", Map.of("action", "REPLACE", "value", "test-secret")),
                "twitch", Map.of(
                        "enabled", false,
                        "clientId", "",
                        "clientSecret", Map.of("action", "KEEP"))));
        assertEquals(200, admin.send("POST", "/admin/api/setup/providers", adminCsrf(admin), providersBody).statusCode());
    }

    private static void signInDashboard(Client client, String discordUserId) throws Exception {
        String csrf = dashboardCsrf(client);
        var start = client.sendForm("/dashboard/api/sign-in",
                "_csrf=" + URLEncoder.encode(csrf, StandardCharsets.UTF_8), null);
        assertEquals(303, start.statusCode());
        String authorizeUrl = start.headers().firstValue("Location").orElseThrow();
        String state = Arrays.stream(URI.create(authorizeUrl).getRawQuery().split("&"))
                .filter(part -> part.startsWith("state="))
                .map(part -> URLDecoder.decode(part.substring("state=".length()), StandardCharsets.UTF_8))
                .findFirst().orElseThrow();
        String callback = OAuthCallbackUrls.DISCORD_PATH + "?code=" + discordUserId
                + "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8);
        var finished = client.get(callback);
        assertEquals(303, finished.statusCode());
        assertEquals("/dashboard/", finished.headers().firstValue("Location").orElseThrow());
    }

    private static String adminCsrf(Client admin) throws Exception {
        return JSON.readTree(admin.get("/admin/api/session").body()).path("csrfToken").asString();
    }

    private static String dashboardCsrf(Client client) throws Exception {
        return JSON.readTree(client.get("/dashboard/api/session").body()).path("csrfToken").asString();
    }

    private static URI uri(int port, String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static final class Client implements AutoCloseable {
        private final int port;
        private final HttpClient http;

        Client(int port) {
            this.port = port;
            this.http = HttpClient.newBuilder()
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        HttpResponse<String> get(String path) throws Exception {
            return send("GET", path, null, null);
        }

        HttpResponse<String> send(String method, String path, String csrf, String jsonBody) throws Exception {
            var builder = HttpRequest.newBuilder(uri(port, path));
            if (csrf != null) {
                builder.header("X-CSRF-TOKEN", csrf);
            }
            if (jsonBody != null) {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> sendForm(String path, String formBody, String csrf) throws Exception {
            var builder = HttpRequest.newBuilder(uri(port, path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody));
            if (csrf != null) {
                builder.header("X-CSRF-TOKEN", csrf);
            }
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> raw(HttpRequest request) throws Exception {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            http.close();
        }
    }
}
