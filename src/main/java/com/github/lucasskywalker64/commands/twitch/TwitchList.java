package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.FollowedChannelView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.ListQuery;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchList implements SubcommandModule {

    // 25 fields * (~48 char name + 180 char value) + title stays strictly under Discord's 6000-char embed limit.
    private static final int MAX_FIELD_VALUE = 180;
    private static final int MAX_PREVIEW_LENGTH = 80;

    private final TwitchNotificationHandler handler;
    private final Executor executor;

    public TwitchList(TwitchNotificationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, null,
                new SubcommandData("list", "List followed Twitch channels for this guild"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaTwitchNotificationGuildDirectory(guild, event.getMember());
        var query = new ListQuery(actor, context.guildId());

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> handler.list(query, directory), executor)
                .thenCompose(outcome -> switch (outcome) {
                    case GuildOperationOutcome.Success(var view) -> {
                        if (view.follows().isEmpty()) {
                            yield hook.editOriginal("No Twitch channels are currently followed in this guild.").submit();
                        }
                        yield hook.editOriginalEmbeds(buildEmbed(view)).submit();
                    }
                    case GuildOperationOutcome.ValidationFailed(_, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Forbidden(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Conflict(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Unauthenticated _ ->
                            hook.editOriginal("Only the guild owner or a Discord administrator can manage Twitch notifications.").submit();
                    case GuildOperationOutcome.Unavailable(_, _, var msg) -> hook.editOriginal(msg).submit();
                }));
    }

    static MessageEmbed buildEmbed(SettingsView view) {
        var embed = new EmbedBuilder().setTitle("Followed Twitch channels (" + view.follows().size() + ")");
        for (FollowedChannelView follow : view.follows()) {
            String channelDisplay = follow.channelMissing()
                    ? "Unavailable channel (" + follow.channelId() + ")"
                    : "<#" + follow.channelId() + ">";
            String roleDisplay = follow.roleId() == null
                    ? "None"
                    : follow.roleMissing()
                    ? "Unavailable role (" + follow.roleId() + ")"
                    : TwitchAdd.formatRoleMention(view.guildId(), follow.roleId());
            String statusDisplay = switch (follow.syncStatus()) {
                case SubscriptionSyncStatus.ACTIVE -> "Active";
                case SubscriptionSyncStatus.PENDING -> "Pending";
                case SubscriptionSyncStatus.FAILED -> "Failed";
                case SubscriptionSyncStatus.DISABLED -> "Twitch disabled";
            };
            String value = "Channel: %s\nRole: %s\nStatus: %s\nMessage: %s"
                    .formatted(channelDisplay, roleDisplay, statusDisplay, previewMessage(follow.message()));
            if (value.length() > MAX_FIELD_VALUE) {
                value = value.substring(0, MAX_FIELD_VALUE - 3) + "...";
            }
            embed.addField(follow.login() + " (" + follow.twitchUserId() + ")", value, false);
        }
        return embed.build();
    }

    private static String previewMessage(String message) {
        String singleLine = message.replace("\n", "\\n");
        return singleLine.length() <= MAX_PREVIEW_LENGTH
                ? singleLine : singleLine.substring(0, MAX_PREVIEW_LENGTH - 3) + "...";
    }
}
