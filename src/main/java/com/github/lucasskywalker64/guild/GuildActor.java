package com.github.lucasskywalker64.guild;

import java.util.Objects;
import java.util.UUID;

public sealed interface GuildActor {
    String discordId();

    record Discord(String discordId, UUID enrollment) implements GuildActor {
        public Discord {
            Objects.requireNonNull(discordId, "discordId");
            Objects.requireNonNull(enrollment, "enrollment");
        }
    }

    record Dashboard(UUID accountId, String discordId, String sessionId, long loginVersion) implements GuildActor {
        public Dashboard {
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(discordId, "discordId");
            Objects.requireNonNull(sessionId, "sessionId");
        }
    }
}
