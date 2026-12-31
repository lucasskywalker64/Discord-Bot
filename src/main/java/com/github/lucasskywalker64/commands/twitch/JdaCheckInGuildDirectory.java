package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.twitch.checkin.CheckInGuildDirectory;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

public final class JdaCheckInGuildDirectory implements CheckInGuildDirectory {

    private final Guild guild;
    private final @Nullable Member invokingMember;

    public JdaCheckInGuildDirectory(Guild guild, @Nullable Member invokingMember) {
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
    }
}
