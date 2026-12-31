package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.guild.reaction.ReactionRoleMapping;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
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
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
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
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
        when(self.canInteract(liveRole)).thenReturn(true);
        when(guild.addRoleToMember(user, liveRole)).thenReturn(failingAdd);

        handler.handleReactionAdd(addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
        verify(user, never()).openPrivateChannel();
    }

    @Test
    void serializesRapidAddAndRemoveForSameUserAndMessageSoRemoveCompletesLast() throws Exception {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "Gamer", CHANNEL_ID, MESSAGE_ID, "👍", Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "👍", null))
                .thenReturn(Optional.of(mapping));

        var guild = mock(Guild.class);
        var role = role(ROLE_ID, "Gamer");
        var self = mock(SelfMember.class);
        var user = user(USER_ID, false);
        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getRoleById(ROLE_ID)).thenReturn(role);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
        when(self.canInteract(role)).thenReturn(true);

        var order = Collections.synchronizedList(new ArrayList<String>());
        var addStarted = new CompletableFuture<Void>();
        var releaseAdd = new CompletableFuture<Void>();
        var removeDone = new CompletableFuture<Void>();

        AuditableRestAction<Void> addRole = mock();
        when(addRole.submit()).thenAnswer(_ -> {
            order.add("add_start");
            addStarted.complete(null);
            return releaseAdd.thenRun(() -> order.add("add_end"));
        });
        AuditableRestAction<Void> removeRole = mock();
        when(removeRole.submit()).thenAnswer(_ -> {
            order.add("remove_start");
            return CompletableFuture.completedFuture((Void) null).thenRun(() -> {
                order.add("remove_end");
                removeDone.complete(null);
            });
        });
        when(guild.addRoleToMember(user, role)).thenReturn(addRole);
        when(guild.removeRoleFromMember(user, role)).thenReturn(removeRole);

        CacheRestAction<PrivateChannel> openDm = mock();
        when(user.openPrivateChannel()).thenReturn(openDm);
        when(openDm.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("DM disabled")));

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var asyncHandler = new ReactionRoleEventHandler(repository, pool);
            asyncHandler.handleReactionAdd(addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
            addStarted.get(5, TimeUnit.SECONDS);

            asyncHandler.handleReactionRemove(removeEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
            // Release the delayed add; remove must only start after add completes.
            releaseAdd.complete(null);
            removeDone.get(5, TimeUnit.SECONDS);
        }

        assertEquals(List.of("add_start", "add_end", "remove_start", "remove_end"), order);
    }

    @Test
    void displayEmbedsStayWithinDiscordTotalCharacterLimitForLargeMappingLists() {
        List<ReactionRoleOperations.MappingView> many = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            many.add(new ReactionRoleOperations.MappingView(
                    "800000000000000" + String.format("%03d", i),
                    "VeryLongRoleNameNumber_" + i,
                    "900000000000000001",
                    "roles-channel",
                    "700000000000000" + String.format("%03d", i),
                    "👍",
                    false,
                    false,
                    false));
        }
        var view = new ReactionRoleOperations.SettingsView(
                GUILD_ID, UUID.randomUUID(), many, List.of(), List.of(), List.of());

        List<MessageEmbed> embeds = ReactionRoleDisplay.buildEmbeds(view);
        assertTrue(embeds.size() >= 1 && embeds.size() <= 10);
        int totalChars = embeds.stream().mapToInt(MessageEmbed::getLength).sum();
        assertTrue(totalChars <= MessageEmbed.EMBED_MAX_LENGTH_BOT,
                "Expected combined embed length <= 6000, got " + totalChars);
        var lastFooter = embeds.getLast().getFooter();
        assertTrue(lastFooter != null && lastFooter.getText() != null
                && lastFooter.getText().contains("Open the dashboard to view all mappings."));
    }

    @Test
    void recoversWhenExecutorRejectsDispatchSoSubsequentEventsDoNotStall() {
        var mapping = new ReactionRoleMapping(
                GUILD_ID, ROLE_ID, "Gamer", CHANNEL_ID, MESSAGE_ID, "👍", Instant.parse("2026-12-30T00:00:00Z"));
        when(repository.findActiveMatch(GUILD_ID, CHANNEL_ID, MESSAGE_ID, "👍", null))
                .thenReturn(Optional.of(mapping));

        var guild = mock(Guild.class);
        var role = role(ROLE_ID, "Gamer");
        var self = mock(SelfMember.class);
        var user = user(USER_ID, false);
        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getRoleById(ROLE_ID)).thenReturn(role);
        when(guild.getSelfMember()).thenReturn(self);
        when(self.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
        when(self.canInteract(role)).thenReturn(true);

        AuditableRestAction<Void> removeRole = mock();
        when(removeRole.submit()).thenReturn(CompletableFuture.completedFuture(null));
        when(guild.removeRoleFromMember(user, role)).thenReturn(removeRole);
        CacheRestAction<PrivateChannel> openDm = mock();
        when(user.openPrivateChannel()).thenReturn(openDm);
        when(openDm.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("DM disabled")));

        var attempts = new AtomicInteger();
        var resilientHandler = new ReactionRoleEventHandler(repository, task -> {
            if (attempts.incrementAndGet() == 1) {
                throw new RejectedExecutionException("executor saturated");
            }
            task.run();
        });

        resilientHandler.handleReactionAdd(addEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));
        resilientHandler.handleReactionRemove(removeEvent(guild, CHANNEL_ID, MESSAGE_ID, user, unicodeEmoji("👍")));

        verify(guild, never()).addRoleToMember(any(), any());
        verify(guild).removeRoleFromMember(user, role);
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
