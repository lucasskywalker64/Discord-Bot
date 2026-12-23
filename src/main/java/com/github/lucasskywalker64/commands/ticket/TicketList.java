package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketList implements SubcommandModule {

    private final TicketService ticketService;
    private final Executor executor;

    public TicketList(TicketService ticketService, Executor executor) {
        this.ticketService = ticketService;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(TicketCreate.ROOT, null, new SubcommandData("list", "List all your tickets"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var gateway = new JdaTicketGateway(guild);
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> ticketService.listOpenerTickets(
                        context.guildId(), context.actorId(), 1, gateway), executor)
                .thenCompose(outcome -> TicketInteractionHandler.replyTicketList(
                        hook, context.guildId(), context.actorId(), outcome)));
    }
}
