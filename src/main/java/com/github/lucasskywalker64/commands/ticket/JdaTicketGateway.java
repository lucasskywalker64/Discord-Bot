package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketDiscordGateway;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class JdaTicketGateway implements TicketDiscordGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaTicketGateway.class);
    private static final int INTRO_HISTORY_LOOKBACK = 25;
    static final EnumSet<Permission> PARTICIPANT_PERMISSIONS = EnumSet.of(
            Permission.VIEW_CHANNEL,
            Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_SEND,
            Permission.MESSAGE_ATTACH_FILES
    );
    static final EnumSet<Permission> BOT_PERMISSIONS = EnumSet.of(
            Permission.VIEW_CHANNEL,
            Permission.MANAGE_CHANNEL,
            Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_SEND,
            Permission.MESSAGE_ATTACH_FILES,
            Permission.MESSAGE_EMBED_LINKS
    );

    private final Guild guild;

    public JdaTicketGateway(Guild guild) {
        this.guild = Objects.requireNonNull(guild, "guild");
    }

    @Override
    public boolean hasCategory(String categoryId) {
        return guild.getCategoryById(categoryId) != null;
    }

    @Override
    public boolean hasSupportRole(String supportRoleId) {
        Role role = guild.getRoleById(supportRoleId);
        return role != null && !role.isPublicRole() && !role.isManaged();
    }

    @Override
    public boolean hasTextChannel(String channelId) {
        return guild.getTextChannelById(channelId) != null;
    }

    @Override
    public Optional<String> findCorrelatedChannel(String categoryId, String channelName,
                                                  UUID correlationId, String openerId) {
        String topicMarker = TicketConstants.correlationTopic(correlationId);
        List<TextChannel> channels = guild.getTextChannels();
        for (TextChannel channel : channels) {
            String topic = channel.getTopic();
            if (topic != null && topic.contains(topicMarker)) {
                return Optional.of(channel.getId());
            }
        }
        long openerIdLong = Long.parseUnsignedLong(openerId);
        for (TextChannel channel : channels) {
            if (!channelName.equals(channel.getName())) {
                continue;
            }
            if (!categoryId.equals(channel.getParentCategoryId())) {
                continue;
            }
            boolean hasOpenerOverride = channel.getMemberPermissionOverrides().stream()
                    .anyMatch(override -> override.getIdLong() == openerIdLong
                            && override.getAllowed().contains(Permission.VIEW_CHANNEL));
            if (hasOpenerOverride) {
                return Optional.of(channel.getId());
            }
        }
        return Optional.empty();
    }

    @Override
    public ChannelCreateResult createTicketChannel(String categoryId, String channelName,
                                                   UUID correlationId, String openerId, String supportRoleId) {
        Category category = guild.getCategoryById(categoryId);
        if (category == null) {
            return new ChannelCreateResult.DefiniteFailure(
                    "The configured ticket category is no longer available. Ask a Discord administrator to update ticket settings.");
        }
        try {
            var action = category.createTextChannel(channelName)
                    .clearPermissionOverrides()
                    .setTopic(TicketConstants.correlationTopic(correlationId))
                    .addPermissionOverride(guild.getPublicRole(), null, EnumSet.of(Permission.VIEW_CHANNEL))
                    .addMemberPermissionOverride(Long.parseUnsignedLong(openerId), PARTICIPANT_PERMISSIONS, null)
                    .addRolePermissionOverride(Long.parseUnsignedLong(supportRoleId), PARTICIPANT_PERMISSIONS, null);
            Member self = guild.getSelfMember();
            if (self != null) {
                action = action.addMemberPermissionOverride(self.getIdLong(), BOT_PERMISSIONS, null);
            }
            TextChannel created = action
                    .timeout(TicketConstants.CHANNEL_CREATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                    .complete();
            return new ChannelCreateResult.Created(created.getId());
        } catch (InsufficientPermissionException _) {
            return new ChannelCreateResult.DefiniteFailure(
                    "The bot lacks Discord permissions to create ticket channels. Ask a Discord administrator to check permissions.");
        } catch (ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.MISSING_PERMISSIONS
                    || response == ErrorResponse.MISSING_ACCESS
                    || response == ErrorResponse.UNKNOWN_CHANNEL
                    || response == ErrorResponse.UNKNOWN_ROLE
                    || response == ErrorResponse.MAX_CHANNELS
                    || response == ErrorResponse.INVALID_FORM_BODY) {
                return new ChannelCreateResult.DefiniteFailure(
                        "Unable to create the ticket channel due to Discord permissions or channel limits. Ask a Discord administrator to check ticket settings.");
            }
            log.warn("Ambiguous Discord error creating ticket channel guildId={} name={}",
                    guild.getId(), channelName, err);
            return new ChannelCreateResult.AmbiguousFailure();
        } catch (RuntimeException failure) {
            log.warn("Ambiguous error creating ticket channel guildId={} name={}",
                    guild.getId(), channelName, failure);
            return new ChannelCreateResult.AmbiguousFailure();
        }
    }

    @Override
    public IntroPostResult ensureIntroPosted(String channelId, String openerId,
                                             String supportRoleId, String introDescription) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return new IntroPostResult.Failed();
        }
        try {
            Member self = guild.getSelfMember();
            long selfId = self == null ? -1L : self.getIdLong();
            long openerIdLong = Long.parseUnsignedLong(openerId);
            boolean alreadyPosted = false;
            boolean openerMessaged = false;
            var historyAction = channel.getHistoryFromBeginning(INTRO_HISTORY_LOOKBACK);
            if (historyAction != null) {
                var history = historyAction.complete();
                List<Message> initial = history == null ? List.of() : history.getRetrievedHistory();
                for (Message msg : initial) {
                    var author = msg.getAuthor();
                    if (author == null) {
                        continue;
                    }
                    if (selfId != -1L && author.getIdLong() == selfId && !msg.getEmbeds().isEmpty()) {
                        alreadyPosted = true;
                    }
                    var msgType = msg.getType();
                    boolean isSystem = msgType != null && msgType.isSystem();
                    if (!author.isBot() && !msg.isWebhookMessage() && !isSystem && author.getIdLong() == openerIdLong) {
                        openerMessaged = true;
                    }
                }
            }
            if (!alreadyPosted) {
                var embed = new EmbedBuilder()
                        .setColor(TicketConstants.TICKET_EMBED_COLOR)
                        .setDescription(introDescription)
                        .build();
                var row = ActionRow.of(
                        Button.danger(
                                TicketConstants.CLOSE_TICKET_BUTTON_ID,
                                TicketConstants.CLOSE_TICKET_BUTTON_LABEL),
                        Button.success(
                                TicketConstants.CLAIM_TICKET_BUTTON_ID,
                                TicketConstants.CLAIM_TICKET_BUTTON_LABEL));
                channel.sendMessage("-# ||<@&" + supportRoleId + ">||")
                        .setEmbeds(embed)
                        .setComponents(row)
                        .complete();
            }
            return new IntroPostResult.Posted(openerMessaged);
        } catch (RuntimeException failure) {
            log.warn("Failed posting ticket intro guildId={} channelId={}", guild.getId(), channelId, failure);
            return new IntroPostResult.Failed();
        }
    }

    @Override
    public void deleteChannelBestEffort(String channelId) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return;
        }
        try {
            channel.delete().complete();
        } catch (RuntimeException failure) {
            log.warn("Best-effort cleanup failed for duplicate ticket channel guildId={} channelId={}",
                    guild.getId(), channelId, failure);
        }
    }

    @Override
    public void logTicketCreated(String logChannelId, int ticketNumber, String openerId) {
        TextChannel logChannel = guild.getTextChannelById(logChannelId);
        if (logChannel == null) {
            log.warn("Ticket log channel {} not found in guild {}", logChannelId, guild.getId());
            return;
        }
        var embed = new EmbedBuilder()
                .setTitle("Ticket Created")
                .setColor(TicketConstants.TICKET_EMBED_COLOR)
                .addField("Ticket ID", String.valueOf(ticketNumber), true)
                .addField("Created By", "<@" + openerId + ">", true)
                .build();
        try {
            logChannel.sendMessageEmbeds(embed).complete();
        } catch (RuntimeException failure) {
            log.warn("Failed sending ticket created log guildId={} logChannelId={}",
                    guild.getId(), logChannelId, failure);
        }
    }
}
