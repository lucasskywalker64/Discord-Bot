package com.github.lucasskywalker64.guild.ticket;

import java.util.Objects;

public record PostedPanelView(String guildId, String channelId, String messageId) {
    public PostedPanelView {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(messageId, "messageId");
    }
}
