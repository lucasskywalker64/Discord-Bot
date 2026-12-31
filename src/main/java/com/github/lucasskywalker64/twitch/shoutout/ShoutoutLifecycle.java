package com.github.lucasskywalker64.twitch.shoutout;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerBinding;
import com.github.lucasskywalker64.twitch.StreamerLifecycleHook;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
public class ShoutoutLifecycle implements StreamerLifecycleHook, ChatLifecycleHook {

    private static final Logger log = LoggerFactory.getLogger(ShoutoutLifecycle.class);

    static final String CHAT = "channel.chat.message";
    static final String RAID = "channel.raid";
    static final String ONLINE = "stream.online";
    static final String OFFLINE = "stream.offline";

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
        var ids = db.queryForList("""
                SELECT twitch_user_id FROM streamer_link WHERE state = 'ACTIVE'
                UNION
                SELECT broadcaster_user_id FROM twitch_eventsub_subscription
                    WHERE desired AND subscription_type IN ('channel.chat.message', 'channel.raid')
                ORDER BY 1
                """, String.class);
        for (String id : ids) {
            tx.executeWithoutResult(_ -> sync(id));
        }
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.shoutout-session-sync-interval-ms:5000}")
    public void initializeSessions() {
        var settings = installation.twitchEventSubSettings();
        if (!settings.isReady()) {
            return;
        }
        var missing = db.query("""
                SELECT l.binding_id, l.twitch_user_id, l.updated_at
                FROM streamer_link l
                WHERE l.state = 'ACTIVE' AND NOT EXISTS (
                    SELECT 1 FROM twitch_shoutout_session s WHERE s.binding_id = l.binding_id)
                """, (rs, _) -> new MissingSession(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3)));
        for (var candidate : missing) {
            try {
                var stream = helix.lookupStreamByUserId(candidate.broadcasterId())
                        .filter(item -> item.userId().equals(candidate.broadcasterId()) && "live".equals(item.type()));
                db.update("""
                        INSERT INTO twitch_shoutout_session (binding_id, stream_id, boundary_at)
                        SELECT binding_id, ?, ? FROM streamer_link
                        WHERE binding_id = ? AND state = 'ACTIVE'
                        ON CONFLICT DO NOTHING
                        """, stream.map(TwitchHelixClient.HelixStream::id).orElse(null),
                        stream.map(TwitchHelixClient.HelixStream::startedAt).map(Timestamp::from)
                                .orElse(candidate.activatedAt()), candidate.bindingId());
            } catch (RestClientException failure) {
                log.warn("Twitch stream lookup failed while initializing shoutouts bindingId={}",
                        candidate.bindingId());
            }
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

    private record MissingSession(UUID bindingId, String broadcasterId, Timestamp activatedAt) {}

    private record Grant(String status, String clientId, String scopes) {}
}
