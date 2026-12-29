package com.github.lucasskywalker64.installation;

import com.fasterxml.jackson.annotation.JsonIgnore;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.github.lucasskywalker64.installation.InstallationConfiguration.DiscordUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.DiscordView;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SecretUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.SetupStep;
import com.github.lucasskywalker64.installation.InstallationConfiguration.Snapshot;
import com.github.lucasskywalker64.installation.InstallationConfiguration.State;
import com.github.lucasskywalker64.installation.InstallationConfiguration.Status;
import com.github.lucasskywalker64.installation.InstallationConfiguration.StorageUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.StorageView;
import com.github.lucasskywalker64.installation.InstallationConfiguration.TwitchUpdate;
import com.github.lucasskywalker64.installation.InstallationConfiguration.TwitchView;
import com.github.lucasskywalker64.installation.InstallationConfiguration.UpdateResult;
import com.github.lucasskywalker64.installation.InstallationConfiguration.YouTubeView;

@Service
@Transactional(timeout = 5)
public class InstallationConfigurationService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int EVENTSUB_SECRET_BYTES = 32;

    private final InstallationConfigurationRepository configurations;
    private final ApplicationEventPublisher events;

    public InstallationConfigurationService(InstallationConfigurationRepository configurations, ApplicationEventPublisher events) {
        this.configurations = configurations;
        this.events = events;
    }

    @Transactional(readOnly = true, timeout = 5)
    public Snapshot read() {
        return snapshot(configurations.findById(1).orElseThrow());
    }

    public UpdateResult updateDiscord(DiscordUpdate update) {
        var saved = configurations.lock();
        var errors = new LinkedHashMap<String, String>();
        var secrets = validateDiscord(saved, update, errors);
        if (!errors.isEmpty()) {
            return new UpdateResult(snapshot(saved), errors);
        }
        String token = secrets.botToken().value();
        String clientSecret = secrets.oauthSecret().value();
        if (saved.discordOauthEnabled != update.oauthEnabled()
                || !Objects.equals(saved.discordClientId, update.clientId())
                || !Objects.equals(saved.discordClientSecret, clientSecret)) {
            saved.discordOauthRevision++;
            saved.discordOauthVerifiedAt = null;
        }
        if (saved.discordBotEnabled != update.botEnabled() || !Objects.equals(saved.discordBotToken, token)) {
            saved.discordBotRevision++;
            saved.discordState = update.botEnabled() ? State.CONNECTING : State.DISABLED;
        }
        saved.discordBotEnabled = update.botEnabled();
        saved.discordBotToken = token;
        saved.discordOauthEnabled = update.oauthEnabled();
        saved.discordClientId = update.clientId();
        saved.discordClientSecret = clientSecret;
        events.publishEvent(new Changed(saved.discordBotRevision));
        return new UpdateResult(snapshot(saved), Map.of());
    }

    public UpdateResult updatePublicUrl(String publicUrl) {
        var saved = configurations.lock();
        var errors = new LinkedHashMap<String, String>();
        String origin = OAuthCallbackUrls.origin(publicUrl);
        if (origin == null && present(publicUrl)) {
            errors.put("publicUrl", "Enter an HTTPS origin without a path, query, fragment or credentials. "
                    + "HTTP is allowed on loopback for local testing.");
        } else if (origin == null && (saved.discordOauthEnabled || saved.twitchEnabled || present(saved.youtubeApiKey))) {
            errors.put("publicUrl", present(saved.youtubeApiKey)
                    ? "Clear the YouTube API key and disable any active Discord sign-in or Twitch settings first."
                    : "Disable Discord sign-in and Twitch before clearing the public base URL.");
        } else if (!Objects.equals(saved.publicUrl, origin)) {
            String previous = saved.publicUrl;
            saved.publicUrl = origin;
            saved.discordOauthRevision++;
            saved.discordOauthVerifiedAt = null;
            saved.twitchOauthRevision++;
            saved.twitchOauthVerifiedAt = null;
            events.publishEvent(new PublicUrlChanged(previous, origin));
            events.publishEvent(new Changed(saved.discordBotRevision));
        }
        return new UpdateResult(snapshot(saved), errors);
    }

    UpdateResult updateYouTube(SecretUpdate update, Instant verifiedAt) {
        var saved = configurations.lock();
        var errors = new LinkedHashMap<String, String>();
        String key = validateYouTube(saved, update, errors).value();
        if (errors.isEmpty()) {
            boolean changed = !Objects.equals(saved.youtubeApiKey, key);
            saved.youtubeApiKey = key;
            saved.youtubeVerifiedAt = present(key) ? verifiedAt : null;
            if (changed) {
                events.publishEvent(new YouTubeChanged(present(key)));
            }
        }
        return new UpdateResult(snapshot(saved), errors);
    }

    public UpdateResult updateTwitch(TwitchUpdate update) {
        var saved = configurations.lock();
        var errors = new LinkedHashMap<String, String>();
        String clientSecret = validateTwitch(saved, update, errors).value();
        if (!errors.isEmpty()) {
            return new UpdateResult(snapshot(saved), errors);
        }
        if (saved.twitchEnabled != update.enabled()
                || !Objects.equals(saved.twitchClientId, update.clientId())
                || !Objects.equals(saved.twitchClientSecret, clientSecret)) {
            saved.twitchOauthRevision++;
            saved.twitchOauthVerifiedAt = null;
        }
        saved.twitchEnabled = update.enabled();
        saved.twitchClientId = update.clientId();
        saved.twitchClientSecret = clientSecret;
        if (update.enabled() && !present(saved.twitchEventSubSecret)) {
            saved.twitchEventSubSecret = generateEventSubSecret();
        }
        events.publishEvent(new Changed(saved.discordBotRevision));
        return new UpdateResult(snapshot(saved), Map.of());
    }

    UpdateResult updateStorage(StorageUpdate update, Instant verifiedAt) {
        var saved = configurations.lock();
        var errors = new LinkedHashMap<String, String>();
        var secrets = validateStorage(saved, update, errors);
        if (!errors.isEmpty()) {
            return new UpdateResult(snapshot(saved), errors);
        }
        saved.storageEnabled = update.enabled();
        saved.storageEndpoint = update.endpoint();
        saved.storageBucket = update.bucket();
        saved.storageRegion = update.region();
        saved.storageAccessKey = secrets.accessKey().value();
        saved.storageSecretKey = secrets.secretKey().value();
        saved.storageVerifiedAt = update.enabled() ? verifiedAt : null;
        events.publishEvent(new Changed(saved.discordBotRevision));
        return new UpdateResult(snapshot(saved), Map.of());
    }

    public UpdateResult updateSetupStep(SetupStep step) {
        var saved = configurations.lock();
        if (step == null) {
            return new UpdateResult(snapshot(saved), Map.of("setupStep", "Choose a setup step."));
        }
        saved.setupStep = step;
        return new UpdateResult(snapshot(saved), Map.of());
    }

    public UpdateResult retryDiscord() {
        var saved = configurations.lock();
        if (saved.discordBotEnabled) {
            saved.discordBotRevision++;
            saved.discordState = State.CONNECTING;
            events.publishEvent(new Changed(saved.discordBotRevision));
        }
        return new UpdateResult(snapshot(saved), Map.of());
    }

    // Server-only connection input. Never expose this as a browser operation.
    @Transactional(readOnly = true, timeout = 5)
    public DiscordConnectionSettings discordConnectionSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new DiscordConnectionSettings(saved.discordBotEnabled, saved.discordBotToken, saved.discordBotRevision);
    }

    @Transactional(readOnly = true, timeout = 5)
    public DiscordOAuthSettings discordOAuthSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new DiscordOAuthSettings(saved.discordOauthEnabled, saved.discordClientId, saved.discordClientSecret,
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.DISCORD_PATH),
                saved.discordOauthRevision);
    }

    @Transactional(readOnly = true, timeout = 5)
    public DiscordOAuthSettings transcriptDiscordOAuthSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new DiscordOAuthSettings(saved.discordOauthEnabled, saved.discordClientId, saved.discordClientSecret,
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TRANSCRIPT_DISCORD_PATH),
                saved.discordOauthRevision);
    }

    public boolean recordDiscordOAuthVerification(long revision, Instant verifiedAt) {
        var saved = configurations.lock();
        if (!saved.discordOauthEnabled || saved.discordOauthRevision != revision) {
            return false;
        }
        saved.discordOauthVerifiedAt = verifiedAt;
        return true;
    }

    @Transactional(readOnly = true, timeout = 5)
    public TwitchOAuthSettings twitchOAuthSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new TwitchOAuthSettings(saved.twitchEnabled, saved.twitchClientId, saved.twitchClientSecret,
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TWITCH_PATH),
                saved.twitchOauthRevision);
    }

    @Transactional(readOnly = true, timeout = 5)
    public TwitchEventSubSettings twitchEventSubSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new TwitchEventSubSettings(saved.twitchEnabled, saved.twitchClientId, saved.twitchClientSecret,
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TWITCH_EVENTSUB_PATH),
                saved.twitchEventSubSecret, saved.twitchOauthRevision);
    }

    @Transactional(readOnly = true, timeout = 5)
    public YouTubeSettings youTubeSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new YouTubeSettings(saved.youtubeApiKey,
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH));
    }

    public record YouTubeSettings(@JsonIgnore String apiKey, String webhookUrl) {
        public boolean ready() {
            return present(apiKey) && present(webhookUrl);
        }

        @Override
        public String toString() {
            return "YouTubeSettings[configured=" + ready() + "]";
        }
    }

    public String ensureTwitchEventSubSecret() {
        var saved = configurations.lock();
        if (!present(saved.twitchEventSubSecret)) {
            saved.twitchEventSubSecret = generateEventSubSecret();
        }
        return saved.twitchEventSubSecret;
    }

    @Transactional(readOnly = true, timeout = 5)
    public StorageSettings storageSettings() {
        var saved = configurations.findById(1).orElseThrow();
        return new StorageSettings(
                saved.storageEnabled,
                saved.storageEndpoint,
                saved.storageBucket,
                present(saved.storageRegion) ? saved.storageRegion.strip() : "auto",
                saved.storageAccessKey,
                saved.storageSecretKey
        );
    }

    public boolean recordTwitchOAuthVerification(long revision, Instant verifiedAt) {
        var saved = configurations.lock();
        if (!saved.twitchEnabled || saved.twitchOauthRevision != revision) {
            return false;
        }
        saved.twitchOauthVerifiedAt = verifiedAt;
        return true;
    }

    public record DiscordOAuthSettings(boolean enabled, String clientId, @JsonIgnore String clientSecret,
                                       String callbackUrl, long revision) {
        @Override
        public String toString() {
            return "DiscordOAuthSettings[enabled=" + enabled + ", revision=" + revision + "]";
        }
    }

    public record TwitchOAuthSettings(boolean enabled, String clientId, @JsonIgnore String clientSecret,
                                      String callbackUrl, long revision) {
        @Override
        public String toString() {
            return "TwitchOAuthSettings[enabled=" + enabled + ", revision=" + revision + "]";
        }
    }

    public record TwitchEventSubSettings(boolean enabled, String clientId, @JsonIgnore String clientSecret,
                                         String webhookUrl, @JsonIgnore String webhookSecret, long revision) {
        public boolean isReady() {
            return enabled && present(clientId) && present(clientSecret) && present(webhookUrl);
        }

        @Override
        public String toString() {
            return "TwitchEventSubSettings[enabled=" + enabled + ", webhookUrl=" + webhookUrl
                    + ", secretConfigured=" + present(webhookSecret) + ", revision=" + revision + "]";
        }
    }

    public record StorageSettings(boolean enabled, String endpoint, String bucket, String region,
                                  @JsonIgnore String accessKey, @JsonIgnore String secretKey) {
        public boolean isConfigured() {
            return enabled && present(endpoint) && present(bucket) && present(accessKey) && present(secretKey);
        }

        @Override
        public String toString() {
            return "StorageSettings[enabled=" + enabled + ", endpoint=" + endpoint
                    + ", bucket=" + bucket + ", region=" + region + "]";
        }
    }

    public void reportDiscordState(long revision, State state) {
        var saved = configurations.lock();
        if (saved.discordBotRevision == revision && saved.discordBotEnabled) {
            saved.discordState = state;
            if (state == State.UNAVAILABLE) {
                saved.discordFailure = "Discord connection failed. Check the bot token and provider availability.";
            }
        }
    }

    public record DiscordConnectionSettings(boolean enabled, @JsonIgnore String token, long revision) {
        @Override
        public String toString() {
            return "DiscordConnectionSettings[enabled=" + enabled + ", token=[redacted], revision=" + revision + "]";
        }
    }

    private static Snapshot snapshot(InstallationConfigurationEntity saved) {
        var status = new Status(saved.discordState, switch (saved.discordState) {
            case DISABLED -> "Enable Discord and supply a bot token.";
            case CONNECTING -> "Connecting to Discord.";
            case CONNECTED -> "Discord is connected.";
            case UNAVAILABLE -> "Discord is unavailable. Check the bot token and provider status, then retry.";
            case CONFIGURED -> "Discord is configured.";
        }, saved.discordFailure);
        return new Snapshot(new DiscordView(saved.discordBotEnabled, present(saved.discordBotToken),
                saved.discordOauthEnabled, saved.discordClientId, present(saved.discordClientSecret),
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.DISCORD_PATH),
                OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TRANSCRIPT_DISCORD_PATH),
                saved.discordOauthRevision, saved.discordOauthVerifiedAt, status),
                new TwitchView(saved.twitchEnabled, saved.twitchClientId, present(saved.twitchClientSecret),
                        OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TWITCH_PATH),
                        OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.TWITCH_EVENTSUB_PATH),
                        saved.twitchOauthRevision, saved.twitchOauthVerifiedAt, configuredStatus(saved.twitchEnabled)),
                new YouTubeView(present(saved.youtubeApiKey),
                        OAuthCallbackUrls.callback(saved.publicUrl, OAuthCallbackUrls.YOUTUBE_WEBSUB_PATH),
                        present(saved.youtubeApiKey)
                                ? new Status(State.CONFIGURED, "YouTube Data API key is saved.", null)
                                : configuredStatus(false), saved.youtubeVerifiedAt),
                new StorageView(saved.storageEnabled, saved.storageEndpoint, saved.storageBucket, saved.storageRegion,
                        present(saved.storageAccessKey), present(saved.storageSecretKey), saved.storageEnabled
                                ? new Status(State.CONFIGURED, "Storage settings are saved.", null)
                                : configuredStatus(false), saved.storageVerifiedAt),
                saved.publicUrl, saved.setupStep);
    }

    private static Status configuredStatus(boolean enabled) {
        return new Status(enabled ? State.CONFIGURED : State.DISABLED,
                enabled ? "Configuration saved. Connectivity is checked by the consuming feature."
                        : "This capability is disabled.", null);
    }

    private static String secret(String field, SecretUpdate update, String saved, Map<String, String> errors) {
        if (update == null || update.action() == null) {
            errors.put(field, "Choose KEEP, REPLACE or CLEAR for this secret.");
            return saved;
        }
        return switch (update.action()) {
            case KEEP -> saved;
            case CLEAR -> null;
            case REPLACE -> {
                required(field, update.value(), errors);
                yield update.value();
            }
        };
    }

    static DiscordSecrets validateDiscord(InstallationConfigurationEntity saved, DiscordUpdate update,
                                           Map<String, String> errors) {
        String token = secret("discord.botToken", update.botToken(), saved.discordBotToken, errors);
        String clientSecret = secret("discord.clientSecret", update.clientSecret(), saved.discordClientSecret, errors);
        if (update.botEnabled()) {
            required("discord.botToken", token, errors);
        }
        if (update.oauthEnabled()) {
            required("discord.clientId", update.clientId(), errors);
            required("discord.clientSecret", clientSecret, errors);
            requirePublicUrl("discord.callbackUrl", saved.publicUrl, errors);
        }
        return new DiscordSecrets(SecretUpdate.replace(token), SecretUpdate.replace(clientSecret));
    }

    static SecretUpdate validateTwitch(InstallationConfigurationEntity saved, TwitchUpdate update,
                                       Map<String, String> errors) {
        String clientSecret = secret("twitch.clientSecret", update.clientSecret(), saved.twitchClientSecret, errors);
        if (update.enabled()) {
            required("twitch.clientId", update.clientId(), errors);
            required("twitch.clientSecret", clientSecret, errors);
            requirePublicUrl("twitch.callbackUrl", saved.publicUrl, errors);
        }
        return SecretUpdate.replace(clientSecret);
    }

    static SecretUpdate validateYouTube(InstallationConfigurationEntity saved, SecretUpdate update,
                                        Map<String, String> errors) {
        String key = secret("youtube.apiKey", update, saved.youtubeApiKey, errors);
        if (present(key)) {
            requirePublicUrl("youtube.apiKey", saved.publicUrl, errors);
            if (!key.matches("[A-Za-z0-9_-]{1,256}")) {
                errors.put("youtube.apiKey", "Enter a valid YouTube Data API key.");
            }
        }
        return SecretUpdate.replace(key);
    }

    static StorageSecrets validateStorage(InstallationConfigurationEntity saved, StorageUpdate update,
                                           Map<String, String> errors) {
        String accessKey = secret("storage.accessKey", update.accessKey(), saved.storageAccessKey, errors);
        String secretKey = secret("storage.secretKey", update.secretKey(), saved.storageSecretKey, errors);
        if (update.enabled()) {
            url("storage.endpoint", update.endpoint(), errors);
            required("storage.bucket", update.bucket(), errors);
            required("storage.accessKey", accessKey, errors);
            required("storage.secretKey", secretKey, errors);
        }
        return new StorageSecrets(SecretUpdate.replace(accessKey), SecretUpdate.replace(secretKey));
    }

    record DiscordSecrets(SecretUpdate botToken, SecretUpdate oauthSecret) {
    }

    record StorageSecrets(SecretUpdate accessKey, SecretUpdate secretKey) {
    }

    private static void requirePublicUrl(String field, String publicUrl, Map<String, String> errors) {
        if (publicUrl == null) {
            errors.put(field, "Set the public base URL in Server settings first.");
        }
    }

    private static void required(String field, String value, Map<String, String> errors) {
        if (!present(value)) {
            errors.put(field, "This field is required when the capability is enabled.");
        }
    }

    private static void url(String field, String value, Map<String, String> errors) {
        try {
            var uri = URI.create(value == null ? "" : value);
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
                errors.put(field, "Use an absolute HTTP or HTTPS URL without credentials or a fragment.");
            }
        } catch (IllegalArgumentException _) {
            errors.put(field, "Use a valid HTTP or HTTPS URL.");
        }
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static String generateEventSubSecret() {
        byte[] bytes = new byte[EVENTSUB_SECRET_BYTES];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public record Changed(long discordBotRevision) {
    }

    public record PublicUrlChanged(@Nullable String previousOrigin, @Nullable String newOrigin) {
    }

    public record YouTubeChanged(boolean configured) {
    }
}
