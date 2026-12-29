package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.JdaNotificationGuildDirectory;
import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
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

public class TwitchRemove implements SubcommandModule {

    private final TwitchNotificationHandler handler;
    private final Executor executor;

    public TwitchRemove(TwitchNotificationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TwitchAdd.ROOT, null,
                new SubcommandData("remove", "Stop following a Twitch channel for this guild")
                        .addOptions(
                                new OptionData(OptionType.STRING, "username",
                                        "Followed Twitch channel username", true)
                                        .setAutoComplete(true)
                                        .setMaxLength(25)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        String username = event.getOption("username").getAsString();

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaNotificationGuildDirectory(guild, event.getMember());
        var command = new RemoveCommand(actor, context.guildId(), context.enrollment(), username);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.remove(command, directory), username), executor)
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
                    "Removed Twitch notification for **%s**.".formatted(username.trim());
            case GuildOperationOutcome.ValidationFailed(_, var msg) -> msg;
            case GuildOperationOutcome.Forbidden(_, _, var msg) -> msg;
            case GuildOperationOutcome.Conflict(_, _, var msg) -> msg;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage Twitch notifications.";
            case GuildOperationOutcome.Unavailable(_, _, var msg) -> msg;
        };
    }
}
