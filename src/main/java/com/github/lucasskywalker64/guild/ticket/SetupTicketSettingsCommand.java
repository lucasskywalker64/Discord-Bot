package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.GuildActor;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

public record SetupTicketSettingsCommand(
        GuildActor actor,
        String guildId,
        UUID expectedEnrollment,
        @Nullable String categoryId,
        @Nullable String supportRoleId,
        @Nullable String logChannelId,
        @Nullable Integer maxOpenTicketsPerUser,
        @Nullable Integer autoCloseAfterHours,
        @Nullable String introMessage,
        @Nullable String panelTitle,
        @Nullable String panelDescription
) {
    public SetupTicketSettingsCommand {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
    }
}
