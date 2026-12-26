package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.ticket.TicketRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.AttachmentObjectStorage;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentKeys;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentService;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentService.ImportedAttachment;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentStatus;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Attachment;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ContentFormat;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Message;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.installation.ProviderTestServer;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class TranscriptAttachmentsHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "222";
    private static final String DEPARTED_READER = "501";
    private static final String OWNER_OLD = "101";
    private static final String OWNER_NEW = "202";
    private static final String OTHER_GUILD_USER = "601";
    private static final String ATT_A_PNG = "1441518057536356503";
    private static final String ATT_A_NOMIME = "1441518057536356504";
    private static final String ATT_A_FAILED = "1441518057536356505";
    private static final String ATT_B_PNG = "1553961213367427112";
    private static final Pattern CSRF_INPUT = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");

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
    }

    @AfterEach
    void tearDown() {
        if (providers != null) {
            providers.close();
        }
    }

    @Test
    void enforcesAttachmentSigningIsolationRestartSurvivalKeySubstitutionIdentitySwitchAndDisabledStorage() throws Exception {
        UUID ticketA1;
        UUID ticketB1;
        String keyAPng = TicketAttachmentKeys.buildObjectKey(GUILD_A, 1, ATT_A_PNG, "スクリーン ショット.png");
        String keyANoMime = TicketAttachmentKeys.buildObjectKey(GUILD_A, 1, ATT_A_NOMIME, "raw dump");
        String keyBPng = TicketAttachmentKeys.buildObjectKey(GUILD_B, 1, ATT_B_PNG, "secret-b.png");

        // Phase 1: Configure OAuth + S3 storage, seed tickets and upload objects through the real S3 adapter.
        try (var app = startApp()) {
            var admin = new Browser(app.adminOrigin());
            claimAndConfigureOAuthAndStorage(admin, app.publicOrigin(), true);

            var ticketRepo = app.context.getBean(TicketRepository.class);
            var transcriptService = app.context.getBean(TranscriptService.class);
            var attachmentService = app.context.getBean(TicketAttachmentService.class);
            var storage = app.context.getBean(AttachmentObjectStorage.class);

            ticketA1 = seedTicket(ticketRepo, GUILD_A, 1, DEPARTED_READER);
            transcriptService.importSnapshot(ticketA1, new TranscriptSnapshot(
                    1, GUILD_A, 1, "ticket-1", DEPARTED_READER, null, OWNER_OLD, "Closed",
                    clock.instant(), clock.instant(), clock.instant(),
                    List.of(new Message("m1", DEPARTED_READER, "Departed", null, false, clock.instant(), null,
                            ContentFormat.MARKDOWN, "See files", Mentions.EMPTY, null, List.of(),
                            List.of(
                                    new Attachment(ATT_A_PNG, "スクリーン ショット.png", "image/png", 999),
                                    new Attachment(ATT_A_NOMIME, "raw dump", null, 11),
                                    new Attachment(ATT_A_FAILED, "broken.pdf", "application/pdf", 500)
                            ), null))),
                    Set.of(DEPARTED_READER, OWNER_OLD));

            ticketB1 = seedTicket(ticketRepo, GUILD_B, 1, OTHER_GUILD_USER);
            transcriptService.importSnapshot(ticketB1, new TranscriptSnapshot(
                    1, GUILD_B, 1, "ticket-1", OTHER_GUILD_USER, null, OTHER_GUILD_USER, null,
                    clock.instant(), clock.instant(), clock.instant(),
                    List.of(new Message("m2", OTHER_GUILD_USER, "Other", null, false, clock.instant(), null,
                            ContentFormat.MARKDOWN, "Private B", Mentions.EMPTY, null, List.of(),
                            List.of(new Attachment(ATT_B_PNG, "secret-b.png", "image/png", 14)), null))),
                    Set.of(OTHER_GUILD_USER));

            uploadBytes(storage, keyAPng, "png-payload-a", "image/png");
            uploadBytes(storage, keyANoMime, "no-mime-a", "application/octet-stream");
            uploadBytes(storage, keyBPng, "secret-guild-b", "image/png");

            attachmentService.importAttachments(ticketA1, List.of(
                    new ImportedAttachment(ATT_A_PNG, "m1", "スクリーン ショット.png", "image/png",
                            999, 13L, TicketAttachmentStatus.ARCHIVED, keyAPng, null, clock.instant()),
                    new ImportedAttachment(ATT_A_NOMIME, "m1", "raw dump", null,
                            11, 9L, TicketAttachmentStatus.ARCHIVED, keyANoMime, null, clock.instant()),
                    new ImportedAttachment(ATT_A_FAILED, "m1", "broken.pdf", "application/pdf",
                            500, null, TicketAttachmentStatus.FAILED, null, "Attachment upload failed", clock.instant())
            ));
            attachmentService.importAttachments(ticketB1, List.of(
                    new ImportedAttachment(ATT_B_PNG, "m2", "secret-b.png", "image/png",
                            14, 14L, TicketAttachmentStatus.ARCHIVED, keyBPng, null, clock.instant())
            ));
        }

        // Phase 2: Restart app against the same DB to verify attachment references survive restart.
        try (var app = startApp()) {
            var admin = new Browser(app.adminOrigin());
            loginAdmin(admin);
            updatePublicUrl(admin, app.publicOrigin());

            var db = app.context.getBean(JdbcTemplate.class);
            String ticketAPath = TranscriptUrls.relativePath(GUILD_A, 1);
            String ticketAAttachments = TranscriptUrls.attachmentsPath(GUILD_A, 1);
            String attAPngPath = TranscriptUrls.attachmentPath(GUILD_A, 1, ATT_A_PNG);
            String attAFailedPath = TranscriptUrls.attachmentPath(GUILD_A, 1, ATT_A_FAILED);
            String ticketBAttachments = TranscriptUrls.attachmentsPath(GUILD_B, 1);
            String attBPngPath = TranscriptUrls.attachmentPath(GUILD_B, 1, ATT_B_PNG);

            // 1. Unauthenticated direct download redirects 302 to sign-in returning to parent transcript page.
            var unauth = new Browser(app.publicOrigin());
            var unauthDownload = unauth.get(attAPngPath);
            assertEquals(302, unauthDownload.statusCode());
            assertEquals("/transcripts/sign-in?returnTo=" + ticketAPath,
                    unauthDownload.headers().firstValue("Location").orElseThrow());
            assertEquals(401, unauth.get(ticketAAttachments).statusCode());

            // 2. Public dashboard session and local-admin session grant ZERO attachment access.
            var dashboardUser = new Browser(app.publicOrigin());
            signInDashboard(dashboardUser, OWNER_OLD);
            assertEquals(401, dashboardUser.get(ticketAAttachments).statusCode());
            assertEquals(302, dashboardUser.get(attAPngPath).statusCode());
            String adminCookie = admin.cookieValue("DISCORD_BOT_LOCAL_ADMIN");
            assertNotNull(adminCookie);
            assertEquals(401, unauth.getWithCookie(ticketAAttachments, "DISCORD_BOT_LOCAL_ADMIN=" + adminCookie).statusCode());
            assertEquals(302, unauth.getWithCookie(attAPngPath, "DISCORD_BOT_LOCAL_ADMIN=" + adminCookie).statusCode());

            // 3. Departed reader signs in via #63 WITHOUT creating a dashboard account, views transcript and downloads attachments.
            int accountsBefore = count(db, "dashboard_account");
            var reader = new Browser(app.publicOrigin());
            signInTranscriptReader(reader, ticketAPath, DEPARTED_READER);
            assertEquals(accountsBefore, count(db, "dashboard_account"));

            var htmlRes = reader.get(ticketAPath);
            assertEquals(200, htmlRes.statusCode());
            assertTrue(htmlRes.body().contains("スクリーン ショット.png"));
            assertTrue(htmlRes.body().contains("Unknown file type"));
            assertTrue(htmlRes.body().contains("Attachment upload failed"));
            assertFalse(htmlRes.body().contains(keyAPng));
            String csp = htmlRes.headers().firstValue("Content-Security-Policy").orElseThrow();
            assertTrue(csp.contains(providers.endpoint()), "CSP should include local HTTP S3 origin: " + csp);

            var mapRes = reader.get(ticketAAttachments);
            assertEquals(200, mapRes.statusCode());
            JsonNode urlMap = JSON.readTree(mapRes.body());
            assertEquals(2, urlMap.size());
            assertTrue(urlMap.has(ATT_A_PNG));
            assertTrue(urlMap.has(ATT_A_NOMIME));
            assertFalse(urlMap.has(ATT_A_FAILED));

            // Signed URL from map downloads exact bytes from S3.
            String signedPngUrl = urlMap.get(ATT_A_PNG).asString();
            var rawS3Res = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(signedPngUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rawS3Res.statusCode());
            assertEquals("png-payload-a", rawS3Res.body());

            // Direct download link returns 302 to fresh presigned URL with UTF-8 Content-Disposition without extra login.
            var redirectRes = reader.get(attAPngPath);
            assertEquals(302, redirectRes.statusCode());
            String redirectLocation = redirectRes.headers().firstValue("Location").orElseThrow();
            assertTrue(redirectLocation.contains(keyAPng));
            assertTrue(URLDecoder.decode(URI.create(redirectLocation).getRawQuery(), StandardCharsets.UTF_8)
                    .contains("response-content-disposition=attachment;"));
            var downloaded = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(redirectLocation)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, downloaded.statusCode());
            assertEquals("png-payload-a", downloaded.body());

            // Failed attachment returns 404 on download endpoint.
            assertEquals(404, reader.get(attAFailedPath).statusCode());

            // 4. Cross-guild access and arbitrary object-key substitution are rejected cleanly.
            assertEquals(404, reader.get(ticketBAttachments).statusCode());
            assertEquals(404, reader.get(attBPngPath).statusCode());
            assertEquals(404, reader.get(ticketAAttachments + "/" + ATT_B_PNG).statusCode());
            assertEquals(404, reader.get(ticketAAttachments + "/guild-222-ticket-1-secret.png").statusCode());
            assertEquals(404, reader.get(ticketAAttachments + "/" + keyBPng).statusCode());
            int encodedKeyStatus = reader.get(ticketAAttachments + "/" + encode(keyBPng)).statusCode();
            assertTrue(encodedKeyStatus == 400 || encodedKeyStatus == 404,
                    "Encoded-slash S3 key substitution must be rejected, got " + encodedKeyStatus);

            // 5. Primary Discord link replacement on a dashboard account cannot transfer attachment access.
            replaceDashboardDiscordIdentity(dashboardUser, OWNER_NEW);
            var newIdentityReader = new Browser(app.publicOrigin());
            signInTranscriptReader(newIdentityReader, ticketAPath, OWNER_NEW);
            assertEquals(404, newIdentityReader.get(ticketAAttachments).statusCode());
            assertEquals(404, newIdentityReader.get(attAPngPath).statusCode());

            var oldIdentityReader = new Browser(app.publicOrigin());
            signInTranscriptReader(oldIdentityReader, ticketAPath, OWNER_OLD);
            assertEquals(200, oldIdentityReader.get(ticketAAttachments).statusCode());
            assertEquals(302, oldIdentityReader.get(attAPngPath).statusCode());

            // 6. Enabled-but-unsignable storage renders transcript HTML 200 with unavailable badges (zero Download links) and 503 on signing endpoints.
            db.update("UPDATE installation_configuration SET storage_endpoint = 'not a valid uri://' WHERE id = 1");
            var unsignableHtml = reader.get(ticketAPath);
            assertEquals(200, unsignableHtml.statusCode());
            assertTrue(unsignableHtml.body().contains("Attachment storage unavailable"));
            assertFalse(unsignableHtml.body().contains("class=\"attachment-download\""));
            assertEquals(503, reader.get(ticketAAttachments).statusCode());
            assertEquals(503, reader.get(attAPngPath).statusCode());

            // 7. Disabling storage at read time keeps transcript HTML 200 with explicit notice, while signing endpoints return 503.
            db.update("UPDATE installation_configuration SET storage_endpoint = ? WHERE id = 1", providers.endpoint());
            disableStorage(admin);
            var degradedHtml = reader.get(ticketAPath);
            assertEquals(200, degradedHtml.statusCode());
            assertTrue(degradedHtml.body().contains("Attachment storage unavailable"));
            assertFalse(degradedHtml.body().contains("class=\"attachment-download\""));
            assertEquals(503, reader.get(ticketAAttachments).statusCode());
            assertEquals(503, reader.get(attAPngPath).statusCode());
        }
    }

    private void uploadBytes(AttachmentObjectStorage storage, String key, String content, String contentType) throws Exception {
        Path tmp = Files.createTempFile("http-test-att-", ".tmp");
        try {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(tmp, bytes);
            storage.uploadFile(key, tmp, bytes.length, contentType);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void claimAndConfigureOAuthAndStorage(Browser admin, String publicOrigin, boolean enableStorage) throws Exception {
        String csrf = adminCsrf(admin);
        assertEquals(204, admin.postForm("/admin/api/claim",
                Map.of("username", "admin", "password", PASSWORD), csrf).statusCode());
        csrf = adminCsrf(admin);
        assertEquals(200, admin.postJson("/admin/api/setup/deployment",
                "{\"publicUrl\":\"" + publicOrigin + "\"}", csrf).statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/providers", """
                {"discord":{"botEnabled":true,"botToken":{"action":"REPLACE","value":"test-bot-token"},
                 "oauthEnabled":true,"clientId":"test-client",
                 "clientSecret":{"action":"REPLACE","value":"test-secret"}},
                 "twitch":{"enabled":false,"clientSecret":{"action":"KEEP"}}}
                """, csrf).statusCode());
        assertEquals(200, admin.postJson("/admin/api/setup/storage", """
                {"enabled":%s,"endpoint":"%s","bucket":"attachments","region":"auto",
                 "accessKey":{"action":"REPLACE","value":"access-key"},
                 "secretKey":{"action":"REPLACE","value":"secret-key"}}
                """.formatted(enableStorage, providers.endpoint()), csrf).statusCode());
    }

    private void loginAdmin(Browser admin) throws Exception {
        String csrf = adminCsrf(admin);
        assertEquals(204, admin.postForm("/admin/api/login",
                Map.of("username", "admin", "password", PASSWORD), csrf).statusCode());
    }

    private void updatePublicUrl(Browser admin, String publicOrigin) throws Exception {
        String csrf = adminCsrf(admin);
        assertEquals(200, admin.postJson("/admin/api/configuration/deployment",
                "{\"publicUrl\":\"" + publicOrigin + "\"}", csrf).statusCode());
    }

    private void disableStorage(Browser admin) throws Exception {
        String csrf = adminCsrf(admin);
        assertEquals(200, admin.postJson("/admin/api/configuration/storage", """
                {"enabled":false,"endpoint":"%s","bucket":"attachments","region":"auto",
                 "accessKey":{"action":"KEEP"},"secretKey":{"action":"KEEP"}}
                """.formatted(providers.endpoint()), csrf).statusCode());
    }

    private void signInDashboard(Browser browser, String discordId) throws Exception {
        String csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var start = browser.postForm("/dashboard/api/sign-in", Map.of(), csrf);
        assertEquals(303, start.statusCode());
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        String state = queryParam(authorize, "state");
        providers.expectDiscordChallenge(discordId, queryParam(authorize, "code_challenge"));
        var cb = browser.get("/dashboard/oauth/discord/callback?state=" + encode(state)
                + "&code=" + discordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
    }

    private void replaceDashboardDiscordIdentity(Browser browser, String newDiscordId) throws Exception {
        String csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var start = browser.postForm("/dashboard/api/replace-discord", Map.of(), csrf);
        assertEquals(303, start.statusCode());
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        String state = queryParam(authorize, "state");
        providers.expectDiscordChallenge(newDiscordId, queryParam(authorize, "code_challenge"));
        var cb = browser.get("/dashboard/oauth/discord/callback?state=" + encode(state)
                + "&code=" + newDiscordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
        assertTrue(cb.headers().firstValue("Location").orElseThrow().contains("oauth=confirm"));

        String confirmation = JSON.readTree(browser.get("/dashboard/api/replacement").body())
                .get("confirmation").asString();
        csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var confirm = browser.postForm("/dashboard/api/confirm-replacement",
                Map.of("confirmation", confirmation), csrf);
        assertEquals(204, confirm.statusCode());
    }

    private void signInTranscriptReader(Browser browser, String returnPath, String discordId) throws Exception {
        var signInPage = browser.get("/transcripts/sign-in?returnTo=" + encode(returnPath));
        assertEquals(200, signInPage.statusCode());
        String csrf = extractCsrf(signInPage.body());
        var start = browser.postForm("/transcripts/auth/discord",
                Map.of("_csrf", csrf, "returnTo", returnPath));
        assertEquals(303, start.statusCode());
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        String state = queryParam(authorize, "state");
        providers.expectDiscordChallenge(discordId, queryParam(authorize, "code_challenge"));
        var cb = browser.get("/transcripts/oauth/discord/callback?state=" + encode(state)
                + "&code=" + discordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
    }

    private static UUID seedTicket(TicketRepository repo, String guildId, int ticketNumber, String openerId) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-26T16:00:00Z");
        Instant lease = now.plusSeconds(30);
        repo.insertCreatingReservation(id, guildId, ticketNumber, openerId, UUID.randomUUID(), lease, now);
        repo.completeReservationToOpen(id, lease, guildId + "-" + ticketNumber, now);
        return id;
    }

    private static int count(JdbcTemplate db, String table) {
        Integer result = db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return result == null ? 0 : result;
    }

    private static String adminCsrf(Browser admin) throws Exception {
        return JSON.readTree(admin.get("/admin/api/session").body()).get("csrfToken").asString();
    }

    private static String extractCsrf(String html) {
        Matcher matcher = CSRF_INPUT.matcher(html);
        assertTrue(matcher.find(), "Expected hidden _csrf input in HTML");
        return matcher.group(1);
    }

    private static String queryParam(URI uri, String name) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .filter(part -> part.startsWith(name + "="))
                .findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private RunningApp startApp() {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers((GenericApplicationContext context) -> {
            providers.register(context);
            context.registerBean("testClock", Clock.class, () -> clock, bean -> bean.setPrimary(true));
            context.registerBean("testDiscordGatewayFactory", DiscordGatewayFactory.class, () -> (_, _) -> {
                JDABuilder builder = mock(JDABuilder.class, RETURNS_SELF);
                JDA jda = mock(JDA.class);
                when(builder.build()).thenReturn(jda);
                return builder;
            }, bean -> bean.setPrimary(true));
        });
        var context = application.run(
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--installation.admin.address=127.0.0.1",
                "--installation.admin.port=0",
                "--dashboard.discord.api-base=" + providers.endpoint() + "/discord",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.flyway.enabled=true"
        );
        return new RunningApp(context);
    }

    private record RunningApp(ConfigurableApplicationContext context) implements AutoCloseable {
        String publicOrigin() {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            return "http://127.0.0.1:" + port;
        }

        String adminOrigin() {
            var tomcat = (TomcatWebServer) ((WebServerApplicationContext) context).getWebServer();
            for (Connector connector : tomcat.getTomcat().getService().findConnectors()) {
                if (connector.getLocalPort() != tomcat.getPort()) {
                    return "http://127.0.0.1:" + connector.getLocalPort();
                }
            }
            throw new IllegalStateException("Admin connector not found");
        }

        @Override
        public void close() {
            context.close();
        }
    }

    private static final class Browser {
        private final String origin;
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(cookies)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        private Browser(String origin) {
            this.origin = origin;
        }

        HttpResponse<String> get(String path) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> getWithCookie(String path, String rawCookieHeader) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path))
                    .header("Cookie", rawCookieHeader)
                    .GET().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postForm(String path, Map<String, String> fields) throws Exception {
            return postForm(path, fields, null);
        }

        HttpResponse<String> postForm(String path, Map<String, String> fields, String csrfHeader) throws Exception {
            String encoded = fields.entrySet().stream()
                    .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                    .reduce((a, b) -> a + "&" + b)
                    .orElse("");
            var builder = HttpRequest.newBuilder(URI.create(origin + path))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(encoded));
            if (csrfHeader != null) {
                builder.header("X-CSRF-TOKEN", csrfHeader);
            }
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(String path, String body, String csrfHeader) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(origin + path))
                    .header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", csrfHeader)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        String cookieValue(String name) {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> name.equals(cookie.getName()))
                    .map(java.net.HttpCookie::getValue)
                    .findFirst()
                    .orElse(null);
        }
    }

    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-26T16:00:00Z");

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
