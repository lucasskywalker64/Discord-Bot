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
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.jspecify.annotations.Nullable;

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
                new SubcommandData("add", "Configure FIRST or Check-in tracking for a Twitch Channel Points reward")
                        .addOptions(TwitchCheckInInteractionHandler.modeOption(),
                                TwitchCheckInInteractionHandler.vipOption()));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaCheckInGuildDirectory(guild, event.getMember());
        var query = new ListQuery(actor, context.guildId());
        TrackingMode mode = TwitchCheckInInteractionHandler.selectedMode(event);
        Boolean vipEnabled = TwitchCheckInInteractionHandler.selectedVipEnabled(event);
        if (mode == TrackingMode.FIRST && Boolean.TRUE.equals(vipEnabled)) {
            return event.reply("FIRST tracking does not accept VIP settings.").setEphemeral(true).submit();
        }

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> handler.list(query, directory), executor)
                .thenCompose(outcome -> outcome instanceof GuildOperationOutcome.Success(var view)
                        ? replyWithPicker(hook, context, view, mode, vipEnabled)
                        : hook.editOriginal(TwitchCheckInInteractionHandler.renderOutcomeFailure(outcome)).submit()));
    }

    private CompletionStage<Message> replyWithPicker(net.dv8tion.jda.api.interactions.InteractionHook hook,
                                               CommandContext context,
                                               SettingsView view, TrackingMode mode, @Nullable Boolean vipEnabled) {
        if (view.streamerState() == StreamerState.NONE || view.streamer() == null) {
            return hook.editOriginal(
                    "Connect an active primary Twitch streamer in the public dashboard before adding reward tracking.")
                    .submit();
        }
        if (view.streamerState() == StreamerState.TRANSITIONING) {
            return hook.editOriginal(
                    "Wait for the primary Twitch streamer transition to finish before adding reward tracking.")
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
                        null, true, null, null, null))
                .toList();
        if (choices.isEmpty()) {
            String message = view.availableRewards().isEmpty()
                    ? "No Twitch Channel Points custom rewards were found for **" + view.streamer().login() + "**."
                    : "All Twitch Channel Points custom rewards for **" + view.streamer().login() + "** are already configured.";
            return hook.editOriginal(message).submit();
        }
        var rows = interactions.createSelectPrompt(
                Action.ADD, mode, vipEnabled, context.guildId(), context.actorId(), view.enrollment(),
                view.streamer().bindingId(), choices, "Choose a Channel Points reward");
        if (rows.isEmpty()) {
            return hook.editOriginal("Too many reward tracking prompts are active right now. Try again shortly.").submit();
        }
        return hook.editOriginal("Select a Twitch Channel Points reward for **" + view.streamer().login() + "**:")
                .setComponents(rows)
                .submit();
    }
}
