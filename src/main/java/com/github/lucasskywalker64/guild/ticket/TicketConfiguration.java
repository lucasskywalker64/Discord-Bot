package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

public record TicketConfiguration(
        String guildId,
        String categoryId,
        String supportRoleId,
        String logChannelId,
        int maxOpenTicketsPerUser,
        int autoCloseAfterHours,
        @Nullable String introMessage,
        @Nullable String panelTitle,
        @Nullable String panelDescription,
        int version
) {
    public TicketConfiguration {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(categoryId, "categoryId");
        Objects.requireNonNull(supportRoleId, "supportRoleId");
        Objects.requireNonNull(logChannelId, "logChannelId");
    }
}
