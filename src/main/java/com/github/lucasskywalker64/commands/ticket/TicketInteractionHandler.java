package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import com.github.lucasskywalker64.guild.ticket.TicketStatus;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

public class TicketInteractionHandler {

    private static final Logger log = LoggerFactory.getLogger(TicketInteractionHandler.class);

    private final TicketService ticketService;
    private final Executor executor;

    public TicketInteractionHandler(TicketService ticketService, Executor executor) {
        this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    public boolean handleButton(ButtonInteractionEvent event) {
        String componentId = event.getComponentId();
        if (TicketConstants.CREATE_TICKET_BUTTON_ID.equals(componentId)) {
            var guild = event.getGuild();
            String openerId = event.getUser().getId();
            executeAsync(
                    () -> event.deferReply(true).submit().thenCompose(hook ->
                            CompletableFuture.supplyAsync(
                                            () -> ticketService.createTicket(guild.getId(), openerId, new JdaTicketGateway(guild)),
                                            executor)
                                    .thenCompose(outcome -> replyCreation(hook, outcome))),
                    event);
            return true;
        }
        if (TicketConstants.CLAIM_TICKET_BUTTON_ID.equals(componentId)) {
            handleClaim(event);
            return true;
        }
        if (componentId.startsWith(TicketConstants.LIST_BUTTON_PREFIX)) {
            handleListPagination(event, componentId);
            return true;
        }
        return false;
    }

    public void handleGuildMessage(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot() || event.isWebhookMessage()) {
            return;
        }
        String guildId = event.getGuild().getId();
        String channelId = event.getChannel().getId();
        String authorId = event.getAuthor().getId();
        executor.execute(() -> {
            try {
                ticketService.markOpenedByOpenerMessage(guildId, channelId, authorId);
            } catch (RuntimeException failure) {
                log.warn("Failed updating pending ticket on opener message guildId={} channelId={}",
                        guildId, channelId, failure);
            }
        });
    }

    static CompletionStage<?> replyCreation(InteractionHook hook, TicketService.CreationOutcome outcome) {
        return switch (outcome) {
            case TicketService.CreationOutcome.Created(var ticket, _) -> {
                var embed = new EmbedBuilder()
                        .setTitle("Ticket Created")
                        .setDescription("Opened a new ticket: <#" + ticket.channelId() + ">")
                        .setColor(TicketConstants.TICKET_EMBED_COLOR)
                        .build();
                yield hook.editOriginalEmbeds(embed).submit();
            }
            case TicketService.CreationOutcome.NotConfigured _ ->
                    hook.editOriginal("The ticket system is not set up.").submit();
            case TicketService.CreationOutcome.InProgress _ ->
                    hook.editOriginal("Ticket creation is already in progress. Try again in a moment.").submit();
            case TicketService.CreationOutcome.LimitReached _ ->
                    hook.editOriginal(TicketConstants.RATE_LIMIT_MESSAGE).submit();
            case TicketService.CreationOutcome.ResourcesMissing(var message) ->
                    hook.editOriginal(message).submit();
            case TicketService.CreationOutcome.DiscordUnavailable _,
                 TicketService.CreationOutcome.StorageUnavailable _ ->
                    hook.editOriginal("Unable to create your ticket right now. Please try again.").submit();
        };
    }

    static CompletionStage<?> replyTicketList(InteractionHook hook, String guildId, String openerId,
                                              TicketService.ListOutcome outcome) {
        return switch (outcome) {
            case TicketService.ListOutcome.StorageUnavailable _ ->
                    hook.editOriginal("Unable to load your tickets right now. Please try again.")
                            .setEmbeds(List.of())
                            .setComponents(List.of())
                            .submit();
            case TicketService.ListOutcome.Listed(var entries, var page, var totalPages, var totalCount) -> {
                if (totalCount == 0) {
                    yield hook.editOriginal("You have no tickets in this guild.")
                            .setEmbeds(List.of())
                            .setComponents(List.of())
                            .submit();
                }
                MessageEmbed embed = buildListEmbed(entries, page, totalPages, totalCount);
                if (totalPages > 1) {
                    var row = buildPaginationRow(guildId, openerId, page, totalPages);
                    yield hook.editOriginal("").setEmbeds(embed).setComponents(row).submit();
                }
                yield hook.editOriginal("").setEmbeds(embed).setComponents(List.of()).submit();
            }
        };
    }

    private void handleClaim(ButtonInteractionEvent event) {
        Guild guild = event.getGuild();
        String channelId = event.getChannel().getId();
        var actor = JdaTicketStaffGateway.actorFrom(guild, event.getUser().getId(), event.getMember());
        var sourceMessage = event.getMessage();
        CompletableFuture.completedFuture(null)
                .thenCompose(_ -> event.deferEdit().submit().thenCompose(hook ->
                        CompletableFuture.supplyAsync(
                                        () -> ticketService.claimTicket(
                                                guild.getId(), channelId, actor,
                                                new JdaTicketStaffGateway(guild, sourceMessage, hook)),
                                        executor)
                                .thenCompose(outcome -> replyClaimOutcome(hook, outcome))))
                .handle((_, failure) -> {
                    if (failure == null) {
                        return CompletableFuture.completedFuture(null);
                    }
                    log.warn("Failed handling ticket claim button channelId={}", channelId, failure);
                    if (event.isAcknowledged()) {
                        return event.getHook().sendMessage("Command failed. Please try again.")
                                .setEphemeral(true)
                                .submit();
                    }
                    return event.reply("Command failed. Please try again.").setEphemeral(true).submit();
                })
                .thenCompose(stage -> stage)
                .exceptionally(failure -> {
                    log.warn("Failed sending ticket claim failure response", failure);
                    return null;
                });
    }

