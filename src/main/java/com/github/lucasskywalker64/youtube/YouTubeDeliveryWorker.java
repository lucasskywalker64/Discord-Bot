package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.youtube.YouTubeDiscordGateway.SendResult;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Delivery;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Phase;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Source;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
class YouTubeDeliveryWorker {

    private static final Duration CHECK_INTERVAL = Duration.ofMinutes(2);
    private static final Duration LATE_START_WINDOW = Duration.ofMinutes(30);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    private static final Duration REJECTED_SEND_RETRY_DELAY = Duration.ofMinutes(5);
    private static final Duration WORK_LEASE = Duration.ofMinutes(2);
    private static final int MAX_SEND_ATTEMPTS = 5;
    private static final int BATCH_SIZE = 8;
    private static final int DISCORD_SEND_TIMEOUT_SECONDS = 15;

    private final YouTubeNotificationsRepository repository;
    private final InstallationConfigurationService installation;
    private final YouTubeProvider provider;
    private final YouTubeDiscordGateway discord;
    private final ConfiguredGuilds routing;
    private final GuildConfigurationRepository configurations;
    private final TransactionTemplate tx;
    private final Clock clock;

    YouTubeDeliveryWorker(YouTubeNotificationsRepository repository, InstallationConfigurationService installation,
                          YouTubeProvider provider, YouTubeDiscordGateway discord, ConfiguredGuilds routing,
                          GuildConfigurationRepository configurations, PlatformTransactionManager transactions, Clock clock) {
        this.repository = repository;
        this.installation = installation;
        this.provider = provider;
        this.discord = discord;
        this.routing = routing;
        this.configurations = configurations;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 1000)
    void processDue() {
        var setup = installation.youTubeSettings();
        if (!setup.ready()) return;
        for (int count = 0; count < BATCH_SIZE && !Thread.currentThread().isInterrupted(); count++) {
            var now = clock.instant();
            var delivery = repository.claimDelivery(now, now.plus(WORK_LEASE)).orElse(null);
            if (delivery == null) return;
            var source = repository.find(delivery.sourceId()).orElse(null);
            if (source == null || source.verifiedAt() == null) continue;
            if (delivery.phase() == Phase.SENDING) {
                settleUncertain(delivery, source.guildId(), delivery.discordChannelId(), delivery.sendStartedAt());
            } else if (delivery.watchUntil() != null && delivery.phase() == Phase.WATCH && now.isAfter(delivery.watchUntil())) {
                repository.finish(delivery, Phase.WAIT_WEBHOOK, now, null);
            } else if (!source.enrollment().equals(routing.enrollment(source.guildId()))) {
                retry(delivery);
            } else {
                check(delivery, source, setup.apiKey());
            }
        }
    }

    private void check(Delivery delivery, Source source, String apiKey) {
        YouTubeProvider.Video video;
        try {
            video = provider.findVideo(delivery.videoId(), apiKey).orElse(null);
        } catch (YouTubeProvider.Unavailable _) {
            retry(delivery);
            return;
        }
        var now = clock.instant();
        if (video == null || !source.channelId().equals(video.channelId()) || !video.publicVideo() || video.endedAt() != null) {
            repository.finish(delivery, Phase.WAIT_WEBHOOK, now, null);
        } else if ("upcoming".equals(video.broadcast())) {
            scheduleNextCheck(delivery, video.scheduledAt(), now);
        } else if ("live".equals(video.broadcast())) {
            send(delivery, source, video.legacyLinkOnly());
        } else if ("none".equals(video.broadcast()) && video.publishedAt() != null && source.verifiedAt() != null
                && !video.publishedAt().isBefore(source.verifiedAt())) {
            send(delivery, source, false);
        } else {
            repository.finish(delivery, Phase.WAIT_WEBHOOK, now, null);
        }
    }

