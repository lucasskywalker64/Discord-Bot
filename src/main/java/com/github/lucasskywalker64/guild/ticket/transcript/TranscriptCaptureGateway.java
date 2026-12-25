package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Set;

public interface TranscriptCaptureGateway {

    CaptureOutcome capture(String guildId, String channelId, int ticketNumber);

    sealed interface CaptureOutcome {

        record Captured(
                String channelName,
                @Nullable String guildOwnerId,
                @Nullable String botUserId,
                List<TranscriptSnapshot.Message> messages,
                Set<String> channelViewerIds
        ) implements CaptureOutcome {
            public Captured {
                Objects.requireNonNull(channelName, "channelName");
                messages = messages == null ? List.of() : List.copyOf(messages);
                channelViewerIds = channelViewerIds == null ? Set.of() : Set.copyOf(channelViewerIds);
            }
        }

        record Failed(String reason) implements CaptureOutcome {
            public Failed {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }
}
