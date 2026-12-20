package com.github.lucasskywalker64.twitch;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TwitchChatRateLimiterTest {
    @Test
    void enforcesSlidingWindowPerTwitchIdentityWithoutCrossSenderInterference() {
        var clock = new MutableClock(Instant.parse("2026-12-19T12:00:00Z"));
        var limiter = new TwitchChatRateLimiter(2, 30_000, 30_000, clock);

        assertTrue(limiter.tryAcquire("7001").isEmpty());
        clock.advance(Duration.ofSeconds(5));
        assertTrue(limiter.tryAcquire("7001").isEmpty());

        // Third send within 30s is blocked for 7001, while 7002 remains unaffected.
        var wait = limiter.tryAcquire("7001");
        assertTrue(wait.isPresent());
        assertEquals(Duration.ofSeconds(25), wait.get());
        assertTrue(limiter.tryAcquire("7002").isEmpty());

        // Once the first timestamp leaves the 30s window, 7001 can send again.
        clock.advance(Duration.ofSeconds(25));
        assertTrue(limiter.tryAcquire("7001").isEmpty());
    }

    @Test
    void applies429CooldownPerIdentityUsingRetryAfterResetAndDefaultBackoff() {
        var clock = new MutableClock(Instant.parse("2026-12-19T12:00:00Z"));
        var limiter = new TwitchChatRateLimiter(20, 30_000, 30_000, clock);

        // Retry-After takes precedence and affects only sender 7001.
        assertEquals(Duration.ofSeconds(12),
                limiter.recordRateLimited("7001", null, Duration.ofSeconds(12)));
        assertEquals(Duration.ofSeconds(12), limiter.tryAcquire("7001").orElseThrow());
        assertTrue(limiter.tryAcquire("7002").isEmpty());

        clock.advance(Duration.ofSeconds(12));
        assertTrue(limiter.tryAcquire("7001").isEmpty());

        // Ratelimit-Reset epoch timestamp sets cooldown when Retry-After is absent.
        Instant reset = clock.instant().plusSeconds(18);
        assertEquals(Duration.ofSeconds(18), limiter.recordRateLimited("7001", reset, null));
        assertEquals(Duration.ofSeconds(18), limiter.tryAcquire("7001").orElseThrow());
        clock.advance(Duration.ofSeconds(18));
        assertTrue(limiter.tryAcquire("7001").isEmpty());

        // Missing headers fall back to default backoff.
        assertEquals(Duration.ofSeconds(30), limiter.recordRateLimited("7001", null, null));
        assertEquals(Duration.ofSeconds(30), limiter.tryAcquire("7001").orElseThrow());

        // Extreme retry-after or reset values are clamped to 1 hour without overflow.
        clock.advance(Duration.ofSeconds(30));
        assertEquals(Duration.ofHours(1),
                limiter.recordRateLimited("7003", null, Duration.ofSeconds(Long.MAX_VALUE)));
        assertEquals(Duration.ofHours(1),
                limiter.recordRateLimited("7004", Instant.MAX, null));
    }

    @Test
    void returnsLaterOfCooldownAndLocalSlotDeadlineAndChecksCooldownWithoutConsumingSlot() {
        var clock = new MutableClock(Instant.parse("2026-12-19T12:00:00Z"));
        var limiter = new TwitchChatRateLimiter(1, 30_000, 30_000, clock);

        // Window of size 1 fills at t=0; a shorter 15s provider Retry-After still reports the 30s local slot deadline.
        assertTrue(limiter.tryAcquire("8001").isEmpty());
        assertEquals(Duration.ofSeconds(30), limiter.recordRateLimited("8001", null, Duration.ofSeconds(15)));
        assertEquals(Duration.ofSeconds(30), limiter.tryAcquire("8001").orElseThrow());
        assertEquals(Duration.ofSeconds(15), limiter.activeCooldown("8001").orElseThrow());

        // activeCooldown does not consume a sliding-window slot for an otherwise idle sender.
        assertTrue(limiter.activeCooldown("8002").isEmpty());
        assertTrue(limiter.tryAcquire("8002").isEmpty());
    }

    @Test
    void prunesIdleSendersPeriodicallyWithoutDroppingActiveCooldowns() {
        var clock = new MutableClock(Instant.parse("2026-12-19T12:00:00Z"));
        var limiter = new TwitchChatRateLimiter(2, 30_000, 30_000, clock);

        for (int i = 0; i < 1100; i++) {
            assertTrue(limiter.tryAcquire("sender-" + i).isEmpty());
        }
        clock.advance(Duration.ofSeconds(31));

        // Trigger periodic sweep above threshold and confirm a fresh cooldown is retained cleanly.
        assertEquals(Duration.ofSeconds(20), limiter.recordRateLimited("active-sender", null, Duration.ofSeconds(20)));
        assertEquals(Duration.ofSeconds(20), limiter.tryAcquire("active-sender").orElseThrow());
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
