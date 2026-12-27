package com.github.lucasskywalker64.twitch.eventsub;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSignatureVerifier.VerificationResult;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
public class EventSubWebhookController {

    private static final Logger log = LoggerFactory.getLogger(EventSubWebhookController.class);
    private static final int MAX_BODY_BYTES = 256 * 1024;
    private static final Duration MESSAGE_DEDUP_TTL = Duration.ofHours(24);
    private static final String TYPE_VERIFICATION = "webhook_callback_verification";
    private static final String TYPE_NOTIFICATION = "notification";
    private static final String TYPE_REVOCATION = "revocation";

    private final InstallationConfigurationService installation;
    private final EventSubSignatureVerifier verifier;
    private final EventSubSubscriptionRepository subscriptions;
    private final List<EventSubNotificationHandler> handlers;
    private final JsonMapper json;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public EventSubWebhookController(InstallationConfigurationService installation,
                                     EventSubSignatureVerifier verifier,
                                     EventSubSubscriptionRepository subscriptions,
                                     List<EventSubNotificationHandler> handlers,
                                     JsonMapper json,
                                     PlatformTransactionManager transactionManager,
                                     Clock clock) {
        this.installation = installation;
        this.verifier = verifier;
        this.subscriptions = subscriptions;
        this.handlers = List.copyOf(handlers);
        this.json = json;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transactions.setTimeout(5);
        this.clock = clock;
    }

    @PostMapping(OAuthCallbackUrls.TWITCH_EVENTSUB_PATH)
    public ResponseEntity<String> receive(HttpServletRequest request) {
        byte[] rawBody;
        try {
            rawBody = readBoundedBody(request.getInputStream());
        } catch (PayloadTooLargeException _) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        } catch (IOException _) {
            return ResponseEntity.badRequest().build();
        }

        var settings = installation.twitchEventSubSettings();
        if (!settings.enabled() || settings.webhookSecret() == null || settings.webhookSecret().isBlank()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        var verification = verifier.verify(
                request.getHeader(EventSubSignatureVerifier.HEADER_MESSAGE_ID),
                request.getHeader(EventSubSignatureVerifier.HEADER_MESSAGE_TIMESTAMP),
                request.getHeader(EventSubSignatureVerifier.HEADER_MESSAGE_SIGNATURE),
                request.getHeader(EventSubSignatureVerifier.HEADER_MESSAGE_TYPE),
                rawBody,
                settings.webhookSecret());

        if (!(verification instanceof VerificationResult.Verified verified)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }

        JsonNode payload;
        try {
            payload = json.readTree(rawBody);
        } catch (JacksonException _) {
            return ResponseEntity.badRequest().build();
        }

        return switch (verified.messageType()) {
            case TYPE_VERIFICATION -> handleVerification(payload, settings.clientId(), settings.webhookUrl());
            case TYPE_NOTIFICATION -> handleNotification(verified, payload);
            case TYPE_REVOCATION -> handleRevocation(verified, payload);
            default -> ResponseEntity.badRequest().build();
        };
    }

    private ResponseEntity<String> handleVerification(JsonNode payload,
                                                      @Nullable String clientId,
                                                      @Nullable String expectedCallbackUrl) {
        String challenge = textOrNull(payload.path("challenge"));
        if (challenge == null) {
            return ResponseEntity.badRequest().build();
        }
        var sub = parseSubscription(payload.path("subscription"));
        if (sub == null) {
            return ResponseEntity.badRequest().build();
        }
        String payloadCallback = textOrNull(payload.path("subscription").path("transport").path("callback"));
        if (payloadCallback != null && expectedCallbackUrl != null && !payloadCallback.equals(expectedCallbackUrl)) {
            log.warn("Rejecting EventSub callback verification for mismatched callback url subscriptionId={}", sub.id());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String recordedCallback = payloadCallback != null ? payloadCallback : expectedCallbackUrl;
        Boolean verifiedDesired = transactions.execute(_ -> subscriptions.markVerified(
                sub.id(), sub.type(), sub.condition(), clientId, recordedCallback, clock.instant()));
        if (!Boolean.TRUE.equals(verifiedDesired)) {
            log.info("Rejecting EventSub callback verification for undesired subscription id={} type={}",
                    sub.id(), sub.type());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok()
                .contentType(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .body(challenge);
    }

    private ResponseEntity<String> handleNotification(VerificationResult.Verified verified, JsonNode payload) {
        var sub = parseSubscription(payload.path("subscription"));
        JsonNode event = payload.path("event");
        if (sub == null || event.isMissingNode() || !event.isObject()) {
            return ResponseEntity.badRequest().build();
        }
        var notification = new EventSubNotification(
                verified.messageId(),
                verified.messageTimestamp(),
                sub.id(),
                sub.type(),
                sub.version(),
                sub.condition(),
                event);
        transactions.executeWithoutResult(_ -> {
            if (!subscriptions.recordMessageIfNew(verified.messageId(), clock.instant(), MESSAGE_DEDUP_TTL)) {
                return;
            }
            for (var handler : handlers) {
                if (handler.supports(sub.type())) {
                    handler.handle(notification);
                }
            }
        });
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<String> handleRevocation(VerificationResult.Verified verified, JsonNode payload) {
        var sub = parseSubscription(payload.path("subscription"));
        if (sub == null) {
            return ResponseEntity.badRequest().build();
        }
        String status = textOrNull(payload.path("subscription").path("status"));
        transactions.executeWithoutResult(_ -> {
            if (!subscriptions.recordMessageIfNew(verified.messageId(), clock.instant(), MESSAGE_DEDUP_TTL)) {
                return;
            }
            subscriptions.markRevoked(sub.id(), sub.type(), sub.condition(), status, clock.instant());
        });
        return ResponseEntity.noContent().build();
    }

    private static @Nullable ParsedSubscription parseSubscription(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String id = textOrNull(node.path("id"));
        String type = textOrNull(node.path("type"));
        if (id == null || type == null) {
            return null;
        }
        String version = textOrNull(node.path("version"));
        Map<String, String> condition = new LinkedHashMap<>();
        JsonNode condNode = node.path("condition");
        if (condNode.isObject()) {
            condNode.properties().forEach(entry -> {
                if (entry.getValue().isString() || entry.getValue().isNumber() || entry.getValue().isBoolean()) {
                    condition.put(entry.getKey(), entry.getValue().asString());
                }
            });
        }
        return new ParsedSubscription(id, type, version == null ? "1" : version, condition);
    }

    private static @Nullable String textOrNull(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        String value = node.asString();
        return value.isBlank() ? null : value;
    }

    private static byte[] readBoundedBody(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > MAX_BODY_BYTES) {
                throw new PayloadTooLargeException();
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private record ParsedSubscription(String id, String type, String version, Map<String, String> condition) {}

    private static final class PayloadTooLargeException extends RuntimeException {}
}
