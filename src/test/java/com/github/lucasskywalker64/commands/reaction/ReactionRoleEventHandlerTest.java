package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.guild.reaction.ReactionRoleMapping;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.entities.emoji.CustomEmoji;
import net.dv8tion.jda.api.entities.emoji.EmojiUnion;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReactionRoleEventHandlerTest {

    private static final String GUILD_ID = "111";
    private static final String CHANNEL_ID = "222";
    private static final String MESSAGE_ID = "333";
    private static final String ROLE_ID = "444";
    private static final String USER_ID = "555";

    @Mock
    private ReactionRoleRepository repository;

    private AtomicBoolean ranOnExecutor;
    private ReactionRoleEventHandler handler;

    @BeforeEach
    void setUp() {
        ranOnExecutor = new AtomicBoolean(false);
        handler = new ReactionRoleEventHandler(repository, task -> {
            ranOnExecutor.set(true);
            task.run();
        });
    }

    @Test
    void reactionAddGrantsRoleAndSendsConfirmationDm() {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "Gamer", CHANNEL_ID, MESSAGE_ID, "👍", Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "👍", null))
                .thenReturn(Optional.of(mapping));

        var guild = mock(Guild.class);
        var role = role(ROLE_ID, "Gamer");
        var self = mock(SelfMember.class);
        var user = user(USER_ID, false);
        AuditableRestAction<Void> addRole = mock();
        when(addRole.submit()).thenReturn(CompletableFuture.completedFuture(null));

        CacheRestAction<PrivateChannel> openDm = mock();
        var dmChannel = mock(PrivateChannel.class);
        var sendDm = mock(MessageCreateAction.class);
        when(user.openPrivateChannel()).thenReturn(openDm);
        when(openDm.submit()).thenReturn(CompletableFuture.completedFuture(dmChannel));
        when(dmChannel.sendMessage("The role Gamer has been successfully added to you!")).thenReturn(sendDm);
        when(sendDm.submit()).thenReturn(CompletableFuture.completedFuture(mock(Message.class)));

        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getRoleById(ROLE_ID)).thenReturn(role);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.canInteract(role)).thenReturn(true);
        when(guild.addRoleToMember(user, role)).thenReturn(addRole);

        var event = addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍"));
        handler.handleReactionAdd(event);

        assertTrue(ranOnExecutor.get());
        verify(guild).addRoleToMember(user, role);
        verify(dmChannel).sendMessage("The role Gamer has been successfully added to you!");
    }

    @Test
    void reactionRemoveRemovesRoleAndKeepsChangeWhenDmIsBlocked() {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "Gamer", CHANNEL_ID, MESSAGE_ID, "<:wave:888888888888888888>",
                Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "<:wave_renamed:888888888888888888>",
                "888888888888888888"))
                .thenReturn(Optional.of(mapping));

        var guild = mock(Guild.class);
        var role = role(ROLE_ID, "Gamer");
        var self = mock(SelfMember.class);
        var user = user(USER_ID, false);
        AuditableRestAction<Void> removeRole = mock();
        when(removeRole.submit()).thenReturn(CompletableFuture.completedFuture(null));

        CacheRestAction<PrivateChannel> openDm = mock();
        when(user.openPrivateChannel()).thenReturn(openDm);
        when(openDm.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Cannot send DMs")));

        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getRoleById(ROLE_ID)).thenReturn(role);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.canInteract(role)).thenReturn(true);
        when(guild.removeRoleFromMember(user, role)).thenReturn(removeRole);

        var customEmoji = mock(EmojiUnion.class, org.mockito.Mockito.withSettings().extraInterfaces(CustomEmoji.class));
        when(customEmoji.getFormatted()).thenReturn("<:wave_renamed:888888888888888888>");
        when(((CustomEmoji) customEmoji).getId()).thenReturn("888888888888888888");

        var event = removeEvent(guild, CHANNEL_ID, MESSAGE_ID, user, customEmoji);
        handler.handleReactionRemove(event);

        verify(guild).removeRoleFromMember(user, role);
        verify(user).openPrivateChannel();
    }

    @Test
    void ignoresBotUsersWithoutQueryingRepositoryOrChangingRoles() {
        var guild = mock(Guild.class);
        var botUser = user("999", true);
        var event = mock(MessageReactionAddEvent.class);
        when(event.isFromGuild()).thenReturn(true);
        when(event.getUser()).thenReturn(botUser);

        handler.handleReactionAdd(event);

        verify(repository, never()).findActiveMatch(any(), any(), any(), any(), any());
        verify(guild, never()).addRoleToMember(any(), any());
    }

    @Test
    void ignoresRetrievedBotUserWhenUserWasUncached() {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "Gamer", CHANNEL_ID, MESSAGE_ID, "👍", Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "👍", null))
                .thenReturn(Optional.of(mapping));

        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_ID);
        var botUser = user("999", true);
        RestAction<User> retrieveUser = mock();
        when(retrieveUser.complete()).thenReturn(botUser);

        var event = addEvent(guild, CHANNEL_ID, MESSAGE_ID, null, unicodeEmoji("👍"));
        when(event.getUserId()).thenReturn("999");
        when(event.retrieveUser()).thenReturn(retrieveUser);

        handler.handleReactionAdd(event);

        verify(guild, never()).addRoleToMember(any(), any());
    }

    @Test
    void handlesMissingRoleAndMissingMemberRecoverably() {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "DeletedRole", CHANNEL_ID, MESSAGE_ID, "👍",
                Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "👍", null))
                .thenReturn(Optional.of(mapping));

        // Missing role: no mutation, no exception.
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getRoleById(ROLE_ID)).thenReturn(null);
        var user = user(USER_ID, false);
        handler.handleReactionAdd(addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
        verify(guild, never()).addRoleToMember(any(), any());
        verify(user, never()).openPrivateChannel();

        // Role mutation fails (e.g. missing member): no DM, no exception.
        var liveRole = role(ROLE_ID, "LiveRole");
        var self = mock(SelfMember.class);
        AuditableRestAction<Void> failingAdd = mock();
        when(failingAdd.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Unknown Member")));
        when(guild.getRoleById(ROLE_ID)).thenReturn(liveRole);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.canInteract(liveRole)).thenReturn(true);
        when(guild.addRoleToMember(user, liveRole)).thenReturn(failingAdd);

        handler.handleReactionAdd(addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
        verify(user, never()).openPrivateChannel();
    }

    private static MessageReactionAddEvent addEvent(Guild guild, String channelId, String messageId,
                                                    User user, EmojiUnion emoji) {
        var event = mock(MessageReactionAddEvent.class);
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(event.isFromGuild()).thenReturn(true);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getMessageId()).thenReturn(messageId);
        when(event.getUser()).thenReturn(user);
        if (user != null) {
            String userId = user.getId();
            when(event.getUserId()).thenReturn(userId);
        }
        when(event.getEmoji()).thenReturn(emoji);
        return event;
    }

    private static MessageReactionRemoveEvent removeEvent(Guild guild, String channelId, String messageId,
                                                          User user, EmojiUnion emoji) {
        var event = mock(MessageReactionRemoveEvent.class);
        var channel = mock(MessageChannelUnion.class);
        when(channel.getId()).thenReturn(channelId);
        when(event.isFromGuild()).thenReturn(true);
        when(event.getGuild()).thenReturn(guild);
        when(event.getChannel()).thenReturn(channel);
        when(event.getMessageId()).thenReturn(messageId);
        when(event.getUser()).thenReturn(user);
        String userId = user.getId();
        when(event.getUserId()).thenReturn(userId);
        when(event.getEmoji()).thenReturn(emoji);
        return event;
    }

    private static EmojiUnion unicodeEmoji(String value) {
        var emoji = mock(EmojiUnion.class);
        when(emoji.getFormatted()).thenReturn(value);
        return emoji;
    }

    private static Role role(String id, String name) {
        var role = mock(Role.class);
        when(role.getId()).thenReturn(id);
        when(role.getName()).thenReturn(name);
        when(role.isPublicRole()).thenReturn(false);
        when(role.isManaged()).thenReturn(false);
        return role;
    }

    private static User user(String id, boolean bot) {
        var user = mock(User.class);
        if (!bot) {
            when(user.getId()).thenReturn(id);
        }
        when(user.isBot()).thenReturn(bot);
        return user;
    }
}
