package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.GuildActor;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

public record UpdateTicketSettingsCommand(
        GuildActor actor,
        String guildId,
        UUID expectedEnrollment,
        @Nullable Integer expectedVersion,
        @Nullable String categoryId,
        @Nullable String supportRoleId,
        @Nullable String logChannelId,
        @Nullable Integer maxOpenTicketsPerUser,
        @Nullable Integer autoCloseAfterHours,
        boolean introMessageSpecified,
        @Nullable String introMessage,
        boolean panelTitleSpecified,
        @Nullable String panelTitle,
        boolean panelDescriptionSpecified,
        @Nullable String panelDescription
) {
    public UpdateTicketSettingsCommand {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
    }
}
