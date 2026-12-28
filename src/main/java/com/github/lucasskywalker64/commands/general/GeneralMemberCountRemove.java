package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.general.GeneralSettingsHandler;
import com.github.lucasskywalker64.guild.general.GeneralSettingsView;
import com.github.lucasskywalker64.guild.general.SetMemberCountChannelCommand;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class GeneralMemberCountRemove implements SubcommandModule {

    private final GeneralSettingsHandler handler;
    private final Executor executor;

    public GeneralMemberCountRemove(GeneralSettingsHandler handler, Executor executor) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(
                GeneralPing.ROOT,
                null,
                new SubcommandData("removemembercount",
                        "Remove the member-count setting without deleting the voice channel"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        GuildDirectory directory = (_, _) -> new GuildDirectory.LookupResult.Present(
                new GeneralMemberCountAdd.JdaGuildView(guild, null));
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> execute(actor, context.guildId(), directory), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    private String execute(GuildActor.Discord actor, String guildId, GuildDirectory directory) {
        var outcome = handler.setMemberCountChannel(
                new SetMemberCountChannelCommand(actor, guildId, actor.enrollment(), null),
                directory);
        return render(outcome);
    }

    private static String render(GuildOperationOutcome<GeneralSettingsView> outcome) {
        return GeneralMemberCountAdd.renderOutcome(outcome, view -> {
            String previous = view.previousMemberCountChannelId();
            return previous == null
                    ? "Member-count voice channel is not set."
                    : "Member-count voice channel removed. Renames stopped and <#%s> was kept.".formatted(previous);
        });
    }
}