    static CompletionStage<?> replyClaimOutcome(InteractionHook hook, TicketService.ClaimOutcome outcome) {
        String message = switch (outcome) {
            case TicketService.ClaimOutcome.Claimed(_, var buttonRemoved, var noticePosted) -> {
                if (buttonRemoved && noticePosted) {
                    yield null;
                }
                if (!buttonRemoved && !noticePosted) {
                    yield "Ticket claimed, but removing the Claim button and posting the claim notice failed.";
                }
                yield !buttonRemoved
                        ? "Ticket claimed, but removing the Claim button failed."
                        : "Ticket claimed, but posting the claim notice failed.";
            }
            case TicketService.ClaimOutcome.AlreadyClaimed(var claimerId, _) ->
                    "This ticket has already been claimed by <@" + claimerId + ">.";
            case TicketService.ClaimOutcome.Forbidden _ ->
                    "Only ticket staff can claim tickets.";
            case TicketService.ClaimOutcome.NotConfigured _ ->
                    "The ticket system is not set up.";
            case TicketService.ClaimOutcome.NotATicket _ ->
                    "This channel is not a ticket.";
            case TicketService.ClaimOutcome.TicketInactive _ ->
                    "This ticket is no longer active.";
            case TicketService.ClaimOutcome.StorageUnavailable _ ->
                    "Unable to claim this ticket right now. Please try again.";
        };
        if (message == null) {
            return CompletableFuture.completedFuture(null);
        }
        return hook.sendMessage(message).setEphemeral(true).submit();
    }

    private void handleListPagination(ButtonInteractionEvent event, String componentId) {
        String[] parts = componentId.split(":");
        // Format: ticketList:<dir>:<guildId>:<openerId>:<targetPage>
        if (parts.length != 5) {
            event.reply("Invalid pagination button.").setEphemeral(true).queue();
            return;
        }
        String expectedGuildId = parts[2];
        String expectedOpenerId = parts[3];
        Guild guild = event.getGuild();
        if (!expectedGuildId.equals(guild.getId())) {
            event.reply("This ticket list belongs to another guild.").setEphemeral(true).queue();
            return;
        }
        if (!expectedOpenerId.equals(event.getUser().getId())) {
            event.reply("You can only page through your own ticket list.").setEphemeral(true).queue();
            return;
        }
        int targetPage;
        try {
            targetPage = Integer.parseInt(parts[4]);
        } catch (NumberFormatException _) {
            event.reply("Invalid pagination page.").setEphemeral(true).queue();
            return;
        }
        executeAsync(
                () -> event.deferEdit().submit().thenCompose(hook ->
                        CompletableFuture.supplyAsync(
                                        () -> ticketService.listOpenerTickets(
                                                guild.getId(), expectedOpenerId, targetPage, new JdaTicketGateway(guild)),
                                        executor)
                                .thenCompose(outcome -> replyTicketList(hook, guild.getId(), expectedOpenerId, outcome))),
                event);
    }

    private void executeAsync(java.util.function.Supplier<CompletionStage<?>> action, ButtonInteractionEvent event) {
        CompletableFuture.completedFuture(null)
                .thenCompose(_ -> action.get())
                .handle((_, failure) -> {
                    if (failure == null) {
                        return CompletableFuture.completedFuture(null);
                    }
                    log.warn("Failed handling ticket button {}", event.getComponentId(), failure);
                    if (event.isAcknowledged()) {
                        return event.getHook().editOriginal("Command failed. Please try again.")
                                .setEmbeds(List.of())
                                .setComponents(List.of())
                                .submit();
                    }
                    return event.reply("Command failed. Please try again.").setEphemeral(true).submit();
                })
                .thenCompose(stage -> stage)
                .exceptionally(failure -> {
                    log.warn("Failed sending ticket button failure response", failure);
                    return null;
                });
    }

    private static MessageEmbed buildListEmbed(List<TicketService.TicketListEntry> entries,
                                               int page, int totalPages, int totalCount) {
        var description = new StringBuilder();
        for (var entry : entries) {
            if (!description.isEmpty()) {
                description.append('\n');
            }
            description.append("**#").append(entry.ticketNumber()).append("** - ")
                    .append(formatStatus(entry.status()));
            if (entry.status() == TicketStatus.PENDING || entry.status() == TicketStatus.OPEN) {
                if (entry.channelAvailable() && entry.channelId() != null) {
                    description.append(" · <#").append(entry.channelId()).append('>');
                } else {
                    description.append(" · (channel unavailable)");
                }
            }
            description.append(" · opened <t:").append(entry.createdAt().getEpochSecond()).append(":R>");
        }
        return new EmbedBuilder()
                .setTitle("Your Tickets")
                .setColor(TicketConstants.PANEL_EMBED_COLOR)
                .setDescription(description.toString())
                .setFooter("Page " + page + " of " + totalPages + " (" + totalCount + " total)")
                .build();
    }

    private static String formatStatus(TicketStatus status) {
        return switch (status) {
            case PENDING -> "Pending";
            case OPEN -> "Open";
            case CLOSED -> "Closed";
            case CREATING -> "Creating";
        };
    }

    private static ActionRow buildPaginationRow(String guildId, String openerId, int page, int totalPages) {
        Button prev = Button.secondary(
                        TicketConstants.LIST_BUTTON_PREFIX + "prev:" + guildId + ":" + openerId + ":" + Math.max(1, page - 1),
                        "Previous")
                .withDisabled(page <= 1);
        Button next = Button.secondary(
                        TicketConstants.LIST_BUTTON_PREFIX + "next:" + guildId + ":" + openerId + ":" + Math.min(totalPages, page + 1),
                        "Next")
                .withDisabled(page >= totalPages);
        return ActionRow.of(prev, next);
    }
}
