package com.github.lucasskywalker64.security;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptHtmlSanitizer;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier.VerificationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

class AdversarialSecurityBoundariesTest {

    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    @ParameterizedTest
    @ValueSource(strings = {
            "<script>alert(1)</script>",
            "<img src=x onerror=alert(1)>",
            "<svg onload=alert(1)><script>alert(2)</script></svg>",
            "<math><mtext><img src=x onerror=alert(1)></mtext></math>",
            "<a href=\"javascript:alert(1)\">click</a>",
            "<a href=\"JaVaScRiPt:alert(1)\">click</a>",
            "<a href=\"data:text/html,<script>alert(1)</script>\">click</a>",
            "<a href=\"vbscript:msgbox(1)\">click</a>",
            "<span class=\"spoiler\" onmouseover=\"alert(1)\" style=\"background:url(javascript:alert(1))\">s</span>",
            "<iframe srcdoc=\"<script>alert(1)</script>\"></iframe>",
            "<img class=\"custom-emoji\" src=\"https://evil.example/emojis/123.png?size=48\" onerror=\"alert(1)\">"
    })
    void transcriptSanitizerStripsExecutableHtmlAndUntrustedSchemes(String payload) {
        for (String clean : new String[] {
                TranscriptHtmlSanitizer.sanitizeLegacyFragment(payload),
                TranscriptHtmlSanitizer.sanitizeRenderedMarkdown(payload)
        }) {
            String lower = clean.toLowerCase(Locale.ROOT);
            assertFalse(lower.contains("<script"), "Script tag survived: " + clean);
            assertFalse(lower.contains("<svg"), "SVG tag survived: " + clean);
            assertFalse(lower.contains("<iframe"), "Iframe tag survived: " + clean);
            assertFalse(lower.contains("onerror="), "onerror survived: " + clean);
            assertFalse(lower.contains("onload="), "onload survived: " + clean);
            assertFalse(lower.contains("onmouseover="), "onmouseover survived: " + clean);
            assertFalse(lower.contains("javascript:"), "javascript: survived: " + clean);
            assertFalse(lower.contains("vbscript:"), "vbscript: survived: " + clean);
            assertFalse(lower.contains("data:text/html"), "data: survived: " + clean);
            assertFalse(lower.contains("evil.example"), "Untrusted emoji host survived: " + clean);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "javascript:alert(1)",
            "data:text/html,<h1>hi</h1>",
            "file:///etc/passwd",
            "//evil.example/phish",
            "https://example.com/\r\nSet-Cookie: a=b",
            "https://example.com/\u0000foo"
    })
    void safeHttpUrlRejectsDangerousSchemesAndControlChars(String raw) {
        assertNull(TranscriptHtmlSanitizer.safeHttpUrl(raw));
    }

    @Test
    void eventSubVerifierRejectsTamperedMissingStaleAndFutureSignatures() throws Exception {
        var verifier = new EventSubSignatureVerifier(Clock.fixed(NOW, ZoneOffset.UTC));
        String secret = "eventsub-test-signing-key";
        byte[] body = "{\"event\":{\"id\":\"1\"}}".getBytes(StandardCharsets.UTF_8);
        String msgId = "msg-sec-1";
        String freshTs = "2026-12-30T11:55:00Z";
        String validSig = signEventSub(secret, msgId, freshTs, body);

        assertInstanceOf(VerificationResult.Verified.class,
                verifier.verify(msgId, freshTs, validSig, "notification", body, secret));

        // Tampered body byte
        byte[] tampered = "{\"event\":{\"id\":\"2\"}}".getBytes(StandardCharsets.UTF_8);
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, freshTs, validSig, "notification", tampered, secret));

        // Wrong secret
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, freshTs, validSig, "notification", body, "wrong-secret"));

        // Missing headers
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(null, freshTs, validSig, "notification", body, secret));
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, freshTs, null, "notification", body, secret));

        // Stale (>10 minutes old) and far-future timestamps
        String staleTs = "2026-12-30T11:40:00Z";
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, staleTs, signEventSub(secret, msgId, staleTs, body),
                        "notification", body, secret));
        String futureTs = "2026-12-30T12:20:00Z";
        assertInstanceOf(VerificationResult.Rejected.class,
                verifier.verify(msgId, futureTs, signEventSub(secret, msgId, futureTs, body),
                        "notification", body, secret));
    }

    private static String signEventSub(String secret, String id, String timestamp, byte[] body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update(id.getBytes(StandardCharsets.UTF_8));
        mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
        mac.update(body);
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal());
    }
}
