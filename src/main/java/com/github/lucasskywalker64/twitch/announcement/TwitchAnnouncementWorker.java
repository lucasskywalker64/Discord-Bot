package com.github.lucasskywalker64.twitch.announcement;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.EditResult;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.LivePayload;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.OfflineVodPayload;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.ReconcileResult;
import com.github.lucasskywalker64.twitch.announcement.TwitchAnnouncementDiscordGateway.SendResult;
import com.github.lucasskywalker64.twitch.announcement.TwitchStreamAnnouncementRepository.AnnouncementRecord;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class TwitchAnnouncementWorker {

    private static final Logger log = LoggerFactory.getLogger(TwitchAnnouncementWorker.class);
    private static final int BATCH_SIZE = 20;
    private static final int MAX_THUMBNAIL_RETRIES = 3;
    private static final int MAX_VOD_TRANSIENT_FAILURES = 6;
    private static final int MAX_SEND_TRANSIENT_FAILURES = 8;
    private static final Duration AMBIGUOUS_RECONCILE_DELAY = Duration.ofSeconds(5);
    private static final Duration MIN_VOD_RECHECK_DELAY = Duration.ofSeconds(30);
    private static final long MAX_BACKOFF_SECONDS = 300L;

    private final TwitchStreamAnnouncementRepository repository;
    private final TwitchHelixClient helix;
    private final TwitchAnnouncementDiscordGateway discord;
    private final ConfiguredGuilds configuredGuilds;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean();

    public TwitchAnnouncementWorker(TwitchStreamAnnouncementRepository repository,
                                    TwitchHelixClient helix,
                                    TwitchAnnouncementDiscordGateway discord,
                                    ConfiguredGuilds configuredGuilds,
                                    PlatformTransactionManager transactionManager,
                                    Clock clock) {
        this.repository = repository;
        this.helix = helix;
        this.discord = discord;
        this.configuredGuilds = configuredGuilds;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduledPass() {
        processOnce();
    }

    public void processOnce() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            processPendingSends();
            processThumbnailRefreshes();
            processOfflineVodChecks();
        } catch (RuntimeException failure) {
            log.warn("Twitch announcement worker pass failed", failure);
        } finally {
            running.set(false);
        }
    }

    private void processPendingSends() {
        List<AnnouncementRecord> claimed = Objects.requireNonNull(
                tx.execute(_ -> repository.claimDuePendingSends(clock.instant(), BATCH_SIZE)));
        for (var record : claimed) {
            handlePendingSend(record);
        }
    }

    private void handlePendingSend(AnnouncementRecord record) {
        Instant now = clock.instant();
        if (configuredGuilds.missing(record.guildId())) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_CANCELLED,
                    "Bot is not installed in guild.", now);
            return;
        }
        if (now.isAfter(record.streamStartedAt().plus(TwitchNotificationConstants.STALE_LIVE_WINDOW))) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_EXPIRED,
                    "Live announcement exceeded staleness window.", now);
            return;
        }

        // Reconcile both explicit ambiguous send failures AND interrupted sends after a crash/lease expiry.
        if (record.sendAmbiguous() || record.sendAttemptStartedAt() != null) {
            Instant since = record.sendAttemptStartedAt() != null ? record.sendAttemptStartedAt() : record.streamStartedAt();
            String watchUrl = JdaTwitchAnnouncementGateway.watchStreamUrl(record.broadcasterLogin());
            String expectedTitle = effectiveLiveTitle(record);
            switch (discord.findRecentLiveAnnouncement(record.guildId(), record.channelId(), since, watchUrl, expectedTitle)) {
                case ReconcileResult.Found(var messageId) -> {
                    repository.markLiveSent(record.id(), messageId, clock.instant());
                    return;
                }
                case ReconcileResult.HistoryUnreadable _ -> {
                    repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_UNVERIFIED,
                            "Ambiguous send could not be verified because Read Message History is unavailable.",
                            clock.instant());
                    return;
                }
                case ReconcileResult.Inconclusive(var reason) -> {
                    repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_UNVERIFIED,
                            reason, clock.instant());
                    return;
                }
                case ReconcileResult.NotFound _ -> {
                    if (record.offlineAt() != null) {
                        repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_CANCELLED,
                                "Stream went offline before live announcement was sent.", clock.instant());
                        return;
                    }
                    String reason = record.lastError() != null && !record.lastError().isBlank()
                            ? record.lastError()
                            : "Previous send attempt was not found in Discord channel history.";
                    retryPendingSend(record, reason);
                    return;
                }
                case ReconcileResult.BotAbsent _ -> {
                    retryAmbiguousReconcile(record, "Discord gateway is not connected to guild.");
                    return;
                }
                case ReconcileResult.TransientFailure(var reason) -> {
                    retryAmbiguousReconcile(record, reason);
                    return;
                }
            }
        }

        if (record.offlineAt() != null) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_CANCELLED,
                    "Stream went offline before live announcement was sent.", clock.instant());
            return;
        }

        AnnouncementRecord enriched = record;
        if (record.streamTitle() == null) {
            enriched = enrichStreamMetadata(record);
            if (enriched == null) {
                return;
            }
        }

        Instant attemptStart = clock.instant();
        if (!repository.markSendAttemptStarted(enriched.id(), attemptStart)) {
            return;
        }
        LivePayload payload = toLivePayload(enriched, attemptStart);

        switch (discord.sendLiveAnnouncement(enriched.guildId(), enriched.channelId(), payload)) {
            case SendResult.Sent(var messageId) -> repository.markLiveSent(enriched.id(), messageId, clock.instant());
            case SendResult.AmbiguousFailure(var reason) ->
                    repository.markSendAmbiguous(enriched.id(), reason, enriched.failures(),
                            clock.instant().plus(AMBIGUOUS_RECONCILE_DELAY), clock.instant());
            case SendResult.TransientFailure(var reason) -> retryPendingSend(enriched, reason);
            case SendResult.BotAbsent _ -> {
                if (configuredGuilds.missing(enriched.guildId())) {
                    repository.markTerminal(enriched.id(), TwitchStreamAnnouncementRepository.STATE_CANCELLED,
                            "Bot is not installed in guild.", clock.instant());
                } else {
                    retryPendingSend(enriched, "Discord gateway is not currently connected.");
                }
            }
            case SendResult.PermanentFailure(_, var reason) ->
                    repository.markTerminal(enriched.id(), TwitchStreamAnnouncementRepository.STATE_FAILED,
                            reason, clock.instant());
        }
    }

    private @Nullable AnnouncementRecord enrichStreamMetadata(AnnouncementRecord record) {
        Instant now = clock.instant();
        try {
            var streamOpt = helix.lookupStreamByUserId(record.twitchUserId());
            if (streamOpt.isPresent()) {
                var stream = streamOpt.get();
                if (!record.streamId().equals(stream.id())) {
                    if (stream.startedAt() != null && stream.startedAt().isAfter(record.streamStartedAt())) {
                        repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_CANCELLED,
                                "Broadcaster is already live on a newer stream.", now);
                        return null;
                    }
                } else {
                    String profileUrl = lookupProfileImageBestEffort(record.twitchUserId());
                    String gameName = stream.gameName();
                    String boxArtUrl = null;
                    if (stream.gameId() != null && !stream.gameId().isBlank()) {
                        try {
                            var gameOpt = helix.lookupGameById(stream.gameId());
                            if (gameOpt.isPresent()) {
                                if (gameName == null || gameName.isBlank()) {
                                    gameName = gameOpt.get().name();
                                }
                                boxArtUrl = gameOpt.get().boxArtUrl();
                            }
                        } catch (RestClientException failure) {
                            log.warn("Twitch game lookup failed gameId={}", stream.gameId(), failure);
                        }
                    }
                    String title = stream.title().isBlank() ? fallbackTitle(record.broadcasterName()) : stream.title();
                    repository.saveEnrichment(record.id(), title, gameName, boxArtUrl, profileUrl,
                            stream.thumbnailUrl(), record.enrichmentAttempts() + 1, now);
                    return withEnrichment(record, title, gameName, boxArtUrl, profileUrl, stream.thumbnailUrl());
                }
            }
        } catch (RestClientException failure) {
            log.warn("Twitch stream lookup failed broadcasterId={}", record.twitchUserId(), failure);
        }

        int nextAttempt = record.enrichmentAttempts() + 1;
        if (nextAttempt < TwitchNotificationConstants.MAX_ENRICHMENT_ATTEMPTS) {
            Duration delay = Duration.ofSeconds(5L * nextAttempt);
            repository.deferEnrichment(record.id(), nextAttempt, now.plus(delay), now);
            return null;
        }
        String profileUrl = lookupProfileImageBestEffort(record.twitchUserId());
        String fallback = fallbackTitle(record.broadcasterName());
        repository.saveEnrichment(record.id(), fallback, null, null, profileUrl, null, nextAttempt, now);
        return withEnrichment(record, fallback, null, null, profileUrl, null);
    }

    private void processThumbnailRefreshes() {
        List<AnnouncementRecord> claimed = Objects.requireNonNull(
                tx.execute(_ -> repository.claimDueThumbnailRefreshes(clock.instant(), BATCH_SIZE)));
        for (var record : claimed) {
            handleThumbnailRefresh(record);
        }
    }

    private void handleThumbnailRefresh(AnnouncementRecord record) {
        Instant now = clock.instant();
        if (record.discordMessageId() == null || record.thumbnailUrlTemplate() == null
                || record.thumbnailUrlTemplate().isBlank() || configuredGuilds.missing(record.guildId())) {
            repository.markThumbnailRefreshed(record.id(), now);
            return;
        }
        LivePayload payload = toLivePayload(record, record.streamStartedAt());
        switch (discord.refreshLiveThumbnail(record.guildId(), record.channelId(), record.discordMessageId(), payload)) {
            case EditResult.Edited _, EditResult.MessageNotFound _, EditResult.PermanentFailure _ ->
                    repository.markThumbnailRefreshed(record.id(), clock.instant());
            case EditResult.BotAbsent _, EditResult.TransientFailure _ -> {
                int nextFailures = record.failures() + 1;
                if (nextFailures >= MAX_THUMBNAIL_RETRIES) {
                    repository.markThumbnailRefreshed(record.id(), clock.instant());
                } else {
                    repository.retryThumbnailRefresh(record.id(), "Thumbnail refresh failed temporarily.",
                            nextFailures, backoff(clock.instant(), nextFailures), clock.instant());
                }
            }
        }
    }

    private void processOfflineVodChecks() {
        List<AnnouncementRecord> claimed = Objects.requireNonNull(
                tx.execute(_ -> repository.claimDueOfflineVodChecks(clock.instant(), BATCH_SIZE)));
        for (var record : claimed) {
            handleOfflineVodCheck(record);
        }
    }

    private void handleOfflineVodCheck(AnnouncementRecord record) {
        Instant now = clock.instant();
        if (record.discordMessageId() == null || configuredGuilds.missing(record.guildId())) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_COMPLETED, null, now);
            return;
        }

        TwitchHelixClient.HelixVideo matchedVod;
        try {
            matchedVod = helix.lookupArchiveVideoForStream(record.twitchUserId(), record.streamId())
                    .orElse(null);
        } catch (RestClientException failure) {
            log.warn("Twitch VOD lookup failed broadcasterId={}", record.twitchUserId(), failure);
            retryVodTransient(record, "Twitch VOD lookup failed temporarily.");
            return;
        }

        if (matchedVod == null) {
            int completedAttempts = record.vodCheckAttempts() + 1;
            if (completedAttempts >= TwitchNotificationConstants.VOD_RECHECK_OFFSETS.size()) {
                repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_COMPLETED,
                        "No matching archive VOD found.", now);
                return;
            }
            Instant base = record.offlineAt() != null ? record.offlineAt() : now;
            Instant nextAt = base.plus(TwitchNotificationConstants.VOD_RECHECK_OFFSETS.get(completedAttempts));
            if (!nextAt.isAfter(now)) {
                nextAt = now.plus(MIN_VOD_RECHECK_DELAY);
            }
            repository.scheduleNextVodCheck(record.id(), completedAttempts, nextAt,
                    "Matching archive VOD not yet available.", now);
            return;
        }

        String profileUrl = record.profileImageUrl();
        if (profileUrl == null) {
            profileUrl = lookupProfileImageBestEffort(record.twitchUserId());
            if (profileUrl != null) {
                repository.updateProfileImageIfMissing(record.id(), profileUrl, now);
            }
        }

        String vodTitle = matchedVod.title().isBlank() ? effectiveLiveTitle(record) : matchedVod.title();
        String vodThumb = TwitchHelixClient.formatTemplateUrl(
                matchedVod.thumbnailUrl(),
                TwitchNotificationConstants.STREAM_THUMBNAIL_WIDTH,
                TwitchNotificationConstants.STREAM_THUMBNAIL_HEIGHT);
        String boxArt = TwitchHelixClient.formatTemplateUrl(
                record.gameBoxArtUrl(),
                TwitchNotificationConstants.GAME_BOX_ART_WIDTH,
                TwitchNotificationConstants.GAME_BOX_ART_HEIGHT);
        Instant offlineAt = record.offlineAt() != null ? record.offlineAt() : now;

        var payload = new OfflineVodPayload(
                record.broadcasterLogin(),
                record.broadcasterName(),
                profileUrl,
                vodTitle,
                matchedVod.url(),
                record.gameName(),
                matchedVod.duration(),
                boxArt,
                vodThumb,
                offlineAt);

        switch (discord.updateOfflineVod(record.guildId(), record.channelId(), record.discordMessageId(), payload)) {
            case EditResult.Edited _, EditResult.MessageNotFound _, EditResult.PermanentFailure _ ->
                    repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_COMPLETED, null, clock.instant());
            case EditResult.BotAbsent _, EditResult.TransientFailure _ ->
                    retryVodTransient(record, "Discord offline VOD update failed temporarily.");
        }
    }

    private void retryAmbiguousReconcile(AnnouncementRecord record, String reason) {
        Instant now = clock.instant();
        int nextFailures = record.failures() + 1;
        Instant nextRetry = backoff(now, nextFailures);
        if (nextFailures >= MAX_SEND_TRANSIENT_FAILURES
                || nextRetry.isAfter(record.streamStartedAt().plus(TwitchNotificationConstants.STALE_LIVE_WINDOW))) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_UNVERIFIED, reason, now);
            return;
        }
        repository.markSendAmbiguous(record.id(), reason, nextFailures, nextRetry, now);
    }

    private void retryPendingSend(AnnouncementRecord record, String reason) {
        Instant now = clock.instant();
        int nextFailures = record.failures() + 1;
        Instant nextRetry = backoff(now, nextFailures);
        if (nextFailures >= MAX_SEND_TRANSIENT_FAILURES
                || nextRetry.isAfter(record.streamStartedAt().plus(TwitchNotificationConstants.STALE_LIVE_WINDOW))) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_EXPIRED, reason, now);
            return;
        }
        repository.recordPendingSendRetry(record.id(), reason, nextFailures, nextRetry, now);
    }

    private void retryVodTransient(AnnouncementRecord record, String reason) {
        Instant now = clock.instant();
        int nextFailures = record.failures() + 1;
        if (nextFailures >= MAX_VOD_TRANSIENT_FAILURES) {
            repository.markTerminal(record.id(), TwitchStreamAnnouncementRepository.STATE_COMPLETED, reason, now);
            return;
        }
        repository.retryVodTransientFailure(record.id(), nextFailures, backoff(now, nextFailures), reason, now);
    }

    private @Nullable String lookupProfileImageBestEffort(String twitchUserId) {
        try {
            return helix.lookupUserById(twitchUserId)
                    .map(TwitchHelixClient.TwitchUser::profileImageUrl)
                    .orElse(null);
        } catch (RestClientException failure) {
            log.warn("Twitch profile image lookup failed broadcasterId={}", twitchUserId, failure);
            return null;
        }
    }

    private static LivePayload toLivePayload(AnnouncementRecord record, Instant timestamp) {
        String streamThumb = TwitchHelixClient.formatTemplateUrl(
                record.thumbnailUrlTemplate(),
                TwitchNotificationConstants.STREAM_THUMBNAIL_WIDTH,
                TwitchNotificationConstants.STREAM_THUMBNAIL_HEIGHT);
        String boxArt = TwitchHelixClient.formatTemplateUrl(
                record.gameBoxArtUrl(),
                TwitchNotificationConstants.GAME_BOX_ART_WIDTH,
                TwitchNotificationConstants.GAME_BOX_ART_HEIGHT);
        return new LivePayload(
                record.broadcasterLogin(),
                record.broadcasterName(),
                record.profileImageUrl(),
                effectiveLiveTitle(record),
                record.gameName(),
                boxArt,
                streamThumb,
                record.messageText(),
                record.roleId(),
                timestamp);
    }

    private static String effectiveLiveTitle(AnnouncementRecord record) {
        return record.streamTitle() != null && !record.streamTitle().isBlank()
                ? record.streamTitle()
                : fallbackTitle(record.broadcasterName());
    }

    private static String fallbackTitle(String broadcasterName) {
        return broadcasterName + " is live on Twitch!";
    }

    private static AnnouncementRecord withEnrichment(AnnouncementRecord r,
                                                     String title,
                                                     @Nullable String gameName,
                                                     @Nullable String boxArtUrl,
                                                     @Nullable String profileImageUrl,
                                                     @Nullable String thumbnailTemplate) {
        return new AnnouncementRecord(
                r.id(), r.guildId(), r.twitchUserId(), r.streamId(), r.channelId(), r.messageText(), r.roleId(),
                r.broadcasterLogin(), r.broadcasterName(), r.streamStartedAt(),
                title, gameName, boxArtUrl, profileImageUrl != null ? profileImageUrl : r.profileImageUrl(),
                thumbnailTemplate, r.enrichmentAttempts() + 1,
                r.state(), r.discordMessageId(), r.sendAttemptStartedAt(), r.sendAmbiguous(),
                r.thumbnailRefreshAt(), r.thumbnailRefreshed(), r.offlineAt(), r.vodCheckAttempts(),
                r.vodNextCheckAt(), r.retryAt(), r.failures(), r.lastError(), r.superseded());
    }

    private static Instant backoff(Instant now, int failures) {
        long seconds = Math.min(MAX_BACKOFF_SECONDS, 2L << Math.min(failures, 8));
        return now.plusSeconds(seconds);
    }
}
