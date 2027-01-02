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
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatus;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchCheckInList implements SubcommandModule {

    private static final int MAX_FIELDS_PER_EMBED = MessageEmbed.MAX_FIELD_AMOUNT;
    private static final int MAX_TOTAL_EMBED_CHARS = MessageEmbed.EMBED_MAX_LENGTH_BOT;
    private static final int MAX_FIELD_NAME_LENGTH = MessageEmbed.TITLE_MAX_LENGTH;
    private static final int MAX_FIELD_VALUE_LENGTH = MessageEmbed.VALUE_MAX_LENGTH;

    static final CommandDefinition.Group GROUP = new CommandDefinition.Group(
            "checkin", "Manage Twitch Channel Points reward tracking");

    private final CheckInRewardHandler handler;
    private final Executor executor;

    public TwitchCheckInList(CheckInRewardHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, GROUP,
                new SubcommandData("list", "List tracked Twitch Channel Points rewards"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaCheckInGuildDirectory(guild, event.getMember());
        var query = new ListQuery(actor, context.guildId());

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> handler.list(query, directory), executor)
                .thenCompose(outcome -> {
                    if (outcome instanceof GuildOperationOutcome.Success(var view)) {
                        if (view.streamerState() == StreamerState.NONE) {
                            return hook.editOriginal(
                                    "No primary Twitch streamer is linked to this guild's dashboard account. "
                                            + "Connect a primary streamer in the public dashboard first.")
                                    .submit();
                        }
                        if (view.streamerState() == StreamerState.TRANSITIONING) {
                            return hook.editOriginal(
                                    "The primary Twitch streamer link is currently transitioning. "
                                            + "Wait for it to finish before managing reward tracking.")
                                    .submit();
                        }
                        return hook.editOriginalEmbeds(buildEmbeds(view)).submit();
                    }
                    return hook.editOriginal(TwitchCheckInInteractionHandler.renderOutcomeFailure(outcome)).submit();
                }));
    }

    public static List<MessageEmbed> buildEmbeds(SettingsView view) {
        String login = view.streamer() == null ? "unknown" : view.streamer().login();
        String baseTitle = "Tracked Twitch rewards for " + login + " (" + view.configuredRewards().size() + ")";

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
        if (view.vipStatus().status() != VipStatus.READY && view.vipStatus().detail() != null) {
            status.append("\nVIP: ").append(view.vipStatus().detail());
        } else if (view.vipStatus().activeManagedVipCount() > 0) {
            status.append("\nManaged VIPs: ").append(view.vipStatus().activeManagedVipCount());
        }
        String description = status.toString();

        if (view.configuredRewards().isEmpty()) {
            return List.of(new EmbedBuilder()
                    .setTitle(truncate(baseTitle, MAX_FIELD_NAME_LENGTH))
                    .setDescription(description)
                    .addField("Configured rewards", "None configured yet. Use `/twitch checkin add` to add one.", false)
                    .build());
        }

        record RawField(String name, String value) {}
        int totalRewards = view.configuredRewards().size();
        int embedCount = (totalRewards + MAX_FIELDS_PER_EMBED - 1) / MAX_FIELDS_PER_EMBED;
        List<String> titles = new ArrayList<>(embedCount);
        int overhead = description.length();
        for (int i = 0; i < embedCount; i++) {
            String title = embedCount == 1
                    ? truncate(baseTitle, MAX_FIELD_NAME_LENGTH)
                    : truncate(baseTitle + " (Page " + (i + 1) + "/" + embedCount + ")", MAX_FIELD_NAME_LENGTH);
            titles.add(title);
            overhead += title.length();
        }

        List<RawField> rawFields = new ArrayList<>(totalRewards);
        int maxNameBudget = Math.min(MAX_FIELD_NAME_LENGTH, Math.max(32, (MAX_TOTAL_EMBED_CHARS - overhead) / (totalRewards * 2)));
        int totalNameChars = 0;
        for (ConfiguredRewardView reward : view.configuredRewards()) {
            String name = truncate(reward.title(), maxNameBudget);
            StringBuilder value = new StringBuilder();
            if (reward.mode() == TrackingMode.FIRST) {
                value.append("FIRST / Leaderboard");
            } else {
                value.append("Check-in (VIP: ").append(reward.vipEnabled() ? "Enabled" : "Disabled").append(")")
                        .append("\nThreshold: ").append(reward.requiredCount())
                        .append(Integer.valueOf(1).equals(reward.requiredCount()) ? " redemption" : " redemptions")
                        .append("\nVIP duration: ").append(reward.durationDays())
                        .append(Integer.valueOf(1).equals(reward.durationDays()) ? " day" : " days");
            }
            if (reward.missingOnTwitch()) {
                value.append("\nWarning: Deleted on Twitch (historical counts retained).");
            } else if (!reward.twitchEnabled()) {
                value.append("\nStatus: Disabled on Twitch");
            } else if (reward.twitchPaused()) {
                value.append("\nStatus: Paused on Twitch");
            }
            rawFields.add(new RawField(name, value.toString()));
            totalNameChars += name.length();
        }

        int valueBudget = Math.max(0, MAX_TOTAL_EMBED_CHARS - overhead - totalNameChars);
        int perFieldCap = computeFairCap(rawFields.stream().map(RawField::value).toList(), valueBudget);

        List<MessageEmbed> embeds = new ArrayList<>(embedCount);
        for (int page = 0; page < embedCount; page++) {
            int from = page * MAX_FIELDS_PER_EMBED;
            int to = Math.min(from + MAX_FIELDS_PER_EMBED, totalRewards);
            var builder = new EmbedBuilder().setTitle(titles.get(page));
            if (page == 0) {
                builder.setDescription(description);
            }
            for (RawField field : rawFields.subList(from, to)) {
                builder.addField(field.name(), truncate(field.value(), perFieldCap), false);
            }
            embeds.add(builder.build());
        }
        return List.copyOf(embeds);
    }

    private static int computeFairCap(List<String> values, int totalBudget) {
        if (values.isEmpty()) {
            return MAX_FIELD_VALUE_LENGTH;
        }
        int low = 0;
        int high = MAX_FIELD_VALUE_LENGTH;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            int sum = 0;
            for (String v : values) {
                sum += Math.min(v.length(), mid);
            }
            if (sum <= totalBudget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    private static String truncate(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        return maxLength <= 3 ? text.substring(0, Math.max(0, maxLength)) : text.substring(0, maxLength - 3) + "...";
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
