package com.github.lucasskywalker64.twitch.shoutout;

import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchChatSender;
import com.github.lucasskywalker64.twitch.TwitchChatSender.SendResult;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.ShoutoutResult;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Component
public class ShoutoutWorker {

    private static final Logger log = LoggerFactory.getLogger(ShoutoutWorker.class);
    private static final Duration BROADCASTER_COOLDOWN = Duration.ofMinutes(2);
    private static final Duration TARGET_COOLDOWN = Duration.ofHours(1);
    private static final String ALL_TARGETS = "";
    private static final int BATCH_SIZE = 20;

    private final TwitchChatSender chat;
    private final TwitchGrants grants;
    private final TwitchHelixClient helix;
    private final JdbcTemplate db;
    private final Clock clock;

    public ShoutoutWorker(TwitchChatSender chat, TwitchGrants grants, TwitchHelixClient helix,
                          JdbcTemplate db, Clock clock) {
        this.chat = chat;
        this.grants = grants;
        this.helix = helix;
        this.db = db;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.shoutout-delivery-interval-ms:1000}")
    public void processDue() {
        var now = Timestamp.from(clock.instant());
        db.update("UPDATE twitch_chat_shoutout SET due_at = NULL WHERE due_at IS NOT NULL AND expires_at <= ?", now);
        db.update("DELETE FROM twitch_raid_shoutout WHERE expires_at <= ?", now);

        for (var entry : db.query("""
                SELECT q.binding_id, q.stream_id, q.chatter_login, q.assignment_id, q.attempts, l.account_id
                FROM twitch_chat_shoutout q JOIN streamer_link l ON l.binding_id = q.binding_id
                JOIN twitch_shoutout_session s ON s.binding_id = q.binding_id AND s.stream_id = q.stream_id
                JOIN installation_configuration i ON i.twitch_enabled AND i.twitch_oauth_revision = s.twitch_revision
                WHERE l.state = 'ACTIVE' AND q.due_at <= ? AND q.expires_at > ?
                ORDER BY q.due_at LIMIT ?
                """, (rs, _) -> new ChatEntry(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getObject(4, UUID.class), rs.getInt(5), rs.getObject(6, UUID.class)), now, now, BATCH_SIZE)) {
            try {
                deliverChat(entry);
            } catch (RuntimeException failure) {
                log.warn("Chat shoutout delivery failed bindingId={}", entry.bindingId(), failure);
            }
        }

        for (var entry : db.query("""
                SELECT q.message_id, q.binding_id, q.raider_id, q.attempts, l.twitch_user_id, l.grant_id
                FROM twitch_raid_shoutout q JOIN streamer_link l ON l.binding_id = q.binding_id
                JOIN twitch_shoutout_session s ON s.binding_id = q.binding_id
                JOIN installation_configuration i ON i.twitch_enabled AND i.twitch_oauth_revision = s.twitch_revision
                WHERE l.state = 'ACTIVE' AND q.due_at <= ? AND q.expires_at > ?
                  AND s.stream_id IS NOT NULL AND s.boundary_at <= q.received_at
                ORDER BY q.due_at LIMIT ?
                """, (rs, _) -> new RaidEntry(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                rs.getInt(4), rs.getString(5), rs.getObject(6, UUID.class)), now, now, BATCH_SIZE)) {
            try {
                deliverRaid(entry);
            } catch (RuntimeException failure) {
                log.warn("Raid shoutout delivery failed bindingId={}", entry.bindingId(), failure);
            }
        }
        db.update("DELETE FROM twitch_raid_shoutout_cooldown WHERE eligible_at <= ?", now);
    }

    private void deliverChat(ChatEntry entry) {
        // Retire this attempt durably before calling Twitch. A crash cannot redeliver an ambiguous attempt.
        var now = Timestamp.from(clock.instant());
        int claimed = db.update("""
                UPDATE twitch_chat_shoutout SET due_at = NULL, attempts = attempts + 1
                WHERE binding_id = ? AND stream_id = ? AND chatter_login = ?
                  AND attempts = ? AND due_at <= ? AND expires_at > ?
                """, entry.bindingId(), entry.streamId(), entry.login(), entry.attempts(), now, now);
        if (claimed == 0) {
            return;
        }
        SendResult result = chat.sendForBinding(entry.accountId(), entry.bindingId(), entry.assignmentId(),
                "!so " + entry.login(), () -> chatAllowed(entry));
        Duration delay = switch (result) {
            case SendResult.RateLimited(var wait) -> wait;
            case SendResult.TemporarilyUnavailable _ -> backoff(entry.attempts());
            default -> null;
        };
        if (delay != null && chatAllowed(entry)) {
            var next = Timestamp.from(clock.instant().plus(delay));
            db.update("""
                    UPDATE twitch_chat_shoutout SET due_at = ?
                    WHERE binding_id = ? AND stream_id = ? AND chatter_login = ? AND expires_at > ?
                    """, next, entry.bindingId(), entry.streamId(), entry.login(), next);
        }
    }

