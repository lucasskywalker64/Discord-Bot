package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Source;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

@Service
class YouTubeSubscriptions {

    private static final Duration VERIFY_RETRY = Duration.ofMinutes(2);
    private static final int BATCH_SIZE = 8;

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

    @Scheduled(fixedDelay = 2000)
    void requestPending() {
        if (!installation.youTubeSettings().ready()) return;
        var now = clock.instant();
        for (var source : repository.claimPending(now, now.plus(VERIFY_RETRY), BATCH_SIZE)) {
            if (!provider.subscribe(source)) repository.subscriptionFailed(source.id());
        }
    }

    @Transactional(timeout = 5)
    boolean confirm(UUID id, String topic, String mode, @Nullable Long lease) {
        var source = repository.find(id).orElse(null);
        if (source == null || !source.topic().equals(topic)) return false;
        if ("denied".equals(mode)) {
            repository.subscriptionFailed(id);
            return true;
        }
        var now = clock.instant();
        return "subscribe".equals(mode) && lease != null && repository.verify(id, now, now.plusSeconds(lease));
    }

    @Transactional(readOnly = true, timeout = 5)
    @Nullable Source verifiedSource(UUID id) {
        return repository.find(id).filter(source -> source.verified(clock.instant())).orElse(null);
    }

    void receive(Source source, Set<String> videoIds) {
        if (videoIds.isEmpty()) return;
        var settings = installation.youTubeSettings();
        if (!settings.ready()) throw new YouTubeProvider.Unavailable();
        Set<String> verified = provider.verifyVideos(videoIds, source.channelId(), settings.apiKey());
        repository.receive(source.id(), verified, clock.instant());
    }
}
