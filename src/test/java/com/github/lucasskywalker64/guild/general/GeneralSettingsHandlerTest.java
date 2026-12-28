package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class GeneralSettingsHandlerTest {

    private static final String GUILD_A = "100000000000000001";
    private static final String GUILD_B = "100000000000000002";
    private static final String OWNER_A = "300000000000000001";
    private static final String OWNER_B = "300000000000000002";
    private static final String CHANNEL_1 = "200000000000000001";
    private static final String CHANNEL_2 = "200000000000000002";
    private static final String APP_ID = "app-client-1";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeEach
    void resetDatabase() throws SQLException {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
    }

    @Test
    void discordAndDashboardActorsShareSettingsStateAndValidation() {
        try (var context = startApplication()) {
            var fixtures = seedTwoAccounts(context);
            var handler = context.getBean(GeneralSettingsHandler.class);
            var channels = List.of(
                    new GuildDirectory.VoiceChannel(CHANNEL_1, "Lobby", 0),
                    new GuildDirectory.VoiceChannel(CHANNEL_2, "Members", 1));
            GuildDirectory directory = presentDirectory(OWNER_A, channels);

            var initial = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A), directory));
            var initialView = (GeneralSettingsView) initial.value();
            assertNull(initialView.memberCountChannelId());
            assertFalse(initialView.memberCountChannelMissing());
            assertEquals(MemberCountStatus.State.UNSET, initialView.memberCountStatus().state());
            assertEquals(channels, initialView.voiceChannels());

            var setByDiscord = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.discordA(), GUILD_A, fixtures.enrollmentA(), CHANNEL_1),
                            directory));
            assertEquals(CHANNEL_1, ((GeneralSettingsView) setByDiscord.value()).memberCountChannelId());

            var readByDashboard = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A), directory));
            assertEquals(CHANNEL_1, ((GeneralSettingsView) readByDashboard.value()).memberCountChannelId());

            var replacedByDashboard = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), CHANNEL_2),
                            directory));
            assertEquals(CHANNEL_2, ((GeneralSettingsView) replacedByDashboard.value()).memberCountChannelId());

            var readByDiscord = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.discordA(), GUILD_A), directory));
            assertEquals(CHANNEL_2, ((GeneralSettingsView) readByDiscord.value()).memberCountChannelId());

            var clearedByDashboard = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), null),
                            directory));
            var clearedView = (GeneralSettingsView) clearedByDashboard.value();
            assertNull(clearedView.memberCountChannelId());
            assertFalse(clearedView.memberCountChannelMissing());
            assertEquals(MemberCountStatus.State.UNSET, clearedView.memberCountStatus().state());
            assertEquals(CHANNEL_2, clearedView.previousMemberCountChannelId());
        }
    }

    @Test
    void enforcesOwnershipCrossAccountIsolationValidationConflictAndUnavailability() {
        try (var context = startApplication()) {
            var fixtures = seedTwoAccounts(context);
            var handler = context.getBean(GeneralSettingsHandler.class);
            var channels = List.of(new GuildDirectory.VoiceChannel(CHANNEL_1, "Lobby", 0));
            GuildDirectory directoryA = presentDirectory(OWNER_A, channels);

            // Set initial valid channel so we can prove rejected writes leave it untouched.
            assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), CHANNEL_1),
                            directoryA));

            // Another account's guild -> Forbidden (NOT_ENROLLED) without touching directory.
            var crossAccount = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardB(), GUILD_A),
                            (_, _) -> { throw new AssertionError("Should not inspect Discord for another account's guild"); }));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_ENROLLED, crossAccount.reason());

            // Ownership transferred -> Forbidden (NOT_OWNER) for read and write.
            GuildDirectory transferred = presentDirectory(OWNER_B, channels);
            var transferredRead = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A), transferred));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_OWNER, transferredRead.reason());
            var transferredWrite = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), CHANNEL_2),
                            transferred));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_OWNER, transferredWrite.reason());

            // Blank or unknown/foreign channel -> ValidationFailed.
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), "   "),
                            directoryA));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), "999999"),
                            directoryA));

            // Deleted stored channel -> read succeeds with memberCountChannelMissing=true.
            GuildDirectory channelDeleted = presentDirectory(OWNER_A,
                    List.of(new GuildDirectory.VoiceChannel(CHANNEL_2, "Replacement", 0)));
            var deletedRead = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A), channelDeleted));
            var deletedView = (GeneralSettingsView) deletedRead.value();
            assertEquals(CHANNEL_1, deletedView.memberCountChannelId());
            assertTrue(deletedView.memberCountChannelMissing());
            assertEquals(MemberCountStatus.State.MISSING_CHANNEL, deletedView.memberCountStatus().state());

            // Bot absent -> Conflict (BOT_ABSENT).
            var absent = assertInstanceOf(GuildOperationOutcome.Conflict.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A),
                            (_, _) -> new GuildDirectory.LookupResult.Absent()));
            assertEquals(GuildOperationOutcome.Conflict.Reason.BOT_ABSENT, absent.reason());

            // Discord unavailable -> Unavailable (DISCORD).
            var discordDown = assertInstanceOf(GuildOperationOutcome.Unavailable.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A),
                            (_, _) -> new GuildDirectory.LookupResult.Unavailable()));
            assertEquals(GuildOperationOutcome.Unavailable.Reason.DISCORD, discordDown.reason());

            // Stale enrollment on write -> Conflict (STALE_ENROLLMENT).
            var staleEnrollment = assertInstanceOf(GuildOperationOutcome.Conflict.class,
                    handler.setMemberCountChannel(
                            new SetMemberCountChannelCommand(fixtures.dashboardA(), GUILD_A, UUID.randomUUID(), CHANNEL_1),
                            directoryA));
            assertEquals(GuildOperationOutcome.Conflict.Reason.STALE_ENROLLMENT, staleEnrollment.reason());

            // Stale session (revoked) -> Unauthenticated before any Discord lookup.
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("DELETE FROM dashboard_session WHERE id=?", fixtures.dashboardA().sessionId());
            assertInstanceOf(GuildOperationOutcome.Unauthenticated.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.dashboardA(), GUILD_A),
                            (_, _) -> { throw new AssertionError("Should not inspect Discord for a revoked session"); }));

            // Storage outage -> Unavailable (STORAGE).
            jdbc.execute("ALTER TABLE guild_configuration RENAME TO unavailable_configuration");
            try {
                var storageDown = assertInstanceOf(GuildOperationOutcome.Unavailable.class,
                        handler.get(new GetGeneralSettingsQuery(fixtures.discordA(), GUILD_A), directoryA));
                assertEquals(GuildOperationOutcome.Unavailable.Reason.STORAGE, storageDown.reason());
            } finally {
                jdbc.execute("ALTER TABLE unavailable_configuration RENAME TO guild_configuration");
            }

            // Original channel remained unchanged across all rejected operations.
            var finalRead = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetGeneralSettingsQuery(fixtures.discordA(), GUILD_A), directoryA));
            assertEquals(CHANNEL_1, ((GeneralSettingsView) finalRead.value()).memberCountChannelId());
        }
    }

    private static GuildDirectory presentDirectory(String ownerId, List<GuildDirectory.VoiceChannel> channels) {
        return (_, _) -> new GuildDirectory.LookupResult.Present(new GuildDirectory.GuildView() {
            @Override
            public String ownerId() {
                return ownerId;
            }

            @Override
            public boolean hasVoiceChannel(String channelId) {
                return channels.stream().anyMatch(c -> c.id().equals(channelId));
            }

            @Override
            public List<GuildDirectory.VoiceChannel> voiceChannels() {
                return channels;
            }
        });
    }

    private Fixtures seedTwoAccounts(ConfigurableApplicationContext context) {
        var jdbc = context.getBean(JdbcTemplate.class);
        UUID accountA = UUID.randomUUID();
        UUID accountB = UUID.randomUUID();
        UUID enrollmentA = UUID.randomUUID();
        UUID enrollmentB = UUID.randomUUID();
        String sessionA = "session-a";
        String sessionB = "session-b";
        Timestamp now = Timestamp.from(Instant.now());
        Timestamp expires = Timestamp.from(Instant.now().plusSeconds(3600));

        jdbc.update("INSERT INTO dashboard_account(id, discord_id, discord_username, discord_login_version) VALUES (?,?,?,0), (?,?,?,0)",
                accountA, OWNER_A, "Alice", accountB, OWNER_B, "Bob");
        jdbc.update("INSERT INTO dashboard_session(id, account_id, login_version, authenticated_at, expires_at) VALUES (?,?,0,?,?), (?,?,0,?,?)",
                sessionA, accountA, now, expires, sessionB, accountB, now, expires);
        jdbc.update("INSERT INTO guild_configuration(guild_id) VALUES (?), (?)", GUILD_A, GUILD_B);
        jdbc.update("INSERT INTO guild_claim(guild_id, account_id, enrollment, state, application_id) VALUES (?,?,?,'ACTIVE',?), (?,?,?,'ACTIVE',?)",
                GUILD_A, accountA, enrollmentA, APP_ID, GUILD_B, accountB, enrollmentB, APP_ID);

        var configuredGuilds = context.getBean(ConfiguredGuilds.class);
        configuredGuilds.refresh();
        configuredGuilds.membership(GUILD_A, true);
        configuredGuilds.membership(GUILD_B, true);

        return new Fixtures(
                new GuildActor.Dashboard(accountA, OWNER_A, sessionA, 0),
                new GuildActor.Dashboard(accountB, OWNER_B, sessionB, 0),
                new GuildActor.Discord(OWNER_A, enrollmentA),
                enrollmentA);
    }

    private ConfigurableApplicationContext startApplication() {
        var context = new SpringApplication(DiscordBotApplication.class).run(
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
        var completed = new CompletableFuture<Void>();
        context.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        return context;
    }

    private record Fixtures(GuildActor.Dashboard dashboardA, GuildActor.Dashboard dashboardB,
                            GuildActor.Discord discordA, UUID enrollmentA) {}
}
