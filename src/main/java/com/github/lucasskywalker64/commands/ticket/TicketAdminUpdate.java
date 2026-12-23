package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.ticket.TicketConfigurationHandler;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketSettingsView;
import com.github.lucasskywalker64.guild.ticket.UpdateTicketSettingsCommand;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketAdminUpdate implements SubcommandModule {

    private final TicketConfigurationHandler handler;
    private final Executor executor;

    public TicketAdminUpdate(TicketConfigurationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TicketAdminSetup.ROOT, null,
                new SubcommandData("update", "Update ticket settings. Omitted options keep their previous values.")
                        .addOptions(
                                new OptionData(OptionType.CHANNEL, "category",
                                        "Category where ticket channels are created", false)
                                        .setChannelTypes(ChannelType.CATEGORY),
                                new OptionData(OptionType.ROLE, "support-role",
                                        "Role pinged in new tickets", false),
                                new OptionData(OptionType.CHANNEL, "log-channel",
                                        "Channel where ticket logs are posted", false)
                                        .setChannelTypes(ChannelType.TEXT),
                                new OptionData(OptionType.INTEGER, "max-open-tickets-per-user",
                                        "Maximum active tickets per user (1-25)", false)
                                        .setMinValue(TicketConstants.MIN_MAX_OPEN_TICKETS)
                                        .setMaxValue(TicketConstants.MAX_MAX_OPEN_TICKETS),
                                new OptionData(OptionType.INTEGER, "auto-close-after",
                                        "First-reply deadline in hours (1-720)", false)
                                        .setMinValue(TicketConstants.MIN_AUTO_CLOSE_HOURS)
                                        .setMaxValue(TicketConstants.MAX_AUTO_CLOSE_HOURS),
                                new OptionData(OptionType.STRING, "intro-message",
                                        "Custom introduction message for new tickets", false)
                                        .setMaxLength(TicketConstants.MAX_INTRO_MESSAGE_LENGTH)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var categoryOpt = event.getOption("category");
        var roleOpt = event.getOption("support-role");
        var logOpt = event.getOption("log-channel");
        var maxOpt = event.getOption("max-open-tickets-per-user");
        var autoCloseOpt = event.getOption("auto-close-after");
        var introOpt = event.getOption("intro-message");

        String categoryId = categoryOpt == null ? null
                : TicketAdminSetup.sameGuildChannelId(guild.getId(), categoryOpt.getAsChannel());
        String supportRoleId = roleOpt == null ? null
                : TicketAdminSetup.sameGuildRoleId(guild.getId(), roleOpt.getAsRole());
        String logChannelId = logOpt == null ? null
                : TicketAdminSetup.sameGuildChannelId(guild.getId(), logOpt.getAsChannel());
        Integer maxOpen = maxOpt == null ? null : maxOpt.getAsInt();
        Integer autoClose = autoCloseOpt == null ? null : autoCloseOpt.getAsInt();
        boolean introSpecified = introOpt != null;
        String introMessage = introSpecified ? introOpt.getAsString() : null;

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaTicketGuildDirectory(guild, event.getMember());
        var command = new UpdateTicketSettingsCommand(
                actor, context.guildId(), context.enrollment(), null,
                categoryId, supportRoleId, logChannelId, maxOpen, autoClose,
                introSpecified, introMessage, false, null, false, null);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.update(command, directory)), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    private static String render(GuildOperationOutcome<TicketSettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> {
                var c = view.configuration();
                yield "Ticket settings updated. Category: <#%s>, Support role: <@&%s>, Log channel: <#%s>, Max active: %d, First-reply deadline: %dh."
                        .formatted(c.categoryId(), c.supportRoleId(), c.logChannelId(),
                                c.maxOpenTicketsPerUser(), c.autoCloseAfterHours());
            }
            case GuildOperationOutcome.ValidationFailed(_, var message) -> message;
            case GuildOperationOutcome.Forbidden(_, _, var message) -> message;
            case GuildOperationOutcome.Conflict(_, _, var message) -> message;
            case GuildOperationOutcome.Unauthenticated _ ->
                    "Only the guild owner or a Discord administrator can manage ticket settings.";
            case GuildOperationOutcome.Unavailable _ -> "Command failed. Please try again.";
        };
    }
}
