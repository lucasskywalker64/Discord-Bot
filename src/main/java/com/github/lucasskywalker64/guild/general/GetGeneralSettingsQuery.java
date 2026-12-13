package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.GuildActor;

import java.util.Objects;

public record GetGeneralSettingsQuery(GuildActor actor, String guildId) {
    public GetGeneralSettingsQuery {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
    }
}
