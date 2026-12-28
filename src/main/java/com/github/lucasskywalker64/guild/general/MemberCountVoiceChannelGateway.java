package com.github.lucasskywalker64.guild.general;

import java.time.Duration;

public interface MemberCountVoiceChannelGateway {

    RenameResult rename(String channelId, Duration timeout);

    sealed interface RenameResult {
        record Renamed(int memberCount) implements RenameResult {}

        record Unchanged(int memberCount) implements RenameResult {}

        record MissingChannel() implements RenameResult {}

        record MissingPermission() implements RenameResult {}

        record RateLimited() implements RenameResult {}

        record Failed() implements RenameResult {}
    }
}
