package com.github.lucasskywalker64.twitch.eventsub;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchEventSubSettings;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.RemoteEventSubSubscription;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.SubscriptionCreateResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.SubscriptionDeleteResult;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository.SubscriptionRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class EventSubReconciler {

    public static final String INVALID_CALLBACK_MESSAGE =
            "Twitch EventSub webhooks require an HTTPS public base URL on port 443. "
                    + "Update the installation's public URL to enable live notifications.";

    private static final Logger log = LoggerFactory.getLogger(EventSubReconciler.class);
    private static final long MAX_BACKOFF_SECONDS = 300L;
    private static final long MAX_REJECTED_BACKOFF_SECONDS = 900L;
    private static final long CONFIG_BLOCKED_RETRY_SECONDS = 24L * 60 * 60;

    private final EventSubSubscriptionRepository subscriptions;
    private final InstallationConfigurationService installation;
    private final TwitchHelixClient helix;
    private final Clock clock;
    private final boolean requireHttpsCallback;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile long lastConfigRevision = -1L;

    public EventSubReconciler(EventSubSubscriptionRepository subscriptions,
                              InstallationConfigurationService installation,
                              TwitchHelixClient helix,
                              Clock clock,
                              @Value("${dashboard.twitch.eventsub.require-https-callback:true}")
                              boolean requireHttpsCallback) {
        this.subscriptions = subscriptions;
        this.installation = installation;
        this.helix = helix;
        this.clock = clock;
        this.requireHttpsCallback = requireHttpsCallback;
    }

    @TransactionalEventListener
    public void onConfigurationChanged(InstallationConfigurationService.Changed event) {
        try {
            subscriptions.resetBackoffForConfigChange(clock.instant());
        } catch (RuntimeException failure) {
            log.warn("Could not reset EventSub backoff after configuration change", failure);
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void reconcileScheduled() {
        reconcileNow();
    }

    public void reconcileNow() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            Instant now = clock.instant();
            subscriptions.pruneExpiredMessages(now);
            TwitchEventSubSettings settings = installation.twitchEventSubSettings();
            if (settings.revision() != lastConfigRevision) {
                lastConfigRevision = settings.revision();
                subscriptions.resetBackoffForConfigChange(now);
            }
            if (!settings.isReady()) {
                return;
            }
            String secret = settings.webhookSecret();
            if (secret == null || secret.isBlank()) {
                secret = installation.ensureTwitchEventSubSecret();
            }
            List<SubscriptionRecord> due = subscriptions.findDueWork(now, settings.clientId(), settings.webhookUrl());
            for (var item : due) {
                if (!item.desired()) {
                    reconcileDelete(settings, item);
                } else {
                    reconcileDesired(settings, secret, item);
                }
            }
        } catch (RuntimeException failure) {
            log.warn("EventSub reconciliation pass failed", failure);
        } finally {
            running.set(false);
        }
    }

    private void reconcileDelete(TwitchEventSubSettings settings, SubscriptionRecord item) {
        Instant now = clock.instant();
        if (item.remoteSubscriptionId() == null || !Objects.equals(item.twitchClientId(), settings.clientId())) {
            subscriptions.deleteLocalIfUndesired(item.id());
            return;
        }
        switch (helix.deleteEventSubSubscription(settings, item.remoteSubscriptionId())) {
            case SubscriptionDeleteResult.Deleted _, SubscriptionDeleteResult.NotFound _ ->
                    subscriptions.deleteLocalIfUndesired(item.id());
            case SubscriptionDeleteResult.TransientFailure(var message) -> {
                int nextFailures = item.failures() + 1;
                subscriptions.recordFailure(item.id(), false, EventSubSubscriptionRepository.STATE_DELETING,
                        message, nextFailures, backoff(now, nextFailures), now);
            }
        }
    }

    private void reconcileDesired(TwitchEventSubSettings settings, String secret, SubscriptionRecord item) {
        Instant now = clock.instant();
        boolean credentialsChanged = item.remoteSubscriptionId() != null
                && !Objects.equals(item.twitchClientId(), settings.clientId());
        boolean callbackChanged = item.remoteSubscriptionId() != null
                && !Objects.equals(item.callbackUrl(), settings.webhookUrl());

        if (credentialsChanged) {
            subscriptions.clearRemoteSubscription(item.id(), now);
            item = withClearedRemote(item);
        } else if (callbackChanged || EventSubSubscriptionRepository.STATE_REVOKED.equals(item.state())) {
            if (item.remoteSubscriptionId() != null) {
                var deleted = helix.deleteEventSubSubscription(settings, item.remoteSubscriptionId());
                if (deleted instanceof SubscriptionDeleteResult.TransientFailure(var message)) {
                    int nextFailures = item.failures() + 1;
                    subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_PENDING,
                            message, nextFailures, backoff(now, nextFailures), now);
                    return;
                }
            }
            subscriptions.clearRemoteSubscription(item.id(), now);
            item = withClearedRemote(item);
        }

        if (requireHttpsCallback && !isValidTwitchWebhookCallback(settings.webhookUrl())) {
            subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_FAILED,
                    INVALID_CALLBACK_MESSAGE, 0, now.plusSeconds(CONFIG_BLOCKED_RETRY_SECONDS), now);
            return;
        }

        if (item.remoteSubscriptionId() != null
                && EventSubSubscriptionRepository.STATE_PENDING.equals(item.state())
                && Objects.equals(item.twitchClientId(), settings.clientId())
                && Objects.equals(item.callbackUrl(), settings.webhookUrl())) {
            if (syncExistingRemote(settings, item, now)) {
                return;
            }
            item = withClearedRemote(item);
        }

        var created = helix.createEventSubSubscription(
                settings,
                item.subscriptionType(),
                item.subscriptionVersion(),
                item.condition(),
                settings.webhookUrl(),
                secret);
        switch (created) {
            case SubscriptionCreateResult.Created(var remote) -> {
                boolean enabled = "enabled".equalsIgnoreCase(remote.status());
                boolean recorded = subscriptions.recordCreated(item.id(), remote.id(), settings.clientId(),
                        settings.webhookUrl(), enabled, clock.instant());
                if (!recorded) {
                    // Desired state became false concurrently while POST was in flight; clean up immediately.
                    helix.deleteEventSubSubscription(settings, remote.id());
                }
            }
            case SubscriptionCreateResult.AlreadyExists _ -> reconcileConflict(settings, secret, item, now);
            case SubscriptionCreateResult.Rejected(_, var message) -> {
                int nextFailures = item.failures() + 1;
                subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_FAILED,
                        message, nextFailures, rejectedBackoff(now, nextFailures), now);
            }
            case SubscriptionCreateResult.TransientFailure(var message) -> {
                int nextFailures = item.failures() + 1;
                subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_PENDING,
                        message, nextFailures, backoff(now, nextFailures), now);
            }
        }
    }

    private boolean syncExistingRemote(TwitchEventSubSettings settings, SubscriptionRecord item, Instant now) {
        return switch (adoptOrPruneRemote(settings, item, now)) {
            case RemoteSync.ADOPTED, RemoteSync.TRANSIENT_FAILURE -> true;
            case RemoteSync.NONE_MATCHED -> {
                subscriptions.clearRemoteSubscription(item.id(), now);
                yield false;
            }
        };
    }

    private void reconcileConflict(TwitchEventSubSettings settings, String secret, SubscriptionRecord item, Instant now) {
        if (adoptOrPruneRemote(settings, item, now) != RemoteSync.NONE_MATCHED) {
            return;
        }
        var recreated = helix.createEventSubSubscription(
                settings, item.subscriptionType(), item.subscriptionVersion(),
                item.condition(), settings.webhookUrl(), secret);
        if (recreated instanceof SubscriptionCreateResult.Created(var remote)) {
            boolean recorded = subscriptions.recordCreated(item.id(), remote.id(), settings.clientId(),
                    settings.webhookUrl(), "enabled".equalsIgnoreCase(remote.status()), clock.instant());
            if (!recorded) {
                helix.deleteEventSubSubscription(settings, remote.id());
            }
            return;
        }
        int nextFailures = item.failures() + 1;
        subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_PENDING,
                "Unable to reconcile existing EventSub subscription.", nextFailures, backoff(now, nextFailures), now);
    }

    private RemoteSync adoptOrPruneRemote(TwitchEventSubSettings settings, SubscriptionRecord item, Instant now) {
        try {
            // Raid subscriptions name the destination as to_broadcaster_user_id, not user_id.
            List<RemoteEventSubSubscription> remotes = "channel.raid".equals(item.subscriptionType())
                    ? helix.listEventSubSubscriptions(settings, item.subscriptionType(), null)
                    : helix.listEventSubSubscriptions(settings, null, item.broadcasterUserId());
            for (var remote : remotes) {
                if (!matchesCondition(item, remote)) {
                    continue;
                }
                if (Objects.equals(remote.callbackUrl(), settings.webhookUrl())
                        && ("enabled".equalsIgnoreCase(remote.status())
                        || "webhook_callback_verification_pending".equalsIgnoreCase(remote.status()))) {
                    boolean enabled = "enabled".equalsIgnoreCase(remote.status());
                    boolean recorded = subscriptions.recordCreated(item.id(), remote.id(), settings.clientId(),
                            settings.webhookUrl(), enabled, now);
                    if (!recorded) {
                        helix.deleteEventSubSubscription(settings, remote.id());
                    }
                    return RemoteSync.ADOPTED;
                }
                helix.deleteEventSubSubscription(settings, remote.id());
            }
            return RemoteSync.NONE_MATCHED;
        } catch (RestClientException failure) {
            log.warn("EventSub remote subscription lookup failed for broadcasterId={}", item.broadcasterUserId(), failure);
            int nextFailures = item.failures() + 1;
            subscriptions.recordFailure(item.id(), true, EventSubSubscriptionRepository.STATE_PENDING,
                    "Twitch EventSub status check failed.", nextFailures, backoff(now, nextFailures), now);
            return RemoteSync.TRANSIENT_FAILURE;
        }
    }

    private enum RemoteSync { ADOPTED, NONE_MATCHED, TRANSIENT_FAILURE }

    private static boolean matchesCondition(SubscriptionRecord local, RemoteEventSubSubscription remote) {
        return local.subscriptionType().equals(remote.type())
                && local.conditionKey().equals(EventSubSubscriptionRepository.conditionKey(remote.condition()));
    }

    private static SubscriptionRecord withClearedRemote(SubscriptionRecord item) {
        return new SubscriptionRecord(
                item.id(), item.subscriptionType(), item.subscriptionVersion(), item.conditionKey(),
                item.condition(), item.broadcasterUserId(), null, null, null,
                EventSubSubscriptionRepository.STATE_PENDING, item.desired(), item.lastError(),
                item.failures(), item.retryAt());
    }

    private static Instant backoff(Instant now, int failures) {
        long seconds = Math.min(MAX_BACKOFF_SECONDS, 2L << Math.min(failures, 8));
        return now.plusSeconds(seconds);
    }

    static boolean isValidTwitchWebhookCallback(@Nullable String callbackUrl) {
        if (callbackUrl == null || callbackUrl.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(callbackUrl);
            String host = uri.getHost();
            int port = uri.getPort();
            return "https".equalsIgnoreCase(uri.getScheme())
                    && host != null && !host.isBlank()
                    && (port == -1 || port == 443);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static Instant rejectedBackoff(Instant now, int failures) {
        long seconds = Math.min(MAX_REJECTED_BACKOFF_SECONDS, 30L << Math.min(failures, 5));
        return now.plusSeconds(seconds);
    }
}
