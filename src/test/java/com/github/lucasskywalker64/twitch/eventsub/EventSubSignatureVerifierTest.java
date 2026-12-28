package com.github.lucasskywalker64.twitch.eventsub;

import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier.VerificationResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class EventSubSignatureVerifierTest {

    private static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");
    private static final String SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final EventSubSignatureVerifier verifier = new EventSubSignatureVerifier(Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void verifiesRawBytesExactlyIncludingWhitespaceAndUnicode() {
        byte[] rawBody = "{  \"event\": { \"title\": \"Café ☕ live!\" }  }\n".getBytes(StandardCharsets.UTF_8);
        String msgId = "msg-raw-1";
        String timestamp = "2026-12-27T11:58:00Z";
        String sig = EventSubSignatureVerifier.computeSignature(msgId, timestamp, rawBody, SECRET);

        var result = verifier.verify(msgId, timestamp, sig, "notification", rawBody, SECRET);
        var verified = assertInstanceOf(VerificationResult.Verified.class, result);
        assertEquals(msgId, verified.messageId());
        assertEquals(Instant.parse(timestamp), verified.messageTimestamp());
        assertEquals("notification", verified.messageType());

        // Compacted/re-serialized JSON bytes must NOT match the original signature.
        byte[] compacted = "{\"event\":{\"title\":\"Café ☕ live!\"}}".getBytes(StandardCharsets.UTF_8);
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, timestamp, sig, "notification", compacted, SECRET));
    }

    @Test
    void rejectsExpiredMissingAndInvalidSignatures() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String msgId = "msg-2";
        String oldTs = "2026-12-27T11:49:59Z";
        String oldSig = EventSubSignatureVerifier.computeSignature(msgId, oldTs, body, SECRET);
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, oldTs, oldSig, "notification", body, SECRET));

        String freshTs = "2026-12-27T11:59:00Z";
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, freshTs, "sha256=deadbeef", "notification", body, SECRET));
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, freshTs, oldSig, "notification", body, ""));
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(null, freshTs, oldSig, "notification", body, SECRET));
    }
}
