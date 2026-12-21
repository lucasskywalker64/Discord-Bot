package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketCreate implements SubcommandModule {

    static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "ticket", "Ticket utilities", DefaultMemberPermissions.ENABLED);

    private final TicketService ticketService;
    private final Executor executor;

    public TicketCreate(TicketService ticketService, Executor executor) {
        this.ticketService = ticketService;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ROOT, null, new SubcommandData("create", "Create a new support ticket"));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var gateway = new JdaTicketGateway(guild);
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> ticketService.createTicket(context.guildId(), context.actorId(), gateway), executor)
                .thenCompose(outcome -> TicketInteractionHandler.replyCreation(hook, outcome)));
    }
}
