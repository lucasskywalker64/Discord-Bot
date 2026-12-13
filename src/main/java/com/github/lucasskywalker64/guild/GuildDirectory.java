package com.github.lucasskywalker64.guild;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public interface GuildDirectory {
    LookupResult inspect(String guildId, @Nullable String expectedApplicationId);

    record VoiceChannel(String id, String name, int position) {
        public VoiceChannel {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
        }
    }

    interface GuildView {
        String ownerId();

        boolean hasVoiceChannel(String channelId);

        List<VoiceChannel> voiceChannels();
    }

    sealed interface LookupResult {
        record Present(GuildView guild) implements LookupResult {
            public Present {
                Objects.requireNonNull(guild, "guild");
            }
        }

        record Absent() implements LookupResult {}

        record Unavailable() implements LookupResult {}
    }
}
