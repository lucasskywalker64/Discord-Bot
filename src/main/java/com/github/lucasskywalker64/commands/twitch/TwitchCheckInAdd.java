package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.Action;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.RewardChoice;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.CatalogStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ListQuery;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerState;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchCheckInAdd implements SubcommandModule {

    private final CheckInRewardHandler handler;
    private final TwitchCheckInInteractionHandler interactions;
    private final Executor executor;

    public TwitchCheckInAdd(CheckInRewardHandler handler,
                            TwitchCheckInInteractionHandler interactions,
                            Executor executor) {
        this.handler = handler;
        this.interactions = interactions;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, TwitchCheckInList.GROUP,
                new SubcommandData("add", "Configure a Twitch Channel Points reward for check-in counting"));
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
                    case GuildOperationOutcome.Success(var view) -> replyWithPicker(hook, context, view);
                    case GuildOperationOutcome.ValidationFailed(_, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Forbidden(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Conflict(_, _, var msg) -> hook.editOriginal(msg).submit();
                    case GuildOperationOutcome.Unauthenticated _ ->
                            hook.editOriginal("Only the guild owner or a Discord administrator can manage Twitch check-in rewards.")
                                    .submit();
                    case GuildOperationOutcome.Unavailable(_, _, var msg) -> hook.editOriginal(msg).submit();
                }));
    }

    private CompletionStage<Message> replyWithPicker(net.dv8tion.jda.api.interactions.InteractionHook hook,
                                               CommandContext context,
                                               SettingsView view) {
        if (view.streamerState() == StreamerState.NONE || view.streamer() == null) {
            return hook.editOriginal(
                    "Connect an active primary Twitch streamer in the public dashboard before adding check-in rewards.")
                    .submit();
        }
        if (view.streamerState() == StreamerState.TRANSITIONING) {
            return hook.editOriginal(
                    "Wait for the primary Twitch streamer transition to finish before adding check-in rewards.")
                    .submit();
        }
        if (view.catalogStatus() != CatalogStatus.AVAILABLE) {
            String message = view.catalogMessage() != null
                    ? view.catalogMessage()
                    : "Unable to load Channel Points custom rewards from Twitch.";
            return hook.editOriginal(message).submit();
        }
        List<RewardChoice> choices = view.availableRewards().stream()
                .filter(r -> !r.configured())
                .map(r -> new RewardChoice(
                        r.rewardId(),
                        r.title(),
                        r.cost() + " channel points" + (r.paused() ? " (paused)" : !r.enabled() ? " (disabled)" : ""),
                        null, null, null))
                .toList();
        if (choices.isEmpty()) {
            String message = view.availableRewards().isEmpty()
                    ? "No Twitch Channel Points custom rewards were found for **" + view.streamer().login() + "**."
                    : "All Twitch Channel Points custom rewards for **" + view.streamer().login() + "** are already configured.";
            return hook.editOriginal(message).submit();
        }
        var row = interactions.createSelectPrompt(
                Action.ADD, context.guildId(), context.actorId(), view.enrollment(),
                view.streamer().bindingId(), choices, "Choose a Channel Points reward");
        if (row == null) {
            return hook.editOriginal("Too many check-in prompts are active right now. Try again shortly.").submit();
        }
        return hook.editOriginal("Select a Twitch Channel Points reward for **" + view.streamer().login() + "**:")
                .setComponents(row)
                .submit();
    }
}
