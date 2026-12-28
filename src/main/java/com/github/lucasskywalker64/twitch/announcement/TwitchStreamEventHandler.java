package com.github.lucasskywalker64.twitch.announcement;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationRepository;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotificationHandler;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;

@Component
public class TwitchStreamEventHandler implements EventSubNotificationHandler {

    private final TwitchNotificationRepository notifications;
    private final TwitchStreamAnnouncementRepository announcements;
    private final ConfiguredGuilds configuredGuilds;
    private final Clock clock;

    public TwitchStreamEventHandler(TwitchNotificationRepository notifications,
                                    TwitchStreamAnnouncementRepository announcements,
                                    ConfiguredGuilds configuredGuilds,
                                    Clock clock) {
        this.notifications = notifications;
        this.announcements = announcements;
        this.configuredGuilds = configuredGuilds;
        this.clock = clock;
    }

    @Override
    public boolean supports(String subscriptionType) {
        return TwitchNotificationConstants.EVENT_STREAM_ONLINE.equals(subscriptionType)
                || TwitchNotificationConstants.EVENT_STREAM_OFFLINE.equals(subscriptionType);
    }

    @Override
    public void handle(EventSubNotification notification) {
        if (TwitchNotificationConstants.EVENT_STREAM_ONLINE.equals(notification.subscriptionType())) {
            handleStreamOnline(notification);
        } else if (TwitchNotificationConstants.EVENT_STREAM_OFFLINE.equals(notification.subscriptionType())) {
            handleStreamOffline(notification);
        }
    }

    private void handleStreamOnline(EventSubNotification notification) {
        JsonNode event = notification.event();
        String streamId = text(event, "id");
        String broadcasterId = text(event, "broadcaster_user_id");
        String broadcasterLogin = text(event, "broadcaster_user_login");
        String broadcasterName = text(event, "broadcaster_user_name");
        String streamType = text(event, "type");
        if (streamId == null || broadcasterId == null || broadcasterLogin == null) {
            return;
        }
        Instant now = clock.instant();
        String normalizedLogin = broadcasterLogin.toLowerCase(Locale.ROOT);
        var lockedOpt = notifications.lockIdentityForWebhook(broadcasterId, normalizedLogin, now);
        if (lockedOpt.isEmpty()) {
            return;
        }

        if (!"live".equalsIgnoreCase(streamType)) {
            return;
        }

        Instant startedAt = parseInstantOr(text(event, "started_at"), notification.messageTimestamp());
        Instant lastOfflineAt = lockedOpt.get().lastOfflineAt();
        if (lastOfflineAt != null && !startedAt.isAfter(lastOfflineAt)) {
            return;
        }
        String displayName = broadcasterName != null ? broadcasterName : normalizedLogin;

        for (var follower : notifications.findActiveFollowersForBroadcaster(broadcasterId)) {
            if (configuredGuilds.missing(follower.guildId())) {
                continue;
            }
            announcements.enqueueLive(
                    follower.guildId(),
                    broadcasterId,
                    streamId,
                    follower.channelId(),
                    follower.message(),
                    follower.roleId(),
                    normalizedLogin,
                    displayName,
                    startedAt,
                    now);
        }
    }

    private void handleStreamOffline(EventSubNotification notification) {
        JsonNode event = notification.event();
        String broadcasterId = text(event, "broadcaster_user_id");
        String broadcasterLogin = text(event, "broadcaster_user_login");
        if (broadcasterId == null) {
            return;
        }
        Instant now = clock.instant();
        var lockedOpt = notifications.lockIdentityForWebhook(broadcasterId, broadcasterLogin, now);
        if (lockedOpt.isEmpty()) {
            return;
        }
        notifications.recordIdentityOfflineAt(broadcasterId, notification.messageTimestamp(), now);
        announcements.recordOfflineForBroadcaster(broadcasterId, notification.messageTimestamp(), now);
    }

    private static @Nullable String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString()) {
            return null;
        }
        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Instant parseInstantOr(@Nullable String raw, Instant fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException _) {
            return fallback;
        }
    }
}
