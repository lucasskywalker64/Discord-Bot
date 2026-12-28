package com.github.lucasskywalker64.commands;

import com.github.lucasskywalker64.guild.NotificationGuildDirectory;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public final class JdaNotificationGuildDirectory implements NotificationGuildDirectory {

    private final Guild guild;
    private final @Nullable Member invokingMember;

    public JdaNotificationGuildDirectory(Guild guild, @Nullable Member invokingMember) {
        this.guild = Objects.requireNonNull(guild, "guild");
        this.invokingMember = invokingMember;
    }

    @Override
    public LookupResult inspect(String guildId, @Nullable String expectedApplicationId, boolean includePublicThreads) {
        if (!guild.getId().equals(guildId)) {
            return new LookupResult.Absent();
        }
        return new LookupResult.Present(new JdaGuildView(guild, invokingMember, includePublicThreads));
    }

    private record JdaGuildView(Guild guild, @Nullable Member invokingMember, boolean includePublicThreads) implements GuildView {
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
        public boolean hasNotificationChannel(String channelId) {
            if (guild.getTextChannelById(channelId) != null || guild.getNewsChannelById(channelId) != null) return true;
            var thread = includePublicThreads ? guild.getThreadChannelById(channelId) : null;
            return isActivePublicThread(thread);
        }

        @Override
        public boolean hasPingRole(String roleId) {
            if (guild.getId().equals(roleId)) {
                return true;
            }
            Role role = guild.getRoleById(roleId);
            return role != null && !role.isManaged();
        }

        @Override
        public List<NotificationChannel> channels() {
            var list = new ArrayList<NotificationChannel>();
            for (var text : guild.getTextChannels()) {
                list.add(new NotificationChannel(text.getId(), text.getName(), text.getPositionRaw(), false));
            }
            for (var news : guild.getNewsChannels()) {
                list.add(new NotificationChannel(news.getId(), news.getName(), news.getPositionRaw(), true));
            }
            if (includePublicThreads) {
                for (var thread : guild.getThreadChannels()) {
                    if (isActivePublicThread(thread)) {
                        list.add(new NotificationChannel(thread.getId(), thread.getName(), Integer.MAX_VALUE, false));
                    }
                }
            }
            list.sort(Comparator.comparingInt(NotificationChannel::position)
                    .thenComparing(NotificationChannel::name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(NotificationChannel::id));
            return List.copyOf(list);
        }

        private static boolean isActivePublicThread(@Nullable ThreadChannel thread) {
            return thread != null && thread.getType() == ChannelType.GUILD_PUBLIC_THREAD && !thread.isArchived();
        }

        @Override
        public List<PingRole> roles() {
            var list = new ArrayList<PingRole>();
            Role everyone = guild.getPublicRole();
            list.add(new PingRole(everyone.getId(), "@everyone", Integer.MAX_VALUE, true));
            guild.getRoles().stream()
                    .filter(r -> !r.isPublicRole() && !r.isManaged())
                    .map(r -> new PingRole(r.getId(), r.getName(), r.getPositionRaw(), false))
                    .sorted(Comparator.comparingInt(PingRole::position).reversed()
                            .thenComparing(PingRole::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(PingRole::id))
                    .forEach(list::add);
            return List.copyOf(list);
        }

        @Override
        public List<GuildEmoji> emojis() {
            return guild.getEmojis().stream()
                    .filter(e -> e.isAvailable() && !e.getName().isBlank())
                    .map(e -> new GuildEmoji(e.getId(), e.getName(), e.isAnimated()))
                    .sorted(Comparator.comparing(GuildEmoji::name, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(GuildEmoji::id))
                    .toList();
        }
    }
}
