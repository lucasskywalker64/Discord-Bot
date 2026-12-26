package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.discord.DiscordGatewayFactory;
import com.github.lucasskywalker64.guild.ticket.TicketRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptRepository;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService.CaptureResult;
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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class TranscriptHttpTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String PASSWORD = "isolated test passphrase";
    private static final String GUILD_A = "111";
    private static final String GUILD_B = "222";
    private static final String OPENER_ID = "501";
    private static final String PARTICIPANT_ID = "502";
    private static final String CLOSER_ID = "503";
    private static final String OWNER_ID = "101";
    private static final String REPLACED_DISCORD_ID = "202";
    private static final String UNAUTHORIZED_ID = "699";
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
    void enforcesTranscriptReaderIsolationOAuthReplayMigrationIdentitySwitchAndAdminCallbackUrl() throws Exception {
        try (var app = startApp()) {
            var admin = new Browser(app.adminOrigin());
            claimAndConfigureDiscordOAuth(admin, app.publicOrigin());

            // Admin console exposes both dashboard and transcript Discord OAuth callback URLs.
            var configRes = admin.get("/admin/api/configuration");
            assertEquals(200, configRes.statusCode());
            JsonNode config = JSON.readTree(configRes.body());
            assertEquals(app.publicOrigin() + "/dashboard/oauth/discord/callback",
                    config.at("/discord/callbackUrl").asString());
            assertEquals(app.publicOrigin() + "/transcripts/oauth/discord/callback",
                    config.at("/discord/transcriptCallbackUrl").asString());

            // Create two tickets in GUILD_A (one newly captured, one migrated HTML_FRAGMENT) and one empty in GUILD_B.
            var ticketRepo = app.context.getBean(TicketRepository.class);
            var transcriptService = app.context.getBean(TranscriptService.class);
            var transcriptRepo = app.context.getBean(TranscriptRepository.class);
            var db = app.context.getBean(JdbcTemplate.class);

            UUID ticket1 = seedClosedTicket(ticketRepo, GUILD_A, 1, OPENER_ID);
            ticketRepo.addParticipants(ticket1, List.of(PARTICIPANT_ID), CLOSER_ID, clock.instant());

            // Capture failure leaves DB clean for retry.
            var failed = transcriptService.captureAndPersist(ticket1, "8001", CLOSER_ID, "Done", clock.instant(),
                    (_, _, _, _) -> new CaptureOutcome.Failed("history page failed"));
            assertInstanceOf(CaptureResult.CaptureFailed.class, failed);
            assertTrue(transcriptRepo.findByTicketId(ticket1).isEmpty());

            // Successful capture persists versioned snapshot + access snapshot (opener, participant, closer, owner, role viewer; no bot).
            var captured = assertInstanceOf(CaptureResult.Captured.class,
                    transcriptService.captureAndPersist(ticket1, "8001", CLOSER_ID, "Resolved", clock.instant(),
                            (_, _, _, _) -> new CaptureOutcome.Captured(
                                    "ticket-1", OWNER_ID, "999",
                                    List.of(
                                            new Message("m1", OPENER_ID, "DepartedOpener", null, false,
                                                    clock.instant(), null, ContentFormat.MARKDOWN,
                                                    "Hi <@&7001> <script>alert(1)</script>",
                                                    new Mentions(Map.of(), Map.of("7001", "Support"), Map.of()),
                                                    null, List.of(),
                                                    List.of(new Attachment("a1", "proof.png", "image/png", 2048)),
                                                    null)),
                                    Set.of("504", "999"))));
            assertEquals(Set.of(OPENER_ID, PARTICIPANT_ID, CLOSER_ID, OWNER_ID, "504"), captured.authorizedReaderIds());
            assertFalse(captured.authorizedReaderIds().contains("999"));

            // Retry does not recapture or expand access.
            var retained = assertInstanceOf(CaptureResult.AlreadyRetained.class,
                    transcriptService.captureAndPersist(ticket1, "8001", "888", "New reason", clock.instant(),
                            (_, _, _, _) -> {
                                throw new AssertionError("Should not invoke gateway on already-retained transcript");
                            }));
            assertEquals(ticket1, retained.transcript().ticketId());
            assertFalse(transcriptService.isAuthorizedReader(GUILD_A, 1, "888"));

            // Seed migrated legacy HTML_FRAGMENT snapshot for GUILD_A ticket #2.
            UUID ticket2 = seedClosedTicket(ticketRepo, GUILD_A, 2, OPENER_ID);
            transcriptService.importSnapshot(ticket2, new TranscriptSnapshot(
                    1, GUILD_A, 2, "ticket-2", OPENER_ID, null, null, null, null, null, clock.instant(),
                    List.of(new Message(null, null, "LegacyAuthor", null, false, clock.instant(), null,
                            ContentFormat.HTML_FRAGMENT,
                            "<span class=\"mention\">@Support</span> Safe legacy <script>bad()</script>",
                            Mentions.EMPTY, null, List.of(), List.of(), null))),
                    Set.of(OPENER_ID));

            // Seed empty history transcript in GUILD_B ticket #1 (same ticket number across guilds!).
            UUID ticketB1 = seedClosedTicket(ticketRepo, GUILD_B, 1, OPENER_ID);
            assertInstanceOf(CaptureResult.Captured.class,
                    transcriptService.captureAndPersist(ticketB1, "8002", OPENER_ID, null, clock.instant(),
                            (_, _, _, _) -> new CaptureOutcome.Captured("ticket-1", OWNER_ID, "999", List.of(), Set.of())));

            String ticket1Path = TranscriptUrls.relativePath(GUILD_A, 1);
            String ticket1Attachments = TranscriptUrls.attachmentsPath(GUILD_A, 1);

            // 1. Direct private-listener request to /transcripts/** returns 404.
            assertEquals(404, admin.get(ticket1Path).statusCode());

            // 2. Unauthenticated browser GET redirects to /transcripts/sign-in; attachments returns 401 JSON.
            var reader = new Browser(app.publicOrigin());
            var unauthPage = reader.get(ticket1Path);
            assertEquals(302, unauthPage.statusCode());
            String signInLocation = unauthPage.headers().firstValue("Location").orElseThrow();
            assertTrue(signInLocation.startsWith("/transcripts/sign-in?returnTo="));
            assertEquals(401, reader.get(ticket1Attachments).statusCode());

            // Tampered returnTo is rejected on sign-in and POST /transcripts/auth/discord.
            var tamperedSignIn = reader.get("/transcripts/sign-in?returnTo=https://evil.example/pwn");
            assertEquals(200, tamperedSignIn.statusCode());
            assertTrue(tamperedSignIn.body().contains("not valid"));
            assertFalse(tamperedSignIn.body().contains("evil.example"));
            var signInPage = reader.get(signInLocation);
            assertEquals(200, signInPage.statusCode());
            String signInCsrf = extractCsrf(signInPage.body());
            var tamperedPost = reader.postForm("/transcripts/auth/discord",
                    Map.of("_csrf", signInCsrf, "returnTo", "/dashboard/"));
            assertEquals(303, tamperedPost.statusCode());
            assertTrue(tamperedPost.headers().firstValue("Location").orElseThrow().contains("notice=invalid_return"));

            // 3. Departed opener without a dashboard account signs in via transcript OAuth -> sees transcript, creates no dashboard account.
            URI authorize = startTranscriptOAuth(reader, ticket1Path);
            assertEquals("identify", queryParam(authorize, "scope"));
            assertEquals(app.publicOrigin() + "/transcripts/oauth/discord/callback", queryParam(authorize, "redirect_uri"));
            String transcriptState = queryParam(authorize, "state");

            // Cross-purpose replay: presenting transcript state at dashboard callback is rejected and creates no dashboard account.
            var crossReplayToDashboard = reader.get("/dashboard/oauth/discord/callback?state="
                    + encode(transcriptState) + "&code=" + OPENER_ID + "&iss=https://discord.com");
            assertEquals(303, crossReplayToDashboard.statusCode());
            assertTrue(crossReplayToDashboard.headers().firstValue("Location").orElseThrow().contains("oauth=expired"));
            assertEquals(0, count(db, "dashboard_account"));

            // Complete legitimate transcript callback as OPENER_ID (no dashboard account).
            providers.expectDiscordChallenge(OPENER_ID, queryParam(authorize, "code_challenge"));
            var callbackRes = reader.get("/transcripts/oauth/discord/callback?state="
                    + encode(transcriptState) + "&code=" + OPENER_ID + "&iss=https://discord.com");
            assertEquals(303, callbackRes.statusCode());
            assertEquals(ticket1Path, callbackRes.headers().firstValue("Location").orElseThrow());
            assertEquals(0, count(db, "dashboard_account"));
            assertEquals(0, count(db, "dashboard_session"));
            assertEquals(1, count(db, "transcript_reader_session"));

            // Replaying the consumed transcript state fails cleanly.
            var replaySame = reader.get("/transcripts/oauth/discord/callback?state="
                    + encode(transcriptState) + "&code=" + OPENER_ID + "&iss=https://discord.com");
            assertEquals(303, replaySame.statusCode());
            assertTrue(replaySame.headers().firstValue("Location").orElseThrow().contains("notice=expired"));

            // Authorized reader loads new snapshot, migrated legacy HTML_FRAGMENT snapshot, empty snapshot, and attachments endpoint.
            var htmlRes = reader.get(ticket1Path);
            assertEquals(200, htmlRes.statusCode());
            assertTrue(htmlRes.body().contains("Ticket #1"));
            assertTrue(htmlRes.body().contains("@Support"));
            assertTrue(htmlRes.body().contains("proof.png"));
            assertFalse(htmlRes.body().contains("<script>alert(1)</script>"));
            assertTrue(htmlRes.headers().firstValue("Content-Security-Policy").orElseThrow().contains("script-src 'self'"));

            var migratedRes = reader.get(TranscriptUrls.relativePath(GUILD_A, 2));
            assertEquals(200, migratedRes.statusCode());
            assertTrue(migratedRes.body().contains("<span class=\"mention\">@Support</span> Safe legacy"));
            assertFalse(migratedRes.body().contains("<script>bad()</script>"));

            var emptyRes = reader.get(TranscriptUrls.relativePath(GUILD_B, 1));
            assertEquals(200, emptyRes.statusCode());
            assertTrue(emptyRes.body().contains("No messages in this transcript"));

            var attOk = reader.get(ticket1Attachments);
            assertEquals(200, attOk.statusCode());
            assertEquals("{}", attOk.body().strip());

            // Transcript cookie grants zero dashboard or admin authority.
            assertEquals(401, reader.get("/dashboard/api/account").statusCode());
            String transcriptCookieValue = reader.cookieValue("DISCORD_BOT_TRANSCRIPT");
            assertNotNull(transcriptCookieValue);
            assertEquals(401, new Browser(app.adminOrigin())
                    .getWithCookie("/admin/api/configuration", "DISCORD_BOT_TRANSCRIPT=" + transcriptCookieValue).statusCode());

            // Re-authenticating while holding a transcript cookie revokes the prior session row atomically.
            int sessionsBeforeReauth = count(db, "transcript_reader_session");
            String reauthCsrf = extractCsrf(htmlRes.body());
            var reauthStart = reader.postForm("/transcripts/auth/discord",
                    Map.of("_csrf", reauthCsrf, "returnTo", ticket1Path));
            assertEquals(303, reauthStart.statusCode());
            URI reauthAuthorize = URI.create(reauthStart.headers().firstValue("Location").orElseThrow());
            providers.expectDiscordChallenge(OPENER_ID, queryParam(reauthAuthorize, "code_challenge"));
            var reauthCb = reader.get("/transcripts/oauth/discord/callback?state="
                    + encode(queryParam(reauthAuthorize, "state")) + "&code=" + OPENER_ID + "&iss=https://discord.com");
            assertEquals(303, reauthCb.statusCode());
            assertEquals(ticket1Path, reauthCb.headers().firstValue("Location").orElseThrow());
            String rotatedTranscriptCookie = reader.cookieValue("DISCORD_BOT_TRANSCRIPT");
            assertNotNull(rotatedTranscriptCookie);
            assertFalse(transcriptCookieValue.equals(rotatedTranscriptCookie));
            assertEquals(sessionsBeforeReauth, count(db, "transcript_reader_session"));
            assertEquals(302, new Browser(app.publicOrigin())
                    .getWithCookie(ticket1Path, "DISCORD_BOT_TRANSCRIPT=" + transcriptCookieValue).statusCode());
            assertEquals(401, new Browser(app.publicOrigin())
                    .getWithCookie(ticket1Attachments, "DISCORD_BOT_TRANSCRIPT=" + transcriptCookieValue).statusCode());
            htmlRes = reader.get(ticket1Path);
            assertEquals(200, htmlRes.statusCode());

            // 4. Denied reader & tampered selectors return uniform 404 and leave dashboard state untouched;
            //    OAuth rejection (after consent prompt) also redirects cleanly without touching dashboard state.
            var deniedReader = new Browser(app.publicOrigin());
            URI rejectedInitial = startTranscriptOAuth(deniedReader, ticket1Path);
            var consentRetry = deniedReader.get("/transcripts/oauth/discord/callback?state="
                    + encode(queryParam(rejectedInitial, "state")) + "&error=interaction_required&iss=https://discord.com");
            assertEquals(303, consentRetry.statusCode());
            URI consentAuthorize = URI.create(consentRetry.headers().firstValue("Location").orElseThrow());
            assertEquals("consent", queryParam(consentAuthorize, "prompt"));
            var deniedConsent = deniedReader.get("/transcripts/oauth/discord/callback?state="
                    + encode(queryParam(consentAuthorize, "state")) + "&error=access_denied&iss=https://discord.com");
            assertEquals(303, deniedConsent.statusCode());
            assertTrue(deniedConsent.headers().firstValue("Location").orElseThrow().contains("notice=rejected"));

            signInTranscriptReader(deniedReader, UNAUTHORIZED_ID, ticket1Path);
            var deniedHtml = deniedReader.get(ticket1Path);
            assertEquals(404, deniedHtml.statusCode());
            assertTrue(deniedHtml.body().contains("person-" + UNAUTHORIZED_ID));
            assertEquals(404, deniedReader.get(ticket1Attachments).statusCode());
            assertEquals(404, deniedReader.get("/transcripts/guilds/999999/tickets/1").statusCode());
            assertEquals(404, deniedReader.get("/transcripts/guilds/" + GUILD_A + "/tickets/999").statusCode());
            assertEquals(0, count(db, "dashboard_account"));

            // 5. Dashboard session & local-admin session grant NO transcript access; dashboard state cannot replay at transcript callback.
            var dashboardUser = new Browser(app.publicOrigin());
            providers.discovery = """
                    [{"id":"111","name":"First","owner":true},{"id":"222","name":"Second","owner":true}]
                    """;
            providers.guildOwners.put(GUILD_A, OWNER_ID);
            providers.guildOwners.put(GUILD_B, OWNER_ID);
            URI dashAuth = startDashboardSignIn(dashboardUser);
            String dashState = queryParam(dashAuth, "state");
            var crossReplayToTranscript = dashboardUser.get("/transcripts/oauth/discord/callback?state="
                    + encode(dashState) + "&code=" + OWNER_ID + "&iss=https://discord.com");
            assertEquals(303, crossReplayToTranscript.statusCode());
            assertTrue(crossReplayToTranscript.headers().firstValue("Location").orElseThrow().contains("notice=expired"));

            // Complete dashboard sign-in as OWNER_ID (who IS authorized on ticket 1!).
            providers.expectDiscordChallenge(OWNER_ID, queryParam(dashAuth, "code_challenge"));
            var dashCb = dashboardUser.get("/dashboard/oauth/discord/callback?state="
                    + encode(dashState) + "&code=" + OWNER_ID + "&iss=https://discord.com");
            assertEquals(303, dashCb.statusCode());
            assertEquals(200, dashboardUser.get("/dashboard/api/account").statusCode());

            // Dashboard cookie alone grants NO transcript HTML or attachment access.
            assertEquals(302, dashboardUser.get(ticket1Path).statusCode());
            assertEquals(401, dashboardUser.get(ticket1Attachments).statusCode());

            // Denied transcript access in the SAME browser holding an active dashboard session leaves dashboard session intact.
            signInTranscriptReader(dashboardUser, UNAUTHORIZED_ID, ticket1Path);
            assertEquals(404, dashboardUser.get(ticket1Path).statusCode());
            assertEquals(200, dashboardUser.get("/dashboard/api/account").statusCode());
            assertEquals(OWNER_ID, JSON.readTree(dashboardUser.get("/dashboard/api/account").body()).get("discordId").asString());

            // Local-admin cookie presented to public listener grants NO transcript access.
            String adminCookie = admin.cookieValue("DISCORD_BOT_LOCAL_ADMIN");
            assertNotNull(adminCookie);
            assertEquals(302, new Browser(app.publicOrigin())
                    .getWithCookie(ticket1Path, "DISCORD_BOT_LOCAL_ADMIN=" + adminCookie).statusCode());
            assertEquals(401, new Browser(app.publicOrigin())
                    .getWithCookie(ticket1Attachments, "DISCORD_BOT_LOCAL_ADMIN=" + adminCookie).statusCode());

            // 6. Guild enrollment + guild replacement (GUILD_A -> GUILD_B) and primary Discord login replacement leave historical raw-ID access unchanged.
            enrollOrSwitchGuild(dashboardUser, GUILD_A);
            enrollOrSwitchGuild(dashboardUser, GUILD_B);
            replaceDashboardDiscordLogin(dashboardUser, REPLACED_DISCORD_ID);
            var oldIdentityReader = new Browser(app.publicOrigin());
            signInTranscriptReader(oldIdentityReader, OWNER_ID, ticket1Path);
            assertEquals(200, oldIdentityReader.get(ticket1Path).statusCode());
            assertEquals(200, oldIdentityReader.get(ticket1Attachments).statusCode());

            var newIdentityReader = new Browser(app.publicOrigin());
            signInTranscriptReader(newIdentityReader, REPLACED_DISCORD_ID, ticket1Path);
            assertEquals(404, newIdentityReader.get(ticket1Path).statusCode());
            assertEquals(404, newIdentityReader.get(ticket1Attachments).statusCode());
            assertEquals(404, newIdentityReader.get(TranscriptUrls.relativePath(GUILD_B, 1)).statusCode());

            // 7. Transcript-only reader (OPENER_ID) can later register a normal dashboard account independently.
            var openerDashboard = new Browser(app.publicOrigin());
            completeDashboardSignIn(openerDashboard, OPENER_ID);
            JsonNode openerAccount = JSON.readTree(openerDashboard.get("/dashboard/api/account").body());
            assertEquals(OPENER_ID, openerAccount.get("discordId").asString());

            // 8. Sign-out revokes transcript session.
            String logoutCsrf = extractCsrf(htmlRes.body());
            var logoutRes = reader.postForm("/transcripts/logout", Map.of("_csrf", logoutCsrf, "returnTo", ticket1Path));
            assertEquals(303, logoutRes.statusCode());
            assertTrue(logoutRes.headers().firstValue("Location").orElseThrow().contains("notice=signed_out"));
            assertEquals(302, reader.get(ticket1Path).statusCode());
            assertEquals(401, reader.get(ticket1Attachments).statusCode());

            // 9. Disabling Discord OAuth returns 503 without leaking ticket existence.
            String adminCsrf = adminCsrf(admin);
            var disableRes = admin.postJson("/admin/api/configuration/discord", """
                    {"botEnabled":false,"botToken":{"action":"KEEP"},
                     "oauthEnabled":false,"clientId":"","clientSecret":{"action":"KEEP"}}
                    """, adminCsrf);
            assertEquals(200, disableRes.statusCode());
            assertEquals(503, oldIdentityReader.get(ticket1Path).statusCode());
            assertEquals(503, oldIdentityReader.get(ticket1Attachments).statusCode());
        }
    }

    private void claimAndConfigureDiscordOAuth(Browser admin, String publicOrigin) throws Exception {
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
                {"enabled":false,"endpoint":"","bucket":"","region":"",
                "accessKey":{"action":"KEEP"},"secretKey":{"action":"KEEP"}}
                """, csrf).statusCode());
    }

    private URI startTranscriptOAuth(Browser browser, String targetPath) throws Exception {
        var page = browser.get("/transcripts/sign-in?returnTo=" + encode(targetPath));
        assertEquals(200, page.statusCode());
        String csrf = extractCsrf(page.body());
        var start = browser.postForm("/transcripts/auth/discord",
                Map.of("_csrf", csrf, "returnTo", targetPath));
        assertEquals(303, start.statusCode());
        return URI.create(start.headers().firstValue("Location").orElseThrow());
    }

    private void signInTranscriptReader(Browser browser, String discordId, String targetPath) throws Exception {
        URI authorize = startTranscriptOAuth(browser, targetPath);
        providers.expectDiscordChallenge(discordId, queryParam(authorize, "code_challenge"));
        String state = queryParam(authorize, "state");
        var cb = browser.get("/transcripts/oauth/discord/callback?state="
                + encode(state) + "&code=" + discordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
        assertEquals(targetPath, cb.headers().firstValue("Location").orElseThrow());
    }

    private URI startDashboardSignIn(Browser browser) throws Exception {
        String csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var start = browser.postForm("/dashboard/api/sign-in", Map.of(), csrf);
        assertEquals(303, start.statusCode());
        return URI.create(start.headers().firstValue("Location").orElseThrow());
    }

    private void completeDashboardSignIn(Browser browser, String discordId) throws Exception {
        URI authorize = startDashboardSignIn(browser);
        providers.expectDiscordChallenge(discordId, queryParam(authorize, "code_challenge"));
        var cb = browser.get("/dashboard/oauth/discord/callback?state="
                + encode(queryParam(authorize, "state")) + "&code=" + discordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
    }

    private void enrollOrSwitchGuild(Browser browser, String guildId) throws Exception {
        String csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var prep = browser.postForm("/dashboard/api/guilds/prepare?id=" + guildId, Map.of(), csrf);
        assertEquals(204, prep.statusCode(), prep::body);
        JsonNode guilds = JSON.readTree(browser.get("/dashboard/api/guilds").body());
        String attempt = guilds.path("preparation").path("attempt").asString();
        csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var confirm = browser.postForm("/dashboard/api/guilds/confirm?attempt=" + encode(attempt), Map.of(), csrf);
        assertEquals(204, confirm.statusCode(), confirm::body);
    }

    private void replaceDashboardDiscordLogin(Browser browser, String newDiscordId) throws Exception {
        String csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var start = browser.postForm("/dashboard/api/replace-discord", Map.of(), csrf);
        assertEquals(303, start.statusCode());
        URI authorize = URI.create(start.headers().firstValue("Location").orElseThrow());
        providers.expectDiscordChallenge(newDiscordId, queryParam(authorize, "code_challenge"));
        var cb = browser.get("/dashboard/oauth/discord/callback?state="
                + encode(queryParam(authorize, "state")) + "&code=" + newDiscordId + "&iss=https://discord.com");
        assertEquals(303, cb.statusCode());
        assertTrue(cb.headers().firstValue("Location").orElseThrow().contains("oauth=confirm"));

        String confirmation = JSON.readTree(browser.get("/dashboard/api/replacement").body())
                .get("confirmation").asString();
        csrf = JSON.readTree(browser.get("/dashboard/api/session").body()).get("csrfToken").asString();
        var confirm = browser.postForm("/dashboard/api/confirm-replacement",
                Map.of("confirmation", confirmation), csrf);
        assertEquals(204, confirm.statusCode());
    }

    private static UUID seedClosedTicket(TicketRepository repo, String guildId, int ticketNumber, String openerId) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.parse("2026-11-21T12:00:00Z");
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
        private volatile Instant now = Instant.parse("2026-11-21T12:00:00Z");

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
