package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.AttemptsFull;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.Purpose;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.TestStatus;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import com.github.lucasskywalker64.twitch.TwitchOAuthClient;
import com.github.lucasskywalker64.twitch.VerifiedTwitchGrant;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TwitchDashboardOAuthTest {
    private static final TwitchOAuthSettings SETTINGS = new TwitchOAuthSettings(
            true, "twitch-client", "twitch-secret", "https://bot.example/dashboard/oauth/twitch/callback", 1);

    @Test
    void enforcesSingleUseBrowserBindingCapsAndProofExpiry() {
        var clock = new MutableClock(Instant.parse("2026-12-17T12:00:00Z"));
        var installation = new InstallationConfigurationService(null, null) {
            @Override
            public TwitchOAuthSettings twitchOAuthSettings() {
                return SETTINGS;
            }
        };
        var client = new TwitchOAuthClient("http://127.0.0.1:1", "https://id.twitch.tv", clock);
        var oauth = new TwitchDashboardOAuth(installation, client, clock);

        UUID accountId = UUID.randomUUID();
        var states = new ArrayList<String>();
        for (int i = 0; i < TwitchDashboardOAuth.MAX_ATTEMPTS_PER_BROWSER + 2; i++) {
            URI uri = oauth.begin(SETTINGS, "browser-a", Purpose.LINK, "session-a", accountId, null);
            assertEquals("true", parameter(uri, "force_verify"));
            states.add(parameter(uri, "state"));
        }
        // Oldest two evicted by per-browser cap.
        assertNull(oauth.take(states.get(0), "browser-a"));
        assertNull(oauth.take(states.get(1), "browser-a"));
        // Wrong browser cannot take valid state and does not consume it.
        assertNull(oauth.take(states.get(2), "browser-b"));
        var taken = oauth.take(states.get(2), "browser-a");
        assertNotNull(taken);
        // Replay fails.
        assertNull(oauth.take(states.get(2), "browser-a"));

        // Stage proof and test browser binding + single-use confirm + expiry.
        var verified = new VerifiedTwitchGrant("twitch-client", "5001", "streamer_a",
                "access-1", "refresh-1", clock.instant().plusSeconds(3600),
                Set.of("channel:read:redemptions"));
        oauth.stage(taken, null, verified);
        assertNull(oauth.proof("session-a", "browser-b"));
        var staged = oauth.proof("session-a", "browser-a");
        assertNotNull(staged);
        assertNull(oauth.confirm("session-a", "browser-b", staged.confirmation()));
        assertNull(oauth.confirm("session-a", "browser-a", "wrong-token"));
        assertNotNull(oauth.confirm("session-a", "browser-a", staged.confirmation()));
        assertNull(oauth.confirm("session-a", "browser-a", staged.confirmation()));

        // Expired attempt and proof are rejected.
        var expiring = oauth.begin(SETTINGS, "browser-c", Purpose.LINK, "session-c", accountId, null);
        var takenC = oauth.take(parameter(expiring, "state"), "browser-c");
        assertNotNull(takenC);
        oauth.stage(takenC, null, verified);
        var expiringState = parameter(oauth.begin(SETTINGS, "browser-c", Purpose.LINK, "session-c", accountId, null), "state");
        clock.advance(TwitchDashboardOAuth.ATTEMPT_LIFETIME.plusSeconds(1));
        assertNull(oauth.take(expiringState, "browser-c"));
        assertNull(oauth.proof("session-c", "browser-c"));

        // Admin test launches with empty scope and expires cleanly.
        var test = oauth.startTest(_ -> true);
        assertEquals(TestStatus.PENDING, oauth.testStatus(test));
        var launched = oauth.launchTest(parameter(test.launchUrl(), "test"), "admin-browser");
        assertNotNull(launched);
        assertEquals("", parameter(launched.authorization(), "scope"));
        assertEquals("true", parameter(launched.authorization(), "force_verify"));
        assertNotNull(oauth.take(parameter(launched.authorization(), "state"), "admin-browser"));
        clock.advance(TwitchDashboardOAuth.ATTEMPT_LIFETIME.plusSeconds(1));
        assertEquals(TestStatus.EXPIRED, oauth.testStatus(test));
    }

    @Test
    void enforcesPerAccountCapGlobalCapacityAndAdminTestPoolIsolation() {
        var clock = new MutableClock(Instant.parse("2026-12-17T12:00:00Z"));
        var installation = new InstallationConfigurationService(null, null) {
            @Override
            public TwitchOAuthSettings twitchOAuthSettings() {
                return SETTINGS;
            }
        };
        var client = new TwitchOAuthClient("http://127.0.0.1:1", "https://id.twitch.tv", clock);
        var oauth = new TwitchDashboardOAuth(installation, client, clock);

        // One account using fresh cookieless browser tokens is still bounded by MAX_ATTEMPTS_PER_ACCOUNT.
        UUID singleAccount = UUID.randomUUID();
        var floodStates = new ArrayList<String>();
        for (int i = 0; i < TwitchDashboardOAuth.MAX_ATTEMPTS_PER_ACCOUNT + 2; i++) {
            floodStates.add(parameter(oauth.begin(SETTINGS, "fresh-browser-" + i, Purpose.LINK,
                    "session-" + i, singleAccount, null), "state"));
        }
        assertNull(oauth.take(floodStates.get(0), "fresh-browser-0"));
        assertNull(oauth.take(floodStates.get(1), "fresh-browser-1"));
        for (int i = 2; i < floodStates.size(); i++) {
            assertNotNull(oauth.take(floodStates.get(i), "fresh-browser-" + i));
        }

        // Filling userAttempts across distinct accounts rejects further user attempts but does not starve admin tests.
        for (int i = 0; i < TwitchDashboardOAuth.MAX_ATTEMPTS; i++) {
            oauth.begin(SETTINGS, "browser-" + i, Purpose.LINK, "session-" + i, UUID.randomUUID(), null);
        }
        assertThrows(AttemptsFull.class,
                () -> oauth.begin(SETTINGS, "overflow", Purpose.LINK, "session-overflow", UUID.randomUUID(), null));

        var adminTest = oauth.startTest(_ -> true);
        var launched = oauth.launchTest(parameter(adminTest.launchUrl(), "test"), "admin-browser");
        assertNotNull(launched);
        assertNotNull(oauth.take(parameter(launched.authorization(), "state"), "admin-browser"));
    }

    private static String parameter(URI uri, String name) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .filter(part -> part.startsWith(name + "="))
                .findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
