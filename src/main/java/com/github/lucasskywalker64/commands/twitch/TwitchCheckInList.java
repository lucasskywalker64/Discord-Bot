package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.CatalogStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ConfiguredRewardView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ListQuery;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerState;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchCheckInList implements SubcommandModule {

    static final CommandDefinition.Group GROUP = new CommandDefinition.Group(
            "checkin", "Manage Twitch Channel Points check-in rewards");

    private final CheckInRewardHandler handler;
    private final Executor executor;

    public TwitchCheckInList(CheckInRewardHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, GROUP,
                new SubcommandData("list", "List configured Twitch check-in rewards"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaCheckInGuildDirectory(guild, event.getMember());
        var query = new ListQuery(actor, context.guildId());

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> handler.list(query, directory), executor)
                .thenCompose(outcome -> switch (outcome) {
                    case GuildOperationOutcome.Success(var view) -> {
                        if (view.streamerState() == StreamerState.NONE) {
                            yield hook.editOriginal(
                                    "No primary Twitch streamer is linked to this guild's dashboard account. "
                                            + "Connect a primary streamer in the public dashboard first.")
                                    .submit();
                        }
                        if (view.streamerState() == StreamerState.TRANSITIONING) {
                            yield hook.editOriginal(
                                    "The primary Twitch streamer link is currently transitioning. "
                                            + "Wait for it to finish before managing check-in rewards.")
                                    .submit();
                        }
                        yield hook.editOriginalEmbeds(buildEmbed(view)).submit();
                    }
                    case GuildOperationOutcome.ValidationFailed(_, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Forbidden(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Conflict(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Unauthenticated _ ->
                            hook.editOriginal("Only the guild owner or a Discord administrator can manage Twitch check-in rewards.")
                                    .submit();
                    case GuildOperationOutcome.Unavailable(_, _, var msg) -> hook.editOriginal(msg).submit();
                }));
    }

    static MessageEmbed buildEmbed(SettingsView view) {
        String login = view.streamer() == null ? "unknown" : view.streamer().login();
        var embed = new EmbedBuilder()
                .setTitle("Twitch check-in rewards for " + login + " (" + view.configuredRewards().size() + ")");

        var status = new StringBuilder();
        status.append("EventSub: ").append(formatEventSub(view.eventSubStatus()));
        if (view.eventSubError() != null && !view.eventSubError().isBlank()) {
            status.append(" (").append(view.eventSubError()).append(")");
        }
        if (view.catalogStatus() != CatalogStatus.AVAILABLE && view.catalogMessage() != null) {
            status.append("\nTwitch rewards: ").append(view.catalogMessage());
        }
        if (view.chatDetail() != null) {
            status.append("\nChat: ").append(view.chatDetail());
        }
        embed.setDescription(status.toString());

        if (view.configuredRewards().isEmpty()) {
            embed.addField("Configured rewards", "None configured yet. Use `/twitch checkin add` to add one.", false);
        } else {
            for (ConfiguredRewardView reward : view.configuredRewards()) {
                StringBuilder value = new StringBuilder();
                value.append("Threshold: ").append(reward.requiredCount())
                        .append(reward.requiredCount() == 1 ? " redemption" : " redemptions")
                        .append("\nVIP duration: ").append(reward.durationDays())
                        .append(reward.durationDays() == 1 ? " day" : " days");
                if (reward.missingOnTwitch()) {
                    value.append("\nWarning: Reward was deleted on Twitch (historical counts retained).");
                } else if (!reward.twitchEnabled()) {
                    value.append("\nStatus: Disabled on Twitch");
                } else if (reward.twitchPaused()) {
                    value.append("\nStatus: Paused on Twitch");
                }
                String name = reward.title().length() <= 256 ? reward.title() : reward.title().substring(0, 253) + "...";
                embed.addField(name, value.toString(), false);
            }
        }
        return embed.build();
    }

    private static String formatEventSub(SubscriptionSyncStatus status) {
        return switch (status) {
            case ACTIVE -> "Active";
            case PENDING -> "Syncing";
            case FAILED -> "Failed";
            case DISABLED -> "Disabled";
        };
    }
}
