package com.github.lucasskywalker64.twitch;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
public class TwitchChatClient {
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient api;

    public TwitchChatClient(@Value("${dashboard.twitch.helix-base:https://api.twitch.tv/helix}") String helixBase) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT).build());
        transport.setReadTimeout(HTTP_TIMEOUT);
        String base = helixBase.endsWith("/") ? helixBase.substring(0, helixBase.length() - 1) : helixBase;
        this.api = RestClient.builder().baseUrl(base).requestFactory(transport).build();
    }

    public SendHttpResult sendMessage(String clientId, String accessToken, String broadcasterId,
                                      String senderId, String message) {
        try {
            var response = api.post()
                    .uri("/chat/messages")
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new SendChatMessageRequest(broadcasterId, senderId, message))
                    .retrieve()
                    .body(SendChatMessageResponse.class);
            if (response == null || response.data() == null || response.data().isEmpty()) {
                return new SendHttpResult.TransientFailure("Twitch returned an empty chat send response");
            }
            var item = response.data().getFirst();
            if (Boolean.TRUE.equals(item.isSent())) {
                return new SendHttpResult.Delivered(item.messageId() == null ? "" : item.messageId());
            }
            var drop = item.dropReason();
            String code = drop != null && drop.code() != null && !drop.code().isBlank()
                    ? drop.code() : "MESSAGE_DROPPED";
            String detail = drop != null && drop.message() != null && !drop.message().isBlank()
                    ? drop.message() : "Twitch dropped the chat message.";
            return new SendHttpResult.Dropped(code, detail);
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                return new SendHttpResult.Unauthorized();
            }
            if (status == 429) {
                HttpHeaders headers = error.getResponseHeaders();
                return new SendHttpResult.RateLimited(parseReset(headers), parseRetryAfter(headers));
            }
            String detail = extractErrorMessage(error);
            if (status == 403) {
                return new SendHttpResult.Forbidden(detail);
            }
            return new SendHttpResult.Rejected(status, detail);
        } catch (RestClientException error) {
            return new SendHttpResult.TransientFailure("Twitch chat send failed");
        }
    }

    private static @Nullable Instant parseReset(@Nullable HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        String value = headers.getFirst("Ratelimit-Reset");
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.ofEpochSecond(Long.parseLong(value.trim()));
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static @Nullable Duration parseRetryAfter(@Nullable HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : null;
        } catch (NumberFormatException _) {
            return null;
        }
    }

    private static String extractErrorMessage(HttpClientErrorException error) {
        try {
            var body = error.getResponseBodyAs(HelixErrorResponse.class);
            if (body != null && body.message() != null && !body.message().isBlank()) {
                return body.message();
            }
        } catch (RuntimeException _) {
            // Fall back to generic status detail.
        }
        return "Twitch rejected the chat message (HTTP " + error.getStatusCode().value() + ").";
    }

    public sealed interface SendHttpResult {
        record Delivered(String messageId) implements SendHttpResult {}
        record Dropped(String code, String message) implements SendHttpResult {}
        record Unauthorized() implements SendHttpResult {}
        record Forbidden(String message) implements SendHttpResult {}
        record Rejected(int status, String message) implements SendHttpResult {}
        record RateLimited(@Nullable Instant resetAt, @Nullable Duration retryAfter) implements SendHttpResult {}
        record TransientFailure(String message) implements SendHttpResult {}
    }

    private record SendChatMessageRequest(@JsonProperty("broadcaster_id") String broadcasterId,
                                          @JsonProperty("sender_id") String senderId,
                                          @JsonProperty("message") String message) {
    }

    private record SendChatMessageResponse(@JsonProperty("data") @Nullable List<SendChatMessageItem> data) {
    }

    private record SendChatMessageItem(@JsonProperty("message_id") @Nullable String messageId,
                                       @JsonProperty("is_sent") @Nullable Boolean isSent,
                                       @JsonProperty("drop_reason") @Nullable DropReason dropReason) {
    }

    private record DropReason(@JsonProperty("code") @Nullable String code,
                              @JsonProperty("message") @Nullable String message) {
    }

    private record HelixErrorResponse(@JsonProperty("message") @Nullable String message) {
    }
}
