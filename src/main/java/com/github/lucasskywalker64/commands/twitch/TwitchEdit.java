package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.JdaNotificationGuildDirectory;
import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.EditCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TwitchEdit implements SubcommandModule {

    private final TwitchNotificationHandler handler;
    private final Executor executor;

    public TwitchEdit(TwitchNotificationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, null,
                new SubcommandData("edit", "Edit a followed Twitch channel notification")
                        .addOptions(
                                new OptionData(OptionType.STRING, "username",
                                        "Followed Twitch channel username", true)
                                        .setAutoComplete(true)
                                        .setMaxLength(25),
                                new OptionData(OptionType.CHANNEL, "channel",
                                        "New Discord text or announcement channel", false)
                                        .setChannelTypes(ChannelType.TEXT, ChannelType.NEWS),
                                new OptionData(OptionType.STRING, "message",
                                        "New announcement message (use \\n for newlines)", false)
                                        .setMaxLength(TwitchNotificationConstants.MAX_MESSAGE_LENGTH),
                                new OptionData(OptionType.BOOLEAN, "clear-message",
                                        "Remove the custom announcement message", false),
                                new OptionData(OptionType.ROLE, "role", "New role to ping", false),
                                new OptionData(OptionType.BOOLEAN, "clear-role",
                                        "Remove the configured ping role", false)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        String username = event.getOption("username").getAsString();
        var channelOpt = event.getOption("channel");
        var messageOpt = event.getOption("message");
        var clearMessageOpt = event.getOption("clear-message");
        var roleOpt = event.getOption("role");
        var clearRoleOpt = event.getOption("clear-role");
        boolean clearMessage = clearMessageOpt != null && clearMessageOpt.getAsBoolean();
        boolean clearRole = clearRoleOpt != null && clearRoleOpt.getAsBoolean();

        if (messageOpt != null && clearMessage) {
            return event.reply("Specify either message or clear-message, not both.").setEphemeral(true).submit();
        }
        if (roleOpt != null && clearRole) {
            return event.reply("Specify either role or clear-role, not both.").setEphemeral(true).submit();
        }

        String channelId = channelOpt == null ? null
                : TwitchAdd.sameGuildChannelId(guild.getId(), channelOpt.getAsChannel());
        String message = clearMessage ? "" : messageOpt == null ? null : messageOpt.getAsString();
        boolean roleSpecified = roleOpt != null || clearRole;
        String roleId = roleOpt == null ? null : TwitchAdd.sameGuildRoleId(guild.getId(), roleOpt.getAsRole());

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaNotificationGuildDirectory(guild, event.getMember());
        var command = new EditCommand(
                actor, context.guildId(), context.enrollment(), username, null,
                channelId, message, roleSpecified, roleId);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.edit(command, directory), username), executor)
                .thenCompose(reply -> hook.editOriginal(reply).submit()));
    }

    @Override
    public CompletionStage<?> handleAutoComplete(CommandContext context, CommandAutoCompleteInteractionEvent event) {
        if (!"username".equals(event.getFocusedOption().getName())) {
            return event.replyChoices(List.of()).submit();
        }
        String typed = event.getFocusedOption().getValue();
        return CompletableFuture
                .supplyAsync(() -> handler.autocompleteLogins(context.guildId(), typed, 25), executor)
                .thenCompose(logins -> event.replyChoices(
                        logins.stream().map(login -> new Command.Choice(login, login)).toList()).submit());
    }

    private static String render(GuildOperationOutcome<SettingsView> outcome, String username) {
        return switch (outcome) {
            case GuildOperationOutcome.Success _ ->
                    "Updated Twitch notification for **%s**.".formatted(username.trim());
            case GuildOperationOutcome.ValidationFailed(_, var msg) -> msg;
            case GuildOperationOutcome.Forbidden(_, _, var msg) -> msg;
            case GuildOperationOutcome.Conflict(_, _, var msg) -> msg;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage Twitch notifications.";
            case GuildOperationOutcome.Unavailable(_, _, var msg) -> msg;
        };
    }
}
