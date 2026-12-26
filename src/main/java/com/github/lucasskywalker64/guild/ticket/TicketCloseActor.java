package com.github.lucasskywalker64.guild.ticket;

import java.util.Objects;
import java.util.Set;

public record TicketCloseActor(
        String userId,
        boolean guildOwner,
        boolean administrator,
        Set<String> roleIds,
        boolean canViewChannel
) {
    public TicketCloseActor {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(roleIds, "roleIds");
        roleIds = Set.copyOf(roleIds);
    }

    public boolean isTicketStaff(String supportRoleId) {
        Objects.requireNonNull(supportRoleId, "supportRoleId");
        return guildOwner || administrator || roleIds.contains(supportRoleId);
    }
}
