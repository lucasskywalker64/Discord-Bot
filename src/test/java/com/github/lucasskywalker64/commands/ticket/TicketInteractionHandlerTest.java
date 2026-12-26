package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.guild.ticket.TicketCloseActor;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import com.github.lucasskywalker64.guild.ticket.TicketStatus;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildMessageChannelUnion;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TicketInteractionHandlerTest {

    @Test
    void closeButtonAndLegacyCloseReasonButtonOpenOptionalReasonModalWhenEligible() {
        var ticketService = mock(TicketService.class);
        var handler = new TicketInteractionHandler(ticketService, Runnable::run);

        for (String buttonId : List.of(TicketConstants.CLOSE_TICKET_BUTTON_ID, TicketConstants.LEGACY_CLOSE_REASON_BUTTON_ID)) {
            var event = mockCloseButtonEvent(buttonId, "100", "700", "9001");
            when(ticketService.prepareCloseButton(eq("100"), eq("700"), any(TicketCloseActor.class)))
                    .thenReturn(new TicketService.CloseButtonCheck.ShowModal("100", "700", 5));
            var modalAction = mock(ModalCallbackAction.class);
            when(modalAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
            when(event.replyModal(any(Modal.class))).thenReturn(modalAction);

            assertTrue(handler.handleButton(event));

            var modalCaptor = ArgumentCaptor.forClass(Modal.class);
            verify(event).replyModal(modalCaptor.capture());
            Modal modal = modalCaptor.getValue();
            assertEquals("ticketCloseModal:100:700", modal.getId());
            Label label = (Label) modal.getComponents().getFirst();
            TextInput input = (TextInput) label.getChild();
            assertEquals(TicketConstants.CLOSE_REASON_INPUT_ID, input.getCustomId());
            assertFalse(input.isRequired());
            assertEquals(TicketConstants.MAX_CLOSE_REASON_LENGTH, input.getMaxLength());
        }
    }

    @Test
    void closeButtonResumesStuckCleanupWithoutShowingModalAndRejectsUnauthorizedImmediately() {
        var ticketService = mock(TicketService.class);
        var handler = new TicketInteractionHandler(ticketService, Runnable::run);

        // Unauthorized -> ephemeral rejection, no modal
        var unauthEvent = mockCloseButtonEvent(TicketConstants.CLOSE_TICKET_BUTTON_ID, "100", "700", "9005");
        when(ticketService.prepareCloseButton(eq("100"), eq("700"), any(TicketCloseActor.class)))
                .thenReturn(new TicketService.CloseButtonCheck.Forbidden());
        var replyAction = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(replyAction.submit()).thenReturn(CompletableFuture.completedFuture(mock(InteractionHook.class)));
        when(unauthEvent.reply(anyString())).thenReturn(replyAction);

        assertTrue(handler.handleButton(unauthEvent));
        verify(unauthEvent, never()).replyModal(any());
        verify(unauthEvent).reply("You are not authorized to close this ticket.");

        // ResumeCleanup -> defers and runs closeTicket directly without modal
        var resumeEvent = mockCloseButtonEvent(TicketConstants.CLOSE_TICKET_BUTTON_ID, "100", "700", "9001");
        when(ticketService.prepareCloseButton(eq("100"), eq("700"), any(TicketCloseActor.class)))
                .thenReturn(new TicketService.CloseButtonCheck.ResumeCleanup());
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(resumeEvent.deferReply(true)).thenReturn(deferAction);
        when(ticketService.closeTicket(eq("100"), eq("700"), eq(null), any(), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.Closed(sampleClosedTicket(), true));

        assertTrue(handler.handleButton(resumeEvent));
        verify(resumeEvent, never()).replyModal(any());
        verify(ticketService).closeTicket(eq("100"), eq("700"), eq(null), any(), any(), any());
        verify(hook, never()).editOriginal(anyString());
    }

    @Test
    void modalHandlerVerifiesGuildAndChannelSelectorAndRepliesOnlyOnFailure() {
        var ticketService = mock(TicketService.class);
        var handler = new TicketInteractionHandler(ticketService, Runnable::run);

        // Mismatched channel ID -> rejected ephemerally without invoking TicketService
        var mismatched = mockModalEvent("ticketCloseModal:100:999", "100", "700", "9001", "Done");
        var rejectAction = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(mismatched.reply(anyString())).thenReturn(rejectAction);
        assertTrue(handler.handleModal(mismatched));
        verify(ticketService, never()).closeTicket(any(), any(), any(), any(), any(), any());
        verify(mismatched).reply("This close prompt does not match the current ticket channel.");

        // Valid modal with capture failure -> edits deferred ephemeral reply
        var validFail = mockModalEvent("ticketCloseModal:100:700", "100", "700", "9001", "Resolved");
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(validFail.deferReply(true)).thenReturn(deferAction);
        var editAction = mock(WebhookMessageEditAction.class);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(ticketService.closeTicket(eq("100"), eq("700"), eq("Resolved"), any(), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.CaptureFailed("Discord 503"));

        assertTrue(handler.handleModal(validFail));
        verify(hook).editOriginal(
                "Failed to save the ticket transcript from Discord. The channel was kept open so you can try again.");
    }

    @Test
    void ticketCloseSubcommandHandlesOptionalReasonAndCleanupWorkerBacksOffFailuresWithoutStarving() {
        var ticketService = mock(TicketService.class);
        var command = new TicketClose(ticketService, Runnable::run);
        var subcommand = command.definition().subcommand();
        assertEquals("close", subcommand.getName());
        assertEquals(1, subcommand.getOptions().size());
        assertEquals(TicketConstants.CLOSE_REASON_INPUT_ID, subcommand.getOptions().getFirst().getName());
        assertFalse(subcommand.getOptions().getFirst().isRequired());
        assertEquals(TicketConstants.MAX_CLOSE_REASON_LENGTH, subcommand.getOptions().getFirst().getMaxLength());

        // Execute /ticket close with optional reason
        var slashEvent = mock(SlashCommandInteractionEvent.class);
        var guild = mock(Guild.class);
        var channel = mock(MessageChannelUnion.class);
        var guildChannel = mock(GuildMessageChannelUnion.class);
        var member = mock(Member.class);
        var hook = mock(InteractionHook.class);
        var deferAction = mock(ReplyCallbackAction.class);
        var editAction = mock(WebhookMessageEditAction.class);
        when(slashEvent.getGuild()).thenReturn(guild);
        when(slashEvent.getChannel()).thenReturn(channel);
        when(slashEvent.getGuildChannel()).thenReturn(guildChannel);
        when(slashEvent.getMember()).thenReturn(member);
        when(slashEvent.getOption(eq(TicketConstants.CLOSE_REASON_INPUT_ID), any())).thenReturn("Resolved via slash");
        when(slashEvent.deferReply(true)).thenReturn(deferAction);
        when(deferAction.submit()).thenReturn(CompletableFuture.completedFuture(hook));
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(hook.editOriginal(anyString())).thenReturn(editAction);
        when(guild.getId()).thenReturn("100");
        when(guild.getOwnerIdLong()).thenReturn(1L);
        when(channel.getId()).thenReturn("700");
        when(member.getRoles()).thenReturn(List.of());
        when(member.hasPermission(guildChannel, Permission.VIEW_CHANNEL)).thenReturn(true);
        when(ticketService.closeTicket(eq("100"), eq("700"), eq("Resolved via slash"), any(), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.DeleteFailed("Delete failed"));

        command.handle(new CommandContext("100", "9001", UUID.randomUUID()), slashEvent).toCompletableFuture().join();
        verify(hook).editOriginal("Delete failed");

        // Cleanup worker excludes backed-off tickets at the DB query level so failing rows never starve healthy tickets.
        var failingTicket = sampleClosedTicket();
        var healthyTicket = new TicketRecord(
                UUID.randomUUID(), "100", 2, "9001", "701", TicketStatus.CLOSING,
                UUID.randomUUID(), null, failingTicket.createdAt(), null, failingTicket.createdAt(),
                failingTicket.createdAt(), null, null, "9001", null, TicketStatus.OPEN,
                failingTicket.createdAt(), true, true, true, true, null, false);
        when(ticketService.findResumableClosingTickets(List.of("100"), List.of(), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of(failingTicket, healthyTicket));
        when(ticketService.findResumableClosingTickets(
                List.of("100"), List.of(failingTicket.id()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of(healthyTicket));
        when(ticketService.resumeClosingTicket(eq(failingTicket.id()), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.DeleteFailed("No perms"));
        when(ticketService.resumeClosingTicket(eq(healthyTicket.id()), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.Closed(healthyTicket, true));

        var fixedClock = Clock.fixed(Instant.parse("2026-12-21T12:00:00Z"), ZoneOffset.UTC);
        var worker = new TicketCloseCleanupWorker(
                ticketService, () -> List.of("100"), id -> "100".equals(id) ? guild : null, fixedClock);
        worker.sweepOnce();
        // Second sweep at same timestamp passes failingTicket.id() in excludedTicketIds before LIMIT.
        worker.sweepOnce();
        verify(ticketService).findResumableClosingTickets(
                List.of("100"), List.of(failingTicket.id()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        verify(ticketService, org.mockito.Mockito.times(1)).resumeClosingTicket(eq(failingTicket.id()), any(), any());
        verify(ticketService, org.mockito.Mockito.times(2)).resumeClosingTicket(eq(healthyTicket.id()), any(), any());

        var offlineWorker = new TicketCloseCleanupWorker(ticketService, List::of, _ -> null, fixedClock);
        offlineWorker.sweepOnce();
        verify(ticketService, org.mockito.Mockito.times(2)).resumeClosingTicket(eq(healthyTicket.id()), any(), any());
    }

    @Test
    void cleanupWorkerEscalatesBackoffAcrossDueRetriesAndClearsOnSuccess() {
        var ticketService = mock(TicketService.class);
        var guild = mock(Guild.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var nowRef = new AtomicReference<>(start);
        Clock advancingClock = new Clock() {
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
                return nowRef.get();
            }
        };
        var flakyTicket = new TicketRecord(
                UUID.randomUUID(), "100", 1, "9001", "701", TicketStatus.CLOSING,
                UUID.randomUUID(), start.minusSeconds(120), start, null, start, start, null, null,
                "9001", null, TicketStatus.OPEN, start, false, false, false, false, null, false);

        when(ticketService.findResumableClosingTickets(List.of("100"), List.of(), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of(flakyTicket));
        when(ticketService.findResumableClosingTickets(
                List.of("100"), List.of(flakyTicket.id()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of());
        when(ticketService.resumeClosingTicket(eq(flakyTicket.id()), any(), any()))
                .thenReturn(
                        new TicketService.CloseOutcome.DeleteFailed("Transient 1"),
                        new TicketService.CloseOutcome.DeleteFailed("Transient 2"),
                        new TicketService.CloseOutcome.Closed(flakyTicket, true));

        var worker = new TicketCloseCleanupWorker(
                ticketService, () -> List.of("100"), id -> "100".equals(id) ? guild : null, advancingClock);

        // Failure #1 at t=0 -> 30s backoff (retryAfter = t+30s).
        worker.sweepOnce();
        // t=15s -> excluded.
        nowRef.set(start.plusSeconds(15));
        worker.sweepOnce();
        // t=30s -> due for retry; failure #2 escalates backoff to 60s (retryAfter = t+90s).
        nowRef.set(start.plusSeconds(30));
        worker.sweepOnce();
        // t=60s -> still excluded because 2nd failure preserved failure count instead of resetting to 30s.
        nowRef.set(start.plusSeconds(60));
        worker.sweepOnce();
        // t=90s -> due for retry; succeeds and clears backoff state.
        nowRef.set(start.plusSeconds(90));
        worker.sweepOnce();
        // Subsequent sweep at t=90s has no excluded IDs.
        worker.sweepOnce();

        verify(ticketService, org.mockito.Mockito.times(2)).findResumableClosingTickets(
                List.of("100"), List.of(flakyTicket.id()), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        verify(ticketService, org.mockito.Mockito.times(4)).findResumableClosingTickets(
                List.of("100"), List.of(), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        verify(ticketService, org.mockito.Mockito.times(4)).resumeClosingTicket(eq(flakyTicket.id()), any(), any());
    }

    @Test
    void closeButtonTimesOutPrecheckBeforeDiscordAckDeadlineAndRepliesEphemerally() throws Exception {
        var ticketService = mock(TicketService.class);
        var releaseDb = new CountDownLatch(1);
        var replied = new CountDownLatch(1);
        when(ticketService.prepareCloseButton(eq("100"), eq("700"), any(TicketCloseActor.class)))
                .thenAnswer(_ -> {
                    releaseDb.await(5, TimeUnit.SECONDS);
                    return new TicketService.CloseButtonCheck.ShowModal("100", "700", 1);
                });

        var event = mockCloseButtonEvent(TicketConstants.CLOSE_TICKET_BUTTON_ID, "100", "700", "9001");
        var replyAction = mock(ReplyCallbackAction.class, RETURNS_SELF);
        when(replyAction.submit()).thenAnswer(_ -> {
            replied.countDown();
            return CompletableFuture.completedFuture(mock(InteractionHook.class));
        });
        when(event.reply(anyString())).thenReturn(replyAction);

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var handler = new TicketInteractionHandler(ticketService, pool, Duration.ofMillis(30));
            assertTrue(handler.handleButton(event));
            assertTrue(replied.await(2, TimeUnit.SECONDS));
            verify(event, never()).replyModal(any());
            verify(event).reply("Unable to close this ticket right now. Please try again.");
        } finally {
            releaseDb.countDown();
        }
    }

    @Test
    void ticketListEmbedShowsClosingStatusAndClosedTranscriptLink() {
        var hook = mock(InteractionHook.class);
        var editAction = mock(WebhookMessageEditAction.class, RETURNS_SELF);
        when(editAction.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(hook.editOriginal(anyString())).thenReturn(editAction);

        Instant now = Instant.parse("2026-12-21T12:00:00Z");
        var entries = List.of(
                new TicketService.TicketListEntry(2, TicketStatus.CLOSING, "702", true, now, now, null),
                new TicketService.TicketListEntry(1, TicketStatus.CLOSED, "701", false, now, now,
                        "https://bot.example.test/transcripts/guilds/100/tickets/1")
        );
        TicketInteractionHandler.replyTicketList(hook, "100", "9001",
                new TicketService.ListOutcome.Listed(entries, 1, 1, 2));

        var embedCaptor = ArgumentCaptor.forClass(MessageEmbed.class);
        verify(editAction).setEmbeds(embedCaptor.capture());
        String description = embedCaptor.getValue().getDescription();
        assertTrue(description.contains("**#2** - Closing · <#702>"));
        assertTrue(description.contains("**#1** - Closed · [Transcript](https://bot.example.test/transcripts/guilds/100/tickets/1)"));
    }

    @Test
    void cleanupWorkerSweepsDueDeadlinesSharesBackoffAcrossPhasesAndClearsNonRetryableOutcomes() {
        var ticketService = mock(TicketService.class);
        var guild = mock(Guild.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var nowRef = new AtomicReference<>(start);
        Clock advancingClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        UUID failingId = UUID.randomUUID();
        UUID reopenedId = UUID.randomUUID();
        UUID dueClosedId = UUID.randomUUID();

        var failingDue = new TicketRecord(
                failingId, "100", 10, "9001", "710", TicketStatus.PENDING,
                UUID.randomUUID(), null, start.minus(Duration.ofHours(72)), start, null, null, null, null,
                null, null, null, null, false, false, false, false, null, false);
        var reopenedDue = new TicketRecord(
                reopenedId, "100", 11, "9001", "711", TicketStatus.PENDING,
                UUID.randomUUID(), null, start.minus(Duration.ofHours(72)), start, null, null, null, null,
                null, null, null, null, false, false, false, false, null, false);
        var closingDone = new TicketRecord(
                dueClosedId, "100", 12, "9001", "712", TicketStatus.PENDING,
                UUID.randomUUID(), null, start.minus(Duration.ofHours(72)), start, null, null, null, null,
                null, null, null, null, false, false, false, false, null, false);

        when(ticketService.findResumableClosingTickets(eq(List.of("100")), any(), eq(TicketConstants.CLOSE_SWEEP_BATCH_SIZE)))
                .thenReturn(List.of());
        when(ticketService.findDuePendingTickets(List.of("100"), List.of(), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of(failingDue, reopenedDue, closingDone));
        when(ticketService.findDuePendingTickets(List.of("100"), List.of(failingId), TicketConstants.CLOSE_SWEEP_BATCH_SIZE))
                .thenReturn(List.of());
        when(ticketService.closeUnansweredTicket(eq(failingId), eq(TicketConstants.AUTO_CLOSE_REASON), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.DeleteFailed("Discord 503"));
        when(ticketService.closeUnansweredTicket(eq(reopenedId), eq(TicketConstants.AUTO_CLOSE_REASON), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.TicketNotPending());
        when(ticketService.closeUnansweredTicket(eq(dueClosedId), eq(TicketConstants.AUTO_CLOSE_REASON), any(), any()))
                .thenReturn(new TicketService.CloseOutcome.Closed(sampleClosedTicket(), true));

        var worker = new TicketCloseCleanupWorker(
                ticketService, () -> List.of("100"), id -> "100".equals(id) ? guild : null, advancingClock);
        worker.sweepOnce();

        // Second sweep before 30s backoff expires excludes failingId from BOTH closing and due-deadline queries,
        // while reopenedId (TicketNotPending) was NOT backed off.
        nowRef.set(start.plusSeconds(10));
        worker.sweepOnce();
        verify(ticketService).findResumableClosingTickets(
                List.of("100"), List.of(failingId), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        verify(ticketService).findDuePendingTickets(
                List.of("100"), List.of(failingId), TicketConstants.CLOSE_SWEEP_BATCH_SIZE);
        verify(ticketService, org.mockito.Mockito.times(1))
                .closeUnansweredTicket(eq(failingId), eq(TicketConstants.AUTO_CLOSE_REASON), any(), any());
    }

    @Test
    void handleGuildMessageIgnoresSystemMessagesFromOpener() {
        var ticketService = mock(TicketService.class);
        var handler = new TicketInteractionHandler(ticketService, Runnable::run);

        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn("100");
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn("700");
        var author = mock(User.class);
        when(author.getId()).thenReturn("9001");
        when(author.isBot()).thenReturn(false);

        var systemMessage = mock(net.dv8tion.jda.api.entities.Message.class);
        when(systemMessage.getType()).thenReturn(net.dv8tion.jda.api.entities.MessageType.CHANNEL_PINNED_ADD);
        var systemEvent = mock(net.dv8tion.jda.api.events.message.MessageReceivedEvent.class);
        when(systemEvent.isFromGuild()).thenReturn(true);
        when(systemEvent.isWebhookMessage()).thenReturn(false);
        when(systemEvent.getAuthor()).thenReturn(author);
        when(systemEvent.getMessage()).thenReturn(systemMessage);

        handler.handleGuildMessage(systemEvent);
        verify(ticketService, never()).markOpenedByOpenerMessage(any(), any(), any());

        var normalMessage = mock(net.dv8tion.jda.api.entities.Message.class);
        when(normalMessage.getType()).thenReturn(net.dv8tion.jda.api.entities.MessageType.DEFAULT);
        var normalEvent = mock(net.dv8tion.jda.api.events.message.MessageReceivedEvent.class);
        when(normalEvent.isFromGuild()).thenReturn(true);
        when(normalEvent.isWebhookMessage()).thenReturn(false);
        when(normalEvent.getGuild()).thenReturn(guild);
        when(normalEvent.getChannel()).thenReturn(channel);
        when(normalEvent.getAuthor()).thenReturn(author);
        when(normalEvent.getMessage()).thenReturn(normalMessage);

        handler.handleGuildMessage(normalEvent);
        verify(ticketService).markOpenedByOpenerMessage("100", "700", "9001");
    }

    private static ButtonInteractionEvent mockCloseButtonEvent(String componentId, String guildId,
                                                               String channelId, String userId) {
        var event = mock(ButtonInteractionEvent.class);
        var guild = mock(Guild.class);
        var channel = mock(MessageChannelUnion.class);
        var guildChannel = mock(GuildMessageChannelUnion.class);
        var member = mock(Member.class);
        var user = mock(User.class);
        when(event.getComponentId()).thenReturn(componentId);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getGuildChannel()).thenReturn(guildChannel);
        when(event.getMember()).thenReturn(member);
        when(event.getUser()).thenReturn(user);
        when(guild.getId()).thenReturn(guildId);
        when(guild.getOwnerIdLong()).thenReturn(1L);
        when(channel.getId()).thenReturn(channelId);
        when(user.getId()).thenReturn(userId);
        when(member.getRoles()).thenReturn(List.of());
        when(member.hasPermission(guildChannel, Permission.VIEW_CHANNEL)).thenReturn(true);
        return event;
    }

    private static ModalInteractionEvent mockModalEvent(String modalId, String guildId, String channelId,
                                                        String userId, String reason) {
        var event = mock(ModalInteractionEvent.class);
        var guild = mock(Guild.class);
        var channel = mock(MessageChannelUnion.class);
        var guildChannel = mock(GuildMessageChannelUnion.class);
        var member = mock(Member.class);
        var user = mock(User.class);
        var mapping = mock(ModalMapping.class);
        when(event.getModalId()).thenReturn(modalId);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getGuildChannel()).thenReturn(guildChannel);
        when(event.getMember()).thenReturn(member);
        when(event.getUser()).thenReturn(user);
        when(event.getValue(TicketConstants.CLOSE_REASON_INPUT_ID)).thenReturn(mapping);
        when(mapping.getAsString()).thenReturn(reason);
        when(guild.getId()).thenReturn(guildId);
        when(guild.getOwnerIdLong()).thenReturn(1L);
        when(channel.getId()).thenReturn(channelId);
        when(user.getId()).thenReturn(userId);
        when(member.getRoles()).thenReturn(List.of());
        when(member.hasPermission(guildChannel, Permission.VIEW_CHANNEL)).thenReturn(true);
        return event;
    }

    private static TicketRecord sampleClosedTicket() {
        Instant now = Instant.parse("2026-12-21T12:00:00Z");
        return new TicketRecord(
                UUID.randomUUID(), "100", 1, "9001", "700", TicketStatus.CLOSED,
                UUID.randomUUID(), null, now, null, now, now, null, null,
                "9001", null, null, now, true, true, true, true, now, false);
    }
}
