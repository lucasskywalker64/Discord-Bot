package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutSettings;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutSettings.Operation;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.utils.FileUpload;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class ShoutoutCommand implements SubcommandModule {

    private static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "shoutout", "Manage Twitch auto-shoutouts", DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));
    private static final int DISCORD_MESSAGE_LIMIT = 2000;

    private final Operation operation;
    private final ShoutoutSettings settings;
    private final Executor executor;

    public ShoutoutCommand(Operation operation, ShoutoutSettings settings, Executor executor) {
        this.operation = operation;
        this.settings = settings;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        var subcommand = switch (operation) {
            case ADD -> new SubcommandData("add", "Add names to the Twitch shoutout list")
                    .addOption(OptionType.STRING, "username", "Twitch logins separated by semicolons", true);
            case REMOVE -> new SubcommandData("remove", "Remove names from the Twitch shoutout list")
                    .addOption(OptionType.STRING, "username", "Twitch logins separated by semicolons", true);
            case DISPLAY -> new SubcommandData("display", "Display the Twitch shoutout list");
            case REMOVE_ALL -> new SubcommandData("removeall", "Clear the Twitch shoutout list")
                    .addOption(OptionType.BOOLEAN, "confirm", "Confirm that all names should be removed", true);
        };
        return new CommandDefinition(ROOT, null, subcommand);
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaCheckInGuildDirectory(event.getGuild(), event.getMember());
        var namesOption = event.getOption("username");
        var confirmOption = event.getOption("confirm");
        List<String> names = namesOption == null ? List.of()
                : Arrays.asList(namesOption.getAsString().split(";"));
        boolean confirmed = confirmOption != null && confirmOption.getAsBoolean();

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> settings.execute(actor, context.guildId(), directory, operation, names, confirmed),
                        executor)
                .thenCompose(outcome -> reply(hook, outcome)));
    }

    private CompletionStage<?> reply(InteractionHook hook, GuildOperationOutcome<ShoutoutSettings.View> outcome) {
        String message = switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> switch (operation) {
                case ADD -> "Added shoutout names.";
                case REMOVE -> "Removed matching shoutout names.";
                case REMOVE_ALL -> "Cleared the shoutout list.";
                case DISPLAY -> view.names().isEmpty() ? "The shoutout list is empty." : String.join("\n", view.names());
            };
            case GuildOperationOutcome.Forbidden(_, _, var failure) -> failure;
            case GuildOperationOutcome.Conflict(_, _, var failure) -> failure;
            case GuildOperationOutcome.Unavailable(_, _, var failure) -> failure;
            case GuildOperationOutcome.ValidationFailed(_, var failure) -> failure;
            case GuildOperationOutcome.Unauthenticated(_, var failure) -> failure;
        };
        if (message.length() > DISCORD_MESSAGE_LIMIT) {
            var file = FileUpload.fromData(message.getBytes(StandardCharsets.UTF_8), "shoutout-list.txt");
            return hook.editOriginal("Twitch shoutout list").setFiles(file).submit();
        }
        return hook.editOriginal(message).submit();
    }
}
