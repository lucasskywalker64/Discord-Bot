package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketClose implements SubcommandModule {

    private final TicketService ticketService;
    private final Executor executor;

    public TicketClose(TicketService ticketService, Executor executor) {
        this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public CommandDefinition definition() {
        var reasonOption = new OptionData(OptionType.STRING, TicketConstants.CLOSE_REASON_INPUT_ID,
                "Optional reason for closing the ticket", false)
                .setMaxLength(TicketConstants.MAX_CLOSE_REASON_LENGTH);
        return new CommandDefinition(
                TicketCreate.ROOT,
                null,
                new SubcommandData("close", "Close the current ticket").addOptions(reasonOption));
    }

    @Override
    public CompletionStage<?> handle(CommandContext context, SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        String channelId = event.getChannel().getId();
        String reason = event.getOption(TicketConstants.CLOSE_REASON_INPUT_ID, OptionMapping::getAsString);
        var actor = JdaTicketCloseGateway.closeActorFrom(
                guild, context.actorId(), event.getMember(), event.getGuildChannel());
        var closeGateway = new JdaTicketCloseGateway(guild);
        var captureGateway = new JdaTranscriptCaptureGateway(guild);
        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> ticketService.closeTicket(
                        context.guildId(), channelId, reason, actor, closeGateway, captureGateway), executor)
                .thenCompose(outcome -> TicketInteractionHandler.replyCloseOutcome(hook, outcome)));
    }
}
