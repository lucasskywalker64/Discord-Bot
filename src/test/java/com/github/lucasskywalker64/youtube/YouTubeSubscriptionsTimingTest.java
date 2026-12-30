package com.github.lucasskywalker64.youtube;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

class YouTubeSubscriptionsTimingTest {

    private static final Instant START = Instant.parse("2026-11-20T19:00:00Z");

    @Test
    void renewAtScalesWithTwentyPercentLeadCappedAtTwentyFourHours() {
        // 5-day Google lease (432,000s): 20% = 24h -> renew 24h early
        assertEquals(START.plus(Duration.ofDays(4)), YouTubeSubscriptions.renewAt(START, 432_000));
        // 10-day lease: capped at 24h early -> renew at day 9
        assertEquals(START.plus(Duration.ofDays(9)), YouTubeSubscriptions.renewAt(START, 864_000));
        // 2-hour lease (7,200s): 20% = 24m -> renew at 1h 36m
        assertEquals(START.plusSeconds(5_760), YouTubeSubscriptions.renewAt(START, 7_200));
        // 60-second lease: 20% = 12s -> renew at 48s
        assertEquals(START.plusSeconds(48), YouTubeSubscriptions.renewAt(START, 60));
        // Tiny leases never underflow
        assertEquals(START.plusSeconds(1), YouTubeSubscriptions.renewAt(START, 2));
        assertEquals(START.plusSeconds(1), YouTubeSubscriptions.renewAt(START, 1));
    }

    @Test
    void backoffScalesExponentiallyAndCapsCleanly() {
        assertEquals(4, YouTubeSubscriptions.transientBackoffSeconds(1));
        assertEquals(8, YouTubeSubscriptions.transientBackoffSeconds(2));
        assertEquals(16, YouTubeSubscriptions.transientBackoffSeconds(3));
        assertEquals(256, YouTubeSubscriptions.transientBackoffSeconds(7));
        assertEquals(300, YouTubeSubscriptions.transientBackoffSeconds(8));
        assertEquals(300, YouTubeSubscriptions.transientBackoffSeconds(20));

        assertEquals(60, YouTubeSubscriptions.rejectedBackoffSeconds(1));
        assertEquals(120, YouTubeSubscriptions.rejectedBackoffSeconds(2));
        assertEquals(480, YouTubeSubscriptions.rejectedBackoffSeconds(4));
        assertEquals(900, YouTubeSubscriptions.rejectedBackoffSeconds(5));
        assertEquals(900, YouTubeSubscriptions.rejectedBackoffSeconds(12));
    }
}
