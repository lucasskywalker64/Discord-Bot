package com.github.lucasskywalker64.twitch.eventsub;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class EventSubSignatureVerifier {

    public static final String HEADER_MESSAGE_ID = "Twitch-Eventsub-Message-Id";
    public static final String HEADER_MESSAGE_TIMESTAMP = "Twitch-Eventsub-Message-Timestamp";
    public static final String HEADER_MESSAGE_SIGNATURE = "Twitch-Eventsub-Message-Signature";
    public static final String HEADER_MESSAGE_TYPE = "Twitch-Eventsub-Message-Type";
    public static final Duration MAX_TIMESTAMP_SKEW = Duration.ofMinutes(10);

    private static final String SIGNATURE_PREFIX = "sha256=";
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private final Clock clock;

    public EventSubSignatureVerifier(Clock clock) {
        this.clock = clock;
    }

    public VerificationResult verify(@Nullable String messageId,
                                     @Nullable String messageTimestamp,
                                     @Nullable String signatureHeader,
                                     @Nullable String messageType,
                                     byte[] rawBody,
                                     @Nullable String secret) {
        if (secret == null || secret.isBlank()) {
            return new VerificationResult.Rejected("Missing EventSub signing secret");
        }
        if (messageId == null || messageId.isBlank()
                || messageTimestamp == null || messageTimestamp.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()
                || messageType == null || messageType.isBlank()) {
            return new VerificationResult.Rejected("Missing required EventSub headers");
        }
        Instant parsedTimestamp;
        try {
            parsedTimestamp = Instant.parse(messageTimestamp);
        } catch (DateTimeParseException _) {
            return new VerificationResult.Rejected("Invalid EventSub timestamp");
        }
        if (Duration.between(parsedTimestamp, clock.instant()).abs().compareTo(MAX_TIMESTAMP_SKEW) > 0) {
            return new VerificationResult.Rejected("Expired EventSub timestamp");
        }
        String expectedSignature = computeSignature(messageId, messageTimestamp, rawBody, secret);
        String providedLower = signatureHeader.toLowerCase(Locale.ROOT);
        boolean matches = MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.UTF_8),
                providedLower.getBytes(StandardCharsets.UTF_8));
        if (!matches) {
            return new VerificationResult.Rejected("Invalid EventSub signature");
        }
        return new VerificationResult.Verified(messageId, parsedTimestamp, messageType.toLowerCase(Locale.ROOT));
    }

    public static String computeSignature(String messageId, String messageTimestamp, byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALGORITHM));
            mac.update(messageId.getBytes(StandardCharsets.UTF_8));
            mac.update(messageTimestamp.getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return SIGNATURE_PREFIX + HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Unable to compute EventSub HMAC-SHA256 signature", failure);
        }
    }

    public sealed interface VerificationResult {
        record Verified(String messageId, Instant messageTimestamp, String messageType) implements VerificationResult {}
        record Rejected(String reason) implements VerificationResult {}
    }
}
