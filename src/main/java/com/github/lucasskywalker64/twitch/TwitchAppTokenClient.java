package com.github.lucasskywalker64.twitch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchEventSubSettings;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

@Component
public class TwitchAppTokenClient {

    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REFRESH_BUFFER = Duration.ofMinutes(5);

    private final RestClient api;
    private final Clock clock;
    private final Object lock = new Object();
    private @Nullable CachedToken cached;

    public TwitchAppTokenClient(@Value("${dashboard.twitch.api-base:https://id.twitch.tv}") String apiBase,
                                Clock clock) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT).build());
        transport.setReadTimeout(HTTP_TIMEOUT);
        this.api = RestClient.builder().baseUrl(apiBase).requestFactory(transport).build();
        this.clock = clock;
    }

    public String getToken(TwitchEventSubSettings settings) {
        Objects.requireNonNull(settings, "settings");
        if (!settings.enabled() || settings.clientId() == null || settings.clientId().isBlank()
                || settings.clientSecret() == null || settings.clientSecret().isBlank()) {
            throw new IllegalStateException("Twitch credentials are not configured.");
        }
        Instant now = clock.instant();
        synchronized (lock) {
            if (cached != null
                    && cached.clientId().equals(settings.clientId())
                    && cached.revision() == settings.revision()
                    && cached.expiresAt().isAfter(now.plus(REFRESH_BUFFER))) {
                return cached.accessToken();
            }
            var form = new LinkedMultiValueMap<String, String>();
            form.add("client_id", settings.clientId());
            form.add("client_secret", settings.clientSecret());
            form.add("grant_type", "client_credentials");
            TokenResponse response;
            try {
                response = api.post()
                        .uri("/oauth2/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .body(form)
                        .retrieve()
                        .body(TokenResponse.class);
            } catch (RestClientException failure) {
                throw new TwitchTokenException("Twitch app access token request failed.", failure);
            }
            if (response == null
                    || response.accessToken() == null || response.accessToken().isBlank()
                    || response.expiresIn() == null || response.expiresIn() <= 0) {
                throw new TwitchTokenException("Twitch did not return a valid app access token.");
            }
            Instant expiresAt = clock.instant().plusSeconds(response.expiresIn());
            cached = new CachedToken(settings.clientId(), settings.revision(), response.accessToken(), expiresAt);
            return response.accessToken();
        }
    }

    public void invalidate(String clientId, long revision) {
        synchronized (lock) {
            if (cached != null && cached.clientId().equals(clientId) && cached.revision() == revision) {
                cached = null;
            }
        }
    }

    private record CachedToken(String clientId, long revision, String accessToken, Instant expiresAt) {}

    private record TokenResponse(@JsonProperty("access_token") @Nullable String accessToken,
                                 @JsonProperty("expires_in") @Nullable Long expiresIn) {}

    static final class TwitchTokenException extends RestClientException {
        TwitchTokenException(String message) {
            super(message);
        }

        TwitchTokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
