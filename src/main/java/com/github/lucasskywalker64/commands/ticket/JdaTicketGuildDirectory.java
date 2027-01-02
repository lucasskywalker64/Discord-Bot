package com.github.lucasskywalker64.commands.ticket;

import com.github.lucasskywalker64.guild.ticket.TicketConstants;
import com.github.lucasskywalker64.guild.ticket.TicketGuildDirectory;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;

public final class JdaTicketGuildDirectory implements TicketGuildDirectory {

    private static final Logger log = LoggerFactory.getLogger(JdaTicketGuildDirectory.class);
    static final EnumSet<Permission> SUPPORT_PERMISSIONS = EnumSet.of(
            Permission.VIEW_CHANNEL,
            Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_SEND,
            Permission.MESSAGE_ATTACH_FILES
    );
    static final EnumSet<Permission> BOT_CATEGORY_PERMISSIONS = EnumSet.of(
            Permission.VIEW_CHANNEL,
            Permission.MANAGE_CHANNEL,
            Permission.MESSAGE_SEND,
            Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_ATTACH_FILES,
            Permission.MESSAGE_EMBED_LINKS
    );

    private final Guild guild;
    private final @Nullable Member invokingMember;

    public JdaTicketGuildDirectory(Guild guild, @Nullable Member invokingMember) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.invokingMember = invokingMember;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId) {
        if (!guild.getId().equals(guildId)) {
            return new LookupResult.Absent();
        }
        return new LookupResult.Present(new JdaGuildView(guild, invokingMember));
    }

    @Override
    public ResourceResult createSupportRole(String guildId, @Nullable String expectedApplicationId, String name) {
        try {
            Role role = guild.createRole().setName(name).setMentionable(true).complete();
            return new ResourceResult.Created(role.getId());
        } catch (RuntimeException failure) {
            return mapFailure(failure);
        }
    }

    @Override
    public ResourceResult createCategory(String guildId, @Nullable String expectedApplicationId, String name,
                                         String supportRoleId) {
        try {
            var action = guild.createCategory(name)
                    .addPermissionOverride(guild.getPublicRole(), null, EnumSet.of(Permission.VIEW_CHANNEL))
                    .addRolePermissionOverride(Long.parseUnsignedLong(supportRoleId), SUPPORT_PERMISSIONS, null);
            Member self = guild.getSelfMember();
            if (self != null) {
                action = action.addMemberPermissionOverride(self.getIdLong(), BOT_CATEGORY_PERMISSIONS, null);
            }
            Category category = action.complete();
            return new ResourceResult.Created(category.getId());
        } catch (RuntimeException failure) {
            return mapFailure(failure);
        }
    }

    @Override
    public ResourceResult createLogChannel(String guildId, @Nullable String expectedApplicationId, String categoryId,
                                           String name) {
        try {
            Category category = guild.getCategoryById(categoryId);
            if (category == null) {
                return new ResourceResult.NotFound();
            }
            var channel = category.createTextChannel(name).complete();
            return new ResourceResult.Created(channel.getId());
        } catch (RuntimeException failure) {
            return mapFailure(failure);
        }
    }

    @Override
    public void deleteRole(String guildId, @Nullable String expectedApplicationId, String roleId) {
        try {
            Role role = guild.getRoleById(roleId);
            if (role != null) {
                role.delete().complete();
            }
        } catch (RuntimeException failure) {
            log.warn("Best-effort role deletion failed roleId={}", roleId, failure);
        }
    }

    @Override
    public void deleteChannel(String guildId, @Nullable String expectedApplicationId, String channelId) {
        try {
            var channel = guild.getGuildChannelById(channelId);
            if (channel != null) {
                channel.delete().complete();
            }
        } catch (RuntimeException failure) {
            log.warn("Best-effort channel deletion failed channelId={}", channelId, failure);
        }
    }

    @Override
    public ResourceResult postPanel(String guildId, @Nullable String expectedApplicationId, String channelId,
                                    String title, String description) {
        try {
            var channel = guild.getTextChannelById(channelId);
            if (channel == null) {
                return new ResourceResult.NotFound();
            }
            var embed = new EmbedBuilder()
                    .setTitle(title)
                    .setDescription(description)
                    .setColor(TicketConstants.PANEL_EMBED_COLOR)
                    .build();
            var row = ActionRow.of(Button.primary(
                    TicketConstants.CREATE_TICKET_BUTTON_ID,
                    TicketConstants.CREATE_TICKET_BUTTON_LABEL));
            var message = channel.sendMessageEmbeds(embed).setComponents(row).complete();
            return new ResourceResult.Created(message.getId());
        } catch (RuntimeException failure) {
            return mapFailure(failure);
        }
    }

    private static ResourceResult mapFailure(RuntimeException failure) {
        if (failure instanceof InsufficientPermissionException) {
            return new ResourceResult.MissingPermissions();
        }
        if (failure instanceof ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.MISSING_PERMISSIONS || response == ErrorResponse.MISSING_ACCESS) {
                return new ResourceResult.MissingPermissions();
            }
            if (response == ErrorResponse.UNKNOWN_CHANNEL || response == ErrorResponse.UNKNOWN_ROLE) {
                return new ResourceResult.NotFound();
            }
            if (response == ErrorResponse.UNKNOWN_GUILD) {
                return new ResourceResult.Absent();
            }
        }
        log.warn("Discord ticket resource operation failed", failure);
        return new ResourceResult.Unavailable();
    }

    private record JdaGuildView(Guild guild, @Nullable Member invokingMember) implements GuildView {
        @Override
        public String ownerId() {
            return Long.toUnsignedString(guild.getOwnerIdLong());
        }

        @Override
        public boolean isAdministrator(String discordId) {
            if (invokingMember != null && discordId.equals(invokingMember.getId())) {
                return invokingMember.hasPermission(Permission.ADMINISTRATOR);
            }
            Member member = guild.getMemberById(discordId);
            return member != null && member.hasPermission(Permission.ADMINISTRATOR);
        }

        @Override
        public boolean hasCategory(String categoryId) {
            return guild.getCategoryById(categoryId) != null;
        }

        @Override
        public boolean hasTextChannel(String channelId) {
            return guild.getTextChannelById(channelId) != null;
        }

        @Override
        public boolean hasAssignableRole(String roleId) {
            Role role = guild.getRoleById(roleId);
            return role != null && !role.isPublicRole() && !role.isManaged();
        }

        @Override
        public List<CategoryChannel> categories() {
            return guild.getCategories().stream()
                    .map(c -> new CategoryChannel(c.getId(), c.getName(), c.getPositionRaw()))
                    .sorted(Comparator.comparingInt(CategoryChannel::position)
                            .thenComparing(CategoryChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(CategoryChannel::id))
                    .toList();
        }

        @Override
        public List<TextChannel> textChannels() {
            return guild.getTextChannels().stream()
                    .map(c -> new TextChannel(c.getId(), c.getName(), c.getPositionRaw()))
                    .sorted(Comparator.comparingInt(TextChannel::position)
                            .thenComparing(TextChannel::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(TextChannel::id))
                    .toList();
        }

        @Override
        public List<AssignableRole> roles() {
            return guild.getRoles().stream()
                    .filter(r -> !r.isPublicRole() && !r.isManaged())
                    .map(r -> new AssignableRole(r.getId(), r.getName(), r.getPositionRaw()))
                    .sorted(Comparator.comparingInt(AssignableRole::position).reversed()
                            .thenComparing(AssignableRole::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(AssignableRole::id))
                    .toList();
        }

        @Override
        public List<GuildEmoji> emojis() {
            return guild.getEmojis().stream()
                    .filter(emoji -> emoji.isAvailable())
                    .map(emoji -> new GuildEmoji(emoji.getId(), emoji.getName(), emoji.isAnimated()))
                    .sorted(Comparator.comparing(GuildEmoji::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(GuildEmoji::id))
                    .toList();
        }
    }
}
