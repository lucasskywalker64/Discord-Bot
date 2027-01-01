package com.github.lucasskywalker64.twitch.shoutout;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotificationHandler;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.github.lucasskywalker64.twitch.shoutout.ShoutoutLifecycle.CHAT;
import static com.github.lucasskywalker64.twitch.shoutout.ShoutoutLifecycle.OFFLINE;
import static com.github.lucasskywalker64.twitch.shoutout.ShoutoutLifecycle.ONLINE;
import static com.github.lucasskywalker64.twitch.shoutout.ShoutoutLifecycle.RAID;

@Component
// The announcement handler can lock the Twitch identity in the same webhook transaction.
@Order(Ordered.LOWEST_PRECEDENCE - 1)
class ShoutoutEventHandler implements EventSubNotificationHandler {

    private static final Duration CHAT_TTL = Duration.ofMinutes(2);
    private static final Duration RAID_TTL = Duration.ofMinutes(15);
    private static final Set<String> TYPES = Set.of(CHAT, RAID, ONLINE, OFFLINE);

    private final InstallationConfigurationService installation;
    private final EventSubSubscriptionRepository subscriptions;
    private final ChatAssignments chat;
    private final JdbcTemplate db;
    private final Clock clock;

    ShoutoutEventHandler(InstallationConfigurationService installation, EventSubSubscriptionRepository subscriptions,
                         ChatAssignments chat, JdbcTemplate db, Clock clock) {
        this.installation = installation;
        this.subscriptions = subscriptions;
        this.chat = chat;
        this.db = db;
        this.clock = clock;
    }

    @Override
    public boolean supports(String type) {
        return TYPES.contains(type);
    }

    @Override
    public void handle(EventSubNotification notification) {
        String type = notification.subscriptionType();
        var event = notification.event();
        String broadcasterId = text(event, RAID.equals(type) ? "to_broadcaster_user_id" : "broadcaster_user_id");
        if (broadcasterId == null) {
            return;
        }
        var expectedCondition = switch (type) {
            case CHAT -> ShoutoutLifecycle.chatCondition(broadcasterId);
            case RAID -> ShoutoutLifecycle.raidCondition(broadcasterId);
            default -> Map.of("broadcaster_user_id", broadcasterId);
        };
        var settings = installation.twitchEventSubSettings();
        if (!expectedCondition.equals(notification.condition()) || !settings.isReady()
                || !subscriptions.acceptsNotification(notification, settings.clientId(), settings.webhookUrl())) {
            return;
        }
        // A concurrent installation pause cancels the work after this ingress transaction commits.
        if (db.query("""
                SELECT id FROM installation_configuration
                WHERE id = 1 AND twitch_enabled AND twitch_oauth_revision = ? FOR SHARE
                """, (rs, _) -> rs.getInt(1), settings.revision()).isEmpty()) {
            return;
        }
        var active = db.query("""
                SELECT l.binding_id, l.account_id, l.updated_at, g.status, g.twitch_client_id, g.scopes
                FROM streamer_link l JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.twitch_user_id = ? AND l.state = 'ACTIVE'
                FOR UPDATE OF l FOR SHARE OF g
                """, (rs, _) -> new Active(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getTimestamp(3).toInstant(), "ACTIVE".equals(rs.getString(4)), rs.getString(5),
                TwitchCapability.parseScopes(rs.getString(6))), broadcasterId).stream().findFirst().orElse(null);
        Instant receivedAt = notification.messageTimestamp();
        if (active == null || receivedAt.isBefore(active.activatedAt())) {
            return;
        }

        boolean grantReady = active.grantActive() && Objects.equals(active.clientId(), settings.clientId());
        switch (type) {
            case ONLINE -> {
                String stream = text(event, "id");
                if (stream != null && "live".equals(text(event, "type"))) {
                    updateSession(active.bindingId(), stream, startedAt(event, receivedAt), settings.revision());
                }
            }
            case OFFLINE -> updateSession(active.bindingId(), null, receivedAt, settings.revision());
            case CHAT -> {
                if (grantReady && TwitchCapability.CHAT_READ.isSatisfiedBy(active.scopes())) {
                    handleChat(active, event, broadcasterId, receivedAt, settings.revision());
                }
            }
            case RAID -> {
                if (grantReady && TwitchCapability.RAID_SHOUTOUTS.isSatisfiedBy(active.scopes())) {
                    handleRaid(active.bindingId(), broadcasterId, notification, settings.revision());
                }
            }
            default -> throw new IllegalArgumentException("Unsupported shoutout event");
        }
    }

