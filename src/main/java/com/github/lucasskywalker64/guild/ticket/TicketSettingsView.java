package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record TicketSettingsView(
        String guildId,
        UUID enrollment,
        @Nullable TicketConfiguration configuration,
        boolean categoryMissing,
        boolean supportRoleMissing,
        boolean logChannelMissing,
        List<TicketGuildDirectory.CategoryChannel> categories,
        List<TicketGuildDirectory.TextChannel> textChannels,
        List<TicketGuildDirectory.AssignableRole> roles,
        List<TicketGuildDirectory.GuildEmoji> emojis
) {
    public TicketSettingsView {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(enrollment, "enrollment");
        categories = List.copyOf(categories);
        textChannels = List.copyOf(textChannels);
        roles = List.copyOf(roles);
        emojis = List.copyOf(emojis);
    }

    public boolean configured() {
        return configuration != null;
    }
}
