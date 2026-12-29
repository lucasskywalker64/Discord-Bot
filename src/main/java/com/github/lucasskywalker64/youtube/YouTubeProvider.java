package com.github.lucasskywalker64.youtube;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
class YouTubeProvider {

    private static final Pattern CHANNEL_ID = Pattern.compile("UC[A-Za-z0-9_-]{22}");
    private static final int VIDEO_BATCH_SIZE = 50;
    private final RestClient rest;
    private final String apiBase;
    private final String hub;

    YouTubeProvider(@Value("${dashboard.youtube.api-base:https://www.googleapis.com/youtube/v3}") String apiBase,
                    @Value("${dashboard.youtube.hub:https://pubsubhubbub.appspot.com/subscribe}") String hub) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        transport.setReadTimeout(Duration.ofSeconds(5));
        this.rest = RestClient.builder().requestFactory(transport).build();
        this.apiBase = apiBase;
        this.hub = hub;
    }

    Optional<Channel> findChannel(String input, String apiKey) {
        if (input.startsWith("@")) {
            return lookupChannel("forHandle", input, apiKey);
        }
        if (CHANNEL_ID.matcher(input).matches()) {
            return lookupChannel("id", input, apiKey);
        }
        return lookupChannel("forHandle", input, apiKey)
                .or(() -> lookupChannel("forUsername", input, apiKey));
    }

    private Optional<Channel> lookupChannel(String parameter, String value, String apiKey) {
        return lookup("/channels", "id,snippet", parameter, value, apiKey)
                .map(item -> {
                    String id = item.path("id").asString("");
                    var snippet = item.path("snippet");
                    String handle = snippet.path("customUrl").asString("").strip();
                    String title = snippet.path("title").asString("").strip();
                    String name = !handle.isEmpty() ? handle : !title.isEmpty() ? title : value;
                    return new Channel(id, name);
                })
                .filter(channel -> CHANNEL_ID.matcher(channel.id()).matches());
    }

    Optional<Video> findVideo(String id, String apiKey) {
        return lookup("/videos", "snippet,contentDetails,liveStreamingDetails,status", "id", id, apiKey)
                .filter(item -> id.equals(item.path("id").asString()))
                .map(item -> {
                    var snippet = item.path("snippet");
                    var live = item.path("liveStreamingDetails");
                    var privacy = item.path("status").path("privacyStatus").asString();
                    return new Video(snippet.path("channelId").asString(), instant(snippet.path("publishedAt")),
                            snippet.path("liveBroadcastContent").asString(), instant(live.path("scheduledStartTime")),
                            instant(live.path("actualEndTime")), live.isObject() && item.path("contentDetails").hasNonNull("duration"),
                            privacy.isEmpty() || "public".equals(privacy));
                });
    }

    Set<String> verifyVideos(Set<String> ids, String channel, String apiKey) {
        var videos = new ArrayList<>(ids);
        var verified = new LinkedHashSet<String>();
        for (int first = 0; first < videos.size(); first += VIDEO_BATCH_SIZE) {
            var batch = videos.subList(first, Math.min(videos.size(), first + VIDEO_BATCH_SIZE));
            for (var item : items("/videos", "snippet", "id", String.join(",", batch), apiKey)) {
                String videoId = item.path("id").asString();
                if (!ids.contains(videoId) || !channel.equals(item.path("snippet").path("channelId").asString())) {
                    throw new IllegalArgumentException("YouTube returned a different video or channel");
                }
                verified.add(videoId);
            }
        }
        return verified;
    }

    private Optional<JsonNode> lookup(String endpoint, String parts, String parameter, String value, String apiKey) {
        return Optional.ofNullable(items(endpoint, parts, parameter, value, apiKey).get(0));
    }

    private JsonNode items(String endpoint, String parts, String parameter, String value, String apiKey) {
        try {
            var response = rest.get().uri(apiBase + endpoint + "?part={part}&" + parameter + "={value}", parts, value)
                    .header("X-Goog-Api-Key", apiKey).retrieve().body(JsonNode.class);
            if (response == null || !response.isObject()) throw new Unavailable();
            var items = response.get("items");
            if (items == null && response.path("pageInfo").path("totalResults").isInt()
                    && response.path("pageInfo").path("totalResults").intValue() == 0) {
                return JsonNodeFactory.instance.arrayNode();
            }
            if (items == null || !items.isArray()) throw new Unavailable();
            return items;
        } catch (RestClientException _) {
            // Avoid returning provider bodies or request details that may contain credentials.
            throw new Unavailable();
        }
    }

    boolean subscribe(YouTubeNotificationsRepository.Source source) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("hub.mode", "subscribe");
        form.add("hub.topic", source.topic());
        form.add("hub.callback", source.callbackUrl());
        form.add("hub.secret", source.secret());
        try {
            return rest.post().uri(hub).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RestClientException _) {
            return false;
        }
    }

    boolean unsubscribe(YouTubeNotificationsRepository.Cleanup cleanup) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("hub.mode", "unsubscribe");
        form.add("hub.topic", cleanup.topic());
        form.add("hub.callback", cleanup.callbackUrl());
        try {
            return rest.post().uri(hub).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful();
        } catch (RestClientException _) {
            return false;
        }
    }

    private static @Nullable Instant instant(JsonNode node) {
        if (!node.isString()) return null;
        try {
            return Instant.parse(node.asString());
        } catch (DateTimeParseException _) {
            throw new Unavailable();
        }
    }

    record Channel(String id, String name) {}

    record Video(String channelId, @Nullable Instant publishedAt, String broadcast,
                 @Nullable Instant scheduledAt, @Nullable Instant endedAt, boolean legacyLinkOnly, boolean publicVideo) {}

    static final class Unavailable extends RuntimeException {
        Unavailable() {
            super("YouTube is unavailable. Try again later.");
        }
    }
}
