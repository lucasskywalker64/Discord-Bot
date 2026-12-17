package com.github.lucasskywalker64.twitch;

import java.time.Instant;
import java.util.Objects;
import java.util.Set;

public record VerifiedTwitchGrant(String clientId, String userId, String login, String accessToken,
                                  String refreshToken, Instant expiresAt, Set<String> scopes) {
    public VerifiedTwitchGrant {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(login, "login");
        Objects.requireNonNull(accessToken, "accessToken");
        Objects.requireNonNull(refreshToken, "refreshToken");
        Objects.requireNonNull(expiresAt, "expiresAt");
        scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes"));
    }

    @Override
    public String toString() {
        return "VerifiedTwitchGrant[userId=" + userId + ", login=" + login + ", expiresAt=" + expiresAt
                + ", scopes=" + scopes + "]";
    }
}
