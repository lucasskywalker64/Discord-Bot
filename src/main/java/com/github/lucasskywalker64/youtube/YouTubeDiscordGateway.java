package com.github.lucasskywalker64.youtube;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

interface YouTubeDiscordGateway {

    CompletableFuture<SendResult> send(String guildId, String destination, String content, @Nullable String pingRoleId);

    @Nullable String findRecent(String guildId, String destination, String videoUrl, Instant since);

    sealed interface SendResult {
        record Sent(String messageId) implements SendResult {}
        record Retry() implements SendResult {}
        record Rejected() implements SendResult {}
        record Uncertain() implements SendResult {}
    }
}