    private void scheduleNextCheck(Delivery delivery, @Nullable Instant scheduled, Instant now) {
        if (scheduled == null || !now.isBefore(scheduled.plus(LATE_START_WINDOW))) {
            repository.finish(delivery, Phase.WAIT_WEBHOOK, now, null);
            return;
        }
        var deadline = scheduled.plus(LATE_START_WINDOW);
        var next = scheduled.isAfter(now) ? scheduled : now.plus(CHECK_INTERVAL);
        repository.watch(delivery, next.isAfter(deadline) ? deadline : next, deadline);
    }

    private void send(Delivery delivery, Source initialSource, boolean linkOnly) {
        var started = clock.instant();
        // Persist the attempt before Discord can receive it so restart recovery only checks history.
        var source = tx.execute(_ -> {
            if (!lockActive(initialSource)) return null;
            var latest = repository.find(initialSource.id()).orElse(null);
            if (latest == null || latest.verifiedAt() == null) return null;
            return repository.startSend(delivery, latest.destinationId(), started, started.plus(WORK_LEASE)) ? latest : null;
        });
        if (source == null) return;
        String link = url(delivery.videoId());
        String role = linkOnly ? null : source.roleId();
        String content = linkOnly ? link : message(source, link);
        // Serialize dispatch with detachment and removal while handing the request to JDA asynchronously.
        var submitted = tx.execute(_ -> lockActive(source) && repository.find(source.id()).isPresent()
                && repository.stillSending(delivery)
                ? discord.send(source.guildId(), source.destinationId(), content, role) : null);
        if (submitted == null) return;
        SendResult result;
        try {
            result = submitted.get(DISCORD_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return;
        } catch (ExecutionException | TimeoutException _) {
            result = new SendResult.Uncertain();
        }
        switch (result) {
            case SendResult.Sent(var id) -> repository.finish(delivery, Phase.SENT, clock.instant(), id);
            case SendResult.Retry _ -> repository.retrySend(delivery, clock.instant().plus(RETRY_DELAY), MAX_SEND_ATTEMPTS);
            case SendResult.Rejected _ -> repository.retrySend(delivery, clock.instant().plus(REJECTED_SEND_RETRY_DELAY), MAX_SEND_ATTEMPTS);
            case SendResult.Uncertain _ -> settleUncertain(delivery, source.guildId(), source.destinationId(), started);
        }
    }

    private boolean lockActive(Source source) {
        return configurations.lockActiveEnrollment(source.guildId(), source.enrollment()).isPresent();
    }

    private void settleUncertain(Delivery delivery, String guildId, @Nullable String channel, @Nullable Instant started) {
        String found = channel == null || started == null ? null : discord.findRecent(guildId, channel, url(delivery.videoId()), started);
        repository.finish(delivery, found == null ? Phase.UNCERTAIN : Phase.SENT, clock.instant(), found);
    }

    private void retry(Delivery delivery) {
        repository.finish(delivery, delivery.phase(), clock.instant().plus(RETRY_DELAY), null);
    }

    private static final int MAX_DISCORD_CONTENT_LENGTH = 2000;
    private static final String SAMPLE_VIDEO_LINK = url("00000000000");

    private static String url(String videoId) {
        return "https://www.youtube.com/watch?v=" + videoId;
    }

    static String formatMessage(String guildId, @Nullable String roleId, String rawMessage, String link) {
        boolean everyone = guildId.equals(roleId);
        String message = rawMessage.replace("\\r\\n", "\n").replace("\\n", "\n");
        if (everyone) message = message.replace("@everyone", "@\u200beveryone").replace("@here", "@\u200bhere");
        boolean hasText = !message.isBlank();
        if (roleId == null) return hasText ? message + "\n" + link : link;
        String mention = everyone ? "@everyone" : "<@&" + roleId + ">";
        return hasText ? mention + " " + message + "\n" + link : mention + "\n" + link;
    }

    static boolean fitsDiscordLimit(String guildId, @Nullable String roleId, String rawMessage) {
        return formatMessage(guildId, roleId, rawMessage, SAMPLE_VIDEO_LINK).length() <= MAX_DISCORD_CONTENT_LENGTH;
    }

    private static String message(Source source, String link) {
        return formatMessage(source.guildId(), source.roleId(), source.message(), link);
    }
}
