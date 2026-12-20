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
import java.util.concurrent.atomic.AtomicReference;

@Component
public class TwitchChatRateLimiter {
    private static final Duration MAX_BACKOFF = Duration.ofHours(1);
    private static final int PRUNE_THRESHOLD = 1024;

    private final int maxMessages;
    private final Duration window;
    private final Duration defaultBackoff;
    private final Clock clock;
    private final ConcurrentHashMap<String, SenderWindow> windows = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> nextPruneAt;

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
        this.defaultBackoff = clampDuration(Duration.ofMillis(defaultBackoffMs));
        this.clock = clock;
        this.nextPruneAt = new AtomicReference<>(clock.instant().plus(this.window));
    }

    public Optional<Duration> tryAcquire(String senderTwitchUserId) {
        Instant now = clock.instant();
        pruneIdleWindowsIfDue(now);
        var waitRef = new AtomicReference<Optional<Duration>>(Optional.empty());
        windows.compute(senderTwitchUserId, (_, existing) -> {
            var bucket = existing != null ? existing : new SenderWindow();
            waitRef.set(bucket.tryAcquire(now, maxMessages, window));
            return bucket;
        });
        return waitRef.get();
    }

    public Optional<Duration> activeCooldown(String senderTwitchUserId) {
        Instant now = clock.instant();
        var waitRef = new AtomicReference<Optional<Duration>>(Optional.empty());
        windows.computeIfPresent(senderTwitchUserId, (_, bucket) -> {
            waitRef.set(bucket.activeCooldown(now, window));
            return bucket.isIdle(now, window) ? null : bucket;
        });
        return waitRef.get();
    }

    public Duration recordRateLimited(String senderTwitchUserId, @Nullable Instant resetAt,
                                      @Nullable Duration retryAfter) {
        Instant now = clock.instant();
        pruneIdleWindowsIfDue(now);
        var waitRef = new AtomicReference<>(defaultBackoff);
        windows.compute(senderTwitchUserId, (_, existing) -> {
            var bucket = existing != null ? existing : new SenderWindow();
            waitRef.set(bucket.recordRateLimited(now, resetAt, retryAfter, maxMessages, window, defaultBackoff));
            return bucket;
        });
        return waitRef.get();
    }

    private void pruneIdleWindowsIfDue(Instant now) {
        if (windows.size() <= PRUNE_THRESHOLD) {
            return;
        }
        Instant scheduled = nextPruneAt.get();
        if (now.isBefore(scheduled)) {
            return;
        }
        if (!nextPruneAt.compareAndSet(scheduled, now.plus(window))) {
            return;
        }
        for (String key : windows.keySet()) {
            windows.computeIfPresent(key, (_, bucket) -> bucket.isIdle(now, window) ? null : bucket);
        }
    }

    private static Duration clampDuration(Duration candidate) {
        return candidate.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : candidate;
    }

    private static final class SenderWindow {
        private final ArrayDeque<Instant> timestamps = new ArrayDeque<>();
        private @Nullable Instant cooldownUntil;

        boolean isIdle(Instant now, Duration window) {
            prune(now, window);
            return timestamps.isEmpty() && (cooldownUntil == null || !cooldownUntil.isAfter(now));
        }

        Optional<Duration> activeCooldown(Instant now, Duration window) {
            prune(now, window);
            if (cooldownUntil != null && cooldownUntil.isAfter(now)) {
                return Optional.of(Duration.between(now, cooldownUntil));
            }
            cooldownUntil = null;
            return Optional.empty();
        }

        Optional<Duration> tryAcquire(Instant now, int limit, Duration window) {
            prune(now, window);
            Instant effectiveDeadline = blockingDeadline(now, limit, window);
            if (effectiveDeadline != null) {
                Duration wait = Duration.between(now, effectiveDeadline);
                return Optional.of(wait.isPositive() ? wait : Duration.ofMillis(1));
            }
            timestamps.addLast(now);
            return Optional.empty();
        }

        Duration recordRateLimited(Instant now, @Nullable Instant resetAt, @Nullable Duration retryAfter,
                                   int limit, Duration window, Duration defaultBackoff) {
            prune(now, window);
            Duration boundedWait;
            if (retryAfter != null && retryAfter.isPositive()) {
                boundedWait = clampDuration(retryAfter);
            } else if (resetAt != null && resetAt.isAfter(now)) {
                boundedWait = clampDuration(Duration.between(now, resetAt));
            } else {
                boundedWait = defaultBackoff;
            }
            Instant candidate = now.plus(boundedWait);
            if (cooldownUntil == null || candidate.isAfter(cooldownUntil)) {
                cooldownUntil = candidate;
            }
            Instant effectiveDeadline = blockingDeadline(now, limit, window);
            if (effectiveDeadline == null) {
                return boundedWait;
            }
            Duration remaining = Duration.between(now, effectiveDeadline);
            return remaining.isPositive() ? remaining : defaultBackoff;
        }

        private @Nullable Instant blockingDeadline(Instant now, int limit, Duration window) {
            Instant deadline = null;
            if (cooldownUntil != null && cooldownUntil.isAfter(now)) {
                deadline = cooldownUntil;
            } else {
                cooldownUntil = null;
            }
            if (timestamps.size() >= limit) {
                Instant nextSlot = timestamps.peekFirst().plus(window);
                if (nextSlot.isAfter(now) && (deadline == null || nextSlot.isAfter(deadline))) {
                    deadline = nextSlot;
                }
            }
            return deadline;
        }

        private void prune(Instant now, Duration window) {
            Instant cutoff = now.minus(window);
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.removeFirst();
            }
        }
    }
}
