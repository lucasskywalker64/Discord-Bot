package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.ticket.JdaTranscriptCaptureGateway.ChannelOverwrite;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.AttachmentSourceLookup;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway.CaptureOutcome;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Mentions;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.MessageType;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.utils.concurrent.Task;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdaTranscriptCaptureGatewayTest {

    private static final String GUILD_ID = "111";
    private static final String CHANNEL_ID = "900";
    private static final long PUBLIC_ROLE_ID = 111L;
    private static final long SUPPORT_ROLE_ID = 5001L;

    @Test
    void capturesMultiPageChronologicalHistoryAndResolvesViewersExcludingBotsAndEveryone() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getName()).thenReturn("ticket-7");

        List<Message> page1NewestFirst = new ArrayList<>();
        for (int i = 105; i >= 6; i--) {
            page1NewestFirst.add(mockMessage(String.valueOf(1000 + i), "201", "User", false,
                    "msg-" + i, Instant.parse("2026-11-21T12:00:00Z").plusSeconds(i)));
        }
        List<Message> page2NewestFirst = new ArrayList<>();
        for (int i = 5; i >= 1; i--) {
            page2NewestFirst.add(mockMessage(String.valueOf(1000 + i), "201", "User", false,
                    "msg-" + i, Instant.parse("2026-11-21T12:00:00Z").plusSeconds(i)));
        }

        MessageHistory initialHistory = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(page1NewestFirst);
        when(channel.getHistory()).thenReturn(initialHistory);
        when(initialHistory.retrievePast(100)).thenReturn(retrievePast);

        MessageHistory secondHistory = mock(MessageHistory.class);
        when(secondHistory.getRetrievedHistory()).thenReturn(page2NewestFirst);
        MessageHistory.MessageRetrieveAction historyBefore = mockRetrieveAction(secondHistory);
        when(channel.getHistoryBefore("1006", 100)).thenReturn(historyBefore);

        Member supportHuman = mockMember("301", "StaffAlice", false, SUPPORT_ROLE_ID);
        Member supportBot = mockMember("302", "HelperBot", true, SUPPORT_ROLE_ID);
        Member deniedSupportHuman = mockMember("303", "DeniedStaff", false, SUPPORT_ROLE_ID);
        Member regularMember = mockMember("304", "RandomMember", false, 9999L);
        stubFindMembers(guild, List.of(supportHuman, supportBot, deniedSupportHuman, regularMember));

        long view = Permission.VIEW_CHANNEL.getRawValue();
        List<ChannelOverwrite> overwrites = List.of(
                new ChannelOverwrite(String.valueOf(PUBLIC_ROLE_ID), true, view, 0L), // @everyone must be ignored
                new ChannelOverwrite(String.valueOf(SUPPORT_ROLE_ID), true, view, 0L),
                new ChannelOverwrite("401", false, view, 0L), // departed human explicit override
                new ChannelOverwrite("999", false, view, 0L), // self bot override excluded
                new ChannelOverwrite("303", false, 0L, view)  // explicit deny overrides support role
        );

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> overwrites);
        var outcome = gateway.capture(GUILD_ID, CHANNEL_ID, 7);

        var captured = assertInstanceOf(CaptureOutcome.Captured.class, outcome);
        assertEquals("ticket-7", captured.channelName());
        assertEquals("101", captured.guildOwnerId());
        assertEquals("999", captured.botUserId());
        assertEquals(105, captured.messages().size());
        assertEquals("msg-1", captured.messages().getFirst().content());
        assertEquals("msg-105", captured.messages().getLast().content());
        assertEquals(Set.of("301", "401"), captured.channelViewerIds());
    }

    @Test
    void acceptsEmptyChannelHistoryAsValid() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getName()).thenReturn("ticket-8");

        MessageHistory history = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(List.of());
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(100)).thenReturn(retrievePast);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var captured = assertInstanceOf(CaptureOutcome.Captured.class, gateway.capture(GUILD_ID, CHANNEL_ID, 8));
        assertTrue(captured.messages().isEmpty());
    }

    @Test
    void enforcesSnapshotCutoffAndReturnsChannelMissingOnUnknownChannel() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getName()).thenReturn("ticket-cutoff");

        Instant cutoff = Instant.parse("2026-11-21T12:00:10Z");
        Message beforeCutoff = mockMessage("1001", "201", "User", false, "before",
                Instant.parse("2026-11-21T12:00:05Z"));
        Message atCutoff = mockMessage("1002", "201", "User", false, "at", cutoff);
        Message afterCutoff = mockMessage("1003", "201", "User", false, "after",
                Instant.parse("2026-11-21T12:00:15Z"));

        MessageHistory cutoffHistory = mock(MessageHistory.class);
        when(cutoffHistory.getRetrievedHistory()).thenReturn(List.of(afterCutoff, atCutoff, beforeCutoff));
        MessageHistory.MessageRetrieveAction retrieveBefore = mockRetrieveAction(cutoffHistory);
        when(channel.getHistoryBefore(anyLong(), eq(100))).thenReturn(retrieveBefore);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var captured = assertInstanceOf(CaptureOutcome.Captured.class,
                gateway.capture(GUILD_ID, CHANNEL_ID, 12, cutoff));
        assertEquals(List.of("before", "at"), captured.messages().stream().map(m -> m.content()).toList());

        var unknownChannelErr = ErrorResponseException.create(
                ErrorResponse.UNKNOWN_CHANNEL, new Response(new java.io.IOException("deleted"), Set.of()));
        MessageHistory.MessageRetrieveAction failing = mockFailingRetrieveAction(unknownChannelErr);
        when(channel.getHistoryBefore(anyLong(), eq(100))).thenReturn(failing);
        assertInstanceOf(CaptureOutcome.ChannelMissing.class,
                gateway.capture(GUILD_ID, CHANNEL_ID, 12, cutoff));

        // When keepAlive returns false between history pages, capture aborts before fetching the next page.
        List<Message> fullPage = new ArrayList<>();
        for (int i = 100; i >= 1; i--) {
            fullPage.add(mockMessage(String.valueOf(3000 + i), "201", "User", false,
                    "msg-" + i, cutoff.minusSeconds(i)));
        }
        MessageHistory fullHistory = mock(MessageHistory.class);
        when(fullHistory.getRetrievedHistory()).thenReturn(fullPage);
        MessageHistory.MessageRetrieveAction firstPageAction = mockRetrieveAction(fullHistory);
        when(channel.getHistoryBefore(anyLong(), eq(100))).thenReturn(firstPageAction);
        assertInstanceOf(CaptureOutcome.Aborted.class,
                gateway.capture(GUILD_ID, CHANNEL_ID, 12, cutoff, () -> false));
    }

    @Test
    void returnsExplicitFailureWhenSecondHistoryPageFails() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);

        List<Message> fullPage = new ArrayList<>();
        for (int i = 100; i >= 1; i--) {
            fullPage.add(mockMessage(String.valueOf(2000 + i), "201", "User", false,
                    "msg-" + i, Instant.parse("2026-11-21T12:00:00Z").plusSeconds(i)));
        }

        MessageHistory initialHistory = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(fullPage);
        when(channel.getHistory()).thenReturn(initialHistory);
        when(initialHistory.retrievePast(100)).thenReturn(retrievePast);

        MessageHistory.MessageRetrieveAction failingPage = mockFailingRetrieveAction(new RuntimeException("Discord 503"));
        when(channel.getHistoryBefore("2001", 100)).thenReturn(failingPage);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var failed = assertInstanceOf(CaptureOutcome.Failed.class, gateway.capture(GUILD_ID, CHANNEL_ID, 9));
        assertFalse(failed.reason().isBlank());
    }

    @Test
    void returnsExplicitFailureWhenChannelOverwriteFetchOrRoleExpansionFails() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);

        MessageHistory history = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(List.of());
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(100)).thenReturn(retrievePast);

        var overwriteFailure = new JdaTranscriptCaptureGateway(guild, (_, _) -> {
            throw new RuntimeException("REST timeout");
        });
        assertInstanceOf(CaptureOutcome.Failed.class, overwriteFailure.capture(GUILD_ID, CHANNEL_ID, 10));

        long view = Permission.VIEW_CHANNEL.getRawValue();
        stubFailingFindMembers(guild, new RuntimeException("Gateway chunk failure"));
        var memberFailure = new JdaTranscriptCaptureGateway(guild, (_, _) ->
                List.of(new ChannelOverwrite(String.valueOf(SUPPORT_ROLE_ID), true, view, 0L)));
        assertInstanceOf(CaptureOutcome.Failed.class, memberFailure.capture(GUILD_ID, CHANNEL_ID, 10));
    }

    @Test
    @SuppressWarnings("unchecked")
    void excludesUncachedThirdPartyBotExplicitOverrideRetainsDepartedUserAndResolvesEmbedRoleChannelMentions() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getName()).thenReturn("ticket-11");

        Role supportRole = mock(Role.class);
        when(supportRole.getName()).thenReturn("Support");
        when(guild.getRoleById("5001")).thenReturn(supportRole);
        TextChannel logChannel = mock(TextChannel.class);
        when(logChannel.getName()).thenReturn("ticket-logs");
        when(guild.getGuildChannelById("6001")).thenReturn(logChannel);

        Message msg = mockMessage("3001", "201", "Alice", false, "", Instant.parse("2026-11-21T12:00:00Z"));
        MessageEmbed embed = mock(MessageEmbed.class);
        when(embed.getDescription()).thenReturn("Escalated to <@&5001> in <#6001>");
        when(embed.getFields()).thenReturn(List.of());
        when(msg.getEmbeds()).thenReturn(List.of(embed));

        MessageHistory history = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(List.of(msg));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(100)).thenReturn(retrievePast);

        Member thirdPartyBot = mockMember("777", "OtherBot", true, 123L);
        CacheRestAction<Member> botLookup = mock(CacheRestAction.class);
        when(botLookup.timeout(anyLong(), any())).thenReturn(botLookup);
        when(botLookup.complete()).thenReturn(thirdPartyBot);
        when(guild.retrieveMemberById("777")).thenReturn(botLookup);

        CacheRestAction<Member> departedLookup = mock(CacheRestAction.class);
        when(departedLookup.timeout(anyLong(), any())).thenReturn(departedLookup);
        ErrorResponseException unknownMember = ErrorResponseException.create(ErrorResponse.UNKNOWN_MEMBER,
                new Response(null, 404, "Not Found", -1, Set.of()));
        when(departedLookup.complete()).thenThrow(unknownMember);
        when(guild.retrieveMemberById("401")).thenReturn(departedLookup);

        long view = Permission.VIEW_CHANNEL.getRawValue();
        List<ChannelOverwrite> overwrites = List.of(
                new ChannelOverwrite("777", false, view, 0L),
                new ChannelOverwrite("401", false, view, 0L));

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> overwrites);
        var captured = assertInstanceOf(CaptureOutcome.Captured.class, gateway.capture(GUILD_ID, CHANNEL_ID, 11));

        assertEquals(Set.of("401"), captured.channelViewerIds());
        assertFalse(captured.channelViewerIds().contains("777"));
        assertEquals("Support", captured.messages().getFirst().mentions().roles().get("5001"));
        assertEquals("ticket-logs", captured.messages().getFirst().mentions().channels().get("6001"));
    }

    @Test
    void ignoresOutOfRangeSnowflakeMentionsWithoutThrowing() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getName()).thenReturn("ticket-12");

        String oversized = "18446744073709551616";
        String rawContent = "User <@" + oversized + "> role <@&" + oversized + "> channel <#" + oversized + ">";
        Message msg = mockMessage("3002", "201", "Alice", false, rawContent, Instant.parse("2026-11-21T12:00:00Z"));
        MessageEmbed embed = mock(MessageEmbed.class);
        when(embed.getDescription()).thenReturn("Embed <@" + oversized + "> <@&" + oversized + "> <#" + oversized + ">");
        when(embed.getFields()).thenReturn(List.of());
        when(msg.getEmbeds()).thenReturn(List.of(embed));

        when(guild.getMemberById(oversized)).thenThrow(new NumberFormatException("overflow"));
        when(guild.getRoleById(oversized)).thenThrow(new NumberFormatException("overflow"));
        when(guild.getGuildChannelById(oversized)).thenThrow(new NumberFormatException("overflow"));

        MessageHistory history = mock(MessageHistory.class);
        RestAction<List<Message>> retrievePast = mockRestAction(List.of(msg));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(100)).thenReturn(retrievePast);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var captured = assertInstanceOf(CaptureOutcome.Captured.class, gateway.capture(GUILD_ID, CHANNEL_ID, 12));

        assertEquals(1, captured.messages().size());
        assertEquals(rawContent, captured.messages().getFirst().content());
        assertTrue(captured.messages().getFirst().mentions().users().isEmpty());
        assertTrue(captured.messages().getFirst().mentions().roles().isEmpty());
        assertTrue(captured.messages().getFirst().mentions().channels().isEmpty());
    }

    @Test
    void fetchesAttachmentSourcesForCrashResumeAndMapsMissingMessageChannelAndErrors() throws Exception {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);

        Message msg = mockMessage("4001", "201", "Alice", false, "hi", Instant.parse("2026-11-21T12:00:00Z"));
        Message.Attachment att = mock(Message.Attachment.class);
        var proxy = mock(net.dv8tion.jda.api.utils.NamedAttachmentProxy.class);
        when(att.getId()).thenReturn("5001");
        when(att.getProxy()).thenReturn(proxy);
        when(proxy.download()).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(
                new java.io.ByteArrayInputStream("ok".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        when(msg.getAttachments()).thenReturn(List.of(att));

        RestAction<Message> okAction = mockRestAction(msg);
        when(channel.retrieveMessageById("4001")).thenReturn(okAction);

        RestAction<Message> missingMsgAction = mock(RestAction.class);
        when(missingMsgAction.timeout(anyLong(), any())).thenReturn(missingMsgAction);
        when(missingMsgAction.complete()).thenThrow(ErrorResponseException.create(
                ErrorResponse.UNKNOWN_MESSAGE, new Response(null, 404, "Not Found", -1, Set.of())));
        when(channel.retrieveMessageById("4002")).thenReturn(missingMsgAction);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var found = assertInstanceOf(AttachmentSourceLookup.Found.class,
                gateway.fetchAttachmentSources(GUILD_ID, CHANNEL_ID, new java.util.LinkedHashSet<>(List.of("4001", "4002"))));
        assertEquals(Set.of("5001"), found.sources().keySet());
        try (var stream = found.sources().get("5001").openStream(java.time.Duration.ofSeconds(5))) {
            assertEquals("ok", new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }

        // Unknown channel returns ChannelMissing.
        RestAction<Message> missingChannelAction = mock(RestAction.class);
        when(missingChannelAction.timeout(anyLong(), any())).thenReturn(missingChannelAction);
        when(missingChannelAction.complete()).thenThrow(ErrorResponseException.create(
                ErrorResponse.UNKNOWN_CHANNEL, new Response(null, 404, "Not Found", -1, Set.of())));
        when(channel.retrieveMessageById("4003")).thenReturn(missingChannelAction);
        assertInstanceOf(AttachmentSourceLookup.ChannelMissing.class,
                gateway.fetchAttachmentSources(GUILD_ID, CHANNEL_ID, Set.of("4003")));

        // Transient Discord error returns Unavailable.
        RestAction<Message> errorAction = mock(RestAction.class);
        when(errorAction.timeout(anyLong(), any())).thenReturn(errorAction);
        when(errorAction.complete()).thenThrow(new IllegalStateException("timeout"));
        when(channel.retrieveMessageById("4004")).thenReturn(errorAction);
        assertInstanceOf(AttachmentSourceLookup.Unavailable.class,
                gateway.fetchAttachmentSources(GUILD_ID, CHANNEL_ID, Set.of("4004")));

        // Remaining ticket budget caps per-message timeout and aborts when exhausted.
        RestAction<Message> cappedAction = mockRestAction(msg);
        when(channel.retrieveMessageById("4005")).thenReturn(cappedAction);
        var capped = assertInstanceOf(AttachmentSourceLookup.Found.class,
                gateway.fetchAttachmentSources(GUILD_ID, CHANNEL_ID, Set.of("4005"), () -> true, () -> 4200L));
        assertEquals(Set.of("5001"), capped.sources().keySet());
        org.mockito.Mockito.verify(cappedAction).timeout(4200L, java.util.concurrent.TimeUnit.MILLISECONDS);

        assertInstanceOf(AttachmentSourceLookup.Aborted.class,
                gateway.fetchAttachmentSources(GUILD_ID, CHANNEL_ID, Set.of("4006"), () -> true, () -> 0L));
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.never()).retrieveMessageById("4006");
    }

    @Test
    void captureTracksSystemMessageIdsAndMarksWebhookMessagesAsBot() {
        Guild guild = mockGuild();
        TextChannel channel = mock(TextChannel.class);
        when(channel.getId()).thenReturn(CHANNEL_ID);
        when(channel.getName()).thenReturn("ticket-9");
        when(guild.getTextChannelById(CHANNEL_ID)).thenReturn(channel);

        Message normalMsg = mockMessage("5001", "9001", "Opener", false, "Hello", Instant.parse("2026-12-21T12:00:00Z"));
        Message pinnedMsg = mockMessage("5002", "9001", "Opener", false, "", Instant.parse("2026-12-21T12:01:00Z"));
        when(pinnedMsg.getType()).thenReturn(MessageType.CHANNEL_PINNED_ADD);
        Message webhookMsg = mockMessage("5003", "9001", "Webhook", false, "Hook", Instant.parse("2026-12-21T12:02:00Z"));
        when(webhookMsg.isWebhookMessage()).thenReturn(true);

        MessageHistory history = mock(MessageHistory.class);
        when(channel.getHistory()).thenReturn(history);
        RestAction<List<Message>> retrieveAction = mockRestAction(List.of(webhookMsg, pinnedMsg, normalMsg));
        when(history.retrievePast(100)).thenReturn(retrieveAction);

        var gateway = new JdaTranscriptCaptureGateway(guild, (_, _) -> List.of());
        var captured = assertInstanceOf(CaptureOutcome.Captured.class,
                gateway.capture(GUILD_ID, CHANNEL_ID, 9, null));

        assertEquals(Set.of("5002"), captured.systemMessageIds());
        assertFalse(captured.messages().get(0).bot());
        assertFalse(captured.messages().get(1).bot());
        assertTrue(captured.messages().get(2).bot());
    }

    private static Guild mockGuild() {
        Guild guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getOwnerIdLong()).thenReturn(101L);
        when(guild.getOwnerId()).thenReturn("101");

        Role publicRole = mock(Role.class);
        when(publicRole.getIdLong()).thenReturn(PUBLIC_ROLE_ID);
        when(guild.getPublicRole()).thenReturn(publicRole);

        SelfMember self = mock(SelfMember.class);
        when(self.getId()).thenReturn("999");
        when(guild.getSelfMember()).thenReturn(self);
        return guild;
    }

    private static Member mockMember(String id, String name, boolean bot, long roleId) {
        Member member = mock(Member.class);
        User user = mock(User.class);
        Role role = mock(Role.class);
        when(role.getIdLong()).thenReturn(roleId);
        when(member.getId()).thenReturn(id);
        when(member.getEffectiveName()).thenReturn(name);
        when(member.getUser()).thenReturn(user);
        when(user.isBot()).thenReturn(bot);
        when(member.getRoles()).thenReturn(List.of(role));
        return member;
    }

    private static Message mockMessage(String id, String authorId, String authorName, boolean bot,
                                       String content, Instant createdAt) {
        Message msg = mock(Message.class);
        User author = mock(User.class);
        Mentions mentions = mock(Mentions.class);
        when(msg.getId()).thenReturn(id);
        when(msg.getAuthor()).thenReturn(author);
        when(author.getId()).thenReturn(authorId);
        when(author.getEffectiveName()).thenReturn(authorName);
        when(author.getEffectiveAvatarUrl()).thenReturn("https://cdn.discordapp.com/avatars/" + authorId + "/a.png");
        when(author.isBot()).thenReturn(bot);
        when(msg.getContentRaw()).thenReturn(content);
        when(msg.getTimeCreated()).thenReturn(OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        when(msg.isEdited()).thenReturn(false);
        when(msg.getMentions()).thenReturn(mentions);
        when(mentions.getMembers()).thenReturn(List.of());
        when(mentions.getUsers()).thenReturn(List.of());
        when(mentions.getRoles()).thenReturn(List.of());
        when(mentions.getChannels()).thenReturn(List.of());
        when(msg.getEmbeds()).thenReturn(List.of());
        when(msg.getAttachments()).thenReturn(List.of());
        when(msg.getStickers()).thenReturn(List.of());
        when(msg.getType()).thenReturn(MessageType.DEFAULT);
        return msg;
    }

    @SuppressWarnings("unchecked")
    private static <T> RestAction<T> mockRestAction(T result) {
        RestAction<T> action = mock(RestAction.class);
        when(action.timeout(anyLong(), any())).thenReturn(action);
        when(action.complete()).thenReturn(result);
        return action;
    }

    private static MessageHistory.MessageRetrieveAction mockRetrieveAction(MessageHistory result) {
        MessageHistory.MessageRetrieveAction action = mock(MessageHistory.MessageRetrieveAction.class);
        when(action.timeout(anyLong(), any())).thenReturn(action);
        when(action.complete()).thenReturn(result);
        return action;
    }

    private static MessageHistory.MessageRetrieveAction mockFailingRetrieveAction(RuntimeException error) {
        MessageHistory.MessageRetrieveAction action = mock(MessageHistory.MessageRetrieveAction.class);
        when(action.timeout(anyLong(), any())).thenReturn(action);
        when(action.complete()).thenThrow(error);
        return action;
    }

    @SuppressWarnings("unchecked")
    private static void stubFindMembers(Guild guild, List<Member> members) {
        Task<List<Member>> task = mock(Task.class);
        when(guild.findMembers(any())).thenReturn(task);
        when(task.onSuccess(any())).thenAnswer(invocation -> {
            Consumer<List<Member>> callback = invocation.getArgument(0);
            callback.accept(members);
            return task;
        });
        when(task.onError(any())).thenReturn(task);
    }

    @SuppressWarnings("unchecked")
    private static void stubFailingFindMembers(Guild guild, Throwable error) {
        Task<List<Member>> task = mock(Task.class);
        when(guild.findMembers(any())).thenReturn(task);
        when(task.onSuccess(any())).thenReturn(task);
        when(task.onError(any())).thenAnswer(invocation -> {
            Consumer<Throwable> callback = invocation.getArgument(0);
            callback.accept(error);
            return task;
        });
    }
}
