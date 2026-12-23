package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class TicketConfigurationHandlerTest {

    private static final String GUILD_A = "100000000000000001";
    private static final String GUILD_B = "100000000000000002";
    private static final String OWNER_A = "300000000000000001";
    private static final String OWNER_B = "300000000000000002";
    private static final String ADMIN_DISCORD_ONLY = "300000000000000099";
    private static final String REGULAR_MEMBER = "300000000000000088";
    private static final String CAT_1 = "400000000000000001";
    private static final String CAT_2 = "400000000000000002";
    private static final String ROLE_1 = "500000000000000001";
    private static final String ROLE_2 = "500000000000000002";
    private static final String TEXT_1 = "600000000000000001";
    private static final String TEXT_2 = "600000000000000002";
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
    void discordAdminWithoutDashboardAccountAndDashboardOwnerShareSettingsAndPartialUpdates() {
        try (var context = startApplication()) {
            var fixtures = seedTwoAccounts(context);
            var handler = context.getBean(TicketConfigurationHandler.class);
            var directory = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));

            // Initial setup by Discord administrator with NO dashboard account, auto-creating all 3 defaults.
            var discordAdmin = new GuildActor.Discord(ADMIN_DISCORD_ONLY, fixtures.enrollmentA());
            var setup = assertInstanceOf(GuildOperationOutcome.Success.class, handler.setup(
                    new SetupTicketSettingsCommand(discordAdmin, GUILD_A, fixtures.enrollmentA(),
                            null, null, null, null, null, null, null, null),
                    directory));
            var setupView = (TicketSettingsView) setup.value();
            assertTrue(setupView.configured());
            assertEquals(3, setupView.configuration().maxOpenTicketsPerUser());
            assertEquals(72, setupView.configuration().autoCloseAfterHours());
            assertFalse(setupView.categoryMissing());
            assertFalse(setupView.supportRoleMissing());
            assertFalse(setupView.logChannelMissing());
            assertEquals(1, directory.createdRoles.size());
            assertEquals(1, directory.createdCategories.size());
            assertEquals(1, directory.createdLogChannels.size());
            String autoCategory = setupView.configuration().categoryId();
            String autoRole = setupView.configuration().supportRoleId();
            String autoLog = setupView.configuration().logChannelId();

            // Re-running setup is rejected without creating new Discord resources.
            var duplicate = assertInstanceOf(GuildOperationOutcome.Conflict.class, handler.setup(
                    new SetupTicketSettingsCommand(discordAdmin, GUILD_A, fixtures.enrollmentA(),
                            null, null, null, null, null, null, null, null),
                    directory));
            assertEquals(GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED, duplicate.reason());
            assertEquals(1, directory.createdRoles.size());

            // Dashboard current owner reads the exact same configuration.
            var dashboardRead = assertInstanceOf(GuildOperationOutcome.Success.class,
                    handler.get(new GetTicketSettingsQuery(fixtures.dashboardA(), GUILD_A), directory));
            var readView = (TicketSettingsView) dashboardRead.value();
            assertEquals(autoCategory, readView.configuration().categoryId());
            assertEquals(autoRole, readView.configuration().supportRoleId());
            assertEquals(autoLog, readView.configuration().logChannelId());

            // Partial update from Discord preserves omitted settings and increments version 1 -> 2.
            var partial = assertInstanceOf(GuildOperationOutcome.Success.class, handler.update(
                    new UpdateTicketSettingsCommand(discordAdmin, GUILD_A, fixtures.enrollmentA(), null,
                            CAT_1, null, null, 5, null,
                            true, "Welcome! Share screenshots.", false, null, false, null),
                    directory));
            var partialConfig = ((TicketSettingsView) partial.value()).configuration();
            assertEquals(CAT_1, partialConfig.categoryId());
            assertEquals(autoRole, partialConfig.supportRoleId());
            assertEquals(autoLog, partialConfig.logChannelId());
            assertEquals(5, partialConfig.maxOpenTicketsPerUser());
            assertEquals(72, partialConfig.autoCloseAfterHours());
            assertEquals("Welcome! Share screenshots.", partialConfig.introMessage());
            assertEquals(2, partialConfig.version());

            // Stale dashboard version (still 1 from before Discord admin's update) is rejected without overwriting.
            var staleBrowser = assertInstanceOf(GuildOperationOutcome.Conflict.class, handler.update(
                    new UpdateTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), 1,
                            CAT_2, ROLE_2, TEXT_2, 10, 48,
                            true, "Stale edit", true, "Stale", true, "Stale"),
                    directory));
            assertEquals(GuildOperationOutcome.Conflict.Reason.STALE_SETTINGS, staleBrowser.reason());
            assertEquals("stale_settings", staleBrowser.code());
            assertEquals(CAT_1, context.getBean(TicketRepository.class).findConfiguration(GUILD_A).orElseThrow().categoryId());

            // Full update from browser with current version (2) succeeds and clears introMessage when blank.
            var browserUpdate = assertInstanceOf(GuildOperationOutcome.Success.class, handler.update(
                    new UpdateTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), 2,
                            CAT_2, ROLE_2, TEXT_2, 10, 48,
                            true, "   ", true, "Need help?", true, "Press below."),
                    directory));
            var browserConfig = ((TicketSettingsView) browserUpdate.value()).configuration();
            assertEquals(CAT_2, browserConfig.categoryId());
            assertEquals(ROLE_2, browserConfig.supportRoleId());
            assertEquals(TEXT_2, browserConfig.logChannelId());
            assertEquals(10, browserConfig.maxOpenTicketsPerUser());
            assertEquals(48, browserConfig.autoCloseAfterHours());
            assertNull(browserConfig.introMessage());
            assertEquals("Need help?", browserConfig.panelTitle());
            assertEquals("Press below.", browserConfig.panelDescription());
            assertEquals(3, browserConfig.version());

            // Post panel uses stored title/description by default and allows overrides.
            var posted = assertInstanceOf(GuildOperationOutcome.Success.class, handler.postPanel(
                    new PostTicketPanelCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(), TEXT_1, null, null),
                    directory));
            var postedView = (PostedPanelView) posted.value();
            assertEquals(TEXT_1, postedView.channelId());
            assertEquals("Need help?|Press below.", directory.postedPanels.getLast());

            // Detaching the guild deletes ticket_configuration via cascade while preserving ticket_counter and tickets.
            var jdbc = context.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO ticket_counter(guild_id, next_ticket_number) VALUES (?, 7)", GUILD_A);
            jdbc.update("DELETE FROM guild_configuration WHERE guild_id = ?", GUILD_A);
            assertTrue(context.getBean(TicketRepository.class).findConfiguration(GUILD_A).isEmpty());
            assertEquals(7, jdbc.queryForObject(
                    "SELECT next_ticket_number FROM ticket_counter WHERE guild_id = ?", Integer.class, GUILD_A));
        }
    }

    @Test
    void enforcesSplitAuthorizationValidationAndCleansUpDefaultsOnSetupFailure() {
        try (var context = startApplication()) {
            var fixtures = seedTwoAccounts(context);
            var handler = context.getBean(TicketConfigurationHandler.class);
            var directory = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));

            // Regular Discord member cannot setup or read.
            var memberActor = new GuildActor.Discord(REGULAR_MEMBER, fixtures.enrollmentA());
            var deniedMember = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.get(new GetTicketSettingsQuery(memberActor, GUILD_A), directory));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED, deniedMember.reason());

            // Another dashboard account cannot touch Guild A.
            var crossAccount = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.get(new GetTicketSettingsQuery(fixtures.dashboardB(), GUILD_A), directory));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_ENROLLED, crossAccount.reason());

            // Range and resource validation rejections.
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, TEXT_1, 0, 72, null, null, null), directory));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, TEXT_1, 26, 72, null, null, null), directory));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, TEXT_1, 3, 721, null, null, null), directory));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            "99999", ROLE_1, TEXT_1, 3, 72, null, null, null), directory));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, GUILD_A, TEXT_1, 3, 72, null, null, null), directory));
            assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, CAT_1, 3, 72, null, null, null), directory));

            // Failure creating log channel cleans up newly created role and category.
            directory.failLogCreation = true;
            var partialFail = assertInstanceOf(GuildOperationOutcome.Conflict.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            null, null, null, 3, 72, null, null, null), directory));
            assertEquals(GuildOperationOutcome.Conflict.Reason.DISCORD_PERMISSION_DENIED, partialFail.reason());
            assertEquals(directory.createdRoles, directory.deletedRoles);
            assertEquals(directory.createdCategories, directory.deletedChannels);
            assertTrue(context.getBean(TicketRepository.class).findConfiguration(GUILD_A).isEmpty());
            directory.failLogCreation = false;

            // Missing selected category during default log creation -> ValidationFailed (not bot_absent).
            directory.logNotFound = true;
            var missingSelectedCat = assertInstanceOf(GuildOperationOutcome.ValidationFailed.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, null, 3, 72, null, null, null), directory));
            assertEquals("invalid_category", missingSelectedCat.code());
            directory.logNotFound = false;

            // After Discord ownership transfer: browser owner is blocked, Discord admin still succeeds.
            var transferred = new FakeTicketDirectory(OWNER_B, Set.of(ADMIN_DISCORD_ONLY));
            var browserBlocked = assertInstanceOf(GuildOperationOutcome.Forbidden.class,
                    handler.get(new GetTicketSettingsQuery(fixtures.dashboardA(), GUILD_A), transferred));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_OWNER, browserBlocked.reason());

            var discordAdmin = new GuildActor.Discord(ADMIN_DISCORD_ONLY, fixtures.enrollmentA());
            var adminSetup = assertInstanceOf(GuildOperationOutcome.Success.class, handler.setup(
                    new SetupTicketSettingsCommand(discordAdmin, GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, TEXT_1, 3, 72, null, null, null), transferred));
            assertTrue(((TicketSettingsView) adminSetup.value()).configured());

            // Unauthorized member calling setup/update/panel on a configured guild still gets Forbidden, not state leak.
            var unauthorizedSetup = assertInstanceOf(GuildOperationOutcome.Forbidden.class, handler.setup(
                    new SetupTicketSettingsCommand(memberActor, GUILD_A, fixtures.enrollmentA(),
                            CAT_1, ROLE_1, TEXT_1, 3, 72, null, null, null), transferred));
            assertEquals(GuildOperationOutcome.Forbidden.Reason.NOT_AUTHORIZED, unauthorizedSetup.reason());
        }
    }

    @Test
    void losingConcurrentSetupPreservesCreatedResourceAdoptedByWinningConfiguration() {
        try (var context = startApplication()) {
            var fixtures = seedTwoAccounts(context);
            var handler = context.getBean(TicketConfigurationHandler.class);
            var directory = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));
            var discordAdmin = new GuildActor.Discord(ADMIN_DISCORD_ONLY, fixtures.enrollmentA());

            // While Setup A creates defaults, Setup B adopts Setup A's newly created role and wins insert first.
            directory.onAfterCreateCategory = createdRoleId -> {
                var winning = assertInstanceOf(GuildOperationOutcome.Success.class, handler.setup(
                        new SetupTicketSettingsCommand(discordAdmin, GUILD_A, fixtures.enrollmentA(),
                                CAT_1, createdRoleId, TEXT_1, 3, 72, null, null, null),
                        directory));
                assertEquals(createdRoleId, ((TicketSettingsView) winning.value()).configuration().supportRoleId());
            };

            var losing = assertInstanceOf(GuildOperationOutcome.Conflict.class, handler.setup(
                    new SetupTicketSettingsCommand(fixtures.dashboardA(), GUILD_A, fixtures.enrollmentA(),
                            null, null, null, 3, 72, null, null, null),
                    directory));
            assertEquals(GuildOperationOutcome.Conflict.Reason.ALREADY_CONFIGURED, losing.reason());

            // Losing setup deleted its own unused category and log channel, but preserved the adopted role.
            assertTrue(directory.deletedRoles.isEmpty());
            assertEquals(2, directory.deletedChannels.size());
            String storedRole = context.getBean(TicketRepository.class).findConfiguration(GUILD_A)
                    .orElseThrow().supportRoleId();
            assertEquals(directory.createdRoles.getFirst(), storedRole);
            assertFalse(directory.deletedRoles.contains(storedRole));
        }
    }

    @Test
    void ambiguousSetupStorageFailurePreservesCommittedOrUnverifiableDefaultsAndCleansUpConfirmedUncommitted() {
        var configs = mock(GuildConfigurationRepository.class);
        var configuredGuilds = mock(ConfiguredGuilds.class);
        when(configuredGuilds.contains(GUILD_A)).thenReturn(true);
        var noOpTx = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
            @Override protected void doCommit(DefaultTransactionStatus status) {}
            @Override protected void doRollback(DefaultTransactionStatus status) {}
        };
        UUID enrollment = UUID.randomUUID();
        var admin = new GuildActor.Discord(ADMIN_DISCORD_ONLY, enrollment);
        var cmd = new SetupTicketSettingsCommand(admin, GUILD_A, enrollment,
                null, null, null, 3, 72, null, null, null);

        // Case 1: commit ack lost after row actually committed -> follow-up read sees committed IDs and preserves them.
        var committedRepo = mock(TicketRepository.class);
        var dirCommitted = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));
        when(committedRepo.lockActiveGuildEnrollment(GUILD_A, enrollment)).thenReturn(true);
        when(committedRepo.insertConfigurationIfAbsent(any())).thenAnswer(inv -> {
            TicketConfiguration inserted = inv.getArgument(0);
            when(committedRepo.findConfiguration(GUILD_A)).thenReturn(Optional.of(inserted));
            throw new DataAccessResourceFailureException("lost commit ack");
        });
        when(committedRepo.findConfiguration(GUILD_A)).thenReturn(Optional.empty());
        var handlerCommitted = new TicketConfigurationHandler(configs, committedRepo, configuredGuilds, noOpTx, Clock.systemUTC());
        assertInstanceOf(GuildOperationOutcome.Unavailable.class, handlerCommitted.setup(cmd, dirCommitted));
        assertTrue(dirCommitted.deletedRoles.isEmpty());
        assertTrue(dirCommitted.deletedChannels.isEmpty());

        // Case 2: storage stays unreachable during follow-up read -> skip destructive cleanup.
        var unreachableRepo = mock(TicketRepository.class);
        var dirUnreachable = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));
        when(unreachableRepo.lockActiveGuildEnrollment(GUILD_A, enrollment)).thenReturn(true);
        when(unreachableRepo.findConfiguration(GUILD_A))
                .thenReturn(Optional.empty())
                .thenThrow(new DataAccessResourceFailureException("db still down"));
        when(unreachableRepo.insertConfigurationIfAbsent(any()))
                .thenThrow(new DataAccessResourceFailureException("lost connection"));
        var handlerUnreachable = new TicketConfigurationHandler(configs, unreachableRepo, configuredGuilds, noOpTx, Clock.systemUTC());
        assertInstanceOf(GuildOperationOutcome.Unavailable.class, handlerUnreachable.setup(cmd, dirUnreachable));
        assertTrue(dirUnreachable.deletedRoles.isEmpty());
        assertTrue(dirUnreachable.deletedChannels.isEmpty());

        // Case 3: storage failure confirmed uncommitted by follow-up empty read -> clean up all 3 created defaults.
        var uncommittedRepo = mock(TicketRepository.class);
        var dirUncommitted = new FakeTicketDirectory(OWNER_A, Set.of(ADMIN_DISCORD_ONLY));
        when(uncommittedRepo.lockActiveGuildEnrollment(GUILD_A, enrollment)).thenReturn(true);
        when(uncommittedRepo.findConfiguration(GUILD_A)).thenReturn(Optional.empty());
        when(uncommittedRepo.insertConfigurationIfAbsent(eq(new TicketConfiguration(
                GUILD_A, "7002", "7001", "7003", 3, 72, null, null, null, 1))))
                .thenThrow(new DataAccessResourceFailureException("rolled back"));
        var handlerUncommitted = new TicketConfigurationHandler(configs, uncommittedRepo, configuredGuilds, noOpTx, Clock.systemUTC());
        assertInstanceOf(GuildOperationOutcome.Unavailable.class, handlerUncommitted.setup(cmd, dirUncommitted));
        assertEquals(List.of("7001"), dirUncommitted.deletedRoles);
        assertEquals(List.of("7003", "7002"), dirUncommitted.deletedChannels);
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

    private record Fixtures(GuildActor.Dashboard dashboardA, GuildActor.Dashboard dashboardB, UUID enrollmentA) {}

    private static final class FakeTicketDirectory implements TicketGuildDirectory {
        private final String ownerId;
        private final Set<String> admins;
        private final AtomicInteger seq = new AtomicInteger(7000);
        final List<String> createdRoles = new ArrayList<>();
        final List<String> createdCategories = new ArrayList<>();
        final List<String> createdLogChannels = new ArrayList<>();
        final List<String> deletedRoles = new ArrayList<>();
        final List<String> deletedChannels = new ArrayList<>();
        final List<String> postedPanels = new ArrayList<>();
        boolean failLogCreation;
        boolean logNotFound;
        java.util.function.Consumer<String> onAfterCreateCategory;

        FakeTicketDirectory(String ownerId, Set<String> admins) {
            this.ownerId = ownerId;
            this.admins = admins;
        }

        @Override
        public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
            var categories = new ArrayList<CategoryChannel>();
            categories.add(new CategoryChannel(CAT_1, "Support", 0));
            categories.add(new CategoryChannel(CAT_2, "Help", 1));
            for (String id : createdCategories) {
                if (!deletedChannels.contains(id)) categories.add(new CategoryChannel(id, "Tickets", 2));
            }
            var texts = new ArrayList<TextChannel>();
            texts.add(new TextChannel(TEXT_1, "general", 0));
            texts.add(new TextChannel(TEXT_2, "logs", 1));
            for (String id : createdLogChannels) {
                if (!deletedChannels.contains(id)) texts.add(new TextChannel(id, "ticket-log", 2));
            }
            var roles = new ArrayList<AssignableRole>();
            roles.add(new AssignableRole(ROLE_1, "Staff", 2));
            roles.add(new AssignableRole(ROLE_2, "Moderators", 1));
            for (String id : createdRoles) {
                if (!deletedRoles.contains(id)) roles.add(new AssignableRole(id, "Ticket Support", 1));
            }
            return new LookupResult.Present(new GuildView() {
                @Override public String ownerId() { return ownerId; }
                @Override public boolean isAdministrator(String discordId) { return admins.contains(discordId); }
                @Override public boolean hasCategory(String categoryId) {
                    return categories.stream().anyMatch(c -> c.id().equals(categoryId));
                }
                @Override public boolean hasTextChannel(String channelId) {
                    return texts.stream().anyMatch(c -> c.id().equals(channelId));
                }
                @Override public boolean hasAssignableRole(String roleId) {
                    return roles.stream().anyMatch(r -> r.id().equals(roleId));
                }
                @Override public List<CategoryChannel> categories() { return categories; }
                @Override public List<TextChannel> textChannels() { return texts; }
                @Override public List<AssignableRole> roles() { return roles; }
            });
        }

        @Override
        public ResourceResult createSupportRole(String guildId, @Nullable String expectedApplicationId, String name) {
            String id = String.valueOf(seq.incrementAndGet());
            createdRoles.add(id);
            return new ResourceResult.Created(id);
        }

        @Override
        public ResourceResult createCategory(String guildId, @Nullable String expectedApplicationId, String name,
                                             String supportRoleId) {
            String id = String.valueOf(seq.incrementAndGet());
            createdCategories.add(id);
            if (onAfterCreateCategory != null) {
                var hook = onAfterCreateCategory;
                onAfterCreateCategory = null;
                hook.accept(supportRoleId);
            }
            return new ResourceResult.Created(id);
        }

        @Override
        public ResourceResult createLogChannel(String guildId, @Nullable String expectedApplicationId, String categoryId,
                                               String name) {
            if (logNotFound) {
                return new ResourceResult.NotFound();
            }
            if (failLogCreation) {
                return new ResourceResult.MissingPermissions();
            }
            String id = String.valueOf(seq.incrementAndGet());
            createdLogChannels.add(id);
            return new ResourceResult.Created(id);
        }

        @Override
        public void deleteRole(String guildId, @Nullable String expectedApplicationId, String roleId) {
            deletedRoles.add(roleId);
        }

        @Override
        public void deleteChannel(String guildId, @Nullable String expectedApplicationId, String channelId) {
            deletedChannels.add(channelId);
        }

        @Override
        public ResourceResult postPanel(String guildId, @Nullable String expectedApplicationId, String channelId,
                                        String title, String description) {
            postedPanels.add(title + "|" + description);
            return new ResourceResult.Created("msg-" + seq.incrementAndGet());
        }
    }
}
