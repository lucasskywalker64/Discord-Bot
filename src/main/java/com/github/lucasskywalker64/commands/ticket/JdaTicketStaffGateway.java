package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketStaffActor;
import com.github.lucasskywalker64.guild.ticket.TicketStaffGateway;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.ActionComponent;
import net.dv8tion.jda.api.components.Component;
import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import net.dv8tion.jda.api.components.MessageTopLevelComponentUnion;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.actionrow.ActionRowChildComponent;
import net.dv8tion.jda.api.components.actionrow.ActionRowChildComponentUnion;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.managers.channel.concrete.TextChannelManager;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class JdaTicketStaffGateway implements TicketStaffGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaTicketStaffGateway.class);

    private final Guild guild;
    private final @Nullable Message sourceMessage;
    private final @Nullable InteractionHook hook;

    public JdaTicketStaffGateway(Guild guild) {
        this(guild, null, null);
    }

    public JdaTicketStaffGateway(Guild guild, @Nullable Message sourceMessage, @Nullable InteractionHook hook) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.sourceMessage = sourceMessage;
        this.hook = hook;
    }

    static TicketStaffActor actorFrom(Guild guild, String userId, @Nullable Member member) {
        if (member == null) {
            return new TicketStaffActor(userId, false, false, Set.of());
        }
        boolean owner = member.isOwner() || guild.getOwnerIdLong() == Long.parseUnsignedLong(userId);
        boolean admin = member.hasPermission(Permission.ADMINISTRATOR);
        Set<String> roleIds = member.getRoles().stream()
                .map(Role::getId)
                .collect(Collectors.toUnmodifiableSet());
        return new TicketStaffActor(userId, owner, admin, roleIds);
    }

    static RemovalResult removeClaimButtonComponents(List<? extends MessageTopLevelComponent> existing,
                                                     String buttonId) {
        List<MessageTopLevelComponent> updated = new ArrayList<>();
        boolean removed = false;
        for (MessageTopLevelComponent component : existing) {
            ActionRow row = asActionRow(component);
            if (row == null) {
                updated.add(component);
                continue;
            }
            List<ActionRowChildComponent> remaining = new ArrayList<>();
            for (ActionRowChildComponent child : row.getComponents()) {
                if (hasCustomId(child, buttonId)) {
                    removed = true;
                } else {
                    remaining.add(child);
                }
            }
            if (!remaining.isEmpty()) {
                updated.add(ActionRow.of(remaining));
            }
        }
        return new RemovalResult(List.copyOf(updated), removed);
    }

    @Override
    public @Nullable String botUserId() {
        Member self = guild.getSelfMember();
        return self == null ? null : self.getId();
    }

    @Override
    public boolean removeClaimButton() {
        if (sourceMessage == null) {
            return false;
        }
        RemovalResult removal = removeClaimButtonComponents(
                sourceMessage.getComponents(), TicketConstants.CLAIM_TICKET_BUTTON_ID);
        if (!removal.removed()) {
            return true;
        }
        long timeoutMs = TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis();
        try {
            if (hook != null) {
                hook.editOriginalComponents(removal.components())
                        .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .complete();
            } else {
                sourceMessage.editMessageComponents(removal.components())
                        .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .complete();
            }
            return true;
        } catch (RuntimeException failure) {
            log.warn("Failed removing claim button guildId={} messageId={}",
                    guild.getId(), sourceMessage.getId(), failure);
            return false;
        }
    }

    @Override
    public void postClaimNotice(String channelId, String claimerId) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            throw new IllegalStateException("Ticket channel not found: " + channelId);
        }
        var embed = new EmbedBuilder()
                .setTitle("Ticket Claimed")
                .setColor(TicketConstants.TICKET_EMBED_COLOR)
                .setDescription("Your ticket will be handled by <@" + claimerId + ">.")
                .build();
        channel.sendMessageEmbeds(embed)
                .timeout(TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                .complete();
    }

    @Override
    public MemberResolution resolveAddTargets(List<String> userIds) {
        List<String> missing = new ArrayList<>();
        List<String> bots = new ArrayList<>();
        long timeoutMs = TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis();

        for (String userId : userIds) {
            Member member = guild.getMemberById(userId);
            if (member == null) {
                try {
                    member = guild.retrieveMemberById(userId)
                            .timeout(timeoutMs, TimeUnit.MILLISECONDS)
                            .complete();
                } catch (ErrorResponseException err) {
                    ErrorResponse response = err.getErrorResponse();
                    if (response == ErrorResponse.UNKNOWN_MEMBER || response == ErrorResponse.UNKNOWN_USER) {
                        missing.add(userId);
                        continue;
                    }
                    log.warn("Discord error retrieving member guildId={} userId={}", guild.getId(), userId, err);
                    return new MemberResolution.DiscordUnavailable();
                } catch (RuntimeException failure) {
                    log.warn("Failed retrieving member guildId={} userId={}", guild.getId(), userId, failure);
                    return new MemberResolution.DiscordUnavailable();
                }
            }
            if (member == null) {
                missing.add(userId);
                continue;
            }
            if (member.getUser().isBot()) {
                bots.add(userId);
            }
        }
        if (!missing.isEmpty() || !bots.isEmpty()) {
            return new MemberResolution.InvalidTargets(List.copyOf(missing), List.copyOf(bots));
        }
        return new MemberResolution.AllValid();
    }

    @Override
    public RemoveTargetCheck checkRemoveTargets(String channelId, List<String> userIds) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return new RemoveTargetCheck.ChannelMissing();
        }
        Set<Long> roleOverrideIds = new HashSet<>();
        for (var override : channel.getRolePermissionOverrides()) {
            roleOverrideIds.add(override.getIdLong());
        }
        List<String> protectedRoles = new ArrayList<>();
        for (String userId : userIds) {
            long idLong = Long.parseUnsignedLong(userId);
            if (guild.getRoleById(userId) != null || roleOverrideIds.contains(idLong)) {
                protectedRoles.add(userId);
            }
        }
        return protectedRoles.isEmpty()
                ? new RemoveTargetCheck.Valid()
                : new RemoveTargetCheck.ProtectedRoles(List.copyOf(protectedRoles));
    }

    @Override
    public PermissionUpdateResult addParticipantOverrides(String channelId, List<String> userIds) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return new PermissionUpdateResult.ChannelMissing();
        }
        try {
            TextChannelManager manager = channel.getManager();
            for (String userId : userIds) {
                manager = manager.putMemberPermissionOverride(
                        Long.parseUnsignedLong(userId), JdaTicketGateway.PARTICIPANT_PERMISSIONS, null);
            }
            manager.timeout(TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).complete();
            return new PermissionUpdateResult.Updated();
        } catch (RuntimeException failure) {
            return mapPermissionFailure(channelId, failure);
        }
    }

    @Override
    public PermissionUpdateResult removeParticipantOverrides(String channelId, List<String> userIds) {
        TextChannel channel = guild.getTextChannelById(channelId);
        if (channel == null) {
            return new PermissionUpdateResult.ChannelMissing();
        }
        try {
            TextChannelManager manager = channel.getManager();
            for (String userId : userIds) {
                manager = manager.removePermissionOverride(Long.parseUnsignedLong(userId));
            }
            manager.timeout(TicketConstants.PERMISSION_UPDATE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).complete();
            return new PermissionUpdateResult.Updated();
        } catch (RuntimeException failure) {
            return mapPermissionFailure(channelId, failure);
        }
    }

    private PermissionUpdateResult mapPermissionFailure(String channelId, RuntimeException failure) {
        if (failure instanceof InsufficientPermissionException) {
            return new PermissionUpdateResult.MissingPermissions();
        }
        if (failure instanceof ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.MISSING_PERMISSIONS || response == ErrorResponse.MISSING_ACCESS) {
                return new PermissionUpdateResult.MissingPermissions();
            }
            if (response == ErrorResponse.UNKNOWN_CHANNEL) {
                return new PermissionUpdateResult.ChannelMissing();
            }
        }
        log.warn("Failed updating ticket channel overrides guildId={} channelId={}",
                guild.getId(), channelId, failure);
        return new PermissionUpdateResult.Unavailable();
    }

    private static @Nullable ActionRow asActionRow(MessageTopLevelComponent component) {
        if (component instanceof ActionRow row) {
            return row;
        }
        if (component instanceof MessageTopLevelComponentUnion union && union.getType() == Component.Type.ACTION_ROW) {
            return union.asActionRow();
        }
        return null;
    }

    private static boolean hasCustomId(ActionRowChildComponent child, String buttonId) {
        if (child instanceof ActionComponent action) {
            return buttonId.equals(action.getCustomId());
        }
        if (child instanceof ActionRowChildComponentUnion union && union.getType() == Component.Type.BUTTON) {
            return buttonId.equals(union.asButton().getCustomId());
        }
        return false;
    }

    record RemovalResult(List<MessageTopLevelComponent> components, boolean removed) {}
}
