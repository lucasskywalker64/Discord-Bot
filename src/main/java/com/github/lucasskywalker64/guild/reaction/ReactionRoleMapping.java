package com.github.lucasskywalker64.guild.reaction;

import java.time.Instant;
import java.util.Objects;

public record ReactionRoleMapping(
        String guildId,
        String roleId,
        String roleName,
        String channelId,
        String messageId,
        String emoji,
        Instant createdAt
) {
    public ReactionRoleMapping {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(roleId, "roleId");
        Objects.requireNonNull(roleName, "roleName");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(emoji, "emoji");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
