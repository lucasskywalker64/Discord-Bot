package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import com.github.lucasskywalker64.guild.ticket.TicketStatus;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.modals.Modal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

public class TicketInteractionHandler {

    private static final Logger log = LoggerFactory.getLogger(TicketInteractionHandler.class);

    private final TicketService ticketService;
    private final Executor executor;
    private final Duration closeButtonPrecheckTimeout;

    public TicketInteractionHandler(TicketService ticketService, Executor executor) {
        this(ticketService, executor, TicketConstants.CLOSE_BUTTON_PRECHECK_TIMEOUT);
    }

    TicketInteractionHandler(TicketService ticketService, Executor executor, Duration closeButtonPrecheckTimeout) {
        this.ticketService = Objects.requireNonNull(ticketService, "ticketService");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.closeButtonPrecheckTimeout = Objects.requireNonNull(closeButtonPrecheckTimeout, "closeButtonPrecheckTimeout");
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
        if (TicketConstants.CLOSE_TICKET_BUTTON_ID.equals(componentId)
                || TicketConstants.LEGACY_CLOSE_REASON_BUTTON_ID.equals(componentId)) {
            handleCloseButton(event);
            return true;
        }
        if (componentId.startsWith(TicketConstants.LIST_BUTTON_PREFIX)) {
            handleListPagination(event, componentId);
            return true;
        }
        return false;
    }

    public boolean handleModal(ModalInteractionEvent event) {
        String modalId = event.getModalId();
        if (!modalId.startsWith(TicketConstants.CLOSE_MODAL_PREFIX)) {
            return false;
        }
        String[] parts = modalId.split(":");
        // Format: ticketCloseModal:<guildId>:<channelId>
        if (parts.length != 3) {
            event.reply("Invalid close confirmation modal.").setEphemeral(true).queue();
            return true;
        }
        Guild guild = event.getGuild();
        String channelId = event.getChannel().getId();
        if (guild == null || !parts[1].equals(guild.getId()) || !parts[2].equals(channelId)) {
            event.reply("This close prompt does not match the current ticket channel.").setEphemeral(true).queue();
            return true;
        }
        var mapping = event.getValue(TicketConstants.CLOSE_REASON_INPUT_ID);
        String reason = mapping == null ? null : mapping.getAsString();
        var actor = JdaTicketCloseGateway.closeActorFrom(
                guild, event.getUser().getId(), event.getMember(), event.getGuildChannel());
        var closeGateway = new JdaTicketCloseGateway(guild);
        var captureGateway = new JdaTranscriptCaptureGateway(guild);
        finishCloseInteraction(
                event.deferReply(true).submit().thenCompose(hook ->
                        CompletableFuture.supplyAsync(
                                        () -> ticketService.closeTicket(
                                                guild.getId(), channelId, reason, actor, closeGateway, captureGateway),
                                        executor)
                                .thenCompose(outcome -> replyCloseOutcome(hook, outcome))),
                event, "modal", channelId);
        return true;
    }

