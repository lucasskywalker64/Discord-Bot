package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.ticket.SetupTicketSettingsCommand;
import com.github.lucasskywalker64.guild.ticket.TicketConfigurationHandler;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketSettingsView;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketAdminSetup implements SubcommandModule {

    static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "ticket-admin",
            "Ticket administration utilities",
            DefaultMemberPermissions.enabledFor(Permission.ADMINISTRATOR));

    private final TicketConfigurationHandler handler;
    private final Executor executor;

    public TicketAdminSetup(TicketConfigurationHandler handler, Executor executor) {
        this.handler = handler;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ROOT, null,
                new SubcommandData("setup", "Configure the ticket system. Omitted resources are created automatically.")
                        .addOptions(
                                new OptionData(OptionType.CHANNEL, "category",
                                        "Category for ticket channels. Default: Tickets", false)
                                        .setChannelTypes(ChannelType.CATEGORY),
                                new OptionData(OptionType.ROLE, "support-role",
                                        "Role pinged in new tickets. Default: Ticket Support", false),
                                new OptionData(OptionType.CHANNEL, "log-channel",
                                        "Channel for ticket logs. Default: ticket-log", false)
                                        .setChannelTypes(ChannelType.TEXT),
                                new OptionData(OptionType.INTEGER, "max-open-tickets-per-user",
                                        "Maximum active tickets per user (1-25). Default: 3", false)
                                        .setMinValue(TicketConstants.MIN_MAX_OPEN_TICKETS)
                                        .setMaxValue(TicketConstants.MAX_MAX_OPEN_TICKETS),
                                new OptionData(OptionType.INTEGER, "auto-close-after",
                                        "First-reply deadline in hours (1-720). Default: 72", false)
                                        .setMinValue(TicketConstants.MIN_AUTO_CLOSE_HOURS)
                                        .setMaxValue(TicketConstants.MAX_AUTO_CLOSE_HOURS),
                                new OptionData(OptionType.STRING, "intro-message",
                                        "Optional custom introduction message for new tickets", false)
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
                : sameGuildChannelId(guild.getId(), categoryOpt.getAsChannel());
        String supportRoleId = roleOpt == null ? null
                : sameGuildRoleId(guild.getId(), roleOpt.getAsRole());
        String logChannelId = logOpt == null ? null
                : sameGuildChannelId(guild.getId(), logOpt.getAsChannel());
        Integer maxOpen = maxOpt == null ? null : maxOpt.getAsInt();
        Integer autoClose = autoCloseOpt == null ? null : autoCloseOpt.getAsInt();
        String introMessage = introOpt == null ? null : introOpt.getAsString();

        var actor = new GuildActor.Discord(context.actorId(), context.enrollment());
        var directory = new JdaTicketGuildDirectory(guild, event.getMember());
        var command = new SetupTicketSettingsCommand(
                actor, context.guildId(), context.enrollment(),
                categoryId, supportRoleId, logChannelId, maxOpen, autoClose, introMessage, null, null);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> render(handler.setup(command, directory)), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    static String sameGuildChannelId(String guildId, net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion channel) {
        return guildId.equals(channel.getGuild().getId()) ? channel.getId() : "foreign:" + channel.getId();
    }

    static String sameGuildRoleId(String guildId, net.dv8tion.jda.api.entities.Role role) {
        return guildId.equals(role.getGuild().getId()) ? role.getId() : "foreign:" + role.getId();
    }

    private static String render(GuildOperationOutcome<TicketSettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> {
                var c = view.configuration();
                yield "Ticket system configured. Category: <#%s>, Support role: <@&%s>, Log channel: <#%s>, Max active: %d, First-reply deadline: %dh."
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
