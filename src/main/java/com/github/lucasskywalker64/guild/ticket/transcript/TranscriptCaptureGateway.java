package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

public interface TranscriptCaptureGateway {

    default CaptureOutcome capture(String guildId, String channelId, int ticketNumber) {
        return capture(guildId, channelId, ticketNumber, null);
    }

    CaptureOutcome capture(String guildId, String channelId, int ticketNumber, @Nullable Instant cutoffAt);

    default CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                   @Nullable Instant cutoffAt, BooleanSupplier keepAlive) {
        return capture(guildId, channelId, ticketNumber, cutoffAt);
    }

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

        record ChannelMissing() implements CaptureOutcome {
        }

        record Aborted() implements CaptureOutcome {
        }

        record Failed(String reason) implements CaptureOutcome {
            public Failed {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }
}
