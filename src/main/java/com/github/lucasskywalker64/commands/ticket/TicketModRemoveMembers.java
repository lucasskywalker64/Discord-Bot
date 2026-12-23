package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketModRemoveMembers implements SubcommandModule {

    private final TicketService ticketService;
    private final Executor executor;

    public TicketModRemoveMembers(TicketService ticketService, Executor executor) {
        this.ticketService = ticketService;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TicketModAddMembers.ROOT, null,
                new SubcommandData("remove-members", "Remove members from a ticket")
                        .addOptions(
                                new OptionData(OptionType.STRING, "members",
                                        "User mentions or 17-20 digit Discord user IDs separated by spaces or commas",
                                        true).setMaxLength(TicketConstants.MAX_MEMBERS_OPTION_LENGTH),
                                new OptionData(OptionType.CHANNEL, "ticket-channel",
                                        "The ticket channel (defaults to the current channel)",
                                        false).setChannelTypes(ChannelType.TEXT)));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var target = TicketModAddMembers.resolveTargetChannel(context.guildId(), event);
        var membersOpt = event.getOption("members");
        String rawMembers = membersOpt == null ? "" : membersOpt.getAsString();
        var actor = JdaTicketStaffGateway.actorFrom(guild, context.actorId(), event.getMember());
        var gateway = new JdaTicketStaffGateway(guild);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> TicketModAddMembers.renderParticipantOutcome(
                        ticketService.removeMembers(
                                context.guildId(), target.channelId(), target.foreign(), rawMembers, actor, gateway),
                        "Removed"), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }
}
