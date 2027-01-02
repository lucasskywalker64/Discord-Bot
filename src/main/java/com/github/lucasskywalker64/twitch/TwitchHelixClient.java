package com.github.lucasskywalker64.twitch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchEventSubSettings;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

@Component
public class TwitchHelixClient {

    private static final Logger log = LoggerFactory.getLogger(TwitchHelixClient.class);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_SUBSCRIPTION_PAGES = 25;
    private static final int ARCHIVE_VIDEO_PAGE_SIZE = 10;

    private final RestClient api;
    private final InstallationConfigurationService installation;
    private final TwitchAppTokenClient appTokens;

    public TwitchHelixClient(@Value("${dashboard.twitch.helix-base:https://api.twitch.tv/helix}") String helixBase,
                             InstallationConfigurationService installation,
                             TwitchAppTokenClient appTokens) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(HTTP_TIMEOUT).build());
        transport.setReadTimeout(HTTP_TIMEOUT);
        String base = helixBase.endsWith("/") ? helixBase.substring(0, helixBase.length() - 1) : helixBase;
        this.api = RestClient.builder().baseUrl(base).requestFactory(transport).build();
        this.installation = installation;
        this.appTokens = appTokens;
    }

    public UserLookupResult lookupUserByLogin(String login) {
        var settings = installation.twitchEventSubSettings();
        if (!hasAppCredentials(settings)) {
            return new UserLookupResult.Disabled();
        }
        String normalized = login.trim().toLowerCase(Locale.ROOT);
        try {
            var response = withAppToken(settings, token -> api.get()
                    .uri(uriBuilder -> uriBuilder.path("/users").queryParam("login", normalized).build())
                    .header("Authorization", "Bearer " + token)
                    .header("Client-Id", settings.clientId())
                    .retrieve()
                    .body(UsersResponse.class));
            if (response == null || response.data() == null || response.data().isEmpty()) {
                return new UserLookupResult.NotFound();
            }
            var item = response.data().getFirst();
            if (item == null || item.id() == null || item.id().isBlank()
                    || item.login() == null || item.login().isBlank()) {
                return new UserLookupResult.Unavailable("Twitch returned an incomplete user record.");
            }
            String displayName = item.displayName() != null && !item.displayName().isBlank()
                    ? item.displayName() : item.login();
            return new UserLookupResult.Found(new TwitchUser(
                    item.id(), item.login().toLowerCase(Locale.ROOT), displayName, blankToNull(item.profileImageUrl())));
        } catch (HttpClientErrorException error) {
            if (error.getStatusCode().value() == 400) {
                return new UserLookupResult.NotFound();
            }
            return new UserLookupResult.Unavailable("Twitch rejected the channel lookup (HTTP "
                    + error.getStatusCode().value() + ").");
        } catch (RestClientException failure) {
            log.warn("Twitch user lookup failed for login={}", normalized, failure);
            return new UserLookupResult.Unavailable("Twitch is temporarily unavailable.");
        }
    }

    public Optional<TwitchUser> lookupUserById(String userId) {
        var settings = installation.twitchEventSubSettings();
        if (!hasAppCredentials(settings)) {
            return Optional.empty();
        }
        var response = withAppToken(settings, token -> api.get()
                .uri(uriBuilder -> uriBuilder.path("/users").queryParam("id", userId).build())
                .header("Authorization", "Bearer " + token)
                .header("Client-Id", settings.clientId())
                .retrieve()
                .body(UsersResponse.class));
        if (response == null || response.data() == null || response.data().isEmpty()) {
            return Optional.empty();
        }
        var item = response.data().getFirst();
        if (item == null || item.id() == null || item.id().isBlank()
                || item.login() == null || item.login().isBlank()) {
            return Optional.empty();
        }
        String displayName = item.displayName() != null && !item.displayName().isBlank()
                ? item.displayName() : item.login();
        return Optional.of(new TwitchUser(
                item.id(), item.login().toLowerCase(Locale.ROOT), displayName, blankToNull(item.profileImageUrl())));
    }

    public Optional<HelixStream> lookupStreamByUserId(String userId) {
        var settings = installation.twitchEventSubSettings();
        if (!hasAppCredentials(settings)) {
            return Optional.empty();
        }
        var response = withAppToken(settings, token -> api.get()
                .uri(uriBuilder -> uriBuilder.path("/streams").queryParam("user_id", userId).build())
                .header("Authorization", "Bearer " + token)
                .header("Client-Id", settings.clientId())
                .retrieve()
                .body(StreamsResponse.class));
        if (response == null || response.data() == null || response.data().isEmpty()) {
            return Optional.empty();
        }
        var item = response.data().getFirst();
        if (item == null || item.id() == null || item.id().isBlank()
                || item.userId() == null || item.userId().isBlank()) {
            return Optional.empty();
        }
        Instant startedAt = parseInstant(item.startedAt());
        return Optional.of(new HelixStream(
                item.id(),
                item.userId(),
                item.userLogin() == null ? "" : item.userLogin().toLowerCase(Locale.ROOT),
                item.userName() == null ? "" : item.userName(),
                blankToNull(item.gameId()),
                blankToNull(item.gameName()),
                item.type() == null ? "" : item.type(),
                item.title() == null ? "" : item.title(),
                blankToNull(item.thumbnailUrl()),
                startedAt));
    }

    public Optional<HelixGame> lookupGameById(String gameId) {
        if (gameId.isBlank()) {
            return Optional.empty();
        }
        var settings = installation.twitchEventSubSettings();
        if (!hasAppCredentials(settings)) {
            return Optional.empty();
        }
        var response = withAppToken(settings, token -> api.get()
                .uri(uriBuilder -> uriBuilder.path("/games").queryParam("id", gameId).build())
                .header("Authorization", "Bearer " + token)
                .header("Client-Id", settings.clientId())
                .retrieve()
                .body(GamesResponse.class));
        if (response == null || response.data() == null || response.data().isEmpty()) {
            return Optional.empty();
        }
        var item = response.data().getFirst();
        if (item == null || item.id() == null || item.id().isBlank()
                || item.name() == null || item.name().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new HelixGame(item.id(), item.name(), blankToNull(item.boxArtUrl())));
    }

    public Optional<HelixVideo> lookupArchiveVideoForStream(String userId, String streamId) {
        var settings = installation.twitchEventSubSettings();
        if (!hasAppCredentials(settings)) {
            return Optional.empty();
        }
        var response = withAppToken(settings, token -> api.get()
                .uri(uriBuilder -> uriBuilder.path("/videos")
                        .queryParam("user_id", userId)
                        .queryParam("type", "archive")
                        .queryParam("first", ARCHIVE_VIDEO_PAGE_SIZE)
                        .build())
                .header("Authorization", "Bearer " + token)
                .header("Client-Id", settings.clientId())
                .retrieve()
                .body(VideosResponse.class));
        if (response == null || response.data() == null || response.data().isEmpty()) {
            return Optional.empty();
        }
        for (var item : response.data()) {
            if (item == null || item.id() == null || item.id().isBlank()
                    || item.url() == null || item.url().isBlank()) {
                continue;
            }
            String itemStreamId = blankToNull(item.streamId());
            if (!streamId.equals(itemStreamId)) {
                continue;
            }
            return Optional.of(new HelixVideo(
                    item.id(),
                    itemStreamId,
                    item.userId() == null ? userId : item.userId(),
                    item.title() == null ? "" : item.title(),
                    item.url(),
                    blankToNull(item.thumbnailUrl()),
                    blankToNull(item.duration()),
                    parseInstant(item.createdAt())));
        }
        return Optional.empty();
    }

    /**
     * Lists EventSub subscriptions. Twitch Helix allows at most one filter query parameter
     * ({@code type} or {@code user_id}); callers must not pass both non-null.
     */
    public List<RemoteEventSubSubscription> listEventSubSubscriptions(TwitchEventSubSettings settings,
                                                                      @Nullable String type,
                                                                      @Nullable String userId) {
        if (type != null && !type.isBlank() && userId != null && !userId.isBlank()) {
            throw new IllegalArgumentException("Twitch Helix rejects combining type and user_id filters.");
        }
        var collected = new ArrayList<RemoteEventSubSubscription>();
        String cursor = null;
        for (int page = 0; page < MAX_SUBSCRIPTION_PAGES; page++) {
            final String activeCursor = cursor;
            var response = withAppToken(settings, token -> api.get()
                    .uri(uriBuilder -> {
                        var builder = uriBuilder.path("/eventsub/subscriptions");
                        if (type != null && !type.isBlank()) {
                            builder.queryParam("type", type);
                        }
                        if (userId != null && !userId.isBlank()) {
                            builder.queryParam("user_id", userId);
                        }
                        if (activeCursor != null && !activeCursor.isBlank()) {
                            builder.queryParam("after", activeCursor);
                        }
                        return builder.build();
                    })
                    .header("Authorization", "Bearer " + token)
                    .header("Client-Id", settings.clientId())
                    .retrieve()
                    .body(EventSubListResponse.class));
            if (response == null || response.data() == null) {
                break;
            }
            for (var item : response.data()) {
                var mapped = toRemoteSubscription(item);
                if (mapped != null) {
                    collected.add(mapped);
                }
            }
            cursor = response.pagination() == null ? null : blankToNull(response.pagination().cursor());
            if (cursor == null) {
                break;
            }
        }
        if (cursor != null) {
            throw new RestClientException("Twitch EventSub subscription listing exceeded "
                    + MAX_SUBSCRIPTION_PAGES + " pages.");
        }
        return List.copyOf(collected);
    }

    public SubscriptionCreateResult createEventSubSubscription(TwitchEventSubSettings settings,
                                                               String type,
                                                               String version,
                                                               Map<String, String> condition,
                                                               String callbackUrl,
                                                               String secret) {
        var payload = new CreateEventSubRequest(
                type,
                version,
                new LinkedHashMap<>(condition),
                new CreateEventSubTransport("webhook", callbackUrl, secret));
        try {
            var response = withAppToken(settings, token -> api.post()
                    .uri("/eventsub/subscriptions")
                    .header("Authorization", "Bearer " + token)
                    .header("Client-Id", settings.clientId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(EventSubListResponse.class));
            if (response == null || response.data() == null || response.data().isEmpty()) {
                return new SubscriptionCreateResult.TransientFailure("Twitch returned an empty subscription response.");
            }
            var created = toRemoteSubscription(response.data().getFirst());
            if (created == null) {
                return new SubscriptionCreateResult.TransientFailure("Twitch returned an invalid subscription record.");
            }
            return new SubscriptionCreateResult.Created(created);
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 409) {
                return new SubscriptionCreateResult.AlreadyExists();
            }
            if (status == 429) {
                return new SubscriptionCreateResult.TransientFailure(
                        "Twitch EventSub rate limit reached. Retrying automatically.");
            }
            String detail = extractErrorMessage(error);
            log.warn("Twitch EventSub create rejected type={} status={} detail={}", type, status, detail);
            if (status == 400) {
                return new SubscriptionCreateResult.Rejected(status,
                        "Twitch rejected the EventSub subscription request. "
                                + "Check the installation's Twitch and public URL settings.");
            }
            if (status == 403) {
                return new SubscriptionCreateResult.Rejected(status,
                        "Twitch rejected the EventSub subscription (authorization denied). "
                                + "Check the installation's Twitch credentials.");
            }
            return new SubscriptionCreateResult.TransientFailure(
                    "Twitch EventSub sync failed temporarily (HTTP " + status + "). Retrying automatically.");
        } catch (RestClientException failure) {
            log.warn("Twitch EventSub create request failed type={}", type, failure);
            return new SubscriptionCreateResult.TransientFailure("Twitch EventSub request failed.");
        }
    }

    public SubscriptionDeleteResult deleteEventSubSubscription(TwitchEventSubSettings settings, String subscriptionId) {
        try {
            withAppToken(settings, token -> {
                api.delete()
                        .uri(uriBuilder -> uriBuilder.path("/eventsub/subscriptions")
                                .queryParam("id", subscriptionId)
                                .build())
                        .header("Authorization", "Bearer " + token)
                        .header("Client-Id", settings.clientId())
                        .retrieve()
                        .toBodilessEntity();
                return null;
            });
            return new SubscriptionDeleteResult.Deleted();
        } catch (HttpClientErrorException error) {
            if (error.getStatusCode().value() == 404) {
                return new SubscriptionDeleteResult.NotFound();
            }
            return new SubscriptionDeleteResult.TransientFailure("Twitch EventSub delete failed (HTTP "
                    + error.getStatusCode().value() + ").");
        } catch (RestClientException failure) {
            log.warn("Twitch EventSub delete request failed id={}", subscriptionId, failure);
            return new SubscriptionDeleteResult.TransientFailure("Twitch EventSub delete failed.");
        }
    }

    public ShoutoutResult sendShoutout(TokenResult token, String broadcasterId, String raiderId, Clock clock) {
        if (token instanceof TokenResult.TemporarilyUnavailable) {
            return new ShoutoutResult.TransientFailure();
        }
        if (!(token instanceof TokenResult.Available(var clientId, var accessToken, var scopes))
                || !TwitchCapability.RAID_SHOUTOUTS.isSatisfiedBy(scopes)) {
            return new ShoutoutResult.ReauthorizationRequired();
        }
        try {
            var response = api.post()
                    .uri(uri -> uri.path("/chat/shoutouts")
                            .queryParam("from_broadcaster_id", broadcasterId)
                            .queryParam("to_broadcaster_id", raiderId)
                            .queryParam("moderator_id", broadcasterId)
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .retrieve()
                    .toBodilessEntity();
            return response.getStatusCode().value() == 204
                    ? new ShoutoutResult.Delivered() : new ShoutoutResult.DeliveryUnconfirmed();
        } catch (HttpClientErrorException error) {
            return switch (error.getStatusCode().value()) {
                case 400 -> new ShoutoutResult.OfflineOrBadRequest();
                case 401 -> new ShoutoutResult.Unauthorized();
                case 429 -> {
                    var headers = error.getResponseHeaders();
                    // The general Helix bucket does not measure broadcaster or target shoutout cooldowns.
                    var reset = headers != null && "0".equals(headers.getFirst("Ratelimit-Remaining"))
                            ? TwitchChatClient.parseReset(headers) : null;
                    yield new ShoutoutResult.RateLimited(TwitchChatClient.parseRetryAfter(headers, clock), reset);
                }
                default -> new ShoutoutResult.Rejected();
            };
        } catch (HttpServerErrorException.ServiceUnavailable _) {
            return new ShoutoutResult.TransientFailure();
        } catch (ResourceAccessException failure) {
            return TwitchChatClient.connectionFailedBeforeDispatch(failure)
                    ? new ShoutoutResult.TransientFailure() : new ShoutoutResult.DeliveryUnconfirmed();
        } catch (RestClientException _) {
            return new ShoutoutResult.DeliveryUnconfirmed();
        }
    }

    public CustomRewardsHttpResult listCustomRewards(String clientId, String accessToken, String broadcasterId) {
        try {
            var response = api.get()
                    .uri(uriBuilder -> uriBuilder.path("/channel_points/custom_rewards")
                            .queryParam("broadcaster_id", broadcasterId)
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .retrieve()
                    .body(CustomRewardsResponse.class);
            if (response == null || response.data() == null) {
                return new CustomRewardsHttpResult.Ok(List.of());
            }
            var rewards = new ArrayList<HelixCustomReward>(response.data().size());
            for (var item : response.data()) {
                if (item == null || item.id() == null || item.id().isBlank()) {
                    continue;
                }
                String title = item.title() == null || item.title().isBlank() ? item.id() : item.title().strip();
                int cost = item.cost() == null ? 0 : Math.max(0, item.cost());
                boolean enabled = !Boolean.FALSE.equals(item.isEnabled());
                boolean paused = Boolean.TRUE.equals(item.isPaused());
                rewards.add(new HelixCustomReward(item.id().strip(), title, cost, enabled, paused));
            }
            return new CustomRewardsHttpResult.Ok(List.copyOf(rewards));
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                return new CustomRewardsHttpResult.Unauthorized();
            }
            if (status == 403) {
                return new CustomRewardsHttpResult.Forbidden(extractErrorMessage(error));
            }
            log.warn("Twitch custom rewards lookup failed broadcasterId={} status={}", broadcasterId, status);
            return new CustomRewardsHttpResult.Unavailable(
                    "Twitch rejected the custom rewards request (HTTP " + status + ").");
        } catch (RestClientException failure) {
            log.warn("Twitch custom rewards request failed broadcasterId={}", broadcasterId, failure);
            return new CustomRewardsHttpResult.Unavailable("Twitch is temporarily unavailable. Try again.");
        }
    }

    public ChannelMembersHttpResult getChannelVips(String clientId, String accessToken, String broadcasterId,
                                                   Collection<String> userIds, Clock clock) {
        return getChannelMembers("/channels/vips", clientId, accessToken, broadcasterId, userIds, clock);
    }

    public ChannelMembersHttpResult getChannelModerators(String clientId, String accessToken, String broadcasterId,
                                                         Collection<String> userIds, Clock clock) {
        return getChannelMembers("/moderation/moderators", clientId, accessToken, broadcasterId, userIds, clock);
    }

    private ChannelMembersHttpResult getChannelMembers(String path, String clientId, String accessToken,
                                                       String broadcasterId, Collection<String> userIds, Clock clock) {
        List<String> filtered = userIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (filtered.isEmpty()) {
            return new ChannelMembersHttpResult.Ok(Set.of());
        }
        if (filtered.size() > 100) {
            throw new IllegalArgumentException("Twitch Helix allows at most 100 user_id filters per request.");
        }
        try {
            var response = api.get()
                    .uri(uriBuilder -> {
                        var builder = uriBuilder.path(path).queryParam("broadcaster_id", broadcasterId);
                        for (String userId : filtered) {
                            builder.queryParam("user_id", userId);
                        }
                        return builder.build();
                    })
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .retrieve()
                    .body(ChannelMembersResponse.class);
            if (response == null || response.data() == null) {
                return new ChannelMembersHttpResult.Ok(Set.of());
            }
            var present = new LinkedHashSet<String>();
            for (var item : response.data()) {
                if (item != null && item.userId() != null && !item.userId().isBlank()) {
                    present.add(item.userId().strip());
                }
            }
            return new ChannelMembersHttpResult.Ok(Set.copyOf(present));
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                return new ChannelMembersHttpResult.Unauthorized();
            }
            if (status == 403) {
                return new ChannelMembersHttpResult.Forbidden(extractErrorMessage(error));
            }
            if (status == 429) {
                var headers = error.getResponseHeaders();
                return new ChannelMembersHttpResult.RateLimited(
                        TwitchChatClient.parseRetryAfter(headers, clock),
                        TwitchChatClient.parseReset(headers));
            }
            log.warn("Twitch channel member lookup failed path={} broadcasterId={} status={}", path, broadcasterId, status);
            return new ChannelMembersHttpResult.TransientFailure(
                    "Twitch rejected the channel lookup (HTTP " + status + ").");
        } catch (RestClientException failure) {
            log.warn("Twitch channel member lookup failed path={} broadcasterId={}", path, broadcasterId, failure);
            return new ChannelMembersHttpResult.TransientFailure("Twitch is temporarily unavailable.");
        }
    }

    public VipMutationHttpResult addChannelVip(String clientId, String accessToken, String broadcasterId,
                                               String userId, Clock clock) {
        try {
            var response = api.post()
                    .uri(uriBuilder -> uriBuilder.path("/channels/vips")
                            .queryParam("broadcaster_id", broadcasterId)
                            .queryParam("user_id", userId)
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .retrieve()
                    .toBodilessEntity();
            return response.getStatusCode().value() == 204
                    ? new VipMutationHttpResult.Succeeded()
                    : new VipMutationHttpResult.Ambiguous(
                            "Unexpected VIP grant status (HTTP " + response.getStatusCode().value() + ").");
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                return new VipMutationHttpResult.Unauthorized();
            }
            if (status == 403) {
                return new VipMutationHttpResult.Forbidden(extractErrorMessage(error));
            }
            if (status == 429) {
                var headers = error.getResponseHeaders();
                return new VipMutationHttpResult.RateLimited(
                        TwitchChatClient.parseRetryAfter(headers, clock),
                        TwitchChatClient.parseReset(headers));
            }
            String detail = extractErrorMessage(error);
            String lower = detail.toLowerCase(Locale.ROOT);
            if (status == 422 || status == 409) {
                if (lower.contains("moderator")) {
                    return new VipMutationHttpResult.AlreadyModerator(detail);
                }
                if (lower.contains("already") && lower.contains("vip")) {
                    return new VipMutationHttpResult.AlreadyVip(detail);
                }
                if (lower.contains("slot") || lower.contains("limit")
                        || lower.contains("maximum") || lower.contains("max") || lower.contains("full")) {
                    return new VipMutationHttpResult.VipSlotsFull(detail);
                }
                if (status == 422) {
                    return new VipMutationHttpResult.VipSlotsFull(detail);
                }
            }
            log.warn("Twitch add VIP rejected broadcasterId={} userId={} status={}", broadcasterId, userId, status);
            return new VipMutationHttpResult.Rejected(status, detail);
        } catch (HttpServerErrorException.ServiceUnavailable _) {
            return new VipMutationHttpResult.TransientFailure("Twitch VIP service is temporarily unavailable.");
        } catch (ResourceAccessException failure) {
            if (TwitchChatClient.connectionFailedBeforeDispatch(failure)) {
                return new VipMutationHttpResult.TransientFailure("Could not connect to Twitch.");
            }
            log.warn("Twitch add VIP response unconfirmed broadcasterId={} userId={}", broadcasterId, userId, failure);
            return new VipMutationHttpResult.Ambiguous("Twitch VIP grant response was lost.");
        } catch (RestClientException failure) {
            log.warn("Twitch add VIP outcome uncertain broadcasterId={} userId={}", broadcasterId, userId, failure);
            return new VipMutationHttpResult.Ambiguous("Twitch VIP grant outcome could not be confirmed.");
        }
    }

    public VipMutationHttpResult removeChannelVip(String clientId, String accessToken, String broadcasterId,
                                                  String userId, Clock clock) {
        try {
            var response = api.delete()
                    .uri(uriBuilder -> uriBuilder.path("/channels/vips")
                            .queryParam("broadcaster_id", broadcasterId)
                            .queryParam("user_id", userId)
                            .build())
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Client-Id", clientId)
                    .retrieve()
                    .toBodilessEntity();
            return response.getStatusCode().value() == 204
                    ? new VipMutationHttpResult.Succeeded()
                    : new VipMutationHttpResult.TransientFailure(
                            "Unexpected VIP removal status (HTTP " + response.getStatusCode().value() + ").");
        } catch (HttpClientErrorException error) {
            int status = error.getStatusCode().value();
            if (status == 401) {
                return new VipMutationHttpResult.Unauthorized();
            }
            if (status == 403) {
                return new VipMutationHttpResult.Forbidden(extractErrorMessage(error));
            }
            if (status == 429) {
                var headers = error.getResponseHeaders();
                return new VipMutationHttpResult.RateLimited(
                        TwitchChatClient.parseRetryAfter(headers, clock),
                        TwitchChatClient.parseReset(headers));
            }
            String detail = extractErrorMessage(error);
            if (status == 422 || status == 404) {
                return new VipMutationHttpResult.NotVip(detail);
            }
            log.warn("Twitch remove VIP rejected broadcasterId={} userId={} status={}", broadcasterId, userId, status);
            return new VipMutationHttpResult.Rejected(status, detail);
        } catch (RestClientException failure) {
            log.warn("Twitch remove VIP failed broadcasterId={} userId={}", broadcasterId, userId, failure);
            return new VipMutationHttpResult.TransientFailure("Twitch VIP removal failed temporarily.");
        }
    }

    public static @Nullable String formatTemplateUrl(@Nullable String template, int width, int height) {
        if (template == null || template.isBlank()) {
            return null;
        }
        return template
                .replace("%{width}", Integer.toString(width))
                .replace("%{height}", Integer.toString(height))
                .replace("{width}", Integer.toString(width))
                .replace("{height}", Integer.toString(height));
    }

    private <T> @Nullable T withAppToken(TwitchEventSubSettings settings, Function<String, @Nullable T> call) {
        String token = appTokens.getToken(settings);
        try {
            return call.apply(token);
        } catch (HttpClientErrorException error) {
            if (error.getStatusCode().value() == 401) {
                appTokens.invalidate(settings.clientId(), settings.revision());
                String refreshed = appTokens.getToken(settings);
                return call.apply(refreshed);
            }
            throw error;
        }
    }

    private static boolean hasAppCredentials(TwitchEventSubSettings settings) {
        return settings.enabled()
                && settings.clientId() != null && !settings.clientId().isBlank()
                && settings.clientSecret() != null && !settings.clientSecret().isBlank();
    }

    private static @Nullable RemoteEventSubSubscription toRemoteSubscription(@Nullable EventSubItem item) {
        if (item == null || item.id() == null || item.id().isBlank()
                || item.type() == null || item.type().isBlank()) {
            return null;
        }
        String callback = item.transport() == null ? null : blankToNull(item.transport().callback());
        Map<String, String> condition = item.condition() == null ? Map.of() : Map.copyOf(item.condition());
        return new RemoteEventSubSubscription(
                item.id(),
                item.type(),
                item.version() == null ? "1" : item.version(),
                item.status() == null ? "" : item.status(),
                condition,
                callback);
    }

    private static String extractErrorMessage(HttpClientErrorException error) {
        try {
            var body = error.getResponseBodyAs(HelixErrorResponse.class);
            if (body != null && body.message() != null && !body.message().isBlank()) {
                return body.message().strip();
            }
        } catch (RuntimeException _) {
            // Fall back to status summary.
        }
        return "Twitch rejected the EventSub request (HTTP " + error.getStatusCode().value() + ").";
    }

    private static @Nullable String blankToNull(@Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static @Nullable Instant parseInstant(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    public record TwitchUser(String id, String login, String displayName, @Nullable String profileImageUrl) {}

    public record HelixStream(String id, String userId, String userLogin, String userName,
                              @Nullable String gameId, @Nullable String gameName, String type, String title,
                              @Nullable String thumbnailUrl, @Nullable Instant startedAt) {}

    public record HelixGame(String id, String name, @Nullable String boxArtUrl) {}

    public record HelixVideo(String id, @Nullable String streamId, String userId, String title, String url,
                             @Nullable String thumbnailUrl, @Nullable String duration, @Nullable Instant createdAt) {}

    public record HelixCustomReward(String id, String title, int cost, boolean enabled, boolean paused) {}

    public sealed interface ShoutoutResult {
        record Delivered() implements ShoutoutResult {}
        record RateLimited(@Nullable Duration retryAfter, @Nullable Instant resetAt) implements ShoutoutResult {}
        record OfflineOrBadRequest() implements ShoutoutResult {}
        record Unauthorized() implements ShoutoutResult {}
        record ReauthorizationRequired() implements ShoutoutResult {}
        record TransientFailure() implements ShoutoutResult {}
        record DeliveryUnconfirmed() implements ShoutoutResult {}
        record Rejected() implements ShoutoutResult {}
    }

    public sealed interface CustomRewardsHttpResult {
        record Ok(List<HelixCustomReward> rewards) implements CustomRewardsHttpResult {}
        record Unauthorized() implements CustomRewardsHttpResult {}
        record Forbidden(String message) implements CustomRewardsHttpResult {}
        record Unavailable(String message) implements CustomRewardsHttpResult {}
    }

    public sealed interface ChannelMembersHttpResult {
        record Ok(Set<String> presentUserIds) implements ChannelMembersHttpResult {}
        record Unauthorized() implements ChannelMembersHttpResult {}
        record Forbidden(String message) implements ChannelMembersHttpResult {}
        record RateLimited(@Nullable Duration retryAfter, @Nullable Instant resetAt) implements ChannelMembersHttpResult {}
        record TransientFailure(String message) implements ChannelMembersHttpResult {}
    }

    public sealed interface VipMutationHttpResult {
        record Succeeded() implements VipMutationHttpResult {}
        record NotVip(String message) implements VipMutationHttpResult {}
        record AlreadyVip(String message) implements VipMutationHttpResult {}
        record AlreadyModerator(String message) implements VipMutationHttpResult {}
        record VipSlotsFull(String message) implements VipMutationHttpResult {}
        record Unauthorized() implements VipMutationHttpResult {}
        record Forbidden(String message) implements VipMutationHttpResult {}
        record Rejected(int status, String message) implements VipMutationHttpResult {}
        record RateLimited(@Nullable Duration retryAfter, @Nullable Instant resetAt) implements VipMutationHttpResult {}
        record TransientFailure(String message) implements VipMutationHttpResult {}
        record Ambiguous(String message) implements VipMutationHttpResult {}
    }

    public record RemoteEventSubSubscription(String id, String type, String version, String status,
                                             Map<String, String> condition, @Nullable String callbackUrl) {}

    public sealed interface UserLookupResult {
        record Found(TwitchUser user) implements UserLookupResult {}
        record NotFound() implements UserLookupResult {}
        record Disabled() implements UserLookupResult {}
        record Unavailable(String message) implements UserLookupResult {}
    }

    public sealed interface SubscriptionCreateResult {
        record Created(RemoteEventSubSubscription subscription) implements SubscriptionCreateResult {}
        record AlreadyExists() implements SubscriptionCreateResult {}
        record Rejected(int status, String message) implements SubscriptionCreateResult {}
        record TransientFailure(String message) implements SubscriptionCreateResult {}
    }

    public sealed interface SubscriptionDeleteResult {
        record Deleted() implements SubscriptionDeleteResult {}
        record NotFound() implements SubscriptionDeleteResult {}
        record TransientFailure(String message) implements SubscriptionDeleteResult {}
    }

    private record UsersResponse(@JsonProperty("data") @Nullable List<UserItem> data) {}
    private record UserItem(@JsonProperty("id") @Nullable String id,
                            @JsonProperty("login") @Nullable String login,
                            @JsonProperty("display_name") @Nullable String displayName,
                            @JsonProperty("profile_image_url") @Nullable String profileImageUrl) {}

    private record StreamsResponse(@JsonProperty("data") @Nullable List<StreamItem> data) {}
    private record StreamItem(@JsonProperty("id") @Nullable String id,
                              @JsonProperty("user_id") @Nullable String userId,
                              @JsonProperty("user_login") @Nullable String userLogin,
                              @JsonProperty("user_name") @Nullable String userName,
                              @JsonProperty("game_id") @Nullable String gameId,
                              @JsonProperty("game_name") @Nullable String gameName,
                              @JsonProperty("type") @Nullable String type,
                              @JsonProperty("title") @Nullable String title,
                              @JsonProperty("thumbnail_url") @Nullable String thumbnailUrl,
                              @JsonProperty("started_at") @Nullable String startedAt) {}

    private record GamesResponse(@JsonProperty("data") @Nullable List<GameItem> data) {}
    private record GameItem(@JsonProperty("id") @Nullable String id,
                            @JsonProperty("name") @Nullable String name,
                            @JsonProperty("box_art_url") @Nullable String boxArtUrl) {}

    private record VideosResponse(@JsonProperty("data") @Nullable List<VideoItem> data) {}
    private record VideoItem(@JsonProperty("id") @Nullable String id,
                             @JsonProperty("stream_id") @Nullable String streamId,
                             @JsonProperty("user_id") @Nullable String userId,
                             @JsonProperty("title") @Nullable String title,
                             @JsonProperty("url") @Nullable String url,
                             @JsonProperty("thumbnail_url") @Nullable String thumbnailUrl,
                             @JsonProperty("duration") @Nullable String duration,
                             @JsonProperty("created_at") @Nullable String createdAt) {}

    private record CreateEventSubRequest(@JsonProperty("type") String type,
                                         @JsonProperty("version") String version,
                                         @JsonProperty("condition") Map<String, String> condition,
                                         @JsonProperty("transport") CreateEventSubTransport transport) {}
    private record CreateEventSubTransport(@JsonProperty("method") String method,
                                           @JsonProperty("callback") String callback,
                                           @JsonProperty("secret") String secret) {}

    private record EventSubListResponse(@JsonProperty("data") @Nullable List<EventSubItem> data,
                                        @JsonProperty("pagination") @Nullable Pagination pagination) {}
    private record Pagination(@JsonProperty("cursor") @Nullable String cursor) {}
    private record EventSubItem(@JsonProperty("id") @Nullable String id,
                                @JsonProperty("status") @Nullable String status,
                                @JsonProperty("type") @Nullable String type,
                                @JsonProperty("version") @Nullable String version,
                                @JsonProperty("condition") @Nullable Map<String, String> condition,
                                @JsonProperty("transport") @Nullable EventSubTransport transport) {}
    private record EventSubTransport(@JsonProperty("method") @Nullable String method,
                                     @JsonProperty("callback") @Nullable String callback) {}
    private record CustomRewardsResponse(@JsonProperty("data") @Nullable List<CustomRewardItem> data) {}
    private record CustomRewardItem(@JsonProperty("id") @Nullable String id,
                                    @JsonProperty("title") @Nullable String title,
                                    @JsonProperty("cost") @Nullable Integer cost,
                                    @JsonProperty("is_enabled") @Nullable Boolean isEnabled,
                                    @JsonProperty("is_paused") @Nullable Boolean isPaused) {}

    private record ChannelMembersResponse(@JsonProperty("data") @Nullable List<ChannelMemberItem> data) {}
    private record ChannelMemberItem(@JsonProperty("user_id") @Nullable String userId) {}

    private record HelixErrorResponse(@JsonProperty("message") @Nullable String message) {}
}
