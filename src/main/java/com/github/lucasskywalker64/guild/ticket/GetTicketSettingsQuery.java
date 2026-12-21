package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.GuildActor;

import java.util.Objects;

public record GetTicketSettingsQuery(GuildActor actor, String guildId) {
    public GetTicketSettingsQuery {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
    }
}
