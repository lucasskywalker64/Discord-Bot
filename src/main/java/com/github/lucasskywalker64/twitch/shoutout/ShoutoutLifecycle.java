package com.github.lucasskywalker64.twitch.shoutout;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerBinding;
import com.github.lucasskywalker64.twitch.StreamerLifecycleHook;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
@DependsOnDatabaseInitialization
public class ShoutoutLifecycle implements StreamerLifecycleHook, ChatLifecycleHook {

    private static final Logger log = LoggerFactory.getLogger(ShoutoutLifecycle.class);

    static final String CHAT = "channel.chat.message";
    static final String RAID = "channel.raid";
    static final String ONLINE = "stream.online";
    static final String OFFLINE = "stream.offline";
    private static final int PAGE_SIZE = 100;

    private final InstallationConfigurationService installation;
    private final EventSubSubscriptionRepository subscriptions;
    private final TwitchHelixClient helix;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ShoutoutLifecycle(InstallationConfigurationService installation, EventSubSubscriptionRepository subscriptions,
                            TwitchHelixClient helix, JdbcTemplate db, PlatformTransactionManager transactions, Clock clock) {
        this.installation = installation;
        this.subscriptions = subscriptions;
        this.helix = helix;
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    @PostConstruct
    void invalidatePersistedSessions() {
        // A live stream may have ended while this process was offline.
        db.update("UPDATE twitch_shoutout_session SET twitch_revision = -1");
    }

    @Override
    public void deactivate(StreamerBinding binding) {
        tx.executeWithoutResult(_ -> {
            // Match stream callbacks and reauthorization: lock the binding before its Twitch identity.
            db.query("SELECT binding_id FROM streamer_link WHERE binding_id = ? FOR UPDATE",
                    (rs, _) -> rs.getObject(1, UUID.class), binding.bindingId());
            sync(binding.twitchUserId());
            db.update("DELETE FROM twitch_shoutout_session WHERE binding_id = ?", binding.bindingId());
            db.update("DELETE FROM twitch_raid_shoutout WHERE binding_id = ?", binding.bindingId());
        });
    }

    @Override
    public void onCleared(ChatBinding previous) {
        db.update("UPDATE twitch_chat_shoutout SET due_at = NULL, expires_at = ? WHERE assignment_id = ?",
                Timestamp.from(clock.instant()), previous.assignmentId());
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.shoutout-sub-sync-interval-ms:5000}")
    public void reconcileSubscriptions() {
        String cursor = "";
        while (true) {
            var ids = db.queryForList("""
                    SELECT twitch_user_id FROM streamer_link WHERE state = 'ACTIVE' AND twitch_user_id > ?
                    UNION
                    SELECT broadcaster_user_id FROM twitch_eventsub_subscription
                        WHERE desired AND subscription_type IN ('channel.chat.message', 'channel.raid')
                          AND broadcaster_user_id > ?
                    ORDER BY 1 LIMIT ?
                    """, String.class, cursor, cursor, PAGE_SIZE);
            for (String id : ids) {
                tx.executeWithoutResult(_ -> sync(id));
            }
            if (ids.size() < PAGE_SIZE) {
                return;
            }
            cursor = ids.getLast();
        }
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.shoutout-session-sync-interval-ms:5000}")
    public void initializeSessions() {
        var settings = installation.twitchEventSubSettings();
        if (!settings.isReady()) {
            return;
        }
        String cursor = "";
        while (true) {
            // Wait for stream callbacks before recording an offline observation from Helix.
            var missing = db.query("""
                    SELECT l.binding_id, l.twitch_user_id
                    FROM streamer_link l LEFT JOIN twitch_shoutout_session s ON s.binding_id = l.binding_id
                    WHERE l.state = 'ACTIVE' AND l.twitch_user_id > ?
                      AND s.twitch_revision IS DISTINCT FROM ?
                      AND 2 = (SELECT COUNT(*) FROM twitch_eventsub_subscription e
                         WHERE e.broadcaster_user_id = l.twitch_user_id
                           AND e.subscription_type IN ('stream.online', 'stream.offline')
                           AND e.desired AND e.state = 'ENABLED' AND e.twitch_client_id = ? AND e.callback_url = ?)
                    ORDER BY l.twitch_user_id LIMIT ?
                    """, (rs, _) -> new MissingSession(rs.getObject(1, UUID.class), rs.getString(2)),
                    cursor, settings.revision(), settings.clientId(), settings.webhookUrl(), PAGE_SIZE);
            missing.forEach(candidate -> initializeSession(candidate, settings.revision()));
            if (missing.size() < PAGE_SIZE) {
                return;
            }
            cursor = missing.getLast().broadcasterId();
        }
    }

    private void initializeSession(MissingSession candidate, long revision) {
        try {
            var observedAt = clock.instant();
            var stream = helix.lookupStreamByUserId(candidate.broadcasterId())
                    .filter(item -> item.userId().equals(candidate.broadcasterId()) && "live".equals(item.type()));
            String streamId = stream.map(TwitchHelixClient.HelixStream::id).orElse(null);
            // An empty Helix response cannot supply a reliable timestamp for going offline.
            var boundary = stream.map(item -> item.startedAt() == null ? observedAt : item.startedAt())
                    .orElse(Instant.EPOCH);
            db.update("""
                    WITH observed AS (
                        INSERT INTO twitch_shoutout_session
                            (binding_id, stream_id, boundary_at, twitch_revision, helix_offline)
                        SELECT l.binding_id, ?, ?, i.twitch_oauth_revision, ?
                        FROM streamer_link l CROSS JOIN installation_configuration i
                        WHERE l.binding_id = ? AND l.state = 'ACTIVE'
                          AND i.twitch_enabled AND i.twitch_oauth_revision = ?
                        ON CONFLICT (binding_id) DO UPDATE SET stream_id = excluded.stream_id,
                            boundary_at = CASE WHEN excluded.helix_offline THEN twitch_shoutout_session.boundary_at
                                ELSE excluded.boundary_at END,
                            twitch_revision = excluded.twitch_revision,
                            helix_offline = excluded.helix_offline
                                AND (twitch_shoutout_session.helix_offline OR twitch_shoutout_session.stream_id IS NOT NULL)
                        WHERE twitch_shoutout_session.twitch_revision < excluded.twitch_revision
                          AND (excluded.helix_offline OR excluded.boundary_at >= twitch_shoutout_session.boundary_at)
                        RETURNING binding_id, stream_id, boundary_at
                    ), obsolete_chat AS (
                        DELETE FROM twitch_chat_shoutout q USING observed s
                        WHERE q.binding_id = s.binding_id AND s.stream_id IS NOT NULL AND q.stream_id <> s.stream_id
                    )
                    DELETE FROM twitch_raid_shoutout q USING observed s
                    WHERE q.binding_id = s.binding_id AND (s.stream_id IS NULL OR q.received_at < s.boundary_at)
                    """, streamId, Timestamp.from(boundary), streamId == null, candidate.bindingId(), revision);
        } catch (RestClientException _) {
            log.warn("Twitch stream lookup failed while initializing shoutouts bindingId={}", candidate.bindingId());
        }
    }

    private void sync(String id) {
        var now = clock.instant();
        subscriptions.reconcileStreamSubscriptions(id, now);
        var settings = installation.twitchEventSubSettings();
        var grant = db.query("""
                SELECT g.status, g.twitch_client_id, g.scopes
                FROM streamer_link l JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.twitch_user_id = ? AND l.state = 'ACTIVE'
                """, (rs, _) -> new Grant(rs.getString(1), rs.getString(2), rs.getString(3)), id)
                .stream().findFirst().orElse(null);
        boolean chatReady = grant != null && settings.isReady() && "ACTIVE".equals(grant.status())
                && Objects.equals(grant.clientId(), settings.clientId())
                && TwitchCapability.CHAT_READ.isSatisfiedBy(TwitchCapability.parseScopes(grant.scopes()));
        subscriptions.reconcileDesired(CHAT, id, chatCondition(id), chatReady, now);
        subscriptions.reconcileDesired(RAID, id, raidCondition(id), grant != null, now);
    }

    static Map<String, String> chatCondition(String id) {
        return Map.of("broadcaster_user_id", id, "user_id", id);
    }

    static Map<String, String> raidCondition(String id) {
        return Map.of("to_broadcaster_user_id", id);
    }

    private record MissingSession(UUID bindingId, String broadcasterId) {}

    private record Grant(String status, String clientId, String scopes) {}
}
