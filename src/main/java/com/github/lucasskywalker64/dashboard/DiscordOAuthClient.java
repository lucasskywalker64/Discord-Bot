package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.DiscordOAuthSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

@Component
public class DiscordOAuthClient {
    private static final Pattern SNOWFLAKE = Pattern.compile("[1-9][0-9]{0,19}");
    private static final int MAX_USERNAME_LENGTH = 64;
    private final RestClient api;

    public DiscordOAuthClient(@Value("${dashboard.discord.api-base:https://discord.com/api/v10}") String apiBase) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        transport.setReadTimeout(Duration.ofSeconds(5));
        api = RestClient.builder().baseUrl(apiBase).requestFactory(transport).build();
    }

    public URI authorization(DiscordOAuthSettings settings, String state, String verifier, boolean promptForConsent,
                      boolean discoverGuilds) {
        return UriComponentsBuilder.fromUriString("https://discord.com/oauth2/authorize")
                .queryParam("response_type", "code")
                .queryParam("scope", discoverGuilds ? "identify guilds" : "identify")
                .queryParam("prompt", promptForConsent ? "consent" : "none")
                .queryParam("client_id", "{client}")
                .queryParam("redirect_uri", "{callback}")
                .queryParam("state", "{state}")
                .queryParam("code_challenge_method", "S256")
                .queryParam("code_challenge", DashboardTokens.challenge(verifier))
                .encode().buildAndExpand(settings.clientId(), settings.callbackUrl(), state).toUri();
    }

    public String exchange(DiscordOAuthSettings settings, String code, String verifier) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", settings.clientId());
        form.add("client_secret", settings.clientSecret());
        form.add("redirect_uri", settings.callbackUrl());
        form.add("code", code);
        form.add("code_verifier", verifier);
        var token = api.post().uri("/oauth2/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(Token.class);
        if (token == null || token.accessToken() == null || token.accessToken().isBlank()
                || !"Bearer".equalsIgnoreCase(token.tokenType())) {
            throw new RestClientException("Discord did not return a bearer token");
        }
        return token.accessToken();
    }

    public Profile identify(DiscordOAuthSettings settings, String code, String verifier, boolean discoverGuilds) {
        String token = exchange(settings, code, verifier);
        var identity = api.get().uri("/users/@me").headers(headers -> headers.setBearerAuth(token))
                .retrieve().body(Identity.class);
        if (identity == null || !validId(identity.id()) || identity.username() == null
                || identity.username().isBlank() || identity.username().length() > MAX_USERNAME_LENGTH) {
            throw new RestClientException("Discord did not return a valid identity");
        }
        if (!discoverGuilds) {
            return new Profile(identity, List.of());
        }
        var guilds = api.get().uri("/users/@me/guilds?limit=200").headers(headers -> headers.setBearerAuth(token))
                .retrieve().body(Guild[].class);
        if (guilds == null) {
            throw new RestClientException("Discord did not return guilds");
        }
        return new Profile(identity, Arrays.stream(guilds).filter(g -> g.owner() && validId(g.id())).toList());
    }

    public record Guild(String id, String name, boolean owner) {}

    public record Profile(Identity identity, List<Guild> owned) {}

    private static boolean validId(String id) {
        if (id == null || !SNOWFLAKE.matcher(id).matches()) {
            return false;
        }
        try {
            Long.parseUnsignedLong(id);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    public record Identity(String id, String username) {
    }

    private record Token(@JsonProperty("access_token") String accessToken,
                         @JsonProperty("token_type") String tokenType) {
    }
}
