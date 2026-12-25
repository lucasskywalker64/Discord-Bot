package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record TranscriptSnapshot(
        int formatVersion,
        String guildId,
        int ticketNumber,
        String channelName,
        @Nullable String openerId,
        @Nullable String claimerId,
        @Nullable String closerId,
        @Nullable String closeReason,
        @Nullable Instant createdAt,
        @Nullable Instant closedAt,
        Instant capturedAt,
        List<Message> messages
) {

    public static final int CURRENT_FORMAT_VERSION = 1;

    public TranscriptSnapshot {
        if (formatVersion != CURRENT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported transcript formatVersion: " + formatVersion);
        }
        Objects.requireNonNull(guildId, "guildId");
        if (ticketNumber < 1) {
            throw new IllegalArgumentException("ticketNumber must be >= 1");
        }
        Objects.requireNonNull(channelName, "channelName");
        Objects.requireNonNull(capturedAt, "capturedAt");
        messages = messages == null ? List.of() : List.copyOf(messages);
    }

    public enum ContentFormat {
        MARKDOWN,
        HTML_FRAGMENT
    }

    public record Mentions(
            Map<String, String> users,
            Map<String, String> roles,
            Map<String, String> channels
    ) {
        public static final Mentions EMPTY = new Mentions(Map.of(), Map.of(), Map.of());

        public Mentions {
            users = users == null ? Map.of() : Map.copyOf(users);
            roles = roles == null ? Map.of() : Map.copyOf(roles);
            channels = channels == null ? Map.of() : Map.copyOf(channels);
        }
    }

    public record ReplyReference(
            @Nullable String messageId,
            @Nullable String authorName,
            @Nullable String contentPreview
    ) {
    }

    public record EmbedAuthor(
            @Nullable String name,
            @Nullable String url,
            @Nullable String iconUrl
    ) {
    }

    public record EmbedFooter(
            @Nullable String text,
            @Nullable String iconUrl
    ) {
    }

    public record EmbedField(
            String name,
            String value,
            boolean inline
    ) {
        public EmbedField {
            name = name == null ? "" : name;
            value = value == null ? "" : value;
        }
    }

    public record Embed(
            @Nullable String title,
            @Nullable String url,
            @Nullable String description,
            @Nullable String color,
            @Nullable EmbedAuthor author,
            @Nullable EmbedFooter footer,
            @Nullable String thumbnailUrl,
            @Nullable String imageUrl,
            @Nullable Instant timestamp,
            List<EmbedField> fields
    ) {
        public Embed {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    public record Attachment(
            String id,
            String fileName,
            @Nullable String contentType,
            long size
    ) {
        public Attachment {
            id = id == null ? "" : id;
            fileName = fileName == null ? "attachment" : fileName;
            size = Math.max(0L, size);
        }
    }

    public record Message(
            @Nullable String id,
            @Nullable String authorId,
            String authorName,
            @Nullable String avatarUrl,
            boolean bot,
            Instant timestamp,
            @Nullable Instant editedTimestamp,
            ContentFormat contentFormat,
            String content,
            Mentions mentions,
            @Nullable ReplyReference replyTo,
            List<Embed> embeds,
            List<Attachment> attachments,
            @Nullable String systemNotice
    ) {
        public Message {
            authorName = authorName == null || authorName.isBlank() ? "Unknown user" : authorName;
            Objects.requireNonNull(timestamp, "timestamp");
            contentFormat = contentFormat == null ? ContentFormat.MARKDOWN : contentFormat;
            content = content == null ? "" : content;
            mentions = mentions == null ? Mentions.EMPTY : mentions;
            embeds = embeds == null ? List.of() : List.copyOf(embeds);
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }
    }
}