    private void updateSession(UUID bindingId, @Nullable String stream, Instant boundary, long revision) {
        int changed = db.update("""
                INSERT INTO twitch_shoutout_session (binding_id, stream_id, boundary_at, twitch_revision)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (binding_id) DO UPDATE SET stream_id = excluded.stream_id,
                    boundary_at = excluded.boundary_at, twitch_revision = excluded.twitch_revision, helix_offline = FALSE
                WHERE (twitch_shoutout_session.boundary_at < excluded.boundary_at
                    OR (twitch_shoutout_session.boundary_at = excluded.boundary_at
                        AND ((excluded.stream_id IS NULL AND twitch_shoutout_session.stream_id IS NOT NULL)
                            OR (excluded.stream_id IS NOT NULL AND twitch_shoutout_session.helix_offline))))
                  AND (excluded.stream_id IS NULL OR twitch_shoutout_session.stream_id IS DISTINCT FROM excluded.stream_id)
                """, bindingId, stream, Timestamp.from(boundary), revision);
        if (changed == 1) {
            db.update("DELETE FROM twitch_chat_shoutout WHERE binding_id = ? AND stream_id IS DISTINCT FROM ?",
                    bindingId, stream);
            if (stream == null) {
                db.update("DELETE FROM twitch_raid_shoutout WHERE binding_id = ?", bindingId);
            } else {
                db.update("DELETE FROM twitch_raid_shoutout WHERE binding_id = ? AND received_at < ?",
                        bindingId, Timestamp.from(boundary));
            }
        }
    }

    private void handleChat(Active active, JsonNode event, String broadcasterId, Instant receivedAt, long revision) {
        String source = text(event, "source_broadcaster_user_id");
        String login = ShoutoutSettings.normalize(text(event, "chatter_user_login"));
        var expiresAt = receivedAt.plus(CHAT_TTL);
        if ((source != null && !source.equals(broadcasterId)) || login == null || !expiresAt.isAfter(clock.instant())) {
            return;
        }
        var assignment = chat.overview(active.accountId());
        if (assignment == null || !assignment.streamerBindingId().equals(active.bindingId())
                || assignment.disabledByAdministrator() || assignment.reauthorizationRequired()
                || assignment.userId().equals(text(event, "chatter_user_id"))) {
            return;
        }
        db.update("""
                INSERT INTO twitch_chat_shoutout
                    (binding_id, stream_id, chatter_login, assignment_id, shared_pause_generation, due_at, expires_at)
                SELECT s.binding_id, s.stream_id, c.chatter_login, a.assignment_id, sc.shoutout_pause_generation, ?, ?
                FROM twitch_shoutout_session s
                JOIN chat_assignment a ON a.streamer_binding_id = s.binding_id AND a.assignment_id = ?
                JOIN twitch_grant g ON g.id = a.grant_id AND g.status = 'ACTIVE' AND g.twitch_client_id = ?
                LEFT JOIN shared_chat_account sc ON a.mode = 'SHARED' AND sc.grant_id = a.grant_id
                CROSS JOIN twitch_auto_shoutout c
                WHERE s.binding_id = ? AND s.stream_id IS NOT NULL AND s.boundary_at <= ? AND s.twitch_revision = ?
                  AND c.account_id = ? AND c.chatter_login = ? AND (a.mode <> 'SHARED' OR sc.enabled)
                  AND regexp_split_to_array(g.scopes, '\\s+') @> ARRAY['user:write:chat']
                FOR SHARE OF g
                ON CONFLICT DO NOTHING
                """, Timestamp.from(clock.instant()), Timestamp.from(expiresAt), assignment.assignmentId(),
                active.clientId(), active.bindingId(), Timestamp.from(receivedAt), revision, active.accountId(), login);
    }

    private void handleRaid(UUID bindingId, String broadcasterId, EventSubNotification notification, long revision) {
        String raider = text(notification.event(), "from_broadcaster_user_id");
        Instant receivedAt = notification.messageTimestamp();
        Instant expires = receivedAt.plus(RAID_TTL);
        if (raider == null || !raider.matches("[0-9]{1,20}") || raider.equals(broadcasterId)
                || !expires.isAfter(clock.instant())) {
            return;
        }
        db.update("""
                INSERT INTO twitch_raid_shoutout (message_id, binding_id, raider_id, received_at, due_at, expires_at)
                SELECT ?, ?, ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM twitch_shoutout_session
                    WHERE binding_id = ? AND (stream_id IS NULL OR boundary_at > ? OR twitch_revision <> ?))
                ON CONFLICT DO NOTHING
                """, notification.messageId(), bindingId, raider, Timestamp.from(receivedAt),
                Timestamp.from(clock.instant()), Timestamp.from(expires), bindingId, Timestamp.from(receivedAt), revision);
    }

    private static Instant startedAt(JsonNode event, Instant fallback) {
        String value = text(event, "started_at");
        try {
            return value == null ? fallback : Instant.parse(value);
        } catch (DateTimeParseException _) {
            return fallback;
        }
    }

    private static @Nullable String text(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isString()) {
            return null;
        }
        String text = value.asString().strip();
        return text.isEmpty() ? null : text;
    }

    private record Active(UUID bindingId, UUID accountId, Instant activatedAt, boolean grantActive,
                          String clientId, Set<String> scopes) {}
}
