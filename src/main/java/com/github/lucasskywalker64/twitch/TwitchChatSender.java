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
        return send(accountId, null, null, message);
    }

    public SendResult sendForBinding(UUID accountId, UUID expectedStreamerBindingId,
                                     UUID expectedAssignmentId, String message) {
        return send(accountId, expectedStreamerBindingId, expectedAssignmentId, message);
    }

    private SendResult send(UUID accountId, @Nullable UUID expectedStreamerBindingId,
                            @Nullable UUID expectedAssignmentId, String message) {
        if (message == null || message.isBlank() || message.length() > MAX_MESSAGE_LENGTH) {
            return new SendResult.Rejected("INVALID_MESSAGE",
                    "Twitch chat messages must be between 1 and " + MAX_MESSAGE_LENGTH + " characters.");
        }
        TwitchOAuthSettings settings = installation.twitchOAuthSettings();
        if (!settings.enabled() || settings.clientId() == null || settings.clientSecret() == null) {
            return new SendResult.Paused("TWITCH_DISABLED");
        }

        var resolution = readTx.execute(_ -> resolveTarget(accountId, expectedStreamerBindingId, expectedAssignmentId));
        if (!(resolution instanceof TargetResolution.Ready(var target))) {
            return resolution instanceof TargetResolution.Failed(var failure)
                    ? failure : new SendResult.TemporarilyUnavailable();
        }

        var token = grants.accessToken(target.grantId());
        if (!(token instanceof TokenResult.Available(var accessToken, var scopes))) {
            return mapTokenFailure(token);
        }
        if (!TwitchCapability.CHAT_SEND.isSatisfiedBy(scopes)) {
            return new SendResult.ReauthorizationRequired("MISSING_SCOPES");
        }

        var limitWait = rateLimiter.tryAcquire(target.senderUserId());
        if (limitWait.isPresent()) {
            return new SendResult.RateLimited(limitWait.get());
        }

        var firstAttempt = client.sendMessage(settings.clientId(), accessToken,
                target.broadcasterUserId(), target.senderUserId(), message);
        if (!(firstAttempt instanceof SendHttpResult.Unauthorized)) {
            return mapHttpOutcome(target, firstAttempt);
        }

        var refreshed = grants.forceRefresh(target.grantId(), accessToken);
        if (!(refreshed instanceof TokenResult.Available(var refreshedToken, var refreshedScopes))) {
            return mapTokenFailure(refreshed);
        }
        if (!TwitchCapability.CHAT_SEND.isSatisfiedBy(refreshedScopes)) {
            return new SendResult.ReauthorizationRequired("MISSING_SCOPES");
        }

        var retryAttempt = client.sendMessage(settings.clientId(), refreshedToken,
                target.broadcasterUserId(), target.senderUserId(), message);
        if (retryAttempt instanceof SendHttpResult.Unauthorized) {
            log.warn("twitch_chat_send_unauthorized_after_refresh accountId={} senderUserId={}",
                    accountId, target.senderUserId());
            return new SendResult.ReauthorizationRequired("UNAUTHORIZED");
        }
        return mapHttpOutcome(target, retryAttempt);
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
                SELECT assignment_id, streamer_binding_id, twitch_user_id, grant_id
                FROM chat_assignment
                WHERE account_id = ?
                """, (rs, _) -> new ActiveChat(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getObject(4, UUID.class)), accountId).stream().findFirst().orElse(null);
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
        return new TargetResolution.Ready(new SendTarget(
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

    private SendResult mapHttpOutcome(SendTarget target, SendHttpResult result) {
        return switch (result) {
            case SendHttpResult.Delivered(var messageId) ->
                    new SendResult.Sent(messageId, target.senderUserId(), target.broadcasterUserId());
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
            case SendHttpResult.TransientFailure(var message) -> {
                log.warn("twitch_chat_send_transient_failure senderUserId={} broadcasterUserId={} detail={}",
                        target.senderUserId(), target.broadcasterUserId(), message);
                yield new SendResult.TemporarilyUnavailable();
            }
            case SendHttpResult.Unauthorized _ ->
                    new SendResult.ReauthorizationRequired("UNAUTHORIZED");
        };
    }

    public sealed interface SendResult {
        record Sent(String messageId, String senderUserId, String broadcasterUserId) implements SendResult {}
        record RateLimited(Duration retryAfter) implements SendResult {}
        record ReauthorizationRequired(String reason) implements SendResult {}
        record Paused(String reason) implements SendResult {}
        record StaleAssignment(String reason) implements SendResult {}
        record Rejected(String code, String message) implements SendResult {}
        record TemporarilyUnavailable() implements SendResult {}
    }

    private record ActiveStreamer(UUID bindingId, String twitchUserId) {
    }

    private record ActiveChat(UUID assignmentId, UUID streamerBindingId, String senderUserId, UUID grantId) {
    }

    private record SendTarget(String broadcasterUserId, String senderUserId, UUID grantId) {
    }

    private sealed interface TargetResolution {
        record Ready(SendTarget target) implements TargetResolution {}
        record Failed(SendResult result) implements TargetResolution {}
    }
}
