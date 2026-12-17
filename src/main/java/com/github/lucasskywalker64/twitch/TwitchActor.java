package com.github.lucasskywalker64.twitch;

import java.util.Objects;
import java.util.UUID;

public record TwitchActor(UUID accountId, String discordId, String sessionId, long loginVersion) {
    public TwitchActor {
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(discordId, "discordId");
        Objects.requireNonNull(sessionId, "sessionId");
    }
}
