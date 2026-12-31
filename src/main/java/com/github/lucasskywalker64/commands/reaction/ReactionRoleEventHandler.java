package com.github.lucasskywalker64.commands.reaction;

import com.github.lucasskywalker64.guild.reaction.ReactionRoleMapping;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import net.dv8tion.jda.api.Permission;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

public class ReactionRoleEventHandler {

    private static final Logger log = LoggerFactory.getLogger(ReactionRoleEventHandler.class);

    private final ReactionRoleRepository repository;
    private final Executor executor;
    private final ConcurrentHashMap<ReactionKey, CompletableFuture<Void>> inFlight = new ConcurrentHashMap<>();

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
        var emoji = event.getEmoji();
        var context = new ReactionEventContext(
                event,
                guild,
                guild.getId(),
                event.getChannel().getId(),
                event.getMessageId(),
                event.getUserId(),
                cachedUser,
                emoji.getFormatted(),
                emoji instanceof CustomEmoji custom ? custom.getId() : null,
                adding);

        // Preserve gateway arrival order per (guild, channel, message, user) so rapid add/remove
        // toggles never complete out of order while still running completely off the gateway thread.
        var key = new ReactionKey(context.guildId(), context.channelId(), context.messageId(), context.userId());
        CompletableFuture<Void> next = new CompletableFuture<>();
        CompletableFuture<Void> previous = inFlight.put(key, next);

        Runnable work = () -> {
            try {
                processReaction(context);
            } finally {
                next.complete(null);
                inFlight.computeIfPresent(key, (_, current) -> current == next ? null : current);
            }
        };

        if (previous == null) {
            schedule(key, next, work);
        } else {
            previous.whenComplete((_, _) -> schedule(key, next, work));
        }
    }

    private void schedule(ReactionKey key, CompletableFuture<Void> next, Runnable work) {
        try {
            executor.execute(work);
        } catch (RuntimeException failure) {
            log.warn("reaction_role_dispatch_rejected guildId={} channelId={} messageId={} userId={}",
                    key.guildId(), key.channelId(), key.messageId(), key.userId(), failure);
            next.complete(null);
            inFlight.computeIfPresent(key, (_, current) -> current == next ? null : current);
        }
    }

    private void processReaction(ReactionEventContext ctx) {
        try {
            Optional<ReactionRoleMapping> match = repository.findActiveMatch(
                    ctx.guildId(), ctx.channelId(), ctx.messageId(), ctx.formattedEmoji(), ctx.customEmojiId());
            if (match.isEmpty()) {
                return;
            }
            ReactionRoleMapping mapping = match.get();

            User user = ctx.cachedUser() != null
                    ? ctx.cachedUser()
                    : retrieveUserSafely(ctx.event(), ctx.guildId(), ctx.userId());
            if (user == null || user.isBot()) {
                return;
            }

            Role role = ctx.guild().getRoleById(mapping.roleId());
            if (role == null) {
                log.warn("reaction_role_missing_role guildId={} channelId={} messageId={} roleId={} userId={}",
                        ctx.guildId(), ctx.channelId(), ctx.messageId(), mapping.roleId(), ctx.userId());
                return;
            }
            if (role.isPublicRole() || role.isManaged()) {
                log.warn("reaction_role_unassignable_role guildId={} roleId={} userId={}",
                        ctx.guildId(), role.getId(), ctx.userId());
                return;
            }
            Member self = ctx.guild().getSelfMember();
            if (self != null && !self.hasPermission(Permission.MANAGE_ROLES)) {
                log.warn("reaction_role_missing_manage_roles guildId={} roleId={} userId={}",
                        ctx.guildId(), role.getId(), ctx.userId());
                return;
            }
            if (self != null && !self.canInteract(role)) {
                log.warn("reaction_role_hierarchy_blocked guildId={} roleId={} userId={}",
                        ctx.guildId(), role.getId(), ctx.userId());
                return;
            }

            String roleName = role.getName();
            var roleAction = ctx.adding()
                    ? ctx.guild().addRoleToMember(user, role)
                    : ctx.guild().removeRoleFromMember(user, role);
            try {
                roleAction.submit().join();
            } catch (CompletionException failure) {
                Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                log.warn("reaction_role_mutation_failed action={} guildId={} channelId={} messageId={} roleId={} userId={} reason={}",
                        ctx.adding() ? "add" : "remove", ctx.guildId(), ctx.channelId(), ctx.messageId(),
                        role.getId(), ctx.userId(), cause.getMessage());
                return;
            }
            log.info("reaction_role_mutation_succeeded action={} guildId={} roleId={} userId={}",
                    ctx.adding() ? "add" : "remove", ctx.guildId(), role.getId(), ctx.userId());
            sendConfirmationDm(user, ctx.guildId(), role.getId(), roleName, ctx.adding());
        } catch (RuntimeException failure) {
            log.warn("reaction_role_event_failed action={} guildId={} channelId={} messageId={} userId={}",
                    ctx.adding() ? "add" : "remove", ctx.guildId(), ctx.channelId(), ctx.messageId(),
                    ctx.userId(), failure);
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

    private record ReactionKey(String guildId, String channelId, String messageId, String userId) {}

    private record ReactionEventContext(
            GenericMessageReactionEvent event,
            Guild guild,
            String guildId,
            String channelId,
            String messageId,
            String userId,
            @Nullable User cachedUser,
            String formattedEmoji,
            @Nullable String customEmojiId,
            boolean adding
    ) {}
}
