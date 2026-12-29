package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Source;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

@Service
public class YouTubeSubscriptions {

    static final Duration VERIFY_WAIT = Duration.ofMinutes(2);
    static final Duration MAX_RENEW_LEAD = Duration.ofHours(24);
    static final int MAX_BACKOFF_SECONDS = 300;
    static final int MAX_REJECTED_BACKOFF_SECONDS = 900;
    private static final long RENEW_LEAD_DIVISOR = 5L;
    private static final long TRANSIENT_BACKOFF_BASE_SECONDS = 2L;
    private static final int TRANSIENT_BACKOFF_MAX_SHIFT = 8;
    private static final long REJECTED_BACKOFF_BASE_SECONDS = 30L;
    private static final int REJECTED_BACKOFF_MAX_SHIFT = 5;
    private static final int SECRET_BYTES = 32;
    private static final int BATCH_SIZE = 8;
    private static final Logger log = LoggerFactory.getLogger(YouTubeSubscriptions.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final YouTubeNotificationsRepository repository;
    private final YouTubeProvider provider;
    private final InstallationConfigurationService installation;
    private final Clock clock;

    YouTubeSubscriptions(YouTubeNotificationsRepository repository, YouTubeProvider provider,
                         InstallationConfigurationService installation, Clock clock) {
        this.repository = repository;
        this.provider = provider;
        this.installation = installation;
        this.clock = clock;
    }

    public record HealthSummary(int activeSubscriptions, int syncingSubscriptions, int failingSubscriptions,
                                int pendingCleanups, int failingCleanups, boolean retryAvailable,
                                String status, String message) {}

    @Transactional(readOnly = true, timeout = 5)
    public HealthSummary health() {
        var now = clock.instant();
        boolean ready = installation.youTubeSettings().ready();
        var counts = repository.healthCounts(now);
        boolean hasFailures = (ready && counts.failingSubscriptions() > 0) || counts.failingCleanups() > 0;
        boolean hasPending = (ready && counts.syncingSubscriptions() > 0) || counts.pendingCleanups() > 0;
        boolean retryAvailable = (ready && counts.waitingRetrySubscriptions() > 0) || counts.waitingRetryCleanups() > 0;
        String status;
        String message;
        if (hasFailures) {
            status = "DEGRADED";
            message = "Some YouTube subscriptions or hub cleanups are failing and retrying automatically. Check server logs for details.";
        } else if (!ready) {
            if (counts.pendingCleanups() > 0) {
                status = "SYNCING";
                message = "YouTube is disabled. Remaining hub cleanups are finishing in the background.";
            } else {
                status = "DISABLED";
                message = "YouTube is disabled.";
            }
        } else if (hasPending) {
            status = "SYNCING";
            message = "YouTube subscriptions or hub cleanups are syncing.";
        } else if (counts.activeSubscriptions() > 0) {
            status = "HEALTHY";
            message = "All YouTube subscriptions are active.";
        } else {
            status = "HEALTHY";
            message = "No guilds are following YouTube channels yet.";
        }
        return new HealthSummary(counts.activeSubscriptions(), counts.syncingSubscriptions(),
                counts.failingSubscriptions(), counts.pendingCleanups(), counts.failingCleanups(),
                retryAvailable, status, message);
    }

    public HealthSummary retryNow() {
        repository.resetRetriesNow(clock.instant());
        requestPending();
        return health();
    }

    @EventListener
    void onPublicUrlChanged(InstallationConfigurationService.PublicUrlChanged event) {
        var now = clock.instant();
        if (event.newOrigin() != null) {
            String webhookBase = event.newOrigin() + OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH;
            int rebound = repository.rebindOrigin(webhookBase, now, UUID::randomUUID, YouTubeSubscriptions::newSecret);
            if (rebound > 0) {
                log.info("Rebound {} YouTube subscription(s) to updated public base URL", rebound);
            }
        } else {
            int cleared = repository.clearOriginCallbacks(now, UUID::randomUUID, YouTubeSubscriptions::newSecret);
            if (cleared > 0) {
                log.info("Scheduled hub cleanup for {} YouTube subscription(s) after public base URL was cleared", cleared);
            }
        }
    }

    @EventListener
    void onYouTubeChanged(InstallationConfigurationService.YouTubeChanged event) {
        if (event.configured()) {
            repository.resetBackoffForConfigChange(clock.instant());
        }
    }

    @Scheduled(fixedDelay = 2000)
    void requestPending() {
        var now = clock.instant();
        reconcileCleanups(now);
        var settings = installation.youTubeSettings();
        if (!settings.ready()) return;
        int rebound = repository.rebindOrigin(settings.webhookUrl(), now, UUID::randomUUID, YouTubeSubscriptions::newSecret);
        if (rebound > 0) {
            log.info("Rebound {} YouTube subscription(s) with mismatched callback origin", rebound);
        }
        reconcileSubscriptions(now);
    }

    @Transactional(timeout = 5)
    boolean confirm(UUID callbackId, String topic, String mode, @Nullable Long lease) {
        String channelId = YouTubeNotificationsRepository.channelIdFromTopic(topic);
        if (channelId == null) return false;
        var now = clock.instant();
        if ("unsubscribe".equals(mode)) {
            return repository.completeCleanup(callbackId, channelId, now);
        }
        if ("denied".equals(mode)) {
            if (repository.recordDenied(callbackId, channelId,
                    failures -> now.plusSeconds(rejectedBackoffSeconds(failures)))) {
                log.warn("YouTube hub denied subscription callbackId={} channel={}", callbackId, channelId);
                return true;
            }
            if (repository.recordCleanupDenied(callbackId, channelId,
                    failures -> now.plusSeconds(rejectedBackoffSeconds(failures)))) {
                log.warn("YouTube hub denied unsubscribe cleanup callbackId={} channel={}", callbackId, channelId);
                return true;
            }
            return false;
        }
        if ("subscribe".equals(mode) && lease != null) {
            return repository.verify(callbackId, channelId, now, now.plusSeconds(lease), renewAt(now, lease));
        }
        return false;
    }

    @Transactional(readOnly = true, timeout = 5)
    @Nullable Source verifiedSource(UUID callbackId) {
        return repository.findByCallbackId(callbackId).filter(source -> source.verified(clock.instant())).orElse(null);
    }

    void receive(Source source, Set<String> videoIds) {
        if (videoIds.isEmpty()) return;
        var settings = installation.youTubeSettings();
        if (!settings.ready()) throw new YouTubeProvider.Unavailable();
        Set<String> verified = provider.verifyVideos(videoIds, source.channelId(), settings.apiKey());
        repository.receive(source.id(), verified, clock.instant());
    }

    static Instant renewAt(Instant now, long leaseSeconds) {
        if (leaseSeconds <= 1) {
            return now.plusSeconds(leaseSeconds);
        }
        long leadSeconds = Math.min(MAX_RENEW_LEAD.toSeconds(), Math.max(1L, leaseSeconds / RENEW_LEAD_DIVISOR));
        return now.plusSeconds(leaseSeconds - Math.min(leadSeconds, leaseSeconds - 1));
    }

    static long transientBackoffSeconds(int failures) {
        return Math.min(MAX_BACKOFF_SECONDS,
                TRANSIENT_BACKOFF_BASE_SECONDS << Math.min(Math.max(1, failures), TRANSIENT_BACKOFF_MAX_SHIFT));
    }

    static long rejectedBackoffSeconds(int failures) {
        return Math.min(MAX_REJECTED_BACKOFF_SECONDS,
                REJECTED_BACKOFF_BASE_SECONDS << Math.min(Math.max(1, failures), REJECTED_BACKOFF_MAX_SHIFT));
    }

    static String newSecret() {
        var secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        return HexFormat.of().formatHex(secret);
    }

    private void reconcileCleanups(Instant now) {
        int pruned = repository.pruneExpiredCleanups(now);
        if (pruned > 0) {
            log.warn("Retired {} expired YouTube hub unsubscribe cleanup(s) after lease expiry", pruned);
        }
        for (var cleanup : repository.claimDueCleanups(now, VERIFY_WAIT, MAX_BACKOFF_SECONDS, BATCH_SIZE)) {
            if (cleanup.failureCount() > 0) {
                log.warn("Retrying YouTube hub unsubscribe for channel={} callbackId={} failures={}",
                        cleanup.channelId(), cleanup.callbackId(), cleanup.failureCount());
            }
            if (!provider.unsubscribe(cleanup)) {
                int nextFailures = cleanup.failureCount() + 1;
                Instant retryAt = clock.instant().plusSeconds(transientBackoffSeconds(nextFailures));
                if (cleanup.requestedAt() != null
                        && repository.recordCleanupFailure(cleanup.callbackId(), cleanup.requestedAt(), retryAt,
                        "YouTube could not confirm unsubscribe. Retrying.")) {
                    log.warn("YouTube hub unsubscribe request failed for channel={} callbackId={} failures={}",
                            cleanup.channelId(), cleanup.callbackId(), nextFailures);
                }
            }
        }
    }

    private void reconcileSubscriptions(Instant now) {
        for (var source : repository.claimDueSubscriptions(now, VERIFY_WAIT, MAX_BACKOFF_SECONDS, BATCH_SIZE)) {
            if (source.failureCount() > 0) {
                log.warn("Retrying YouTube hub subscribe for guild={} channel={} action={} failures={}",
                        source.guildId(), source.channelId(), source.pendingAction(), source.failureCount());
            }
            if (!provider.subscribe(source)) {
                int nextFailures = source.failureCount() + 1;
                Instant retryAt = clock.instant().plusSeconds(transientBackoffSeconds(nextFailures));
                if (source.requestedAt() != null
                        && repository.recordSubscribeFailure(source.id(), source.requestedAt(), retryAt,
                        "YouTube could not verify the subscription. Retrying.")) {
                    log.warn("YouTube hub subscribe request failed for guild={} channel={} action={} failures={}",
                            source.guildId(), source.channelId(), source.pendingAction(), nextFailures);
                }
            }
        }
    }
}
