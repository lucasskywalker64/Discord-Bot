package com.github.lucasskywalker64.twitch.announcement;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.LivePayload;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.OfflineVodPayload;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.ReconcileResult;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.SendResult;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.Component;
import net.dv8tion.jda.api.components.MessageTopLevelComponentUnion;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdaTwitchAnnouncementGatewayTest {

    @Test
    void formatsMessagesWithoutCrashingAndBuildsRoleMentionsCorrectly() {
        assertEquals("Hello world!", JdaTwitchAnnouncementGateway.formatMessageText("Hello world!"));
        assertEquals("Line 1\nLine 2\nLine 3", JdaTwitchAnnouncementGateway.formatMessageText("Line 1\\nLine 2\\nLine 3"));
        assertEquals("@everyone Hey live!", JdaTwitchAnnouncementGateway.buildLiveContent("111", "111", "Hey live!"));
        assertEquals("<@&5001> Hey live!", JdaTwitchAnnouncementGateway.buildLiveContent("111", "5001", "Hey live!"));
        assertEquals("Hey live!", JdaTwitchAnnouncementGateway.buildLiveContent("111", null, "Hey live!"));
        assertEquals("@everyone", JdaTwitchAnnouncementGateway.buildLiveContent("111", "111", ""));
        assertEquals("<@&5001>", JdaTwitchAnnouncementGateway.buildLiveContent("111", "5001", ""));
        assertEquals("", JdaTwitchAnnouncementGateway.buildLiveContent("111", null, ""));
    }

    @Test
    void sendLiveAnnouncementUsesEmbedOnlyWhenMessageAndRoleAreOmitted() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var jda = mock(JDA.class);
        var self = mock(SelfUser.class);
        var channel = mock(GuildMessageChannel.class);
        var createAction = mock(MessageCreateAction.class, RETURNS_SELF);
        var message = mock(Message.class);

        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "6001")).thenReturn(channel);
        when(guild.getJDA()).thenReturn(jda);
        when(jda.getSelfUser()).thenReturn(self);
        when(self.getName()).thenReturn("DiscordBot");
        when(channel.sendMessageEmbeds(any(MessageEmbed.class))).thenReturn(createAction);
        when(createAction.complete()).thenReturn(message);
        when(message.getId()).thenReturn("msg-empty");

        var gateway = new JdaTwitchAnnouncementGateway(lifecycle);
        var payload = new LivePayload(
                "alpha_tv", "AlphaTV", "https://cdn.example/avatar.png",
                "Speedrun Practice", "Elden Ring", "https://cdn.example/box.jpg",
                "https://cdn.example/thumb.jpg", "", null,
                Instant.parse("2026-12-27T12:00:00Z"));

        var result = gateway.sendLiveAnnouncement("111", "6001", payload);
        assertEquals("msg-empty", assertInstanceOf(SendResult.Sent.class, result).messageId());
        verify(channel).sendMessageEmbeds(any(MessageEmbed.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendLiveAnnouncementRestrictsAllowedMentionsAndPreservesEmbedFields() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var jda = mock(JDA.class);
        var self = mock(SelfUser.class);
        var channel = mock(GuildMessageChannel.class);
        var createAction = mock(MessageCreateAction.class, RETURNS_SELF);
        var message = mock(Message.class);

        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "6001")).thenReturn(channel);
        when(guild.getJDA()).thenReturn(jda);
        when(jda.getSelfUser()).thenReturn(self);
        when(self.getName()).thenReturn("DiscordBot");
        when(channel.sendMessage(anyString())).thenReturn(createAction);
        when(createAction.complete()).thenReturn(message);
        when(message.getId()).thenReturn("msg-100");

        var gateway = new JdaTwitchAnnouncementGateway(lifecycle);
        var payload = new LivePayload(
                "alpha_tv", "AlphaTV", "https://cdn.example/avatar.png",
                "Speedrun Practice", "Elden Ring", "https://cdn.example/box.jpg",
                "https://cdn.example/thumb.jpg", "We are live!\\nJoin in!", "5001",
                Instant.parse("2026-12-27T12:00:00Z"));

        var result = gateway.sendLiveAnnouncement("111", "6001", payload);
        var sent = assertInstanceOf(SendResult.Sent.class, result);
        assertEquals("msg-100", sent.messageId());

        verify(channel).sendMessage("<@&5001> We are live!\nJoin in!");
        ArgumentCaptor<Collection<Message.MentionType>> mentionTypes = ArgumentCaptor.forClass(Collection.class);
        verify(createAction).setAllowedMentions(mentionTypes.capture());
        assertEquals(EnumSet.noneOf(Message.MentionType.class), mentionTypes.getValue());
        verify(createAction).mentionRoles("5001");

        ArgumentCaptor<MessageEmbed> embedCaptor = ArgumentCaptor.forClass(MessageEmbed.class);
        verify(createAction).addEmbeds(embedCaptor.capture());
        var embed = embedCaptor.getValue();
        assertEquals("Speedrun Practice", embed.getTitle());
        assertEquals("AlphaTV", embed.getAuthor().getName());
        assertEquals("https://twitch.tv/alpha_tv", embed.getAuthor().getUrl());
        assertEquals("Game", embed.getFields().getFirst().getName());
        assertEquals("Elden Ring", embed.getFields().getFirst().getValue());
        assertTrue(embed.getImage().getUrl().startsWith("https://cdn.example/thumb.jpg?t="));
        assertEquals("DiscordBot", embed.getFooter().getText());
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateOfflineVodEditsEmbedWithWatchVodAndLastOnlineFooter() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var channel = mock(GuildMessageChannel.class);
        var editAction = mock(MessageEditAction.class, RETURNS_SELF);

        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "6001")).thenReturn(channel);
        when(channel.editMessageById("msg-100", "AlphaTV was live")).thenReturn(editAction);

        var gateway = new JdaTwitchAnnouncementGateway(lifecycle);
        var payload = new OfflineVodPayload(
                "alpha_tv", "AlphaTV", "https://cdn.example/avatar.png",
                "Speedrun VOD", "https://www.twitch.tv/videos/999",
                "Elden Ring", "2h15m", "https://cdn.example/box.jpg",
                "https://cdn.example/vod.jpg", Instant.parse("2026-12-27T14:00:00Z"));

        var result = gateway.updateOfflineVod("111", "6001", "msg-100", payload);
        assertInstanceOf(TwitchAnnouncementDiscordGateway.EditResult.Edited.class, result);

        ArgumentCaptor<MessageEmbed> embedCaptor = ArgumentCaptor.forClass(MessageEmbed.class);
        verify(editAction).setEmbeds(embedCaptor.capture());
        var embed = embedCaptor.getValue();
        assertEquals("Speedrun VOD", embed.getTitle());
        assertEquals("Last online", embed.getFooter().getText());
        assertEquals(2, embed.getFields().size());
        assertEquals("Game", embed.getFields().get(0).getName());
        assertEquals("Duration", embed.getFields().get(1).getName());
        assertEquals("2h15m", embed.getFields().get(1).getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void findRecentLiveAnnouncementPaginatesAcrossBusyChannelAndStopsInconclusiveAtCap() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var jda = mock(JDA.class);
        var self = mock(SelfUser.class);
        var channel = mock(GuildMessageChannel.class);
        var history = mock(MessageHistory.class);
        var retrieveAction = mock(RestAction.class);

        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "6001")).thenReturn(channel);
        when(guild.getJDA()).thenReturn(jda);
        when(jda.getSelfUser()).thenReturn(self);
        when(self.getId()).thenReturn("bot-1");
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(50)).thenReturn(retrieveAction);

        Instant since = Instant.parse("2026-12-27T12:00:00Z");
        Message chatter = mockMessage("other-msg", "other-user", since.plusSeconds(10), null, null);
        Message nonActionRowBotMsg = mock(Message.class);
        var botAuthor = mock(User.class);
        var nonActionRow = mock(MessageTopLevelComponentUnion.class);
        when(nonActionRowBotMsg.getId()).thenReturn("v2-msg");
        when(nonActionRowBotMsg.getAuthor()).thenReturn(botAuthor);
        when(botAuthor.getId()).thenReturn("bot-1");
        when(nonActionRowBotMsg.getTimeCreated()).thenReturn(OffsetDateTime.ofInstant(since.plusSeconds(5), ZoneOffset.UTC));
        when(nonActionRow.getType()).thenReturn(Component.Type.CONTAINER);
        when(nonActionRow.asActionRow()).thenThrow(new IllegalStateException("Not an ActionRow"));
        when(nonActionRowBotMsg.getComponents()).thenReturn(List.of(nonActionRow));
        when(nonActionRowBotMsg.getEmbeds()).thenReturn(List.of());

        Message match = mockMessage("matched-msg", "bot-1", since.plusSeconds(2),
                "https://twitch.tv/alpha_tv", "Boss Rush");
        List<Message> fullChatterPage = Collections.nCopies(50, chatter);
        List<Message> secondPage = List.of(chatter, nonActionRowBotMsg, match);

        when(retrieveAction.complete()).thenReturn(fullChatterPage, secondPage);

        var gateway = new JdaTwitchAnnouncementGateway(lifecycle);
        var found = gateway.findRecentLiveAnnouncement("111", "6001", since, "https://twitch.tv/alpha_tv", "Boss Rush");
        assertEquals("matched-msg", assertInstanceOf(ReconcileResult.Found.class, found).messageId());

        // When 5 full pages are still newer than cutoff with no match, return Inconclusive instead of NotFound.
        when(retrieveAction.complete()).thenReturn(fullChatterPage);
        var inconclusive = gateway.findRecentLiveAnnouncement("111", "6001", since, "https://twitch.tv/alpha_tv", "Boss Rush");
        assertInstanceOf(ReconcileResult.Inconclusive.class, inconclusive);
    }

    private static Message mockMessage(String id, String authorId, Instant createdAt,
                                       String watchUrl, String embedTitle) {
        var message = mock(Message.class);
        var author = mock(User.class);
        when(message.getId()).thenReturn(id);
        when(message.getAuthor()).thenReturn(author);
        when(author.getId()).thenReturn(authorId);
        when(message.getTimeCreated()).thenReturn(OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        if (watchUrl != null) {
            var component = mock(MessageTopLevelComponentUnion.class);
            when(component.getType()).thenReturn(Component.Type.ACTION_ROW);
            when(component.asActionRow()).thenReturn(ActionRow.of(Button.link(watchUrl, "Watch Stream")));
            when(message.getComponents()).thenReturn(List.of(component));
        } else {
            when(message.getComponents()).thenReturn(List.of());
        }
        if (embedTitle != null) {
            var embed = mock(MessageEmbed.class);
            when(embed.getTitle()).thenReturn(embedTitle);
            when(message.getEmbeds()).thenReturn(List.of(embed));
        } else {
            when(message.getEmbeds()).thenReturn(List.of());
        }
        return message;
    }
}
