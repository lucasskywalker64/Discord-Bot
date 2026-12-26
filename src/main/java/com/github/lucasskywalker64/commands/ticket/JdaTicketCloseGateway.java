package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketCloseActor;
import com.github.lucasskywalker64.guild.ticket.TicketCloseGateway;
import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketRecord;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.internal.requests.restaction.AuditableRestActionImpl;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class JdaTicketCloseGateway implements TicketCloseGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaTicketCloseGateway.class);
    private static final String TRANSCRIPT_BUTTON_LABEL = "View Online Transcript";

    private final Guild guild;
    private final ChannelDeleter channelDeleter;

    public JdaTicketCloseGateway(Guild guild) {
        this(guild, JdaTicketCloseGateway::defaultDeleteChannel);
    }

    JdaTicketCloseGateway(Guild guild, ChannelDeleter channelDeleter) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.channelDeleter = Objects.requireNonNull(channelDeleter, "channelDeleter");
    }

    @Override
    public void logTicketClosed(String logChannelId, TicketRecord ticket,
                                @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {
        TextChannel logChannel = guild.getTextChannelById(logChannelId);
        if (logChannel == null) {
            log.warn("Ticket log channel {} not found in guild {}", logChannelId, guild.getId());
            return;
        }
        MessageEmbed embed = buildCloseEmbed(ticket, channelAlreadyDeleted);
        attachTranscriptButton(logChannel.sendMessageEmbeds(embed), transcriptUrl, channelAlreadyDeleted)
                .timeout(TicketConstants.CLOSE_ACTION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .complete();
    }

    @Override
    public void sendOpenerCloseDm(TicketRecord ticket, @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {
        var jda = guild.getJDA();
        if (jda == null) {
            return;
        }
        long timeoutMs = TicketConstants.CLOSE_ACTION_TIMEOUT.toMillis();
        User user;
        try {
            user = jda.retrieveUserById(ticket.openerId())
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
        } catch (ErrorResponseException err) {
            if (err.getErrorResponse() == ErrorResponse.UNKNOWN_USER) {
                log.info("Skipping ticket close DM; user {} not found", ticket.openerId());
                return;
            }
            throw err;
        }
        if (user == null) {
            return;
        }
        MessageEmbed embed = buildCloseEmbed(ticket, channelAlreadyDeleted);
        try {
            var privateChannel = user.openPrivateChannel()
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
            attachTranscriptButton(privateChannel.sendMessageEmbeds(embed), transcriptUrl, channelAlreadyDeleted)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
        } catch (ErrorResponseException err) {
            if (err.getErrorResponse() == ErrorResponse.CANNOT_SEND_TO_USER) {
                log.info("Skipping ticket close DM; user {} does not accept DMs", ticket.openerId());
                return;
            }
            throw err;
        }
    }

    private static net.dv8tion.jda.api.requests.restaction.MessageCreateAction attachTranscriptButton(
            net.dv8tion.jda.api.requests.restaction.MessageCreateAction action,
            @Nullable String transcriptUrl, boolean channelAlreadyDeleted) {
        if (transcriptUrl != null && !channelAlreadyDeleted) {
            return action.setComponents(ActionRow.of(Button.link(transcriptUrl, TRANSCRIPT_BUTTON_LABEL)));
        }
        return action;
    }

    @Override
    public ChannelDeleteResult deleteTicketChannel(String channelId) {
        long timeoutMs = TicketConstants.CLOSE_ACTION_TIMEOUT.toMillis();
        try {
            channelDeleter.delete(guild, channelId)
                    .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .complete();
            return new ChannelDeleteResult.Deleted();
        } catch (InsufficientPermissionException _) {
            return new ChannelDeleteResult.MissingPermissions();
        } catch (ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.UNKNOWN_CHANNEL) {
                return new ChannelDeleteResult.AlreadyAbsent();
            }
            if (response == ErrorResponse.MISSING_PERMISSIONS || response == ErrorResponse.MISSING_ACCESS) {
                return new ChannelDeleteResult.MissingPermissions();
            }
            log.warn("Discord error deleting ticket channel guildId={} channelId={}", guild.getId(), channelId, err);
            return new ChannelDeleteResult.Unavailable();
        } catch (RuntimeException failure) {
            log.warn("Failed deleting ticket channel guildId={} channelId={}", guild.getId(), channelId, failure);
            return new ChannelDeleteResult.Unavailable();
        }
    }

    static MessageEmbed buildCloseEmbed(TicketRecord ticket, boolean channelAlreadyDeleted) {
        var builder = new EmbedBuilder()
                .setTitle("Ticket Closed")
                .setColor(TicketConstants.CLOSE_EMBED_COLOR)
                .addField("Ticket ID", "#" + ticket.ticketNumber(), true)
                .addField("Created By", "<@" + ticket.openerId() + ">", true)
                .addField("Closed By", ticket.closerId() == null ? "Automatic" : "<@" + ticket.closerId() + ">", true)
                .addField("Created At", "<t:" + ticket.createdAt().getEpochSecond() + ":F>", true)
                .addField("Claimed By", ticket.claimerId() == null ? "Not claimed" : "<@" + ticket.claimerId() + ">", true)
                .addBlankField(true)
                .addField("Reason", ticket.closeReason() == null ? "No reason specified" : ticket.closeReason(), false);
        if (channelAlreadyDeleted) {
            builder.setDescription(
                    "The ticket channel was already deleted on Discord before a transcript could be captured.");
        }
        return builder.build();
    }

    static TicketCloseActor closeActorFrom(Guild guild, String userId,
                                           @Nullable Member member, @Nullable GuildChannel channel) {
        if (member == null) {
            return new TicketCloseActor(userId, false, false, Set.of(), false);
        }
        boolean owner = member.isOwner() || guild.getOwnerIdLong() == Long.parseUnsignedLong(userId);
        boolean admin = member.hasPermission(Permission.ADMINISTRATOR);
        Set<String> roleIds = member.getRoles().stream()
                .map(Role::getId)
                .collect(Collectors.toUnmodifiableSet());
        boolean canView = channel instanceof IPermissionContainer permChannel
                && member.hasPermission(permChannel, Permission.VIEW_CHANNEL);
        return new TicketCloseActor(userId, owner, admin, roleIds, canView);
    }

    static RestAction<Void> defaultDeleteChannel(Guild guild, String channelId) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel != null) {
            return channel.delete();
        }
        return new AuditableRestActionImpl<>(
                guild.getJDA(),
                Route.Channels.DELETE_CHANNEL.compile(channelId));
    }

    @FunctionalInterface
    interface ChannelDeleter {
        RestAction<Void> delete(Guild guild, String channelId);
    }
}
