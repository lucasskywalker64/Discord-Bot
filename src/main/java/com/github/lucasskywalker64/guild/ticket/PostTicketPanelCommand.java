package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.GuildActor;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

public record PostTicketPanelCommand(
        GuildActor actor,
        String guildId,
        UUID expectedEnrollment,
        String channelId,
        @Nullable String titleOverride,
        @Nullable String descriptionOverride
) {
    public PostTicketPanelCommand {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
        Objects.requireNonNull(channelId, "channelId");
    }
}
