package com.github.lucasskywalker64.twitch.announcement;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

public interface TwitchAnnouncementDiscordGateway {

    SendResult sendLiveAnnouncement(String guildId, String channelId, LivePayload payload);

    ReconcileResult findRecentLiveAnnouncement(String guildId, String channelId, Instant since,
                                               String watchStreamUrl, String expectedTitle);

    EditResult refreshLiveThumbnail(String guildId, String channelId, String messageId, LivePayload payload);

    EditResult updateOfflineVod(String guildId, String channelId, String messageId, OfflineVodPayload payload);

    record LivePayload(
            String broadcasterLogin,
            String broadcasterName,
            @Nullable String profileImageUrl,
            String streamTitle,
            @Nullable String gameName,
            @Nullable String boxArtUrl,
            @Nullable String streamThumbnailUrl,
            String messageText,
            @Nullable String roleId,
            Instant timestamp
    ) {}

    record OfflineVodPayload(
            String broadcasterLogin,
            String broadcasterName,
            @Nullable String profileImageUrl,
            String vodTitle,
            String vodUrl,
            @Nullable String gameName,
            @Nullable String duration,
            @Nullable String boxArtUrl,
            @Nullable String vodThumbnailUrl,
            Instant offlineAt
    ) {}

    sealed interface SendResult {
        record Sent(String messageId) implements SendResult {}
        record PermanentFailure(String code, String reason) implements SendResult {}
        record TransientFailure(String reason) implements SendResult {}
        record AmbiguousFailure(String reason) implements SendResult {}
        record BotAbsent() implements SendResult {}
    }

    sealed interface ReconcileResult {
        record Found(String messageId) implements ReconcileResult {}
        record NotFound() implements ReconcileResult {}
        record HistoryUnreadable() implements ReconcileResult {}
        record Inconclusive(String reason) implements ReconcileResult {}
        record TransientFailure(String reason) implements ReconcileResult {}
        record BotAbsent() implements ReconcileResult {}
    }

    sealed interface EditResult {
        record Edited() implements EditResult {}
        record MessageNotFound() implements EditResult {}
        record PermanentFailure(String reason) implements EditResult {}
        record TransientFailure(String reason) implements EditResult {}
        record BotAbsent() implements EditResult {}
    }
}
