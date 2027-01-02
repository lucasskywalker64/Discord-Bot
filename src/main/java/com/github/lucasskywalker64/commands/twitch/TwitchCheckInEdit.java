package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.Action;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.RewardChoice;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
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

public class TwitchCheckInEdit implements SubcommandModule {

    private final CheckInRewardHandler handler;
    private final TwitchCheckInInteractionHandler interactions;
    private final Executor executor;

    public TwitchCheckInEdit(CheckInRewardHandler handler,
                             TwitchCheckInInteractionHandler interactions,
                             Executor executor) {
        this.handler = handler;
        this.interactions = interactions;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, TwitchCheckInList.GROUP,
                new SubcommandData("edit", "Change a tracked reward's mode or Check-in settings")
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
                    "Connect an active primary Twitch streamer in the public dashboard before editing reward tracking.")
                    .submit();
        }
        if (view.streamerState() == StreamerState.TRANSITIONING) {
            return hook.editOriginal(
                    "Wait for the primary Twitch streamer transition to finish before editing reward tracking.")
                    .submit();
        }
        if (view.configuredRewards().isEmpty()) {
            return hook.editOriginal("No rewards are configured for tracking for **" + view.streamer().login() + "**.")
                    .submit();
        }
        List<RewardChoice> choices = view.configuredRewards().stream()
                .map(r -> new RewardChoice(
                        r.rewardId(),
                        r.title(),
                        TwitchCheckInInteractionHandler.describeMode(
                                r.mode(), r.vipEnabled(), r.requiredCount(), r.durationDays())
                                + (r.missingOnTwitch() ? " (deleted on Twitch)" : ""),
                        r.mode(),
                        r.vipEnabled(),
                        r.requiredCount(),
                        r.durationDays(),
                        r.version()))
                .toList();
        var rows = interactions.createSelectPrompt(
                Action.EDIT, mode, vipEnabled, context.guildId(), context.actorId(), view.enrollment(),
                view.streamer().bindingId(), choices, "Choose a tracked reward to edit");
        if (rows.isEmpty()) {
            return hook.editOriginal("Too many reward tracking prompts are active right now. Try again shortly.").submit();
        }
        return hook.editOriginal("Select a tracked reward to edit:")
                .setComponents(rows)
                .submit();
    }
}
