package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.guild.GuildConfiguration;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfiguration.DiscordUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SecretUpdate;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.guild.UnavailableGuildJoinedEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionState;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.Interaction;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.AutoCompleteCallbackAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.anyCollection;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
@ExtendWith(MockitoExtension.class)
class DiscordAdapterTest {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Mock
    private JDA discord;

    @Mock(answer = Answers.RETURNS_SELF)
    private JDABuilder builder;

    @Mock
    private ScheduledExecutorService registrationScheduler;

    private ConfigurableApplicationContext activeApplication;

    @BeforeEach
    void configureConnection() throws InterruptedException {
        when(builder.build()).thenReturn(discord);
        when(discord.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
    }

    @Test
    void retriesAFailedRemovalAuditBeforeRecordingResumption() throws InterruptedException {
        String id = "100000000000000073";
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(id, null));
            var listener = listener();
            var guild = guild(id);
            when(guild.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
            var jdbc = application.getBean(JdbcTemplate.class);
            // Sequence increments survive rollback, so exactly the first insert fails.
            jdbc.execute("CREATE SEQUENCE audit_attempt");
            try {
                jdbc.execute("""
                        ALTER TABLE guild_audit ADD CONSTRAINT fail_once
                        CHECK (nextval('audit_attempt') > 1) NOT VALID
                        """);
                listener.onEvent(new GuildLeaveEvent(discord, 1, guild));
                listener.onEvent(new GuildJoinEvent(discord, 2, guild));
                assertMembershipHistory(jdbc, id, List.of("SUSPEND", "RESUME"));
            } finally {
                jdbc.execute("ALTER TABLE guild_audit DROP CONSTRAINT IF EXISTS fail_once");
                jdbc.execute("DROP SEQUENCE audit_attempt");
            }
        }
    }

