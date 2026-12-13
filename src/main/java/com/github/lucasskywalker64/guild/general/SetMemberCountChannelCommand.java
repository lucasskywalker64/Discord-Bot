package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.GuildActor;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

public record SetMemberCountChannelCommand(GuildActor actor, String guildId, UUID expectedEnrollment,
                                           @Nullable String channelId) {
    public SetMemberCountChannelCommand {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
    }
}
