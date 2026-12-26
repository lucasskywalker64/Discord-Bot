package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

public interface TranscriptCaptureGateway {

    default CaptureOutcome capture(String guildId, String channelId, int ticketNumber) {
        return capture(guildId, channelId, ticketNumber, null);
    }

    CaptureOutcome capture(String guildId, String channelId, int ticketNumber, @Nullable Instant cutoffAt);

    default CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                   @Nullable Instant cutoffAt, BooleanSupplier keepAlive) {
        return capture(guildId, channelId, ticketNumber, cutoffAt);
    }

    default AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId, Set<String> messageIds) {
        return new AttachmentSourceLookup.Unavailable("Attachment source lookup is not configured");
    }

    default AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId,
                                                          Set<String> messageIds, BooleanSupplier keepAlive) {
        return fetchAttachmentSources(guildId, channelId, messageIds);
    }

    default AttachmentSourceLookup fetchAttachmentSources(String guildId, String channelId,
                                                          Set<String> messageIds, BooleanSupplier keepAlive,
                                                          LongSupplier remainingBudgetMs) {
        return fetchAttachmentSources(guildId, channelId, messageIds, keepAlive);
    }

    @FunctionalInterface
    interface AttachmentDownloader {
        InputStream openStream(Duration timeout) throws IOException;
    }

    sealed interface AttachmentSourceLookup {
        record Found(Map<String, AttachmentDownloader> sources) implements AttachmentSourceLookup {
            public Found {
                sources = sources == null ? Map.of() : Map.copyOf(sources);
            }
        }

        record ChannelMissing() implements AttachmentSourceLookup {
        }

        record Aborted() implements AttachmentSourceLookup {
        }

        record Unavailable(String reason) implements AttachmentSourceLookup {
            public Unavailable {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    sealed interface CaptureOutcome {

        record Captured(
                String channelName,
                @Nullable String guildOwnerId,
                @Nullable String botUserId,
                List<TranscriptSnapshot.Message> messages,
                Set<String> channelViewerIds,
                Map<String, AttachmentDownloader> attachmentSources,
                Set<String> systemMessageIds
        ) implements CaptureOutcome {
            public Captured(
                    String channelName,
                    @Nullable String guildOwnerId,
                    @Nullable String botUserId,
                    List<TranscriptSnapshot.Message> messages,
                    Set<String> channelViewerIds
            ) {
                this(channelName, guildOwnerId, botUserId, messages, channelViewerIds, Map.of(), Set.of());
            }

            public Captured(
                    String channelName,
                    @Nullable String guildOwnerId,
                    @Nullable String botUserId,
                    List<TranscriptSnapshot.Message> messages,
                    Set<String> channelViewerIds,
                    Map<String, AttachmentDownloader> attachmentSources
            ) {
                this(channelName, guildOwnerId, botUserId, messages, channelViewerIds, attachmentSources, Set.of());
            }

            public Captured {
                Objects.requireNonNull(channelName, "channelName");
                messages = messages == null ? List.of() : List.copyOf(messages);
                channelViewerIds = channelViewerIds == null ? Set.of() : Set.copyOf(channelViewerIds);
                attachmentSources = attachmentSources == null ? Map.of() : Map.copyOf(attachmentSources);
                systemMessageIds = systemMessageIds == null ? Set.of() : Set.copyOf(systemMessageIds);
            }

            public java.util.Optional<Instant> findEarliestHumanReply(String userId, @Nullable Instant cutoffAt) {
                Instant earliest = null;
                for (var message : messages) {
                    if (message.bot()) {
                        continue;
                    }
                    if (!userId.equals(message.authorId())) {
                        continue;
                    }
                    if (message.id() != null && systemMessageIds.contains(message.id())) {
                        continue;
                    }
                    Instant ts = message.timestamp();
                    if (cutoffAt != null && ts.isAfter(cutoffAt)) {
                        continue;
                    }
                    if (earliest == null || ts.isBefore(earliest)) {
                        earliest = ts;
                    }
                }
                return java.util.Optional.ofNullable(earliest);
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