    @Test
    void queuedMembershipHistoryKeepsTheObservedIdentityAfterDeparture() throws InterruptedException {
        String id = "100000000000000072";
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(id, null));
            var listener = listener();
            var guild = guild(id);
            when(guild.updateCommands()).thenReturn(mock(CommandListUpdateAction.class, RETURNS_SELF));
            var jdbc = application.getBean(JdbcTemplate.class);
            application.getBean(TransactionTemplate.class).executeWithoutResult(_ -> {
                // Hold the first write so the second event cannot reach storage until after departure.
                jdbc.execute("LOCK TABLE guild_audit IN ACCESS EXCLUSIVE MODE");
                listener.onEvent(new GuildLeaveEvent(discord, 1, guild));
                listener.onEvent(new GuildJoinEvent(discord, 2, guild));
                jdbc.update("DELETE FROM guild_claim WHERE guild_id=?", id);
                jdbc.update("UPDATE dashboard_account SET discord_id='90072' WHERE discord_id=?", id);
            });
            assertMembershipHistory(jdbc, id, List.of("SUSPEND", "RESUME"));
        }
    }

    private static void assertMembershipHistory(JdbcTemplate jdbc, String id, List<String> expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        List<String> actions;
        do {
            actions = jdbc.queryForList("""
                    SELECT action FROM guild_audit WHERE guild_id=? AND discord_id=? ORDER BY id
                    """, String.class, id, id);
            if (actions.size() >= expected.size()) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, actions);
    }

    @Test
    void reinvitationResumesAfterAStorageOutageAndAfterRestart() {
        String guildId = "100000000000000070";
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var listener = listener();
            var guild = guild(guildId);
            var jdbc = application.getBean(JdbcTemplate.class);
            var snapshot = application.getBean(ConfiguredGuilds.class);
            jdbc.execute("ALTER TABLE guild_configuration RENAME TO unavailable_for_removal");
            try {
                assertThrows(DataAccessException.class, snapshot::refresh);
                listener.onEvent(new GuildLeaveEvent(discord, 1, guild));
            } finally {
                jdbc.execute("ALTER TABLE unavailable_for_removal RENAME TO guild_configuration");
            }
            snapshot.refresh();
            assertFalse(snapshot.contains(guildId));
            var action = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(action);
            listener.onEvent(new GuildJoinEvent(discord, 2, guild));
            verify(action).queue(any(), any());
            assertTrue(snapshot.contains(guildId));
        }
        try (var _ = startApplication()) {
            var guild = guild(guildId);
            var action = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(action);
            listener().onEvent(new GuildReadyEvent(discord, 3, guild));
            verify(action).queue(any(), any());
        }
    }

    @Test
    void removalCancelsPendingRetriesAndOfflineReinvitationResumesOnReady() {
        String id = "100000000000000071";
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(id, null));
            var guild = guild(id);
            var action = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(action);
            ScheduledFuture<?> retry = mock();
            doReturn(retry).when(registrationScheduler).schedule(any(Runnable.class), eq(1L), eq(TimeUnit.SECONDS));
            doAnswer(call -> {
                call.<Consumer<Throwable>>getArgument(1).accept(new IOException("disconnected"));
                return null;
            }).when(action).queue(any(), any());
            var listener = listener();
            listener.onEvent(new GuildReadyEvent(discord, 1, guild));
            listener.onEvent(new GuildLeaveEvent(discord, 2, guild));
            verify(retry).cancel(false);
        }
        try (var _ = startApplication()) {
            var guild = guild(id);
            var action = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(action);
            listener().onEvent(new GuildReadyEvent(discord, 3, guild));
            verify(action).queue(any(), any());
        }
    }

    @Test
    void refreshExcludesRemovedGuildsAndFailsClosedIfReloadFails() {
        try (var application = startApplication()) {
            String guildId = "100000000000000006";
            var repository = application.getBean(GuildConfigurationRepository.class);
            repository.saveAndFlush(new GuildConfiguration(guildId, null));
            var listener = listener();
            var guild = guild(guildId);
            repository.deleteById(guildId);
            application.getBean(ConfiguredGuilds.class).refresh();
            listener.onEvent(new GuildReadyEvent(discord, 1, guild));
            verify(guild, never()).updateCommands();

            repository.saveAndFlush(new GuildConfiguration(guildId, null));
            var snapshot = application.getBean(ConfiguredGuilds.class);
            snapshot.refresh();
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.execute("ALTER TABLE guild_configuration RENAME TO temporarily_unavailable_configuration");
            try {
                assertThrows(DataAccessException.class, snapshot::refresh);
                listener.onEvent(new GuildReadyEvent(discord, 2, guild));
                verify(guild, never()).updateCommands();
            } finally {
                jdbc.execute("ALTER TABLE temporarily_unavailable_configuration RENAME TO guild_configuration");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"io", "wrapped-io", "server", "permission", "validation"})
    void retriesOnlyTransientRegistrationFailures(String kind) {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            Throwable failure = switch (kind) {
                case "io" -> new IOException("disconnected");
                case "wrapped-io" -> ErrorResponseException.create(ErrorResponse.SERVER_ERROR,
                        new Response(new IOException("disconnected"), Set.of()));
                case "server" -> discordFailure(503);
                case "permission" -> discordFailure(403);
                default -> discordFailure(400);
            };
            boolean transientFailure = !kind.equals("permission") && !kind.equals("validation");
            if (transientFailure) {
                ScheduledFuture<?> scheduled = mock();
                doReturn(scheduled).when(registrationScheduler).schedule(any(Runnable.class), eq(1L), eq(TimeUnit.SECONDS));
            }
            doAnswer(call -> { call.<Consumer<Throwable>>getArgument(1).accept(failure); return null; })
                    .when(registration).queue(any(), any());

            listener().onEvent(new GuildReadyEvent(discord, 1, guild));

            verify(registrationScheduler, times(transientFailure ? 1 : 0))
                    .schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
            verify(registration).queue(any(), any());
        }
    }

    @Test
    void cancelsPendingRetriesAndIgnoresOldCallbacksAfterRestart() throws InterruptedException {
        var restarted = mock(JDA.class);
        when(builder.build()).thenReturn(discord, restarted);
        when(restarted.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            List<Consumer<Throwable>> failures = new ArrayList<>();
            doAnswer(call -> { failures.add(call.getArgument(1)); return null; }).when(registration).queue(any(), any());
            ScheduledFuture<?> scheduled = mock();
            doReturn(scheduled).when(registrationScheduler).schedule(any(Runnable.class), eq(1L), eq(TimeUnit.SECONDS));
            var listener = listener();
            listener.onEvent(new GuildReadyEvent(discord, 1, guild));
            failures.getFirst().accept(new IOException("disconnected"));
            var retry = ArgumentCaptor.forClass(Runnable.class);
            verify(registrationScheduler).schedule(retry.capture(), eq(1L), eq(TimeUnit.SECONDS));

            application.stop();
            var shutdown = inOrder(scheduled, discord);
            shutdown.verify(scheduled).cancel(false);
            shutdown.verify(discord).shutdown();
            application.start();
            verify(builder, timeout(5_000).times(2)).build();
            awaitLifecycle(application);
            listener.onEvent(new GuildReadyEvent(discord, 2, guild));
            verify(registration).queue(any(), any());
            listener().onEvent(new GuildReadyEvent(restarted, 2, guild));
            failures.getFirst().accept(new IOException("late callback"));
            retry.getValue().run();

            verify(registration, times(2)).queue(any(), any());
            verify(registrationScheduler, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        }
    }

    @Test
    void allowsRegistrationAgainAfterSuccessfulCompletion() {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            List<Consumer<List<Command>>> completions = new ArrayList<>();
            doAnswer(call -> { completions.add(call.getArgument(0)); return null; }).when(registration).queue(any(), any());
            var listener = listener();
            listener.onEvent(new GuildReadyEvent(discord, 1, guild));
            completions.getFirst().accept(List.of());
            listener.onEvent(new GuildAvailableEvent(discord, 2, guild));
            verify(registration, times(2)).queue(any(), any());
        }
    }

    @Test
    void retriesTransientRegistrationFailuresWithBoundedBackoff() {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            List<Consumer<Throwable>> failures = new ArrayList<>();
            doAnswer(call -> { failures.add(call.getArgument(1)); return null; })
                    .when(registration).queue(any(), any());
            ScheduledFuture<?> scheduled = mock();
            doReturn(scheduled).when(registrationScheduler).schedule(any(Runnable.class), eq(1L), eq(TimeUnit.SECONDS));
            doReturn(scheduled).when(registrationScheduler).schedule(any(Runnable.class), eq(2L), eq(TimeUnit.SECONDS));
            var listener = listener();

            listener.onEvent(new GuildReadyEvent(discord, 1, guild));
            assertEquals(1, failures.size());
            failures.get(0).accept(new IOException("connection lost"));
            var retry = ArgumentCaptor.forClass(Runnable.class);
            verify(registrationScheduler).schedule(retry.capture(), eq(1L), eq(TimeUnit.SECONDS));
            listener.onEvent(new GuildAvailableEvent(discord, 2, guild));
            verify(registration, times(1)).queue(any(), any());
            retry.getValue().run();
            failures.get(1).accept(new IOException("connection lost"));
            verify(registrationScheduler).schedule(retry.capture(), eq(2L), eq(TimeUnit.SECONDS));
            retry.getValue().run();
            failures.get(2).accept(new IOException("connection lost"));

            verify(registration, times(3)).queue(any(), any());
            verify(registrationScheduler, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        }
    }

    @Test
    void dispatchesConfiguredGuildCommandsWithoutQueryingTheDatabase() {
        try (var application = startApplication(new EchoCommand())) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class).saveAndFlush(new GuildConfiguration(guildId, null));
            var listener = listener();
            var interaction = echo(guild(guildId));
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.execute("ALTER TABLE guild_configuration RENAME TO temporarily_unavailable_configuration");
            try {
                listener.onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));
                verify(reply).setContent("Echo from 100000000000000001 by 300000000000000001");
                verify(reply).submit();
            } finally {
                jdbc.execute("ALTER TABLE temporarily_unavailable_configuration RENAME TO guild_configuration");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsSiblingNamesSharedBySubcommandsAndGroups(boolean groupFirst) {
        var direct = new EchoCommand() {
            @Override
            public CommandDefinition definition() {
                var definition = super.definition();
                return new CommandDefinition(definition.root(), null, new SubcommandData("diagnostics", "Show diagnostics"));
            }
        };
        var grouped = new EchoCommand();
        var failure = startupFailure(groupFirst ? new SubcommandModule[]{grouped, direct} : new SubcommandModule[]{direct, grouped});
        assertTrue(failure instanceof IllegalStateException);
        assertEquals("Conflicting subcommand and group name: general/diagnostics", failure.getMessage());
    }

    @Test
    void registersModuleOwnedDescriptionsAndPermissions() {
        var module = new EchoCommand() {
            @Override
            public CommandDefinition definition() {
                return new CommandDefinition(
                        new CommandDefinition.Root("tools", "Developer tools", DefaultMemberPermissions.ENABLED),
                        new CommandDefinition.Group("diagnostics", "Run diagnostics"),
                        new SubcommandData("echo", "Echo the guild"));
            }
        };
        try (var application = startApplication(module)) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);

            listener().onEvent(new GuildReadyEvent(discord, 1, guild));

            var commands = ArgumentCaptor.forClass(CommandData[].class);
            verify(registration).addCommands(commands.capture());
            assertEquals(List.of("general", "message", "reactionrole", "shoutout", "ticket", "ticket-admin", "ticket-mod",
                            "tools", "twitch", "youtube"),
                    java.util.Arrays.stream(commands.getValue()).map(CommandData::getName).toList());
            var tools = java.util.Arrays.stream(commands.getValue())
                    .filter(command -> "tools".equals(command.getName()))
                    .findFirst().orElseThrow();
            assertEquals("tools", tools.getName());
            assertEquals(DefaultMemberPermissions.ENABLED, tools.getDefaultPermissions());
            var definition = tools.toData();
            assertEquals("Developer tools", definition.getString("description"));
            var message = java.util.Arrays.stream(commands.getValue())
                    .filter(command -> "message".equals(command.getName()))
                    .findFirst().orElseThrow();
            assertEquals(DefaultMemberPermissions.DISABLED, message.getDefaultPermissions());
            var shoutout = java.util.Arrays.stream(commands.getValue())
                    .filter(command -> "shoutout".equals(command.getName()))
                    .findFirst().orElseThrow();
            assertEquals(DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR), shoutout.getDefaultPermissions());

            assertEquals("Run diagnostics", definition.getArray("options").getObject(0).getString("description"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"root-description", "root-permissions", "group-description"})
    void rejectsConflictingMetadataBeforeStartingTheGateway(String conflict) {
        var module = new EchoCommand() {
            @Override
            public CommandDefinition definition() {
                return new CommandDefinition(
                        new CommandDefinition.Root("general", "root-description".equals(conflict) ? "Different" : "General utilities",
                                "root-permissions".equals(conflict) ? DefaultMemberPermissions.ENABLED : DefaultMemberPermissions.DISABLED),
                        new CommandDefinition.Group("diagnostics", "group-description".equals(conflict) ? "Different" : "Run diagnostics"),
                        new SubcommandData("mirror", "Echo the guild"));
            }
        };
        var failure = startupFailure(new EchoCommand(), module);
        assertTrue(failure instanceof IllegalStateException);
        assertEquals("group-description".equals(conflict) ? "Conflicting group metadata: general/diagnostics"
                : "Conflicting root metadata: general", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsSynchronousAndAsynchronousFailuresBeforeAcknowledgement(boolean synchronous) {
        var module = new EchoCommand() {
            @Override
            public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
                if (synchronous) {
                    throw new IllegalStateException("failed");
                }
                return CompletableFuture.failedFuture(new IllegalStateException("failed"));
            }
        };
        try (var application = startApplication(module)) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = echo(guild(guildId));
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener().onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(reply).setContent("Command failed. Please try again.");
            verify(reply).setEphemeral(true);
            verify(reply).submit();
        }
    }

    @Test
    void answersFailedAutocompleteWithNoChoices() {
        var module = new EchoCommand() {
            @Override
            public CompletionStage<?> handleAutoComplete(CommandContext context, CommandAutoCompleteInteractionEvent event) {
                return CompletableFuture.failedFuture(new IllegalStateException("failed"));
            }
        };
        try (var application = startApplication(module)) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = mock(CommandAutoCompleteInteraction.class);
            var guild = guild(guildId);
            when(interaction.getGuild()).thenReturn(guild);
            when(interaction.getName()).thenReturn("general");
            when(interaction.getSubcommandGroup()).thenReturn("diagnostics");
            when(interaction.getSubcommandName()).thenReturn("echo");
            actor(interaction);
            var reply = mock(AutoCompleteCallbackAction.class);
            when(interaction.replyChoices(List.of())).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener().onEvent(new CommandAutoCompleteInteractionEvent(discord, 1, interaction));

            verify(interaction).replyChoices(List.of());
            verify(reply).submit();
        }
    }

    @Test
    void routesUsingTheRegisteredSubcommandName() {
        var module = new EchoCommand() {
            @Override
            public CommandDefinition definition() {
                var definition = super.definition();
                return new CommandDefinition(definition.root(), definition.group(), new SubcommandData("mirror", "Echo the guild"));
            }
        };
        try (var application = startApplication(module)) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = mock(SlashCommandInteraction.class);
            var guild = guild(guildId);
            when(interaction.getGuild()).thenReturn(guild);
            when(interaction.getName()).thenReturn("general");
            when(interaction.getSubcommandGroup()).thenReturn("diagnostics");
            when(interaction.getSubcommandName()).thenReturn("mirror");
            actor(interaction);
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener().onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(reply).setContent("Echo from 100000000000000002 by 300000000000000001");
            verify(reply).submit();
        }
    }

    @Test
    void reportsFailedPingInsteadOfLeavingTheDeferredReplyPending() {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = ping(guild(guildId));
            var acknowledgement = mock(ReplyCallbackAction.class, RETURNS_SELF);
            var hook = mock(InteractionHook.class);
            WebhookMessageEditAction<Message> response = mock();
            RestAction<Long> restPing = mock();
            when(interaction.deferReply()).thenReturn(acknowledgement);
            when(acknowledgement.submit()).thenReturn(CompletableFuture.completedFuture(hook));
            when(interaction.isAcknowledged()).thenReturn(true);
            when(interaction.getHook()).thenReturn(hook);
            when(discord.getRestPing()).thenReturn(restPing);
            when(restPing.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")));
            when(hook.editOriginal("Command failed. Please try again.")).thenReturn(response);
            when(response.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener().onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(hook).editOriginal("Command failed. Please try again.");
            verify(response).submit();
        }
    }

    @Test
    void routesAutocompleteToTheInjectedModuleInItsGuild() {
        try (var application = startApplication(new EchoCommand())) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = mock(CommandAutoCompleteInteraction.class);
            var guild = guild(guildId);
            when(interaction.getGuild()).thenReturn(guild);
            when(interaction.getName()).thenReturn("general");
            when(interaction.getSubcommandGroup()).thenReturn("diagnostics");
            when(interaction.getSubcommandName()).thenReturn("echo");
            actor(interaction);
            var reply = mock(AutoCompleteCallbackAction.class);
            when(interaction.replyChoices(anyCollection())).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener().onEvent(new CommandAutoCompleteInteractionEvent(discord, 1, interaction));

            ArgumentCaptor<Collection<Command.Choice>> choices = ArgumentCaptor.captor();
            verify(interaction).replyChoices(choices.capture());
            assertEquals(1, choices.getValue().size());
            assertEquals("100000000000000002", choices.getValue().iterator().next().getAsString());
            verify(reply).submit();
        }
    }

    @ParameterizedTest
    @CsvSource({"general,,missing", "general,diagnostics,missing", "other,,ping", "general,,"})
    void rejectsUnknownRoutesWithoutCallingPing(String root, String group, String subcommand) {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var interaction = mock(SlashCommandInteraction.class);
            var guild = guild(guildId);
            when(interaction.getGuild()).thenReturn(guild);
            when(interaction.getName()).thenReturn(root);
            when(interaction.getSubcommandGroup()).thenReturn(group);
            when(interaction.getSubcommandName()).thenReturn(subcommand);
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);

            listener().onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(reply).setContent("Unknown command.");
            verify(reply).setEphemeral(true);
            verify(reply).queue();
            verify(discord, never()).getRestPing();
        }
    }

    @Test
    void rejectsDuplicateRoutesBeforeStartingTheGateway() {
        var failure = startupFailure(new EchoCommand(), new EchoCommand());
        assertTrue(failure instanceof IllegalStateException);
        assertEquals("Duplicate subcommand: general/diagnostics/echo", failure.getMessage());
    }

    @Test
    void registersAndRoutesAnInjectedGroupedCommandAlongsidePing() {
        try (var application = startApplication(new EchoCommand())) {
            String guildId = "100000000000000002";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            var listener = listener();

            listener.onEvent(new GuildReadyEvent(discord, 1, guild));

            var commands = ArgumentCaptor.forClass(CommandData[].class);
            verify(registration).addCommands(commands.capture());
            var options = commands.getValue()[0].toData().getArray("options");
            assertEquals(5, options.length());
            var group = options.getObject(4);
            assertEquals("diagnostics", group.getString("name"));
            assertEquals("echo", group.getArray("options").getObject(0).getString("name"));

            var interaction = mock(SlashCommandInteraction.class);
            when(interaction.getGuild()).thenReturn(guild);
            when(interaction.getName()).thenReturn("general");
            when(interaction.getSubcommandGroup()).thenReturn("diagnostics");
            when(interaction.getSubcommandName()).thenReturn("echo");
            actor(interaction);
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);
            when(reply.submit()).thenReturn(CompletableFuture.completedFuture(null));

            listener.onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(reply).setContent("Echo from 100000000000000002 by 300000000000000001");
            verify(reply).submit();
            verify(discord, never()).getRestPing();
        }
    }

    @Test
    void registersPingWhenAConfiguredGuildIsJoined() {
        try (var application = startApplication()) {
            String guildId = "100000000000000001";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);

            listener().onEvent(new GuildJoinEvent(discord, 1, guild));

            verify(registration).queue(any(), any());
        }
    }

    @Test
    void registersPingWhenAnUnavailableConfiguredGuildBecomesAvailable() {
        try (var application = startApplication()) {
            String guildId = "100000000000000004";
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration(guildId, null));
            var guild = guild(guildId);
            var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
            when(guild.updateCommands()).thenReturn(registration);
            var listener = listener();

            listener.onEvent(new UnavailableGuildJoinedEvent(discord, 1, Long.parseLong(guildId)));
            verify(guild, never()).updateCommands();
            listener.onEvent(new GuildAvailableEvent(discord, 2, guild));

            var commands = ArgumentCaptor.forClass(CommandData[].class);
            verify(registration).addCommands(commands.capture());
            var definition = commands.getValue()[0].toData();
            assertEquals("general", definition.getString("name"));
            assertEquals("ping", definition.getArray("options").getObject(0).getString("name"));
            verify(registration).queue(any(), any());

            var unconfigured = guild("100000000000000003");
            listener.onEvent(new GuildAvailableEvent(discord, 3, unconfigured));
            verify(unconfigured, never()).updateCommands();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "100000000000000003")
    void rejectsPingWithoutAConfiguredGuild(String guildId) {
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class)
                    .saveAndFlush(new GuildConfiguration("100000000000000001", null));
            var interaction = mock(SlashCommandInteraction.class);
            var guild = guildId == null ? null : guild(guildId);
            when(interaction.getGuild()).thenReturn(guild);
            var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(interaction.deferReply()).thenReturn(reply);

            listener().onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

            verify(reply).setContent("Use this command in a configured guild.");
            verify(reply).setEphemeral(true);
            verify(reply).queue();
            verify(discord, never()).getRestPing();
        }
    }

    @Test
    void answersPingInTheActualGuildAfterAcknowledgingIt() {
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAllAndFlush(List.of(
                    new GuildConfiguration("100000000000000001", null),
                    new GuildConfiguration("100000000000000002", null)));
            var listener = listener();
            RestAction<Long> restPing = mock();
            when(discord.getRestPing()).thenReturn(restPing);
            when(restPing.submit()).thenReturn(CompletableFuture.completedFuture(42L));
            when(discord.getGatewayPing()).thenReturn(17L);

            for (String guildId : List.of("100000000000000001", "100000000000000002")) {
                clearInvocations(discord);
                var interaction = ping(guild(guildId));
                var acknowledgement = mock(ReplyCallbackAction.class, RETURNS_SELF);
                var hook = mock(InteractionHook.class);
                WebhookMessageEditAction<Message> response = mock();
                var acknowledged = new CompletableFuture<InteractionHook>();
                when(interaction.deferReply()).thenReturn(acknowledgement);
                when(acknowledgement.submit()).thenReturn(acknowledged);
                when(hook.editOriginal(anyString())).thenReturn(response);
                when(response.submit()).thenReturn(CompletableFuture.completedFuture(null));

                listener.onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));

                verify(discord, never()).getRestPing();
                acknowledged.complete(hook);

                var order = inOrder(acknowledgement, hook);
                order.verify(acknowledgement).setEphemeral(true);
                order.verify(acknowledgement).submit();
                order.verify(hook).editOriginal("Rest ping: 42 ms\nGateway ping: 17 ms");
                verify(response).submit();
            }
        }
    }

    @Test
    void registersPingInEachConfiguredGuildAndStopsWithSpring() throws InterruptedException {
        try (var application = startApplication()) {
            application.getBean(GuildConfigurationRepository.class).saveAllAndFlush(List.of(
                    new GuildConfiguration("100000000000000001", null),
                    new GuildConfiguration("100000000000000002", null)));
            var listener = listener();

            for (String guildId : List.of("100000000000000001", "100000000000000002")) {
                Guild guild = guild(guildId);
                var registration = mock(CommandListUpdateAction.class, RETURNS_SELF);
                when(guild.updateCommands()).thenReturn(registration);

                listener.onEvent(new GuildReadyEvent(discord, 1, guild));

                var commands = ArgumentCaptor.forClass(CommandData[].class);
                verify(registration).addCommands(commands.capture());
                var definition = commands.getValue()[0].toData();
                assertEquals("general", definition.getString("name"));
                assertEquals("ping", definition.getArray("options").getObject(0).getString("name"));
                assertEquals("0", definition.getString("default_member_permissions"));
                verify(registration).queue(any(), any());
            }

            Guild unknown = guild("100000000000000003");
            listener.onEvent(new GuildReadyEvent(discord, 1, unknown));
            verify(unknown, never()).updateCommands();
        }

        verify(discord).shutdown();
        verify(discord).awaitShutdown(Duration.ofSeconds(10));
        verify(discord, never()).shutdownNow();
    }

    @Test
    void restartsWithOneListenerAndSpringOwnedShutdown() throws InterruptedException {
        var restarted = mock(JDA.class);
        when(builder.build()).thenReturn(discord, restarted);
        when(restarted.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);

        try (var application = startApplication()) {
            application.stop();
            application.start();
            verify(builder, timeout(5_000).times(2)).build();
            awaitLifecycle(application);
        }

        verify(builder, times(2)).addEventListeners(any(EventListener.class));
        var builderOrder = inOrder(builder);
        builderOrder.verify(builder).setEnableShutdownHook(false);
        builderOrder.verify(builder, times(2)).build();
        verify(discord).shutdown();
        verify(restarted).shutdown();
        verify(discord, never()).shutdownNow();
        verify(restarted, never()).shutdownNow();
    }

    @Test
    void forcesShutdownIfGracefulShutdownTimesOut() throws InterruptedException {
        when(discord.awaitShutdown(Duration.ofSeconds(10))).thenReturn(false);
        when(discord.awaitShutdown(Duration.ofSeconds(5))).thenReturn(true);
        try (var _ = startApplication()) {
            // Closing Spring must also stop a gateway with pending requests.
        }

        var order = inOrder(discord);
        order.verify(discord).shutdown();
        order.verify(discord).awaitShutdown(Duration.ofSeconds(10));
        order.verify(discord).shutdownNow();
        order.verify(discord).awaitShutdown(Duration.ofSeconds(5));
    }

    private ConfigurableApplicationContext startApplication(SubcommandModule... modules) {
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> {
            var beans = (GenericApplicationContext) context;
            beans.registerBean("testDiscordFactory", DiscordGatewayFactory.class, () -> (_, _) -> builder);
            beans.registerBean("testRegistrationScheduler", ScheduledExecutorService.class, () -> registrationScheduler);
            for (int index = 0; index < modules.length; index++) {
                var module = modules[index];
                beans.registerBean("testCommand" + index, SubcommandModule.class, () -> module);
            }
        });
        activeApplication = application.run(
                "--server.port=0",
                "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF");
        activeApplication.getBean(InstallationConfigurationService.class).updateDiscord(new DiscordUpdate(
                true, SecretUpdate.replace("test-token"), false, null, SecretUpdate.keep()));
        verify(builder, timeout(5_000).atLeastOnce()).build();
        awaitLifecycle(activeApplication);
        return activeApplication;
    }

    private static void awaitLifecycle(ConfigurableApplicationContext application) {
        var completed = new CompletableFuture<Void>();
        application.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
    }

    private Throwable startupFailure(SubcommandModule... modules) {
        reset(builder, discord);
        Throwable failure = assertThrows(RuntimeException.class, () -> startApplication(modules));
        while (failure.getCause() != null) {
            failure = failure.getCause();
        }
        verify(builder, never()).build();
        return failure;
    }

    private EventListener listener() {
        // These routing fixtures enroll every configured guild before delivering gateway events.
        activeApplication.getBean(JdbcTemplate.class).execute("""
                WITH accounts AS (
                    INSERT INTO dashboard_account(id,discord_id,discord_username)
                    SELECT gen_random_uuid(),guild_id,'owner' FROM guild_configuration
                    ON CONFLICT(discord_id) DO UPDATE SET discord_username='owner' RETURNING *
                )
                INSERT INTO guild_claim(guild_id,account_id,state)
                SELECT discord_id,id,'ACTIVE' FROM accounts ON CONFLICT DO NOTHING
                """);
        activeApplication.getBean(ConfiguredGuilds.class).refresh();
        var listener = ArgumentCaptor.forClass(Object.class);
        verify(builder, atLeastOnce()).addEventListeners(listener.capture());
        var session = (EventListener) listener.getValue();
        var ready = mock(ReadyEvent.class);
        when(ready.getState()).thenReturn(SessionState.READY);
        when(ready.getJDA()).thenReturn(discord);
        if (!activeApplication.getBean(ConfiguredGuilds.class).snapshot().isEmpty()) {
            doReturn(mock(Guild.class)).when(discord).getGuildById(anyString());
        }
        session.onEvent(ready);
        return session;
    }

    private static Guild guild(String id) {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(id);
        return guild;
    }

    private static ErrorResponseException discordFailure(int status) {
        var raw = new okhttp3.Response.Builder()
                .request(new okhttp3.Request.Builder().url("https://discord.invalid/").build())
                .protocol(okhttp3.Protocol.HTTP_1_1).code(status).message("test failure")
                .body(okhttp3.ResponseBody.create("{\"message\":\"test failure\"}", okhttp3.MediaType.get("application/json")))
                .build();
        return ErrorResponseException.create(status >= 500 ? ErrorResponse.SERVER_ERROR : ErrorResponse.MISSING_PERMISSIONS,
                new Response(raw, 0, Set.of()));
    }

    private static SlashCommandInteraction ping(Guild guild) {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("general");
        when(interaction.getSubcommandName()).thenReturn("ping");
        actor(interaction);
        return interaction;
    }

    private static void actor(Interaction interaction) {
        var user = mock(User.class);
        when(user.getId()).thenReturn("300000000000000001");
        when(interaction.getUser()).thenReturn(user);
    }

    private static SlashCommandInteraction echo(Guild guild) {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn("general");
        when(interaction.getSubcommandGroup()).thenReturn("diagnostics");
        when(interaction.getSubcommandName()).thenReturn("echo");
        actor(interaction);
        return interaction;
    }

    private static class EchoCommand implements SubcommandModule {

        @Override
        public CommandDefinition definition() {
            return new CommandDefinition(
                    new CommandDefinition.Root("general", "General utilities", DefaultMemberPermissions.DISABLED),
                    new CommandDefinition.Group("diagnostics", "Run diagnostics"),
                    new SubcommandData("echo", "Echo the guild")
                            .addOption(OptionType.STRING, "query", "Search diagnostics", false, true));
        }

        @Override
        public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
            return event.reply("Echo from " + context.guildId() + " by " + context.actorId()).submit();
        }

        @Override
        public CompletionStage<?> handleAutoComplete(CommandContext context, CommandAutoCompleteInteractionEvent event) {
            return event.replyChoice("Guild", context.guildId()).submit();
        }
    }
}
