package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.JdaNotificationGuildDirectory;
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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchList implements SubcommandModule {

    private static final int MAX_EMBED_TOTAL_LENGTH = MessageEmbed.EMBED_MAX_LENGTH_BOT;
    private static final int MAX_FIELD_VALUE_LENGTH = MessageEmbed.VALUE_MAX_LENGTH;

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
        var directory = new JdaNotificationGuildDirectory(guild, event.getMember());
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
        String title = "Followed Twitch channels (" + view.follows().size() + ")";
        var embed = new EmbedBuilder().setTitle(title);

        record RawField(String name, String value) {}
        List<RawField> fields = new ArrayList<>(view.follows().size());
        int totalNamesLength = 0;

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
            String name = follow.login() + " (" + follow.twitchUserId() + ")";
            String message = follow.message().replace("\\r\\n", "\n").replace("\\n", "\n");
            String value = message.isEmpty()
                    ? "Channel: %s\nRole: %s\nStatus: %s\nMessage: None"
                    .formatted(channelDisplay, roleDisplay, statusDisplay)
                    : "Channel: %s\nRole: %s\nStatus: %s\nMessage:\n%s"
                    .formatted(channelDisplay, roleDisplay, statusDisplay, message);
            fields.add(new RawField(name, value));
            totalNamesLength += name.length();
        }

        int valueBudget = Math.max(0, MAX_EMBED_TOTAL_LENGTH - title.length() - totalNamesLength);
        int perFieldCap = computeFairCap(fields.stream().map(RawField::value).toList(), valueBudget);

        for (RawField field : fields) {
            embed.addField(field.name(), truncateSafely(field.value(), perFieldCap), false);
        }
        return embed.build();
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

    private static String truncateSafely(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        if (maxLength <= 3) {
            return text.substring(0, Math.max(0, maxLength));
        }
        int cut = maxLength - 3;
        // Avoid slicing inside a Discord custom emoji or mention tag like <a:name:123456>.
        int lastOpen = text.lastIndexOf('<', cut - 1);
        int lastClose = text.lastIndexOf('>', cut - 1);
        if (lastOpen > lastClose) {
            cut = lastOpen;
        }
        while (cut > 0 && Character.isWhitespace(text.charAt(cut - 1))) {
            cut--;
        }
        return text.substring(0, cut) + "...";
    }
}