    public void handleGuildMessage(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot() || event.isWebhookMessage()) {
            return;
        }
        var message = event.getMessage();
        if (message != null && message.getType() != null && message.getType().isSystem()) {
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

    static Modal buildCloseModal(String guildId, String channelId) {
        TextInput reasonInput = TextInput.create(TicketConstants.CLOSE_REASON_INPUT_ID, TextInputStyle.PARAGRAPH)
                .setRequired(false)
                .setMaxLength(TicketConstants.MAX_CLOSE_REASON_LENGTH)
                .setPlaceholder("Optional reason for closing the ticket")
                .build();
        return Modal.create(TicketConstants.CLOSE_MODAL_PREFIX + guildId + ":" + channelId, "Close Ticket")
                .addComponents(Label.of("Reason (optional)", reasonInput))
                .build();
    }

    static CompletionStage<?> replyCloseOutcome(InteractionHook hook, TicketService.CloseOutcome outcome) {
        String message = switch (outcome) {
            case TicketService.CloseOutcome.Closed _ -> null;
            case TicketService.CloseOutcome.AlreadyClosed _ ->
                    "This ticket is already closed.";
            case TicketService.CloseOutcome.InProgress _ ->
                    "This ticket is already being closed.";
            case TicketService.CloseOutcome.NotConfigured _ ->
                    "The ticket system is not set up.";
            case TicketService.CloseOutcome.Forbidden _ ->
                    "You are not authorized to close this ticket.";
            case TicketService.CloseOutcome.NotATicket _,
                 TicketService.CloseOutcome.TicketNotPending _,
                 TicketService.CloseOutcome.DeadlineNotDue _ ->
                    "This channel is not an active ticket.";
            case TicketService.CloseOutcome.InvalidReason(var reasonMessage) ->
                    reasonMessage;
            case TicketService.CloseOutcome.CaptureFailed _ ->
                    "Failed to save the ticket transcript from Discord. The channel was kept open so you can try again.";
            case TicketService.CloseOutcome.DeleteFailed(var deleteMessage) ->
                    deleteMessage;
            case TicketService.CloseOutcome.StorageUnavailable _ ->
                    "Unable to close this ticket right now. Please try again.";
        };
        if (message == null) {
            return CompletableFuture.completedFuture(null);
        }
        return hook.editOriginal(message).submit();
    }

    private void handleCloseButton(ButtonInteractionEvent event) {
        Guild guild = event.getGuild();
        String channelId = event.getChannel().getId();
        var actor = JdaTicketCloseGateway.closeActorFrom(
                guild, event.getUser().getId(), event.getMember(), event.getGuildChannel());
        var work = CompletableFuture
                .supplyAsync(() -> ticketService.prepareCloseButton(guild.getId(), channelId, actor), executor)
                .completeOnTimeout(
                        new TicketService.CloseButtonCheck.StorageUnavailable(),
                        closeButtonPrecheckTimeout.toMillis(),
                        TimeUnit.MILLISECONDS)
                .thenCompose(check -> {
                    CompletionStage<?> stage = switch (check) {
                        case TicketService.CloseButtonCheck.ShowModal(var gId, var cId, _) ->
                                event.replyModal(buildCloseModal(gId, cId)).submit();
                        case TicketService.CloseButtonCheck.ResumeCleanup _ ->
                                event.deferReply(true).submit().thenCompose(hook ->
                                        CompletableFuture.supplyAsync(
                                                        () -> ticketService.closeTicket(
                                                                guild.getId(), channelId, null, actor,
                                                                new JdaTicketCloseGateway(guild),
                                                                new JdaTranscriptCaptureGateway(guild)),
                                                        executor)
                                                .thenCompose(outcome -> replyCloseOutcome(hook, outcome)));
                        case TicketService.CloseButtonCheck.InProgress _ ->
                                event.reply("This ticket is already being closed.").setEphemeral(true).submit();
                        case TicketService.CloseButtonCheck.AlreadyClosed _ ->
                                event.reply("This ticket is already closed.").setEphemeral(true).submit();
                        case TicketService.CloseButtonCheck.NotConfigured _ ->
                                event.reply("The ticket system is not set up.").setEphemeral(true).submit();
                        case TicketService.CloseButtonCheck.Forbidden _ ->
                                event.reply("You are not authorized to close this ticket.").setEphemeral(true).submit();
                        case TicketService.CloseButtonCheck.NotATicket _ ->
                                event.reply("This channel is not a ticket.").setEphemeral(true).submit();
                        case TicketService.CloseButtonCheck.StorageUnavailable _ ->
                                event.reply("Unable to close this ticket right now. Please try again.")
                                        .setEphemeral(true).submit();
                    };
                    return stage;
                });
        finishCloseInteraction(work, event, "button", channelId);
    }

    private void finishCloseInteraction(CompletionStage<?> work,
                                        net.dv8tion.jda.api.interactions.callbacks.IReplyCallback event,
                                        String source, String channelId) {
        work.handle((_, failure) -> {
                    if (failure == null) {
                        return CompletableFuture.completedFuture(null);
                    }
                    log.warn("Failed handling ticket close {} channelId={}", source, channelId, failure);
                    if (event.isAcknowledged()) {
                        return event.getHook().editOriginal("Command failed. Please try again.").submit();
                    }
                    return event.reply("Command failed. Please try again.").setEphemeral(true).submit();
                })
                .thenCompose(stage -> stage)
                .exceptionally(failure -> {
                    log.warn("Failed sending ticket close {} failure response", source, failure);
                    return null;
                });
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
            if (entry.status() == TicketStatus.PENDING
                    || entry.status() == TicketStatus.OPEN
                    || entry.status() == TicketStatus.CLOSING) {
                if (entry.channelAvailable() && entry.channelId() != null) {
                    description.append(" · <#").append(entry.channelId()).append('>');
                } else {
                    description.append(" · (channel unavailable)");
                }
            } else if (entry.status() == TicketStatus.CLOSED && entry.transcriptUrl() != null) {
                description.append(" · [Transcript](").append(entry.transcriptUrl()).append(')');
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
            case CLOSING -> "Closing";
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
