package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.guild.reaction.ReactionRoleMapping;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.emoji.CustomEmoji;
import net.dv8tion.jda.api.events.message.react.GenericMessageReactionEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;

public class ReactionRoleEventHandler {

    private static final Logger log = LoggerFactory.getLogger(ReactionRoleEventHandler.class);

    private final ReactionRoleRepository repository;
    private final Executor executor;

    public ReactionRoleEventHandler(ReactionRoleRepository repository, Executor executor) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    public void handleReactionAdd(MessageReactionAddEvent event) {
        dispatch(event, true);
    }

    public void handleReactionRemove(MessageReactionRemoveEvent event) {
        dispatch(event, false);
    }

    private void dispatch(GenericMessageReactionEvent event, boolean adding) {
        if (!event.isFromGuild()) {
            return;
        }
        User cachedUser = event.getUser();
        if (cachedUser != null && cachedUser.isBot()) {
            return;
        }
        Guild guild = event.getGuild();
        String guildId = guild.getId();
        String channelId = event.getChannel().getId();
        String messageId = event.getMessageId();
        String userId = event.getUserId();
        var emoji = event.getEmoji();
        String formattedEmoji = emoji.getFormatted();
        String customEmojiId = emoji instanceof CustomEmoji custom ? custom.getId() : null;

        executor.execute(() -> processReaction(
                event, guild, guildId, channelId, messageId, userId, cachedUser,
                formattedEmoji, customEmojiId, adding));
    }

    private void processReaction(GenericMessageReactionEvent event, Guild guild,
                                 String guildId, String channelId, String messageId,
                                 String userId, @Nullable User cachedUser,
                                 String formattedEmoji, @Nullable String customEmojiId,
                                 boolean adding) {
        try {
            Optional<ReactionRoleMapping> match = repository.findActiveMatch(
                    guildId, channelId, messageId, formattedEmoji, customEmojiId);
            if (match.isEmpty()) {
                return;
            }
            ReactionRoleMapping mapping = match.get();

            User user = cachedUser != null ? cachedUser : retrieveUserSafely(event, guildId, userId);
            if (user == null || user.isBot()) {
                return;
            }

            Role role = guild.getRoleById(mapping.roleId());
            if (role == null) {
                log.warn("reaction_role_missing_role guildId={} channelId={} messageId={} roleId={} userId={}",
                        guildId, channelId, messageId, mapping.roleId(), userId);
                return;
            }
            if (role.isPublicRole() || role.isManaged()) {
                log.warn("reaction_role_unassignable_role guildId={} roleId={} userId={}",
                        guildId, role.getId(), userId);
                return;
            }
            Member self = guild.getSelfMember();
            if (self != null && !self.canInteract(role)) {
                log.warn("reaction_role_hierarchy_blocked guildId={} roleId={} userId={}",
                        guildId, role.getId(), userId);
                return;
            }

            String roleName = role.getName();
            var roleAction = adding
                    ? guild.addRoleToMember(user, role)
                    : guild.removeRoleFromMember(user, role);
            roleAction.submit().whenComplete((_, roleError) -> {
                if (roleError != null) {
                    log.warn("reaction_role_mutation_failed action={} guildId={} channelId={} messageId={} roleId={} userId={} reason={}",
                            adding ? "add" : "remove", guildId, channelId, messageId,
                            role.getId(), userId, roleError.getMessage());
                    return;
                }
                log.info("reaction_role_mutation_succeeded action={} guildId={} roleId={} userId={}",
                        adding ? "add" : "remove", guildId, role.getId(), userId);
                sendConfirmationDm(user, guildId, role.getId(), roleName, adding);
            });
        } catch (RuntimeException failure) {
            log.warn("reaction_role_event_failed action={} guildId={} channelId={} messageId={} userId={}",
                    adding ? "add" : "remove", guildId, channelId, messageId, userId, failure);
        }
    }

    private static @Nullable User retrieveUserSafely(GenericMessageReactionEvent event, String guildId, String userId) {
        try {
            var action = event.retrieveUser();
            return action == null ? null : action.complete();
        } catch (RuntimeException failure) {
            log.warn("reaction_role_missing_user guildId={} userId={} reason={}",
                    guildId, userId, failure.getMessage());
            return null;
        }
    }

    private static void sendConfirmationDm(User user, String guildId, String roleId, String roleName, boolean adding) {
        String text = adding
                ? "The role " + roleName + " has been successfully added to you!"
                : "The role " + roleName + " has been successfully removed from you!";
        try {
            user.openPrivateChannel().submit()
                    .thenCompose(channel -> channel.sendMessage(text).submit())
                    .whenComplete((_, dmError) -> {
                        if (dmError != null) {
                            log.info("reaction_role_dm_failed guildId={} roleId={} userId={} reason={}",
                                    guildId, roleId, user.getId(), dmError.getMessage());
                        } else {
                            log.debug("reaction_role_dm_sent guildId={} roleId={} userId={}",
                                    guildId, roleId, user.getId());
                        }
                    });
        } catch (RuntimeException dmError) {
            log.info("reaction_role_dm_failed guildId={} roleId={} userId={} reason={}",
                    guildId, roleId, user.getId(), dmError.getMessage());
        }
    }
}
