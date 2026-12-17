package com.github.lucasskywalker64.twitch;

import java.util.UUID;

public interface TwitchGrantConsumer {
    boolean isGrantInUse(UUID grantId);
}
