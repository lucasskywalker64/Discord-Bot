package com.github.lucasskywalker64.twitch;

import java.util.Objects;
import java.util.UUID;

public record StreamerBinding(UUID bindingId, UUID accountId, String twitchUserId, String twitchLogin, UUID grantId) {
    public StreamerBinding {
        Objects.requireNonNull(bindingId, "bindingId");
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(twitchUserId, "twitchUserId");
        Objects.requireNonNull(twitchLogin, "twitchLogin");
        Objects.requireNonNull(grantId, "grantId");
    }
}
