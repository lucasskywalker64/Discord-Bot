package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.ticket.PostTicketPanelCommand;
import com.github.lucasskywalker64.guild.ticket.PostedPanelView;
import com.github.lucasskywalker64.guild.ticket.TicketConfigurationHandler;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketAdminPanel implements SubcommandModule {

    private final TicketConfigurationHandler handler;
    private final Executor executor;

    public TicketAdminPanel(TicketConfigurationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TicketAdminSetup.ROOT, null,
                new SubcommandData("panel", "Post the Create Ticket panel")
                        .addOptions(
                                new OptionData(OptionType.CHANNEL, "channel",
                                        "Target text channel. Defaults to the current channel", false)
                                        .setChannelTypes(ChannelType.TEXT),
                                new OptionData(OptionType.STRING, "title",
                                        "Optional override for the panel embed title", false)
                                        .setMaxLength(TicketConstants.MAX_PANEL_TITLE_LENGTH),
                                new OptionData(OptionType.STRING, "description",
                                        "Optional override for the panel embed description", false)
                                        .setMaxLength(TicketConstants.MAX_PANEL_DESCRIPTION_LENGTH)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var channelOpt = event.getOption("channel");
        var titleOpt = event.getOption("title");
        var descOpt = event.getOption("description");

        String channelId = channelOpt == null
                ? event.getChannel().getId()
                : TicketAdminSetup.sameGuildChannelId(guild.getId(), channelOpt.getAsChannel());
        String title = titleOpt == null ? null : titleOpt.getAsString();
        String description = descOpt == null ? null : descOpt.getAsString();

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaTicketGuildDirectory(guild, event.getMember());
        var command = new PostTicketPanelCommand(
                actor, context.guildId(), context.enrollment(), channelId, title, description);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.postPanel(command, directory)), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    private static String render(GuildOperationOutcome<PostedPanelView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var posted) ->
                    "Ticket panel posted in <#%s>.".formatted(posted.channelId());
            case GuildOperationOutcome.ValidationFailed(_, var message) -> message;
            case GuildOperationOutcome.Forbidden(_, _, var message) -> message;
            case GuildOperationOutcome.Conflict(_, _, var message) -> message;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage ticket settings.";
            case GuildOperationOutcome.Unavailable _ -> "Command failed. Please try again.";
        };
    }
}
