package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DiscordDashboardOAuth.AttemptsFull;
import com.github.lucasskywalker64.dashboard.DiscordDashboardOAuth.Purpose;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.DiscordOAuthSettings;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DiscordDashboardOAuthTest {
    private static final DiscordOAuthSettings SETTINGS = new DiscordOAuthSettings(
            true, "test-client", "test-secret", "https://bot.example/dashboard/oauth/discord/callback", 1);

    @Test
    void capsPerBrowserAttemptsAndIsolatesPrivilegedFlowsFromAnonymousSignInFlood() {
        var installation = new InstallationConfigurationService(null, null) {
            @Override
            public DiscordOAuthSettings discordOAuthSettings() {
                return SETTINGS;
            }
        };
        var oauth = new DiscordDashboardOAuth(installation, new DiscordOAuthClient("http://127.0.0.1:1"),
                Clock.fixed(Instant.parse("2026-11-21T12:00:00Z"), ZoneOffset.UTC));

        var sameBrowserStates = new ArrayList<String>();
        for (int i = 0; i < DiscordDashboardOAuth.MAX_ATTEMPTS_PER_BROWSER + 2; i++) {
            sameBrowserStates.add(stateOf(oauth.begin(SETTINGS, "browser-a", Purpose.SIGN_IN, null)));
        }
        assertNull(oauth.take(sameBrowserStates.get(0), "browser-a"));
        assertNull(oauth.take(sameBrowserStates.get(1), "browser-a"));
        for (int i = 2; i < sameBrowserStates.size(); i++) {
            assertNotNull(oauth.take(sameBrowserStates.get(i), "browser-a"));
        }

        for (int i = 0; i < DiscordDashboardOAuth.MAX_ATTEMPTS; i++) {
            oauth.begin(SETTINGS, "flood-" + i, Purpose.SIGN_IN, null);
        }
        assertThrows(AttemptsFull.class, () -> oauth.begin(SETTINGS, "overflow-browser", Purpose.SIGN_IN, null));

        String replaceState = stateOf(oauth.begin(SETTINGS, "user-browser", Purpose.REPLACE, "session-1"));
        assertNotNull(oauth.take(replaceState, "user-browser"));

        var claim = new DashboardRecovery.Claim(UUID.randomUUID(), 0,
                DashboardRecovery.CredentialKind.SAVED_CODE, "hash", new DiscordOAuthClient.Identity("101", "user"));
        String recoverState = stateOf(oauth.beginRecovery(SETTINGS, "recovery-browser", claim));
        assertNotNull(oauth.take(recoverState, "recovery-browser"));

        var test = oauth.startTest(_ -> true);
        String launchToken = parameter(test.launchUrl(), "test");
        var launched = oauth.launchTest(launchToken, "admin-browser");
        assertNotNull(launched);
        assertNotNull(oauth.take(stateOf(launched.authorization()), "admin-browser"));
    }

    private static String stateOf(URI uri) {
        return parameter(uri, "state");
    }

    private static String parameter(URI uri, String name) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .filter(part -> part.startsWith(name + "="))
                .findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }
}
