package com.github.lucasskywalker64.commands.youtube;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.JdaNotificationGuildDirectory;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.Access;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.Fields;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.View;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class YouTubeCommand implements SubcommandModule {

    private static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "youtube", "Manage YouTube notifications", DefaultMemberPermissions.DISABLED);

    public enum Action { ADD, EDIT, DISPLAY, REMOVE }

    private final YouTubeNotificationSettings settings;
    private final Executor executor;
    private final Action action;

    public YouTubeCommand(YouTubeNotificationSettings settings, Executor executor, Action action) {
        this.settings = settings;
        this.executor = executor;
        this.action = action;
    }

    @Override
    public CommandDefinition definition() {
        var name = new OptionData(OptionType.STRING, "name", "YouTube @handle, legacy username, or channel ID", true)
                .setMaxLength(100);
        var subcommand = switch (action) {
            case ADD -> new SubcommandData("add", "Follow a YouTube channel").addOptions(name);
            case EDIT -> new SubcommandData("edit", "Edit a YouTube notification").addOptions(name);
            case DISPLAY -> new SubcommandData("display", "List this guild's YouTube notification sources");
            case REMOVE -> new SubcommandData("remove", "Stop following a YouTube channel").addOptions(name);
        };
        if (action == Action.ADD || action == Action.EDIT) {
            boolean required = action == Action.ADD;
            subcommand.addOptions(new OptionData(OptionType.CHANNEL, "channel", "Discord destination", required)
                            .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS, ChannelType.GUILD_PUBLIC_THREAD),
                    new OptionData(OptionType.STRING, "message", "Optional announcement message (use \\n for newlines)", false)
                            .setMaxLength(YouTubeNotificationSettings.MAX_MESSAGE_LENGTH),
                    new OptionData(OptionType.ROLE, "role", "Optional role to ping", false));
            if (action == Action.EDIT) {
                subcommand.addOptions(
                        new OptionData(OptionType.BOOLEAN, "clear-message",
                                "Remove the custom announcement message", false),
                        new OptionData(OptionType.BOOLEAN, "clear-role",
                                "Remove the configured ping role", false));
            }
        }
        return new CommandDefinition(ROOT, null, subcommand);
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var access = new Access(actor, context.guildId(), context.enrollment());
        var directory = new JdaNotificationGuildDirectory(event.getGuild(), event.getMember());
        var target = event.getOption("name");
        String name = target == null ? "" : target.getAsString();
        var channel = event.getOption("channel");
        var message = event.getOption("message");
        var clearMessageOption = event.getOption("clear-message");
        var role = event.getOption("role");
        var clearRoleOption = event.getOption("clear-role");
        boolean clearMessage = clearMessageOption != null && clearMessageOption.getAsBoolean();
        boolean clearRole = clearRoleOption != null && clearRoleOption.getAsBoolean();
        if (action == Action.EDIT && message != null && clearMessage) {
            return event.reply("Specify either message or clear-message, not both.").setEphemeral(true).submit();
        }
        if (action == Action.EDIT && role != null && clearRole) {
            return event.reply("Specify either role or clear-role, not both.").setEphemeral(true).submit();
        }
        String messageText = clearMessage ? "" : message == null ? (action == Action.ADD ? "" : null) : message.getAsString();
        boolean roleSpecified = role != null || clearRole;
        var fields = new Fields(channel == null ? null : channel.getAsChannel().getId(),
                messageText, role == null ? null : role.getAsRole().getId(), roleSpecified);
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture.supplyAsync(() -> {
            var result = switch (action) {
                case ADD -> settings.add(access, directory, name, fields);
                case EDIT -> settings.edit(access, directory, name, null, fields);
                case DISPLAY -> settings.list(access, directory);
                case REMOVE -> settings.remove(access, directory, name);
            };
            return render(result);
        }, executor).thenCompose(reply -> hook.editOriginal(reply)
                .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).submit()));
    }

    private String render(GuildOperationOutcome<View> result) {
        return switch (result) {
            case GuildOperationOutcome.Success(var view) -> switch (action) {
                case ADD -> "YouTube source added. Announcements will start once setup finishes.";
                case EDIT -> "YouTube announcement settings saved.";
                case DISPLAY -> list(view);
                case REMOVE -> "YouTube source removed. Future announcements for that source have stopped.";
            };
            case GuildOperationOutcome.ValidationFailed(_, var message) -> message;
            case GuildOperationOutcome.Unauthenticated(_, var message) -> message;
            case GuildOperationOutcome.Forbidden(_, _, var message) -> message;
            case GuildOperationOutcome.Conflict(_, _, var message) -> message;
            case GuildOperationOutcome.Unavailable(_, _, var message) -> message;
        };
    }

    private static String list(View view) {
        if (view.follows().isEmpty()) return "This guild follows no YouTube channels.";
        var reply = new StringBuilder("YouTube notification sources\n");
        for (var source : view.follows()) {
            String role = source.roleId() == null ? "no role ping"
                    : view.guildId().equals(source.roleId()) ? "@everyone" : "<@&" + source.roleId() + ">";
            String statusLabel = switch (source.status()) {
                case "ACTIVE" -> "active";
                case "PENDING" -> "setting up";
                case "DISABLED" -> "youtube disabled";
                default -> "paused";
            };
            String line = "- %s (`%s`) → <#%s>, %s · %s%s\n".formatted(source.name(), source.channelId(),
                    source.destinationId(), role, statusLabel,
                    source.uncertainDelivery() ? " · delivery uncertain" : "");
            if (reply.length() + line.length() > 1900) {
                reply.append("See the dashboard for the full list.");
                break;
            }
            reply.append(line);
            if (source.problem() != null && !source.problem().isBlank()
                    && reply.length() + source.problem().length() + 3 < 1850) {
                reply.append("  ").append(source.problem()).append('\n');
            }
            if (!source.message().isEmpty() && reply.length() + source.message().length() < 1850) {
                reply.append(source.message()).append('\n');
            }
        }
        return reply.toString();
    }
}
