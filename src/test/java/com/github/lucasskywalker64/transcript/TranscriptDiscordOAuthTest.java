package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.dashboard.DiscordOAuthClient;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TranscriptDiscordOAuthTest {

    private static final DiscordOAuthSettings SETTINGS = new DiscordOAuthSettings(
            true, "test-client", "test-secret",
            "https://bot.example/transcripts/oauth/discord/callback", 1);

    @Test
    void usesIdentifyScopeOnlyEnforcesPerBrowserCapAndRejectsInvalidReturnPaths() {
        var installation = mock(InstallationConfigurationService.class);
        when(installation.transcriptDiscordOAuthSettings()).thenReturn(SETTINGS);
        var oauth = new TranscriptDiscordOAuth(installation, new DiscordOAuthClient("http://127.0.0.1:1"),
                Clock.fixed(Instant.parse("2026-11-21T12:00:00Z"), ZoneOffset.UTC));

        assertThrows(IllegalArgumentException.class,
                () -> oauth.begin(SETTINGS, "browser-a", "https://evil.example/x", false));
        assertThrows(IllegalArgumentException.class,
                () -> oauth.begin(SETTINGS, "browser-a", "/dashboard/", false));

        URI first = oauth.begin(SETTINGS, "browser-a", "/transcripts/guilds/111/tickets/3", false);
        assertEquals("identify", parameter(first, "scope"));
        assertEquals("https://bot.example/transcripts/oauth/discord/callback", parameter(first, "redirect_uri"));
        assertEquals("none", parameter(first, "prompt"));

        String state = parameter(first, "state");
        assertNull(oauth.take(state, "other-browser"));
        var attempt = oauth.take(state, "browser-a");
        assertNotNull(attempt);
        assertEquals("/transcripts/guilds/111/tickets/3", attempt.returnPath());
        assertNull(oauth.take(state, "browser-a")); // single-use

        var states = new ArrayList<String>();
        for (int i = 0; i < TranscriptDiscordOAuth.MAX_ATTEMPTS_PER_BROWSER + 2; i++) {
            states.add(parameter(oauth.begin(SETTINGS, "browser-b", "/transcripts/guilds/111/tickets/3", false), "state"));
        }
        assertNull(oauth.take(states.get(0), "browser-b"));
        assertNull(oauth.take(states.get(1), "browser-b"));
        for (int i = 2; i < states.size(); i++) {
            assertNotNull(oauth.take(states.get(i), "browser-b"));
        }
    }

    private static String parameter(URI uri, String name) {
        return Arrays.stream(uri.getRawQuery().split("&"))
                .filter(part -> part.startsWith(name + "="))
                .findFirst()
                .map(part -> URLDecoder.decode(part.substring(name.length() + 1), StandardCharsets.UTF_8))
                .orElseThrow();
    }
}
