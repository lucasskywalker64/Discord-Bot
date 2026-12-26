package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.DiscordBotApplication;
import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.commands.ticket.JdaTicketGateway;
import com.github.lucasskywalker64.commands.ticket.JdaTicketStaffGateway;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketDiscordGateway;
import com.github.lucasskywalker64.guild.ticket.TicketStaffGateway;
import com.github.lucasskywalker64.installation.InstallationConfiguration.DiscordUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SecretUpdate;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.SessionState;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.ChannelAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.PermissionOverrideAction;
import net.dv8tion.jda.api.requests.restaction.RoleAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.MessageEditCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DiscordTicketTest {

    private static final String GUILD_A = "100000000000000001";
    private static final String OWNER_A = "300000000000000001";
    private static final String ADMIN_USER = "300000000000000009";
    private static final String MEMBER_USER = "300000000000000088";
    private static final String BOT_USER = "300000000000000000";
    private static final String CATEGORY_ID = "400000000000000001";
    private static final String SUPPORT_ROLE_ID = "500000000000000001";
    private static final String LOG_CHANNEL_ID = "600000000000000001";
    private static final String PANEL_CHANNEL_ID = "600000000000000002";
    private static final String TICKET_CHANNEL_1 = "700000000000000001";
    private static final String TICKET_CHANNEL_2 = "700000000000000002";

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private JDA discord;
    private EventListener activeListener;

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
    void discordOnlyAdminSetupPanelButtonCreateFirstMessageAndListWorkWithoutDashboardAccount() throws Exception {
        provisionGuild();
        try (var application = startApplication()) {
            var guild = mockGuild();

            // Non-admin member cannot run /ticket-admin setup.
            String denied = invokeSlash(guild, MEMBER_USER, false, "ticket-admin", "setup", List.of()).text();
            assertEquals("Only the guild owner or a Discord administrator can manage ticket settings.", denied);

            // Administrator without dashboard account runs /ticket-admin setup creating defaults.
            String setupReply = invokeSlash(guild, ADMIN_USER, true, "ticket-admin", "setup", List.of()).text();
            assertTrue(setupReply.contains("Ticket system configured."), setupReply);
            assertTrue(setupReply.contains("Max active: 3"), setupReply);
            assertTrue(setupReply.contains("First-reply deadline: 72h"), setupReply);

            // Administrator posts panel to current channel.
            String panelReply = invokeSlash(guild, ADMIN_USER, true, "ticket-admin", "panel", List.of()).text();
            assertEquals("Ticket panel posted in <#" + PANEL_CHANNEL_ID + ">.", panelReply);

            // Regular member with NO dashboard account clicks the legacy createTicket button.
            var createdEmbed = invokeButton(guild, MEMBER_USER, TicketConstants.CREATE_TICKET_BUTTON_ID).embed();
            assertNotNull(createdEmbed);
            assertEquals("Ticket Created", createdEmbed.getTitle());
            assertEquals("Opened a new ticket: <#" + TICKET_CHANNEL_1 + ">", createdEmbed.getDescription());

            // Regular member with NO dashboard account also creates a ticket via /ticket create slash command.
            var slashCreated = invokeSlash(guild, MEMBER_USER, false, "ticket", "create", List.of()).embed();
            assertNotNull(slashCreated);
            assertEquals("Ticket Created", slashCreated.getTitle());
            assertEquals("Opened a new ticket: <#" + TICKET_CHANNEL_2 + ">", slashCreated.getDescription());

            // Verify explicit channel creation calls clear inherited overrides and apply a bounded timeout.
            var category = guild.getCategoryById(CATEGORY_ID);
            var action1 = category.createTextChannel("ticket-1");
            var action2 = category.createTextChannel("ticket-2");
            verify(action1).clearPermissionOverrides();
            verify(action1).timeout(TicketConstants.CHANNEL_CREATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            verify(action2).clearPermissionOverrides();
            verify(action2).timeout(TicketConstants.CHANNEL_CREATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            // Opener sends first message in ticket-1 -> PENDING transitions to OPEN (synchronized without sleep).
            var msgEvent = mockGuildMessage(guild, TICKET_CHANNEL_1, MEMBER_USER, false);
            activeListener.onEvent(msgEvent);

            var jdbc = application.getBean(JdbcTemplate.class);
            var executor = application.getBean("guildSettingsExecutor", org.springframework.core.task.SimpleAsyncTaskExecutor.class);
            // Synchronize with virtual-thread tasks by checking DB once async transition completes.
            var opened = new CompletableFuture<String>();
            executor.execute(() -> {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline) {
                    String s = jdbc.queryForObject(
                            "SELECT status FROM ticket WHERE guild_id = ? AND ticket_number = 1", String.class, GUILD_A);
                    if ("OPEN".equals(s)) {
                        opened.complete(s);
                        return;
                    }
                    Thread.onSpinWait();
                }
                opened.complete("TIMEOUT");
            });
            assertEquals("OPEN", opened.get(5, TimeUnit.SECONDS));

            // Opener runs /ticket list -> receives ephemeral embed listing #2 Pending and #1 Open.
            var listEmbed = invokeSlash(guild, MEMBER_USER, false, "ticket", "list", List.of()).embed();
            assertNotNull(listEmbed);
            assertEquals("Your Tickets", listEmbed.getTitle());
            assertTrue(listEmbed.getDescription().contains("**#1** - Open · <#" + TICKET_CHANNEL_1 + ">"),
                    listEmbed.getDescription());
            assertTrue(listEmbed.getDescription().contains("**#2** - Pending · <#" + TICKET_CHANNEL_2 + ">"),
                    listEmbed.getDescription());

            // Button click from an unenrolled guild is rejected cleanly.
            var unknownGuild = mock(Guild.class);
            when(unknownGuild.getId()).thenReturn("999999999999999999");
            var unknownInteraction = mock(ButtonInteraction.class);
            when(unknownInteraction.getGuild()).thenReturn(unknownGuild);
            when(unknownInteraction.getComponentId()).thenReturn(TicketConstants.CREATE_TICKET_BUTTON_ID);
            var unknownReply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(unknownInteraction.deferReply()).thenReturn(unknownReply);
            activeListener.onEvent(new ButtonInteractionEvent(discord, 2, unknownInteraction));
            verify(unknownReply).setContent("Use this command in a configured guild.");
            verify(unknownReply).setEphemeral(true);
            verify(unknownReply).queue();
        }
    }

    @Test
    void rejectsForeignChannelInDiscordSetupAndHandlesListPaginationButtonActorCheck() throws Exception {
        provisionGuild();
        try (var application = startApplication()) {
            var guild = mockGuild();
            var foreignGuild = mock(Guild.class);
            when(foreignGuild.getId()).thenReturn("999999999999999998");
            var foreignCategory = mock(GuildChannelUnion.class);
            when(foreignCategory.getGuild()).thenReturn(foreignGuild);
            when(foreignCategory.getId()).thenReturn(CATEGORY_ID);
            var opt = mock(OptionMapping.class);
            when(opt.getName()).thenReturn("category");
            when(opt.getAsChannel()).thenReturn(foreignCategory);

            String rejected = invokeSlash(guild, ADMIN_USER, true, "ticket-admin", "setup", List.of(opt)).text();
            assertEquals("Choose an existing category in this guild.", rejected);

            // Pagination button clicked by another user is rejected.
            var wrongUserInteraction = mock(ButtonInteraction.class);
            when(wrongUserInteraction.getGuild()).thenReturn(guild);
            when(wrongUserInteraction.getComponentId()).thenReturn(
                    TicketConstants.LIST_BUTTON_PREFIX + "next:" + GUILD_A + ":" + MEMBER_USER + ":2");
            var otherUser = mock(User.class);
            when(otherUser.getId()).thenReturn(ADMIN_USER);
            when(wrongUserInteraction.getUser()).thenReturn(otherUser);
            var wrongReply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(wrongUserInteraction.deferReply()).thenReturn(wrongReply);
            activeListener.onEvent(new ButtonInteractionEvent(discord, 3, wrongUserInteraction));
            verify(wrongReply).setContent("You can only page through your own ticket list.");
            verify(wrongReply).setEphemeral(true);
            verify(wrongReply).queue();

            // Pagination button bound to another guild is rejected.
            var wrongGuildInteraction = mock(ButtonInteraction.class);
            when(wrongGuildInteraction.getGuild()).thenReturn(guild);
            when(wrongGuildInteraction.getComponentId()).thenReturn(
                    TicketConstants.LIST_BUTTON_PREFIX + "next:999999:" + MEMBER_USER + ":2");
            var memberUser = mock(User.class);
            when(memberUser.getId()).thenReturn(MEMBER_USER);
            when(wrongGuildInteraction.getUser()).thenReturn(memberUser);
            var wrongGuildReply = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(wrongGuildInteraction.deferReply()).thenReturn(wrongGuildReply);
            activeListener.onEvent(new ButtonInteractionEvent(discord, 4, wrongGuildInteraction));
            verify(wrongGuildReply).setContent("This ticket list belongs to another guild.");
            verify(wrongGuildReply).setEphemeral(true);
            verify(wrongGuildReply).queue();
        }
    }

    @Test
    void introRecoveryInspectsHistoryFromBeginningAndDetectsOpenerMessageWithoutReposting() {
        var guild = mockGuild();
        var channel = guild.getTextChannelById(TICKET_CHANNEL_1);
        var botUser = mock(User.class);
        when(botUser.getIdLong()).thenReturn(Long.parseUnsignedLong(BOT_USER));
        when(botUser.isBot()).thenReturn(true);
        var botIntro = mock(Message.class);
        when(botIntro.getAuthor()).thenReturn(botUser);
        when(botIntro.getEmbeds()).thenReturn(List.of(mock(MessageEmbed.class)));

        var openerUser = mock(User.class);
        when(openerUser.getIdLong()).thenReturn(Long.parseUnsignedLong(MEMBER_USER));
        when(openerUser.isBot()).thenReturn(false);
        var openerMsg = mock(Message.class);
        when(openerMsg.getAuthor()).thenReturn(openerUser);
        when(openerMsg.isWebhookMessage()).thenReturn(false);

        var history = mock(MessageHistory.class);
        when(history.getRetrievedHistory()).thenReturn(List.of(botIntro, openerMsg));
        var retrieveAction = mock(MessageHistory.MessageRetrieveAction.class);
        when(retrieveAction.complete()).thenReturn(history);
        when(channel.getHistoryFromBeginning(25)).thenReturn(retrieveAction);

        var gateway = new JdaTicketGateway(guild);
        var result = assertInstanceOf(TicketDiscordGateway.IntroPostResult.Posted.class,
                gateway.ensureIntroPosted(TICKET_CHANNEL_1, MEMBER_USER, SUPPORT_ROLE_ID, "Intro"));
        assertTrue(result.openerAlreadyMessaged());
        verify(channel).getHistoryFromBeginning(25);
        verify(channel, never()).sendMessage(anyString());
    }

    @Test
    void registersTicketModWithEnabledPermissionsAndHandlesClaimAddAndRemoveEndToEnd() throws Exception {
        provisionGuild();
        try (var application = startApplication()) {
            var registry = application.getBean(CommandRegistry.class);
            var ticketMod = registry.definitions().stream()
                    .filter(cmd -> "ticket-mod".equals(cmd.getName()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(DefaultMemberPermissions.ENABLED, ticketMod.getDefaultPermissions());
            var subNames = ticketMod.toData().getArray("options");
            assertEquals(2, subNames.length());

            var guild = mockGuild();
            var supportRole = guild.getRoleById(SUPPORT_ROLE_ID);
            var ticketChannel = guild.getTextChannelById(TICKET_CHANNEL_1);
            var roleOverride = mock(PermissionOverride.class);
            when(roleOverride.getIdLong()).thenReturn(Long.parseUnsignedLong(SUPPORT_ROLE_ID));
            when(ticketChannel.getRolePermissionOverrides()).thenReturn(List.of(roleOverride));

            var participant1Id = "300000000000000051";
            var departedId = "300000000000000052";
            var staff1Id = "300000000000000061";
            var staff2Id = "300000000000000062";
            var participant1Member = mock(Member.class);
            var participant1User = mock(User.class);
            when(participant1User.isBot()).thenReturn(false);
            when(participant1Member.getUser()).thenReturn(participant1User);
            when(participant1Member.getId()).thenReturn(participant1Id);
            var upsertAction = mock(PermissionOverrideAction.class, RETURNS_SELF);
            when(ticketChannel.upsertPermissionOverride(participant1Member)).thenReturn(upsertAction);
            var participant1Override = mock(PermissionOverride.class);
            when(participant1Override.getIdLong()).thenReturn(Long.parseUnsignedLong(participant1Id));
            AuditableRestAction<Void> deleteParticipant1 = mock(RETURNS_SELF);
            when(participant1Override.delete()).thenReturn(deleteParticipant1);
            var departedOverride = mock(PermissionOverride.class);
            when(departedOverride.getIdLong()).thenReturn(Long.parseUnsignedLong(departedId));
            AuditableRestAction<Void> deleteDeparted = mock(RETURNS_SELF);
            when(departedOverride.delete()).thenReturn(deleteDeparted);
            when(ticketChannel.getMemberPermissionOverrides())
                    .thenReturn(List.of(participant1Override, departedOverride));
            // Miss cache for participant1 to verify retrieveMemberById fallback.
            CacheRestAction<Member> retrieveMember = mock(RETURNS_SELF);
            when(retrieveMember.complete()).thenReturn(participant1Member);
            when(guild.getMemberById(participant1Id)).thenReturn(null);
            when(guild.retrieveMemberById(participant1Id)).thenReturn(retrieveMember);

            invokeSlash(guild, ADMIN_USER, true, "ticket-admin", "setup", List.of());
            invokeButton(guild, MEMBER_USER, TicketConstants.CREATE_TICKET_BUTTON_ID);

            // Intro message includes both Close and Claim buttons.
            var introSend = ticketChannel.sendMessage(anyString());
            verify(ticketChannel).sendMessage("-# ||<@&" + SUPPORT_ROLE_ID + ">||");
            var componentsCaptor = ArgumentCaptor.forClass(net.dv8tion.jda.api.components.MessageTopLevelComponent.class);
            verify(introSend).setComponents(componentsCaptor.capture());
            var introRow = (ActionRow) componentsCaptor.getValue();
            assertEquals(
                    List.of(TicketConstants.CLOSE_TICKET_BUTTON_ID, TicketConstants.CLAIM_TICKET_BUTTON_ID),
                    introRow.getButtons().stream().map(Button::getCustomId).toList());

            // /ticket registers create, list, and close subcommands.
            var ticketCmd = registry.definitions().stream()
                    .filter(cmd -> "ticket".equals(cmd.getName()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(3, ticketCmd.toData().getArray("options").length());

            // Modal interaction from an unenrolled guild is rejected cleanly by DiscordListener.
            var foreignGuildModal = mock(Guild.class);
            when(foreignGuildModal.getId()).thenReturn("999999999999999997");
            var modalInteraction = mock(net.dv8tion.jda.api.interactions.modals.ModalInteraction.class);
            when(modalInteraction.getGuild()).thenReturn(foreignGuildModal);
            when(modalInteraction.getModalId()).thenReturn(TicketConstants.CLOSE_MODAL_PREFIX + "999:888");
            var modalReject = mock(ReplyCallbackAction.class, RETURNS_SELF);
            when(modalInteraction.deferReply()).thenReturn(modalReject);
            activeListener.onEvent(new net.dv8tion.jda.api.events.interaction.ModalInteractionEvent(discord, 9, modalInteraction));
            verify(modalReject).setContent("Use this command in a configured guild.");
            verify(modalReject).setEphemeral(true);
            verify(modalReject).queue();

            // Unauthorized click is rejected ephemerally without editing the intro message.
            var claimMessage = mock(Message.class);
            when(claimMessage.getId()).thenReturn("99001");
            when(claimMessage.getComponents()).thenReturn(List.of());
            var unauthorized = invokeClaimButton(guild, TICKET_CHANNEL_1, MEMBER_USER, false, List.of(), claimMessage, null);
            assertEquals("Only ticket staff can claim tickets.", unauthorized.ephemeralMessage());
            verify(unauthorized.hook(), never()).editOriginalComponents(anyCollection());

            // Authorized support-role staff with NO dashboard account claims ticket-1.
            var noticePosted = new java.util.concurrent.CountDownLatch(1);
            var claimEmbedAction = mock(MessageCreateAction.class, RETURNS_SELF);
            when(claimEmbedAction.complete()).thenAnswer(_ -> {
                noticePosted.countDown();
                return mock(Message.class);
            });
            when(ticketChannel.sendMessageEmbeds(any(MessageEmbed.class), any(MessageEmbed[].class)))
                    .thenReturn(claimEmbedAction);
            var claimMsgWithButton = mock(Message.class);
            when(claimMsgWithButton.getId()).thenReturn("99002");
            var unionRow = mock(net.dv8tion.jda.api.components.MessageTopLevelComponentUnion.class);
            when(unionRow.getType()).thenReturn(net.dv8tion.jda.api.components.Component.Type.ACTION_ROW);
            when(unionRow.asActionRow()).thenReturn(ActionRow.of(
                    Button.success(TicketConstants.CLAIM_TICKET_BUTTON_ID, TicketConstants.CLAIM_TICKET_BUTTON_LABEL)));
            when(claimMsgWithButton.getComponents()).thenReturn(List.of(unionRow));

            var claimed = invokeClaimButton(guild, TICKET_CHANNEL_1, staff1Id, false, List.of(supportRole),
                    claimMsgWithButton, noticePosted);
            assertEquals(null, claimed.ephemeralMessage());
            verify(claimed.hook()).editOriginalComponents(List.of());
            var noticeCaptor = ArgumentCaptor.forClass(MessageEmbed.class);
            verify(ticketChannel).sendMessageEmbeds(noticeCaptor.capture());
            assertEquals("Ticket Claimed", noticeCaptor.getValue().getTitle());
            assertEquals("Your ticket will be handled by <@" + staff1Id + ">.", noticeCaptor.getValue().getDescription());

            // Second staff click receives ephemeral already-claimed reply without posting a second notice.
            var secondClaim = invokeClaimButton(guild, TICKET_CHANNEL_1, staff2Id, false, List.of(supportRole),
                    claimMessage, null);
            assertEquals("This ticket has already been claimed by <@" + staff1Id + ">.", secondClaim.ephemeralMessage());
            verify(ticketChannel, org.mockito.Mockito.times(1)).sendMessageEmbeds(any(MessageEmbed.class));

            // /ticket-mod add-members defaults to invoking ticket channel and uses targeted member upsert.
            var addMembersOpt = mock(OptionMapping.class);
            when(addMembersOpt.getName()).thenReturn("members");
            when(addMembersOpt.getAsString()).thenReturn("<@" + participant1Id + ">");
            String addReply = invokeSlashInChannel(guild, TICKET_CHANNEL_1, staff1Id, false, List.of(supportRole),
                    "ticket-mod", "add-members", List.of(addMembersOpt)).text();
            assertEquals("Added <@" + participant1Id + "> to <#" + TICKET_CHANNEL_1 + ">.", addReply);
            verify(guild).retrieveMemberById(participant1Id);
            verify(ticketChannel).upsertPermissionOverride(participant1Member);
            verify(upsertAction).setPermissions(
                    EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
                            Permission.MESSAGE_SEND, Permission.MESSAGE_ATTACH_FILES),
                    List.of());
            verify(upsertAction).timeout(TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            verify(upsertAction).complete();

            // /ticket-mod remove-members accepts explicit ticket-channel and departed raw user ID without touching role overrides.
            var channelOpt = mock(OptionMapping.class);
            var targetUnion = mock(GuildChannelUnion.class);
            when(targetUnion.getGuild()).thenReturn(guild);
            when(targetUnion.getId()).thenReturn(TICKET_CHANNEL_1);
            when(channelOpt.getName()).thenReturn("ticket-channel");
            when(channelOpt.getAsChannel()).thenReturn(targetUnion);
            var removeMembersOpt = mock(OptionMapping.class);
            when(removeMembersOpt.getName()).thenReturn("members");
            when(removeMembersOpt.getAsString()).thenReturn(departedId + " " + participant1Id);
            String removeReply = invokeSlashInChannel(guild, PANEL_CHANNEL_ID, staff1Id, false, List.of(supportRole),
                    "ticket-mod", "remove-members", List.of(removeMembersOpt, channelOpt)).text();
            assertEquals("Removed <@" + departedId + ">, <@" + participant1Id + "> from <#" + TICKET_CHANNEL_1 + ">.",
                    removeReply);
            verify(deleteDeparted).complete();
            verify(deleteParticipant1).complete();
            verify(roleOverride, never()).delete();

            // Foreign guild ticket-channel is rejected cleanly.
            var foreignGuild = mock(Guild.class);
            when(foreignGuild.getId()).thenReturn("999999999999999997");
            var foreignUnion = mock(GuildChannelUnion.class);
            when(foreignUnion.getGuild()).thenReturn(foreignGuild);
            when(foreignUnion.getId()).thenReturn(TICKET_CHANNEL_1);
            var foreignChannelOpt = mock(OptionMapping.class);
            when(foreignChannelOpt.getName()).thenReturn("ticket-channel");
            when(foreignChannelOpt.getAsChannel()).thenReturn(foreignUnion);
            String foreignReply = invokeSlashInChannel(guild, PANEL_CHANNEL_ID, staff1Id, false, List.of(supportRole),
                    "ticket-mod", "remove-members", List.of(removeMembersOpt, foreignChannelOpt)).text();
            assertEquals("Channel is not a ticket channel.", foreignReply);

            // Log channel only received ticket-created messages, zero member add/remove logs.
            var logChannel = guild.getTextChannelById(LOG_CHANNEL_ID);
            verify(logChannel, org.mockito.Mockito.times(1)).sendMessageEmbeds(any(MessageEmbed.class));
        }
    }

    @Test
    void jdaStaffGatewayHandlesRoleCheckAndRemoveOverrideFailure() {
        var guild = mockGuild();
        var channel = guild.getTextChannelById(TICKET_CHANNEL_1);
        var targetMember = mock(Member.class);
        when(guild.getMemberById(MEMBER_USER)).thenReturn(targetMember);
        var upsertAction = mock(PermissionOverrideAction.class, RETURNS_SELF);
        when(channel.upsertPermissionOverride(targetMember)).thenReturn(upsertAction);
        when(upsertAction.complete()).thenThrow(new RuntimeException("boom"));
        var targetOverride = mock(PermissionOverride.class);
        when(targetOverride.getIdLong()).thenReturn(Long.parseUnsignedLong(MEMBER_USER));
        AuditableRestAction<Void> deleteAction = mock(RETURNS_SELF);
        when(targetOverride.delete()).thenReturn(deleteAction);
        when(deleteAction.complete()).thenThrow(new RuntimeException("boom"));
        when(channel.getMemberPermissionOverrides()).thenReturn(List.of(targetOverride));

        var gateway = new JdaTicketStaffGateway(guild);
        var roleCheck = assertInstanceOf(TicketStaffGateway.RemoveTargetCheck.ProtectedRoles.class,
                gateway.checkRemoveTargets(TICKET_CHANNEL_1, List.of(SUPPORT_ROLE_ID)));
        assertEquals(List.of(SUPPORT_ROLE_ID), roleCheck.roleIds());

        var addFailure = assertInstanceOf(TicketStaffGateway.PermissionUpdateResult.Unavailable.class,
                gateway.addParticipantOverrides(TICKET_CHANNEL_1, List.of(MEMBER_USER)));
        assertTrue(addFailure.confirmedUserIds().isEmpty());
        var removeFailure = assertInstanceOf(TicketStaffGateway.PermissionUpdateResult.Unavailable.class,
                gateway.removeParticipantOverrides(TICKET_CHANNEL_1, List.of(MEMBER_USER)));
        assertTrue(removeFailure.confirmedUserIds().isEmpty());

        // botUserId falls back to JDA SelfUser when guild.getSelfMember() is null (JDABuilder.createLight).
        when(guild.getSelfMember()).thenReturn(null);
        var jda = mock(JDA.class);
        var selfUser = mock(net.dv8tion.jda.api.entities.SelfUser.class);
        when(selfUser.getId()).thenReturn(BOT_USER);
        when(jda.getSelfUser()).thenReturn(selfUser);
        when(guild.getJDA()).thenReturn(jda);
        assertEquals(BOT_USER, gateway.botUserId());
    }

    private Guild mockGuild() {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_A);
        when(guild.getOwnerIdLong()).thenReturn(Long.parseUnsignedLong(OWNER_A));
        var publicRole = mock(Role.class);
        when(publicRole.getId()).thenReturn(GUILD_A);
        when(publicRole.isPublicRole()).thenReturn(true);
        when(guild.getPublicRole()).thenReturn(publicRole);

        var selfMember = mock(SelfMember.class);
        when(selfMember.getIdLong()).thenReturn(Long.parseUnsignedLong(BOT_USER));
        when(guild.getSelfMember()).thenReturn(selfMember);

        var supportRole = mock(Role.class);
        when(supportRole.getId()).thenReturn(SUPPORT_ROLE_ID);
        when(supportRole.getName()).thenReturn("Ticket Support");
        when(supportRole.isPublicRole()).thenReturn(false);
        when(supportRole.isManaged()).thenReturn(false);
        var roleAction = mock(RoleAction.class, RETURNS_SELF);
        when(roleAction.complete()).thenReturn(supportRole);
        when(guild.createRole()).thenReturn(roleAction);

        var category = mock(Category.class);
        when(category.getId()).thenReturn(CATEGORY_ID);
        when(category.getName()).thenReturn("Tickets");
        ChannelAction<Category> catAction = mock(RETURNS_SELF);
        when(catAction.complete()).thenReturn(category);
        when(guild.createCategory(anyString())).thenReturn(catAction);

        var logChannel = mock(TextChannel.class);
        when(logChannel.getId()).thenReturn(LOG_CHANNEL_ID);
        when(logChannel.getName()).thenReturn("ticket-log");
        var logSend = mock(MessageCreateAction.class, RETURNS_SELF);
        when(logSend.complete()).thenReturn(mock(Message.class));
        when(logChannel.sendMessageEmbeds(any(MessageEmbed.class), any(MessageEmbed[].class))).thenReturn(logSend);

        var ticketChannel = mock(TextChannel.class);
        when(ticketChannel.getId()).thenReturn(TICKET_CHANNEL_1);
        when(ticketChannel.getName()).thenReturn("ticket-1");
        var history = mock(MessageHistory.class);
        when(history.getRetrievedHistory()).thenReturn(List.of());
        var historyAction = mock(MessageHistory.MessageRetrieveAction.class);
        when(historyAction.complete()).thenReturn(history);
        when(ticketChannel.getHistoryFromBeginning(25)).thenReturn(historyAction);
        var pingSend = mock(MessageCreateAction.class, RETURNS_SELF);
        when(pingSend.complete()).thenReturn(mock(Message.class));
        when(ticketChannel.sendMessage(anyString())).thenReturn(pingSend);

        var ticketChannel2 = mock(TextChannel.class);
        when(ticketChannel2.getId()).thenReturn(TICKET_CHANNEL_2);
        when(ticketChannel2.getName()).thenReturn("ticket-2");
        when(ticketChannel2.getHistoryFromBeginning(25)).thenReturn(historyAction);
        when(ticketChannel2.sendMessage(anyString())).thenReturn(pingSend);

        ChannelAction<TextChannel> logAction = mock(RETURNS_SELF);
        when(logAction.complete()).thenReturn(logChannel);
        when(category.createTextChannel("ticket-log")).thenReturn(logAction);

        ChannelAction<TextChannel> ticketAction = mock(RETURNS_SELF);
        when(ticketAction.complete()).thenReturn(ticketChannel);
        when(category.createTextChannel("ticket-1")).thenReturn(ticketAction);

        ChannelAction<TextChannel> ticketAction2 = mock(RETURNS_SELF);
        when(ticketAction2.complete()).thenReturn(ticketChannel2);
        when(category.createTextChannel("ticket-2")).thenReturn(ticketAction2);

        var panelChannel = mock(TextChannel.class);
        when(panelChannel.getId()).thenReturn(PANEL_CHANNEL_ID);
        when(panelChannel.getName()).thenReturn("support-panel");
        var panelMessage = mock(Message.class);
        when(panelMessage.getId()).thenReturn("88001");
        var panelSend = mock(MessageCreateAction.class, RETURNS_SELF);
        when(panelSend.complete()).thenReturn(panelMessage);
        when(panelChannel.sendMessageEmbeds(any(MessageEmbed.class), any(MessageEmbed[].class))).thenReturn(panelSend);

        when(guild.getRoleById(SUPPORT_ROLE_ID)).thenReturn(supportRole);
        when(guild.getCategoryById(CATEGORY_ID)).thenReturn(category);
        when(guild.getTextChannelById(LOG_CHANNEL_ID)).thenReturn(logChannel);
        when(guild.getTextChannelById(PANEL_CHANNEL_ID)).thenReturn(panelChannel);
        when(guild.getTextChannelById(TICKET_CHANNEL_1)).thenReturn(ticketChannel);
        when(guild.getTextChannelById(TICKET_CHANNEL_2)).thenReturn(ticketChannel2);
        when(guild.getCategories()).thenReturn(List.of(category));
        when(guild.getTextChannels()).thenReturn(List.of(panelChannel, logChannel, ticketChannel, ticketChannel2));
        when(guild.getRoles()).thenReturn(List.of(publicRole, supportRole));
        return guild;
    }

    private MessageReceivedEvent mockGuildMessage(Guild guild, String channelId, String authorId, boolean bot) {
        var event = mock(MessageReceivedEvent.class);
        when(event.isFromGuild()).thenReturn(true);
        when(event.isWebhookMessage()).thenReturn(false);
        when(event.getGuild()).thenReturn(guild);
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(event.getChannel()).thenReturn(channel);
        var author = mock(User.class);
        when(author.getId()).thenReturn(authorId);
        when(author.isBot()).thenReturn(bot);
        when(event.getAuthor()).thenReturn(author);
        return event;
    }

    private ReplyResult invokeSlash(Guild guild, String userId, boolean admin, String root, String sub,
                                    List<OptionMapping> options) throws Exception {
        return invokeSlashInChannel(guild, PANEL_CHANNEL_ID, userId, admin, List.of(), root, sub, options);
    }

    private ReplyResult invokeSlashInChannel(Guild guild, String channelId, String userId, boolean admin,
                                             List<Role> roles, String root, String sub,
                                             List<OptionMapping> options) throws Exception {
        var interaction = mock(SlashCommandInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getName()).thenReturn(root);
        when(interaction.getSubcommandName()).thenReturn(sub);
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(channel.getType()).thenReturn(ChannelType.TEXT);
        when(interaction.getChannel()).thenReturn(channel);
        when(interaction.getChannelType()).thenReturn(ChannelType.TEXT);
        var user = mock(User.class);
        when(user.getId()).thenReturn(userId);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(userId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(admin);
        when(member.getRoles()).thenReturn(roles);
        when(interaction.getMember()).thenReturn(member);
        when(interaction.getOptions()).thenReturn(options);

        var result = new CompletableFuture<ReplyResult>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
        var hook = mock(InteractionHook.class);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);
        wireHook(hook, result);

        activeListener.onEvent(new SlashCommandInteractionEvent(discord, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private ClaimResult invokeClaimButton(Guild guild, String channelId, String userId, boolean admin,
                                          List<Role> roles, Message sourceMessage,
                                          java.util.concurrent.CountDownLatch expectedNotice) throws Exception {
        var interaction = mock(ButtonInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getComponentId()).thenReturn(TicketConstants.CLAIM_TICKET_BUTTON_ID);
        when(interaction.getMessage()).thenReturn(sourceMessage);
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(interaction.getChannel()).thenReturn(channel);
        var user = mock(User.class);
        when(user.getId()).thenReturn(userId);
        when(interaction.getUser()).thenReturn(user);
        var member = mock(Member.class);
        when(member.getId()).thenReturn(userId);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(admin);
        when(member.getRoles()).thenReturn(roles);
        when(interaction.getMember()).thenReturn(member);

        var editCallback = mock(MessageEditCallbackAction.class, RETURNS_SELF);
        var hook = mock(InteractionHook.class);
        WebhookMessageEditAction<Message> componentEdit = mock(RETURNS_SELF);
        when(componentEdit.complete()).thenReturn(sourceMessage);
        when(hook.editOriginalComponents(anyCollection())).thenReturn(componentEdit);
        var ephemeralText = new AtomicReference<String>();
        var done = new CompletableFuture<String>();
        WebhookMessageCreateAction<Message> followUp = mock(RETURNS_SELF);
        when(hook.sendMessage(anyString())).thenAnswer(call -> {
            ephemeralText.set(call.getArgument(0));
            return followUp;
        });
        when(followUp.submit()).thenAnswer(_ -> {
            done.complete(ephemeralText.get());
            return CompletableFuture.completedFuture(null);
        });
        when(interaction.deferEdit()).thenReturn(editCallback);
        when(editCallback.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);

        activeListener.onEvent(new ButtonInteractionEvent(discord, 1, interaction));
        if (expectedNotice != null) {
            assertTrue(expectedNotice.await(10, TimeUnit.SECONDS), "Expected public claim notice");
            return new ClaimResult(ephemeralText.get(), hook);
        }
        String msg = done.get(10, TimeUnit.SECONDS);
        return new ClaimResult(msg, hook);
    }

    private ReplyResult invokeButton(Guild guild, String userId, String componentId) throws Exception {
        var interaction = mock(ButtonInteraction.class);
        when(interaction.getGuild()).thenReturn(guild);
        when(interaction.getComponentId()).thenReturn(componentId);
        var user = mock(User.class);
        when(user.getId()).thenReturn(userId);
        when(interaction.getUser()).thenReturn(user);
        var result = new CompletableFuture<ReplyResult>();
        var reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(interaction.deferReply()).thenReturn(reply);
        var hook = mock(InteractionHook.class);
        when(reply.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(interaction.isAcknowledged()).thenReturn(true);
        when(interaction.getHook()).thenReturn(hook);
        wireHook(hook, result);

        activeListener.onEvent(new ButtonInteractionEvent(discord, 1, interaction));
        return result.get(10, TimeUnit.SECONDS);
    }

    private static void wireHook(InteractionHook hook, CompletableFuture<ReplyResult> result) {
        WebhookMessageEditAction<Message> textAction = mock(RETURNS_SELF);
        var textRef = new AtomicReference<String>();
        var embedRef = new AtomicReference<MessageEmbed>();
        when(hook.editOriginal(anyString())).thenAnswer(call -> {
            textRef.set(call.getArgument(0));
            return textAction;
        });
        when(textAction.setEmbeds(any(MessageEmbed.class))).thenAnswer(call -> {
            embedRef.set(call.getArgument(0));
            return textAction;
        });
        when(textAction.submit()).thenAnswer(_ -> {
            result.complete(new ReplyResult(textRef.get(), embedRef.get()));
            return CompletableFuture.completedFuture(null);
        });

        WebhookMessageEditAction<Message> embedAction = mock(RETURNS_SELF);
        when(hook.editOriginalEmbeds(any(MessageEmbed.class))).thenAnswer(call -> {
            embedRef.set(call.getArgument(0));
            return embedAction;
        });
        when(embedAction.submit()).thenAnswer(_ -> {
            result.complete(new ReplyResult(null, embedRef.get()));
            return CompletableFuture.completedFuture(null);
        });
    }

    private void provisionGuild() throws InterruptedException {
        try (var application = startApplication()) {
            var jdbc = application.getBean(JdbcTemplate.class);
            jdbc.update("INSERT INTO guild_configuration (guild_id) VALUES (?)", GUILD_A);
            jdbc.update("""
                    WITH owner AS (
                        INSERT INTO dashboard_account(id, discord_id, discord_username)
                        VALUES (gen_random_uuid(), ?, 'OwnerA') RETURNING id
                    )
                    INSERT INTO guild_claim(guild_id, account_id, state)
                    SELECT ?, id, 'ACTIVE' FROM owner
                    """, OWNER_A, GUILD_A);
        }
    }

    private ConfigurableApplicationContext startApplication() throws InterruptedException {
        discord = mock(JDA.class);
        when(discord.awaitShutdown(Duration.ofSeconds(10))).thenReturn(true);
        var builder = mock(JDABuilder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(discord);
        var application = new SpringApplication(DiscordBotApplication.class);
        application.addInitializers(context -> ((GenericApplicationContext) context)
                .registerBean("testDiscordFactory", DiscordGatewayFactory.class, () -> (_, _) -> builder));
        var context = application.run(
                "--spring.main.web-application-type=none",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off", "--logging.level.root=OFF");
        context.getBean(InstallationConfigurationService.class).updateDiscord(new DiscordUpdate(
                true, SecretUpdate.replace("test-token"), false, null, SecretUpdate.keep()));
        verify(builder, timeout(5_000)).build();
        var completed = new CompletableFuture<Void>();
        context.getBean("discordLifecycleExecutor", ExecutorService.class).execute(() -> completed.complete(null));
        completed.orTimeout(5, TimeUnit.SECONDS).join();
        var listener = ArgumentCaptor.forClass(Object.class);
        verify(builder).addEventListeners(listener.capture());
        activeListener = (EventListener) listener.getValue();
        var ready = mock(ReadyEvent.class);
        when(ready.getState()).thenReturn(SessionState.READY);
        when(ready.getJDA()).thenReturn(discord);
        var installed = mock(Guild.class);
        when(discord.getGuildById(anyString())).thenReturn(installed);
        activeListener.onEvent(ready);
        return context;
    }

    private record ReplyResult(String text, MessageEmbed embed) {}

    private record ClaimResult(String ephemeralMessage, InteractionHook hook) {}
}