    private boolean chatAllowed(ChatEntry entry) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM twitch_chat_shoutout q
                    JOIN twitch_shoutout_session s ON s.binding_id = q.binding_id AND s.stream_id = q.stream_id
                    JOIN streamer_link l ON l.binding_id = s.binding_id AND l.state = 'ACTIVE'
                    JOIN twitch_grant g ON g.id = l.grant_id AND g.status = 'ACTIVE'
                    JOIN chat_assignment a ON a.assignment_id = q.assignment_id
                    LEFT JOIN shared_chat_account sc ON a.mode = 'SHARED' AND sc.grant_id = a.grant_id
                    JOIN installation_configuration i ON i.twitch_enabled AND i.twitch_client_id = g.twitch_client_id
                    WHERE q.binding_id = ? AND q.stream_id = ? AND q.chatter_login = ? AND q.expires_at > ?
                      AND s.twitch_revision = i.twitch_oauth_revision
                      AND (a.mode <> 'SHARED' OR (sc.enabled AND sc.shoutout_pause_generation = q.shared_pause_generation))
                      AND regexp_split_to_array(g.scopes, '\\s+') @> ARRAY['user:read:chat', 'user:bot']
                )
                """, Boolean.class, entry.bindingId(), entry.streamId(), entry.login(), Timestamp.from(clock.instant())));
    }

    private void deliverRaid(RaidEntry entry) {
        var now = clock.instant();
        int claimed = db.update("""
                UPDATE twitch_raid_shoutout SET due_at = NULL, attempts = attempts + 1
                WHERE message_id = ? AND attempts = ? AND due_at <= ? AND expires_at > ?
                """, entry.messageId(), entry.attempts(), Timestamp.from(now), Timestamp.from(now));
        if (claimed == 0) {
            return;
        }
        Instant eligible = eligibleAt(entry, now);
        if (eligible.isAfter(now)) {
            retryRaid(entry, eligible);
            return;
        }
        var token = grants.accessToken(entry.grantId());
        if (token instanceof TokenResult.TemporarilyUnavailable) {
            retryRaid(entry, clock.instant().plus(backoff(entry.attempts())));
            return;
        }
        if (!raidAllowed(entry)) {
            finishRaid(entry);
            return;
        }

        now = clock.instant();
        Instant reservedUntil = now.plus(BROADCASTER_COOLDOWN);
        if (!reserveBroadcaster(entry, now, reservedUntil)) {
            retryRaid(entry, eligibleAt(entry, now));
            return;
        }
        Instant targetReservedUntil = now.plus(TARGET_COOLDOWN);
        extendCooldown(entry.broadcasterId(), entry.raiderId(), targetReservedUntil);
        ShoutoutResult result = sendRaid(entry, token);
        now = clock.instant();
        switch (result) {
            case ShoutoutResult.Delivered _, ShoutoutResult.DeliveryUnconfirmed _ -> {
                extendCooldown(entry.broadcasterId(), ALL_TARGETS, now.plus(BROADCASTER_COOLDOWN));
                extendCooldown(entry.broadcasterId(), entry.raiderId(), now.plus(TARGET_COOLDOWN));
                finishRaid(entry);
            }
            case ShoutoutResult.RateLimited(var wait, var resetAt) -> {
                releaseReservation(entry.broadcasterId(), entry.raiderId(), targetReservedUntil);
                Instant retry = wait == null ? now : now.plus(wait);
                if (resetAt != null && resetAt.isAfter(retry)) {
                    retry = resetAt;
                }
                if (!retry.isAfter(now)) {
                    retry = now.plus(BROADCASTER_COOLDOWN);
                }
                if (db.update("""
                        UPDATE twitch_raid_shoutout_cooldown SET eligible_at = ?
                        WHERE broadcaster_id = ? AND target_id = ? AND eligible_at = ?
                        """, Timestamp.from(retry), entry.broadcasterId(), ALL_TARGETS, Timestamp.from(reservedUntil)) == 0) {
                    extendCooldown(entry.broadcasterId(), ALL_TARGETS, retry);
                }
                retryRaid(entry, eligibleAt(entry, retry));
            }
            case ShoutoutResult.TransientFailure _ -> {
                releaseReservation(entry.broadcasterId(), ALL_TARGETS, reservedUntil);
                releaseReservation(entry.broadcasterId(), entry.raiderId(), targetReservedUntil);
                retryRaid(entry, now.plus(backoff(entry.attempts())));
            }
            default -> {
                releaseReservation(entry.broadcasterId(), ALL_TARGETS, reservedUntil);
                releaseReservation(entry.broadcasterId(), entry.raiderId(), targetReservedUntil);
                finishRaid(entry);
            }
        }
    }

    private ShoutoutResult sendRaid(RaidEntry entry, TokenResult token) {
        if (!raidAllowed(entry)) {
            return new ShoutoutResult.OfflineOrBadRequest();
        }
        var first = helix.sendShoutout(token, entry.broadcasterId(), entry.raiderId(), clock);
        if (first instanceof ShoutoutResult.Unauthorized && token instanceof TokenResult.Available available) {
            var refreshed = grants.forceRefresh(entry.grantId(), available.accessToken());
            if (!raidAllowed(entry)) {
                return new ShoutoutResult.OfflineOrBadRequest();
            }
            var retry = helix.sendShoutout(refreshed, entry.broadcasterId(), entry.raiderId(), clock);
            if (retry instanceof ShoutoutResult.Unauthorized && refreshed instanceof TokenResult.Available latest) {
                return switch (grants.verifyRejectedToken(entry.grantId(), latest.accessToken())) {
                    case TokenResult.TemporarilyUnavailable _ -> new ShoutoutResult.TransientFailure();
                    case TokenResult.Available(_, _, var scopes) ->
                            TwitchCapability.RAID_SHOUTOUTS.isSatisfiedBy(scopes)
                                    ? new ShoutoutResult.TransientFailure()
                                    : new ShoutoutResult.ReauthorizationRequired();
                    default -> new ShoutoutResult.ReauthorizationRequired();
                };
            }
            return retry;
        }
        return first;
    }

    private boolean raidAllowed(RaidEntry entry) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM twitch_raid_shoutout q
                    JOIN streamer_link l ON l.binding_id = q.binding_id AND l.state = 'ACTIVE'
                    JOIN twitch_grant g ON g.id = l.grant_id AND g.status = 'ACTIVE'
                    JOIN twitch_shoutout_session s ON s.binding_id = q.binding_id
                    JOIN installation_configuration i ON i.twitch_enabled AND i.twitch_client_id = g.twitch_client_id
                    WHERE q.message_id = ? AND q.expires_at > ? AND s.twitch_revision = i.twitch_oauth_revision
                      AND s.stream_id IS NOT NULL AND s.boundary_at <= q.received_at
                      AND regexp_split_to_array(g.scopes, '\\s+') @> ARRAY['moderator:manage:shoutouts']
                )
                """, Boolean.class, entry.messageId(), Timestamp.from(clock.instant())));
    }

    private Instant eligibleAt(RaidEntry entry, Instant now) {
        @Nullable Timestamp eligible = db.queryForObject("""
                SELECT MAX(eligible_at) FROM twitch_raid_shoutout_cooldown
                WHERE broadcaster_id = ? AND target_id IN (?, ?)
                """, Timestamp.class, entry.broadcasterId(), ALL_TARGETS, entry.raiderId());
        return eligible != null && eligible.toInstant().isAfter(now) ? eligible.toInstant() : now;
    }

    private boolean reserveBroadcaster(RaidEntry entry, Instant now, Instant until) {
        return db.update("""
                INSERT INTO twitch_raid_shoutout_cooldown (broadcaster_id, target_id, eligible_at)
                SELECT ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM twitch_raid_shoutout_cooldown
                    WHERE broadcaster_id = ? AND target_id = ? AND eligible_at > ?)
                ON CONFLICT (broadcaster_id, target_id) DO UPDATE SET eligible_at = excluded.eligible_at
                WHERE twitch_raid_shoutout_cooldown.eligible_at <= ?
                """, entry.broadcasterId(), ALL_TARGETS, Timestamp.from(until),
                entry.broadcasterId(), entry.raiderId(), Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    private void releaseReservation(String broadcasterId, String targetId, Instant until) {
        db.update("""
                DELETE FROM twitch_raid_shoutout_cooldown WHERE broadcaster_id = ? AND target_id = ? AND eligible_at = ?
                """, broadcasterId, targetId, Timestamp.from(until));
    }

    private void extendCooldown(String broadcasterId, String targetId, Instant eligible) {
        db.update("""
                INSERT INTO twitch_raid_shoutout_cooldown (broadcaster_id, target_id, eligible_at)
                VALUES (?, ?, ?)
                ON CONFLICT (broadcaster_id, target_id) DO UPDATE
                SET eligible_at = GREATEST(twitch_raid_shoutout_cooldown.eligible_at, excluded.eligible_at)
                """, broadcasterId, targetId, Timestamp.from(eligible));
    }

    private void retryRaid(RaidEntry entry, Instant nextAttempt) {
        var next = Timestamp.from(nextAttempt);
        db.update("UPDATE twitch_raid_shoutout SET due_at = ? WHERE message_id = ? AND expires_at > ?",
                next, entry.messageId(), next);
    }

    private void finishRaid(RaidEntry entry) {
        db.update("DELETE FROM twitch_raid_shoutout WHERE message_id = ?", entry.messageId());
    }

    private static Duration backoff(int attempts) {
        return Duration.ofSeconds(2L << Math.min(attempts, 4));
    }

    private record ChatEntry(UUID bindingId, String streamId, String login, UUID assignmentId, int attempts,
                             UUID accountId) {}
    private record RaidEntry(String messageId, UUID bindingId, String raiderId, int attempts, String broadcasterId,
                             UUID grantId) {}
}
