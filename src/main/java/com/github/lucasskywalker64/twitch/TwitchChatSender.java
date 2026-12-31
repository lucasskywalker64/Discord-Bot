package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import com.github.lucasskywalker64.twitch.TwitchChatClient.SendHttpResult;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

@Service
public class TwitchChatSender {
    static final int MAX_MESSAGE_LENGTH = 500;
    private static final Logger log = LoggerFactory.getLogger(TwitchChatSender.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final TwitchChatClient client;
    private final TwitchChatRateLimiter rateLimiter;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;

    public TwitchChatSender(InstallationConfigurationService installation, TwitchGrants grants,
                            TwitchChatClient client, TwitchChatRateLimiter rateLimiter,
                            JdbcTemplate db, PlatformTransactionManager transactionManager) {
        this.installation = installation;
        this.grants = grants;
        this.client = client;
        this.rateLimiter = rateLimiter;
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    }

    public SendResult sendForAccount(UUID accountId, String message) {
        return send(accountId, null, null, message, null);
    }

    public SendResult sendForBinding(UUID accountId, UUID expectedStreamerBindingId,
                                     UUID expectedAssignmentId, String message) {
        return send(accountId, expectedStreamerBindingId, expectedAssignmentId, message, null);
    }

    /**
     * Rechecks feature-specific delivery authority before dispatch and reports unconfirmed attempts separately.
     */
    public SendResult sendForBinding(UUID accountId, UUID expectedStreamerBindingId,
                                     UUID expectedAssignmentId, String message, BooleanSupplier deliveryAllowed) {
        return send(accountId, expectedStreamerBindingId, expectedAssignmentId, message, deliveryAllowed);
    }

    private SendResult send(UUID accountId, @Nullable UUID expectedStreamerBindingId,
                            @Nullable UUID expectedAssignmentId, String message,
                            @Nullable BooleanSupplier deliveryAllowed) {
        if (message == null || message.isBlank() || message.length() > MAX_MESSAGE_LENGTH) {
            return new SendResult.Rejected("INVALID_MESSAGE",
                    "Twitch chat messages must be between 1 and " + MAX_MESSAGE_LENGTH + " characters.");
        }
        if (!isTwitchEnabled(installation.twitchOAuthSettings())) {
            return new SendResult.Paused("TWITCH_DISABLED");
        }

        var resolution = readTx.execute(_ -> resolveTarget(accountId, expectedStreamerBindingId, expectedAssignmentId));
        if (!(resolution instanceof TargetResolution.Ready(var target))) {
            return resolution instanceof TargetResolution.Failed(var failure)
                    ? failure : new SendResult.TemporarilyUnavailable();
        }

        var token = grants.accessToken(target.grantId());
        if (!(token instanceof TokenResult.Available(var clientId, var accessToken, var scopes))) {
            return mapTokenFailure(token);
        }
        if (!TwitchCapability.CHAT_SEND.isSatisfiedBy(scopes)) {
            return new SendResult.ReauthorizationRequired("MISSING_SCOPES");
        }

        var preDispatchFailure = recheckBeforeDispatch(accountId, target);
        if (preDispatchFailure != null) {
            return preDispatchFailure;
        }

        var limitWait = rateLimiter.tryAcquire(target.senderUserId());
        if (limitWait.isPresent()) {
            return new SendResult.RateLimited(limitWait.get());
        }

        if (deliveryAllowed != null && !deliveryAllowed.getAsBoolean()) {
            return new SendResult.StaleAssignment("DELIVERY_FENCE_CHANGED");
        }
        var firstAttempt = client.sendMessage(clientId, accessToken,
                target.channelUserId(), target.senderUserId(), message);
        if (!(firstAttempt instanceof SendHttpResult.Unauthorized)) {
            return mapHttpOutcome(target, firstAttempt, deliveryAllowed != null);
        }

        var refreshed = grants.forceRefresh(target.grantId(), accessToken);
        if (!(refreshed instanceof TokenResult.Available(var refreshedClientId, var refreshedToken, var refreshedScopes))) {
            return mapTokenFailure(refreshed);
        }
        if (!TwitchCapability.CHAT_SEND.isSatisfiedBy(refreshedScopes)) {
            return new SendResult.ReauthorizationRequired("MISSING_SCOPES");
        }

        var preRetryFailure = recheckBeforeDispatch(accountId, target);
        if (preRetryFailure != null) {
            return preRetryFailure;
        }

        var cooldownWait = rateLimiter.activeCooldown(target.senderUserId());
        if (cooldownWait.isPresent()) {
            return new SendResult.RateLimited(cooldownWait.get());
        }

        if (deliveryAllowed != null && !deliveryAllowed.getAsBoolean()) {
            return new SendResult.StaleAssignment("DELIVERY_FENCE_CHANGED");
        }
        var retryAttempt = client.sendMessage(refreshedClientId, refreshedToken,
                target.channelUserId(), target.senderUserId(), message);
        if (retryAttempt instanceof SendHttpResult.Unauthorized) {
            log.warn("twitch_chat_send_unauthorized_after_refresh accountId={} senderUserId={}",
                    accountId, target.senderUserId());
            return reconcileRejectedRetryToken(target, refreshedToken);
        }
        return mapHttpOutcome(target, retryAttempt, deliveryAllowed != null);
    }

    private SendResult reconcileRejectedRetryToken(SendTarget target, String rejectedToken) {
        var verified = grants.verifyRejectedToken(target.grantId(), rejectedToken);
        if (verified instanceof TokenResult.Available(_, _, var scopes)) {
            if (!TwitchCapability.CHAT_SEND.isSatisfiedBy(scopes)) {
                return new SendResult.ReauthorizationRequired("MISSING_SCOPES");
            }
            return new SendResult.TemporarilyUnavailable();
        }
        return mapTokenFailure(verified);
    }

    private @Nullable SendResult recheckBeforeDispatch(UUID accountId, SendTarget target) {
        if (!isTwitchEnabled(installation.twitchOAuthSettings())) {
            return new SendResult.Paused("TWITCH_DISABLED");
        }
        var current = readTx.execute(_ -> resolveTarget(accountId, target.streamerBindingId(), target.assignmentId()));
        if (current instanceof TargetResolution.Ready) {
            return null;
        }
        return current instanceof TargetResolution.Failed(var failure)
                ? failure : new SendResult.TemporarilyUnavailable();
    }

    private static boolean isTwitchEnabled(TwitchOAuthSettings settings) {
        return settings.enabled() && settings.clientId() != null && settings.clientSecret() != null;
    }

    private TargetResolution resolveTarget(UUID accountId, @Nullable UUID expectedStreamerBindingId,
                                           @Nullable UUID expectedAssignmentId) {
        var streamer = db.query("""
                SELECT binding_id, twitch_user_id
                FROM streamer_link
                WHERE account_id = ? AND state = 'ACTIVE'
                """, (rs, _) -> new ActiveStreamer(rs.getObject(1, UUID.class), rs.getString(2)),
                accountId).stream().findFirst().orElse(null);
        if (streamer == null) {
            return expectedStreamerBindingId != null
                    ? new TargetResolution.Failed(new SendResult.StaleAssignment("STREAMER_BINDING_CHANGED"))
                    : new TargetResolution.Failed(new SendResult.Paused("NO_ACTIVE_STREAMER"));
        }
        if (expectedStreamerBindingId != null && !streamer.bindingId().equals(expectedStreamerBindingId)) {
            return new TargetResolution.Failed(new SendResult.StaleAssignment("STREAMER_BINDING_CHANGED"));
        }
        var assignment = db.query("""
                SELECT assignment_id, streamer_binding_id, mode, twitch_user_id, grant_id
                FROM chat_assignment
                WHERE account_id = ?
                """, (rs, _) -> new ActiveChat(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                ChatAssignments.ChatMode.valueOf(rs.getString(3)),
                rs.getString(4),
                rs.getObject(5, UUID.class)), accountId).stream().findFirst().orElse(null);
        if (assignment == null) {
            return expectedAssignmentId != null
                    ? new TargetResolution.Failed(new SendResult.StaleAssignment("CHAT_ASSIGNMENT_CHANGED"))
                    : new TargetResolution.Failed(new SendResult.Paused("NO_CHAT_ASSIGNMENT"));
        }
        if (!assignment.streamerBindingId().equals(streamer.bindingId())) {
            return new TargetResolution.Failed(new SendResult.StaleAssignment("STREAMER_BINDING_CHANGED"));
        }
        if (expectedAssignmentId != null && !assignment.assignmentId().equals(expectedAssignmentId)) {
            return new TargetResolution.Failed(new SendResult.StaleAssignment("CHAT_ASSIGNMENT_CHANGED"));
        }
        if (assignment.mode() == ChatAssignments.ChatMode.SHARED) {
            var shared = db.query("""
                    SELECT enabled, twitch_user_id, grant_id
                    FROM shared_chat_account
                    WHERE id = 1
                    """, (rs, _) -> new SharedAccountState(
                    rs.getBoolean(1), rs.getString(2), rs.getObject(3, UUID.class)))
                    .stream().findFirst().orElse(null);
            if (shared == null) {
                return expectedAssignmentId != null
                        ? new TargetResolution.Failed(new SendResult.StaleAssignment("CHAT_ASSIGNMENT_CHANGED"))
                        : new TargetResolution.Failed(new SendResult.Paused("SHARED_CHAT_DISABLED"));
            }
            if (!shared.enabled()) {
                return new TargetResolution.Failed(new SendResult.Paused("SHARED_CHAT_DISABLED"));
            }
            if (!shared.twitchUserId().equals(assignment.senderUserId())
                    || !shared.grantId().equals(assignment.grantId())) {
                return new TargetResolution.Failed(new SendResult.StaleAssignment("CHAT_ASSIGNMENT_CHANGED"));
            }
        }
        return new TargetResolution.Ready(new SendTarget(
                streamer.bindingId(), assignment.assignmentId(),
                streamer.twitchUserId(), assignment.senderUserId(), assignment.grantId()));
    }

    private SendResult mapTokenFailure(TokenResult result) {
        return switch (result) {
            case TokenResult.Paused(var reason) -> new SendResult.Paused(reason);
            case TokenResult.ReauthorizationRequired(var reason) -> new SendResult.ReauthorizationRequired(reason);
            case TokenResult.NotFound _ -> new SendResult.StaleAssignment("GRANT_MISSING");
            case TokenResult.TemporarilyUnavailable _ -> new SendResult.TemporarilyUnavailable();
            case TokenResult.Available _ -> throw new IllegalStateException("Unexpected available token");
        };
    }

    private SendResult mapHttpOutcome(SendTarget target, SendHttpResult result, boolean stopOnUnconfirmedDelivery) {
        return switch (result) {
            case SendHttpResult.Delivered(var messageId) ->
                    new SendResult.Sent(messageId, target.senderUserId(), target.channelUserId());
            case SendHttpResult.Dropped(var code, var message) ->
                    new SendResult.Rejected(code, message);
            case SendHttpResult.Forbidden(var message) ->
                    new SendResult.Rejected("FORBIDDEN", message);
            case SendHttpResult.Rejected(var status, var message) ->
                    new SendResult.Rejected("HTTP_" + status, message);
            case SendHttpResult.RateLimited(var resetAt, var retryAfter) -> {
                Duration wait = rateLimiter.recordRateLimited(target.senderUserId(), resetAt, retryAfter);
                yield new SendResult.RateLimited(wait);
            }
            case SendHttpResult.TransientFailure(var message, var deliveryUnconfirmed) -> {
                log.warn("twitch_chat_send_transient_failure senderUserId={} channelUserId={} detail={}",
                        target.senderUserId(), target.channelUserId(), message);
                yield stopOnUnconfirmedDelivery && deliveryUnconfirmed
                        ? new SendResult.DeliveryUnconfirmed()
                        : new SendResult.TemporarilyUnavailable();
            }
            case SendHttpResult.Unauthorized _ ->
                    new SendResult.TemporarilyUnavailable();
        };
    }

    public sealed interface SendResult {
        record Sent(String messageId, String senderUserId, String channelUserId) implements SendResult {}
        record RateLimited(Duration retryAfter) implements SendResult {}
        record ReauthorizationRequired(String reason) implements SendResult {}
        record Paused(String reason) implements SendResult {}
        record StaleAssignment(String reason) implements SendResult {}
        record Rejected(String code, String message) implements SendResult {}
        record TemporarilyUnavailable() implements SendResult {}
        record DeliveryUnconfirmed() implements SendResult {}
    }

    private record ActiveStreamer(UUID bindingId, String twitchUserId) {
    }

    private record ActiveChat(UUID assignmentId, UUID streamerBindingId, ChatAssignments.ChatMode mode,
                              String senderUserId, UUID grantId) {
    }

    private record SharedAccountState(boolean enabled, String twitchUserId, UUID grantId) {
    }

    private record SendTarget(UUID streamerBindingId, UUID assignmentId,
                              String channelUserId, String senderUserId, UUID grantId) {
    }

    private sealed interface TargetResolution {
        record Ready(SendTarget target) implements TargetResolution {}
        record Failed(SendResult result) implements TargetResolution {}
    }
}
