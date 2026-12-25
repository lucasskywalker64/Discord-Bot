package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.dashboard.DashboardTokens;
import com.github.lucasskywalker64.dashboard.DiscordOAuthClient;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.DiscordOAuthSettings;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

@Service
public class TranscriptDiscordOAuth {

    static final String STATE_PREFIX = "tr.";
    static final Duration ATTEMPT_LIFETIME = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 10_000;
    static final int MAX_ATTEMPTS_PER_BROWSER = 4;

    private final InstallationConfigurationService installation;
    private final DiscordOAuthClient discord;
    private final Clock clock;
    private final Map<String, Attempt> attempts = new LinkedHashMap<>();

    public TranscriptDiscordOAuth(InstallationConfigurationService installation,
                                  DiscordOAuthClient discord, Clock clock) {
        this.installation = Objects.requireNonNull(installation, "installation");
        this.discord = Objects.requireNonNull(discord, "discord");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public @Nullable DiscordOAuthSettings settings() {
        var settings = installation.transcriptDiscordOAuthSettings();
        return settings.enabled() && settings.callbackUrl() != null ? settings : null;
    }

    public @Nullable DiscordOAuthSettings settings(Attempt attempt) {
        if (!clock.instant().isBefore(attempt.expiresAt())) {
            return null;
        }
        var current = settings();
        return current != null && current.revision() == attempt.revision() ? current : null;
    }

    public synchronized URI begin(DiscordOAuthSettings settings, String browser, String returnPath,
                                  boolean promptForConsent) {
        if (!TranscriptUrls.isValidReturnPath(returnPath)) {
            throw new IllegalArgumentException("Invalid transcript return path");
        }
        Instant now = clock.instant();
        attempts.values().removeIf(attempt -> !now.isBefore(attempt.expiresAt()));
        evictExcessForBrowser(browser);
        if (attempts.size() >= MAX_ATTEMPTS) {
            throw new AttemptsFull();
        }
        String state = STATE_PREFIX + DashboardTokens.create();
        String verifier = DashboardTokens.create();
        attempts.put(state, new Attempt(browser, settings.revision(), returnPath, verifier,
                promptForConsent, now.plus(ATTEMPT_LIFETIME)));
        return discord.authorization(settings, state, verifier, promptForConsent, false);
    }

    public synchronized @Nullable Attempt take(@Nullable String state, @Nullable String browser) {
        if (state == null || browser == null || !state.startsWith(STATE_PREFIX)) {
            return null;
        }
        Attempt attempt = attempts.get(state);
        if (attempt == null || !Objects.equals(attempt.browser(), browser)) {
            return null;
        }
        attempts.remove(state);
        return clock.instant().isBefore(attempt.expiresAt()) ? attempt : null;
    }

    private void evictExcessForBrowser(String browser) {
        long count = attempts.values().stream().filter(attempt -> attempt.browser().equals(browser)).count();
        if (count < MAX_ATTEMPTS_PER_BROWSER) {
            return;
        }
        var iterator = attempts.entrySet().iterator();
        while (iterator.hasNext() && count >= MAX_ATTEMPTS_PER_BROWSER) {
            if (iterator.next().getValue().browser().equals(browser)) {
                iterator.remove();
                count--;
            }
        }
    }

    public record Attempt(
            String browser,
            long revision,
            String returnPath,
            String verifier,
            boolean promptForConsent,
            Instant expiresAt
    ) {
    }

    public static final class AttemptsFull extends RuntimeException {
    }
}
