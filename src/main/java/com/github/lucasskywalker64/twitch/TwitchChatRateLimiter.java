package com.github.lucasskywalker64.twitch;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class TwitchChatRateLimiter {
    private final int maxMessages;
    private final Duration window;
    private final Duration defaultBackoff;
    private final Clock clock;
    private final ConcurrentHashMap<String, SenderWindow> windows = new ConcurrentHashMap<>();

    public TwitchChatRateLimiter(
            @Value("${dashboard.twitch.chat-rate-limit-messages:20}") int maxMessages,
            @Value("${dashboard.twitch.chat-rate-limit-window-ms:30000}") long windowMs,
            @Value("${dashboard.twitch.chat-rate-limit-default-backoff-ms:30000}") long defaultBackoffMs,
            Clock clock) {
        if (maxMessages <= 0) {
            throw new IllegalArgumentException("maxMessages must be positive");
        }
        if (windowMs <= 0) {
            throw new IllegalArgumentException("windowMs must be positive");
        }
        if (defaultBackoffMs <= 0) {
            throw new IllegalArgumentException("defaultBackoffMs must be positive");
        }
        this.maxMessages = maxMessages;
        this.window = Duration.ofMillis(windowMs);
        this.defaultBackoff = Duration.ofMillis(defaultBackoffMs);
        this.clock = clock;
    }

    public Optional<Duration> tryAcquire(String senderTwitchUserId) {
        var bucket = windows.computeIfAbsent(senderTwitchUserId, _ -> new SenderWindow());
        return bucket.tryAcquire(clock.instant(), maxMessages, window);
    }

    public Duration recordRateLimited(String senderTwitchUserId, @Nullable Instant resetAt,
                                      @Nullable Duration retryAfter) {
        var bucket = windows.computeIfAbsent(senderTwitchUserId, _ -> new SenderWindow());
        return bucket.recordRateLimited(clock.instant(), resetAt, retryAfter, defaultBackoff);
    }

    private static final class SenderWindow {
        private final ArrayDeque<Instant> timestamps = new ArrayDeque<>();
        private @Nullable Instant cooldownUntil;

        synchronized Optional<Duration> tryAcquire(Instant now, int limit, Duration window) {
            prune(now, window);
            if (cooldownUntil != null && cooldownUntil.isAfter(now)) {
                return Optional.of(Duration.between(now, cooldownUntil));
            }
            cooldownUntil = null;
            if (timestamps.size() >= limit) {
                Instant nextSlot = timestamps.peekFirst().plus(window);
                Duration wait = Duration.between(now, nextSlot);
                return Optional.of(wait.isPositive() ? wait : Duration.ofMillis(1));
            }
            timestamps.addLast(now);
            return Optional.empty();
        }

        synchronized Duration recordRateLimited(Instant now, @Nullable Instant resetAt,
                                                @Nullable Duration retryAfter, Duration defaultBackoff) {
            Instant candidate;
            if (retryAfter != null && retryAfter.isPositive()) {
                candidate = now.plus(retryAfter);
            } else if (resetAt != null && resetAt.isAfter(now)) {
                candidate = resetAt;
            } else {
                candidate = now.plus(defaultBackoff);
            }
            if (cooldownUntil == null || candidate.isAfter(cooldownUntil)) {
                cooldownUntil = candidate;
            }
            Duration remaining = Duration.between(now, cooldownUntil);
            return remaining.isPositive() ? remaining : defaultBackoff;
        }

        private void prune(Instant now, Duration window) {
            Instant cutoff = now.minus(window);
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.removeFirst();
            }
        }
    }
}
