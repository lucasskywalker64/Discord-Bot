package com.github.lucasskywalker64.twitch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class TwitchOAuthClient {
    private static final Pattern TWITCH_USER_ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final int MAX_LOGIN_LENGTH = 64;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient api;
    private final String authorizeBase;
    private final Clock clock;

    public TwitchOAuthClient(@Value("${dashboard.twitch.api-base:https://id.twitch.tv}") String apiBase,
                             @Value("${dashboard.twitch.authorize-base:https://id.twitch.tv}") String authorizeBase,
                             Clock clock) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT).build());
        transport.setReadTimeout(HTTP_TIMEOUT);
        this.api = RestClient.builder().baseUrl(apiBase).requestFactory(transport).build();
        this.authorizeBase = authorizeBase.endsWith("/")
                ? authorizeBase.substring(0, authorizeBase.length() - 1) : authorizeBase;
        this.clock = clock;
    }

    public URI authorization(TwitchOAuthSettings settings, String state, List<String> scopes, boolean forceVerify) {
        return UriComponentsBuilder.fromUriString(authorizeBase + "/oauth2/authorize")
                .queryParam("response_type", "code")
                .queryParam("client_id", "{client}")
                .queryParam("redirect_uri", "{callback}")
                .queryParam("scope", "{scope}")
                .queryParam("state", "{state}")
                .queryParam("force_verify", forceVerify)
                .encode()
                .buildAndExpand(settings.clientId(), settings.callbackUrl(), String.join(" ", scopes), state)
                .toUri();
    }

    public void exchangeForTest(TwitchOAuthSettings settings, String code) {
        var token = postCodeExchange(settings, code);
        if (token == null || token.accessToken() == null || token.accessToken().isBlank()
                || !"bearer".equalsIgnoreCase(token.tokenType())) {
            throw new RestClientException("Twitch did not return a bearer token");
        }
    }

    public TokenBundle exchange(TwitchOAuthSettings settings, String code) {
        var token = postCodeExchange(settings, code);
        return toBundle(token);
    }

    public TokenBundle refresh(TwitchOAuthSettings settings, String refreshToken) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "refresh_token");
        form.add("client_id", settings.clientId());
        form.add("client_secret", settings.clientSecret());
        form.add("refresh_token", refreshToken);
        try {
            var token = api.post().uri("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().body(TokenResponse.class);
            return toBundle(token);
        } catch (HttpClientErrorException error) {
            if (isPermanentStatus(error.getStatusCode())) {
                throw new PermanentRejection("Twitch rejected the refresh token", error);
            }
            throw new TransientFailure("Twitch token refresh failed", error);
        } catch (RestClientException error) {
            throw new TransientFailure("Twitch token refresh failed", error);
        }
    }

    public ValidatedToken validate(String accessToken) {
        try {
            var validated = api.get().uri("/oauth2/validate")
                    .header("Authorization", "OAuth " + accessToken)
                    .retrieve()
                    .body(ValidateResponse.class);
            if (validated == null
                    || validated.clientId() == null || validated.clientId().isBlank()
                    || !validUserId(validated.userId())
                    || validated.login() == null || validated.login().isBlank()
                    || validated.login().length() > MAX_LOGIN_LENGTH
                    || validated.expiresIn() == null || validated.expiresIn() < 0) {
                throw new TransientFailure("Twitch returned an invalid token validation payload", null);
            }
            return new ValidatedToken(validated.clientId(), validated.userId(), validated.login(),
                    normalizeScopes(validated.scopes()), validated.expiresIn());
        } catch (HttpClientErrorException error) {
            if (error.getStatusCode().value() == 401) {
                throw new PermanentRejection("Twitch rejected the access token", error);
            }
            throw new TransientFailure("Twitch token validation failed", error);
        } catch (RestClientException error) {
            throw new TransientFailure("Twitch token validation failed", error);
        }
    }

    private @Nullable TokenResponse postCodeExchange(TwitchOAuthSettings settings, String code) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", settings.clientId());
        form.add("client_secret", settings.clientSecret());
        form.add("redirect_uri", settings.callbackUrl());
        form.add("code", code);
        return api.post().uri("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(TokenResponse.class);
    }

    private TokenBundle toBundle(@Nullable TokenResponse token) {
        if (token == null
                || token.accessToken() == null || token.accessToken().isBlank()
                || token.refreshToken() == null || token.refreshToken().isBlank()
                || !"bearer".equalsIgnoreCase(token.tokenType())
                || token.expiresIn() == null || token.expiresIn() <= 0) {
            throw new RestClientException("Twitch did not return a valid OAuth token bundle");
        }
        Set<String> scopes = token.scope() == null ? null : normalizeScopes(token.scope());
        return new TokenBundle(token.accessToken(), token.refreshToken(),
                clock.instant().plusSeconds(token.expiresIn()), scopes);
    }

    private static Set<String> normalizeScopes(@Nullable List<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(new LinkedHashSet<>(scopes.stream()
                .filter(scope -> scope != null && !scope.isBlank()).toList()));
    }

    private static boolean isPermanentStatus(HttpStatusCode status) {
        int code = status.value();
        return code == 400 || code == 401;
    }

    private static boolean validUserId(@Nullable String id) {
        return id != null && TWITCH_USER_ID.matcher(id).matches();
    }

    public record TokenBundle(String accessToken, String refreshToken, Instant expiresAt,
                              @Nullable Set<String> scopes) {
        @Override
        public String toString() {
            return "TokenBundle[expiresAt=" + expiresAt + ", scopes=" + scopes + "]";
        }
    }

    public record ValidatedToken(String clientId, String userId, String login, Set<String> scopes, long expiresInSeconds) {
    }

    public static final class PermanentRejection extends RuntimeException {
        public PermanentRejection(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    public static final class TransientFailure extends RuntimeException {
        public TransientFailure(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    private record TokenResponse(@JsonProperty("access_token") @Nullable String accessToken,
                                 @JsonProperty("refresh_token") @Nullable String refreshToken,
                                 @JsonProperty("expires_in") @Nullable Long expiresIn,
                                 @JsonProperty("token_type") @Nullable String tokenType,
                                 @JsonProperty("scope") @Nullable List<String> scope) {
    }

    private record ValidateResponse(@JsonProperty("client_id") @Nullable String clientId,
                                    @JsonProperty("user_id") @Nullable String userId,
                                    @JsonProperty("login") @Nullable String login,
                                    @JsonProperty("scopes") @Nullable List<String> scopes,
                                    @JsonProperty("expires_in") @Nullable Long expiresIn) {
    }
}
