package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.commands.CommandContext;
import com.github.lucasskywalker64.commands.CommandDefinition;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

public class TicketModAddMembers implements SubcommandModule {

    static final CommandDefinition.Root ROOT = new CommandDefinition.Root(
            "ticket-mod",
            "Ticket staff moderation utilities",
            DefaultMemberPermissions.ENABLED);

    private final TicketService ticketService;
    private final Executor executor;

    public TicketModAddMembers(TicketService ticketService, Executor executor) {
        this.ticketService = ticketService;
        this.executor = executor;
    }

    @Override
    public CommandDefinition definition() {
        return new CommandDefinition(ROOT, null,
                new SubcommandData("add-members", "Add Discord members to a ticket")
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
        var target = resolveTargetChannel(context.guildId(), event);
        var membersOpt = event.getOption("members");
        String rawMembers = membersOpt == null ? "" : membersOpt.getAsString();
        var actor = JdaTicketStaffGateway.actorFrom(guild, context.actorId(), event.getMember());
        var gateway = new JdaTicketStaffGateway(guild);

        return event.deferReply(true).submit().thenCompose(hook -> CompletableFuture
                .supplyAsync(() -> renderParticipantOutcome(
                        ticketService.addMembers(
                                context.guildId(), target.channelId(), target.foreign(), rawMembers, actor, gateway),
                        "Added"), executor)
                .thenCompose(message -> hook.editOriginal(message).submit()));
    }

    static TargetChannel resolveTargetChannel(String guildId, SlashCommandInteractionEvent event) {
        var channelOpt = event.getOption("ticket-channel");
        if (channelOpt != null) {
            var channel = channelOpt.getAsChannel();
            if (!guildId.equals(channel.getGuild().getId())) {
                return new TargetChannel(null, true);
            }
            return new TargetChannel(channel.getId(), false);
        }
        if (event.getChannelType() == ChannelType.TEXT) {
            return new TargetChannel(event.getChannel().getId(), false);
        }
        return new TargetChannel(null, false);
    }

    static String renderParticipantOutcome(TicketService.ParticipantOutcome outcome, String verb) {
        return switch (outcome) {
            case TicketService.ParticipantOutcome.Updated(var channelId, var userIds) ->
                    verb + " " + formatMentions(userIds) + ("Added".equals(verb) ? " to <#" : " from <#")
                            + channelId + ">.";
            case TicketService.ParticipantOutcome.NotConfigured _ ->
                    "The ticket system is not set up.";
            case TicketService.ParticipantOutcome.Forbidden _ ->
                    "Only ticket staff can manage ticket members.";
            case TicketService.ParticipantOutcome.NotATicket _ ->
                    "Channel is not a ticket channel.";
            case TicketService.ParticipantOutcome.TicketInactive _ ->
                    "This ticket is no longer active.";
            case TicketService.ParticipantOutcome.InvalidTargets(var message) -> message;
            case TicketService.ParticipantOutcome.DiscordFailure(var message) -> message;
            case TicketService.ParticipantOutcome.DiscordUnavailable _ ->
                    "Unable to update ticket permissions on Discord right now. Please try again.";
            case TicketService.ParticipantOutcome.StorageUnavailable(boolean discordUpdated) ->
                    discordUpdated
                            ? "Discord permissions were updated, but saving the change failed. Retry this command to reconcile."
                            : "Unable to update ticket members right now. Please try again.";
        };
    }

    private static String formatMentions(List<String> userIds) {
        return userIds.stream().map(id -> "<@" + id + ">").collect(Collectors.joining(", "));
    }

    record TargetChannel(@Nullable String channelId, boolean foreign) {}
}
