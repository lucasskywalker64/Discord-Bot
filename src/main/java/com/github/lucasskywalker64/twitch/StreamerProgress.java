package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.guild.GuildDirectory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class StreamerProgress {
    private static final Logger log = LoggerFactory.getLogger(StreamerProgress.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int MAX_STEPS_PER_PASS = 4;
    private static final int BATCH_LIMIT = 100;
    private static final long MAX_BACKOFF_SECONDS = 300L;
    private static final int MAX_BACKOFF_SHIFT = 8;

    private final TwitchGrants grants;
    private final GuildDirectory guildDirectory;
    private final List<StreamerLifecycleHook> hooks;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, ReentrantLock> accountLocks = new ConcurrentHashMap<>();

    public StreamerProgress(TwitchGrants grants, GuildDirectory guildDirectory, List<StreamerLifecycleHook> hooks,
                            ApplicationEventPublisher events, JdbcTemplate db,
                            PlatformTransactionManager transactionManager, Clock clock) {
        this.grants = grants;
        this.guildDirectory = guildDirectory;
        this.hooks = List.copyOf(hooks);
        this.events = events;
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.progress-interval-ms:1000}")
    public void resume() {
        var now = Timestamp.from(clock.instant());
        List<UUID> accountIds = readTx.execute(_ -> db.query("""
                SELECT account_id
                FROM streamer_link
                WHERE (deadline IS NOT NULL AND deadline <= ?)
                   OR (state IN ('DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')
                       AND (retry_at IS NULL OR retry_at <= ?))
                GROUP BY account_id
                ORDER BY MIN(deadline) ASC NULLS LAST
                LIMIT ?
                """, (rs, _) -> rs.getObject(1, UUID.class), now, now, BATCH_LIMIT));
        if (accountIds == null || accountIds.isEmpty()) {
            return;
        }
        for (UUID accountId : accountIds) {
            tryAdvance(accountId);
        }
    }

    public void tryAdvance(UUID accountId) {
        var lock = accountLocks.computeIfAbsent(accountId, _ -> new ReentrantLock());
        lock.lock();
        try {
            advanceLocked(accountId);
        } finally {
            lock.unlock();
        }
    }

    void safeAdvance(UUID accountId) {
        try {
            tryAdvance(accountId);
        } catch (RuntimeException failure) {
            log.warn("streamer_immediate_progress_deferred accountId={}", accountId, failure);
        }
    }

    StreamerLinks.ActionOutcome abandonPending(TwitchActor actor, UUID expectedBindingId) {
        var lock = accountLocks.computeIfAbsent(actor.accountId(), _ -> new ReentrantLock());
        lock.lock();
        try {
            var result = Objects.requireNonNull(writeTx.execute(_ -> {
                if (!lockActiveSession(actor)) {
                    return AbandonResult.STALE_SESSION;
                }
                var pending = db.query("""
                        SELECT binding_id, twitch_user_id, grant_id, state, operation
                        FROM streamer_link
                        WHERE account_id = ? AND state IN ('PENDING_ACTIVATION', 'ACTIVATING')
                        FOR UPDATE
                        """, (rs, _) -> new PendingRow(
                        rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        LinkState.valueOf(rs.getString(4)), rs.getString(5)),
                        actor.accountId()).stream().findFirst().orElse(null);
                if (pending == null) {
                    return AbandonResult.NOT_FOUND;
                }
                if (!pending.bindingId().equals(expectedBindingId)) {
                    return AbandonResult.CONFLICT;
                }
                if (pending.state() == LinkState.ACTIVATING) {
                    var now = Timestamp.from(clock.instant());
                    db.update("""
                            UPDATE streamer_link
                            SET state = 'DEACTIVATING', deadline = NULL, retry_at = NULL,
                                failures = 0, problem = NULL, updated_at = ?
                            WHERE binding_id = ? AND state = 'ACTIVATING'
                            """, now, pending.bindingId());
                    TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                            actor.accountId(), actor.discordId(), pending.twitchUserId(), null,
                            pending.bindingId(), pending.operation(), "ABANDONED"));
                    return AbandonResult.NEEDS_TEARDOWN;
                }
                db.update("DELETE FROM streamer_link WHERE binding_id = ? AND state = 'PENDING_ACTIVATION'",
                        pending.bindingId());
                grants.deleteIfUnused(pending.grantId());
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        actor.accountId(), actor.discordId(), pending.twitchUserId(), null,
                        pending.bindingId(), pending.operation(), "ABANDONED"));
                return AbandonResult.DONE;
            }));
            if (result == AbandonResult.NEEDS_TEARDOWN) {
                try {
                    advanceLocked(actor.accountId());
                } catch (RuntimeException failure) {
                    log.warn("streamer_abandon_teardown_deferred accountId={}", actor.accountId(), failure);
                }
            }
            return switch (result) {
                case DONE, NEEDS_TEARDOWN -> StreamerLinks.ActionOutcome.OK;
                case CONFLICT -> StreamerLinks.ActionOutcome.CONFLICT;
                case NOT_FOUND -> StreamerLinks.ActionOutcome.NOT_FOUND;
                case STALE_SESSION -> StreamerLinks.ActionOutcome.STALE_SESSION;
            };
        } finally {
            lock.unlock();
        }
    }

    Optional<ActiveGuild> findActiveGuild(UUID accountId) {
        return db.query("""
                SELECT guild_id, application_id
                FROM guild_claim
                WHERE account_id = ? AND state = 'ACTIVE'
                """, (rs, _) -> new ActiveGuild(rs.getString(1), rs.getString(2)),
                accountId).stream().findFirst();
    }

    private void advanceLocked(UUID accountId) {
        for (int step = 0; step < MAX_STEPS_PER_PASS; step++) {
            if (!advanceOnce(accountId)) {
                break;
            }
        }
    }

    private boolean advanceOnce(UUID accountId) {
        var now = clock.instant();
        var links = readTx.execute(_ -> loadLinks(accountId));
        if (links == null || links.isEmpty()) {
            return false;
        }
        var pending = links.stream()
                .filter(link -> link.state() == LinkState.PENDING_ACTIVATION || link.state() == LinkState.ACTIVATING)
                .findFirst().orElse(null);
        if (pending != null && pending.deadline() != null && !pending.deadline().isAfter(now)) {
            expirePending(pending);
            return true;
        }

        var deactivating = links.stream()
                .filter(link -> link.state() == LinkState.DEACTIVATING)
                .findFirst().orElse(null);
        if (deactivating != null) {
            if (deactivating.retryAt() != null && deactivating.retryAt().isAfter(now)) {
                return false;
            }
            return deactivate(deactivating);
        }

        boolean hasActive = links.stream().anyMatch(link -> link.state() == LinkState.ACTIVE);
        if (hasActive || pending == null) {
            return false;
        }
        if (pending.retryAt() != null && pending.retryAt().isAfter(now)) {
            return false;
        }
        if (pending.state() == LinkState.PENDING_ACTIVATION) {
            return promoteToActivating(pending);
        }
        return activate(pending);
    }

    private void expirePending(LinkRow pending) {
        writeTx.executeWithoutResult(_ -> {
            var account = lockAccount(pending.accountId());
            if (account.isEmpty()) {
                return;
            }
            if (pending.state() == LinkState.ACTIVATING) {
                var now = Timestamp.from(clock.instant());
                int updated = db.update("""
                        UPDATE streamer_link
                        SET state = 'DEACTIVATING', deadline = NULL, retry_at = NULL,
                            failures = 0, problem = NULL, updated_at = ?
                        WHERE binding_id = ? AND state = 'ACTIVATING'
                        """, now, pending.bindingId());
                if (updated == 1) {
                    TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                            pending.accountId(), account.get().discordId(), pending.twitchUserId(), null,
                            pending.bindingId(), pending.operation(), "EXPIRED"));
                }
                return;
            }
            int deleted = db.update(
                    "DELETE FROM streamer_link WHERE binding_id = ? AND state = 'PENDING_ACTIVATION'",
                    pending.bindingId());
            if (deleted == 1) {
                grants.deleteIfUnused(pending.grantId());
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        pending.accountId(), account.get().discordId(), pending.twitchUserId(), null,
                        pending.bindingId(), pending.operation(), "EXPIRED"));
            }
        });
    }

    private boolean deactivate(LinkRow deactivating) {
        var binding = deactivating.toBinding();
        try {
            for (var hook : hooks) {
                hook.deactivate(binding);
            }
        } catch (RuntimeException failure) {
            log.warn("streamer_teardown_failed bindingId={} twitchUserId={}",
                    deactivating.bindingId(), deactivating.twitchUserId(), failure);
            recordFailure(deactivating, "TEARDOWN_FAILED");
            return false;
        }
        return Boolean.TRUE.equals(writeTx.execute(_ -> {
            var account = lockAccount(deactivating.accountId());
            if (account.isEmpty()) {
                return false;
            }
            int deleted = db.update(
                    "DELETE FROM streamer_link WHERE binding_id = ? AND state = 'DEACTIVATING'",
                    deactivating.bindingId());
            if (deleted != 1) {
                return false;
            }
            grants.deleteIfUnused(deactivating.grantId());
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    deactivating.accountId(), account.get().discordId(), deactivating.twitchUserId(), null,
                    deactivating.bindingId(), "DEACTIVATE", "COMPLETE"));
            db.update("""
                    UPDATE streamer_link
                    SET retry_at = NULL, problem = NULL, updated_at = ?
                    WHERE account_id = ? AND state = 'PENDING_ACTIVATION'
                    """, Timestamp.from(clock.instant()), deactivating.accountId());
            return true;
        }));
    }

    private boolean promoteToActivating(LinkRow pending) {
        var context = readTx.execute(_ -> readPromotionContext(pending.accountId()));
        if (context == null) {
            return false;
        }
        var activeGuild = context.activeGuild();
        var check = verifyActiveGuild(context);
        switch (check) {
            case GuildCheck.Unavailable _ -> {
                recordFailure(pending, "DISCORD_UNAVAILABLE");
                return false;
            }
            case GuildCheck.Denied(var outcome) -> {
                return cancelPending(pending, context, outcome);
            }
            case GuildCheck.Allowed _ -> {
                // Continue to promotion below.
            }
        }
        return Boolean.TRUE.equals(writeTx.execute(_ -> {
            var account = lockAccount(pending.accountId());
            if (account.isEmpty()) {
                return false;
            }
            var currentGuild = findActiveGuild(pending.accountId()).orElse(null);
            if (!account.get().discordId().equals(context.discordId()) || !Objects.equals(activeGuild, currentGuild)) {
                return true;
            }
            Boolean hasBlocking = db.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM streamer_link
                        WHERE account_id = ? AND state IN ('ACTIVE', 'DEACTIVATING')
                    )
                    """, Boolean.class, pending.accountId());
            if (Boolean.TRUE.equals(hasBlocking)) {
                return false;
            }
            var now = Timestamp.from(clock.instant());
            int updated = db.update("""
                    UPDATE streamer_link
                    SET state = 'ACTIVATING', retry_at = NULL, problem = NULL, updated_at = ?
                    WHERE binding_id = ? AND state = 'PENDING_ACTIVATION'
                      AND (deadline IS NULL OR deadline > ?)
                    """, now, pending.bindingId(), now);
            return updated == 1;
        }));
    }

    private boolean cancelPending(LinkRow pending, PromotionContext checkedContext, String outcome) {
        return Boolean.TRUE.equals(writeTx.execute(_ -> {
            var account = lockAccount(pending.accountId());
            if (account.isEmpty()) {
                return false;
            }
            var currentGuild = findActiveGuild(pending.accountId()).orElse(null);
            if (!account.get().discordId().equals(checkedContext.discordId())
                    || !Objects.equals(checkedContext.activeGuild(), currentGuild)) {
                return true;
            }
            int deleted = db.update(
                    "DELETE FROM streamer_link WHERE binding_id = ? AND state = 'PENDING_ACTIVATION'",
                    pending.bindingId());
            if (deleted == 1) {
                grants.deleteIfUnused(pending.grantId());
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        pending.accountId(), account.get().discordId(), pending.twitchUserId(), null,
                        pending.bindingId(), pending.operation(), outcome));
            }
            return false;
        }));
    }

    private boolean cancelActivating(LinkRow activating, PromotionContext checkedContext, String outcome) {
        return Boolean.TRUE.equals(writeTx.execute(_ -> {
            var account = lockAccount(activating.accountId());
            if (account.isEmpty()) {
                return false;
            }
            var currentGuild = findActiveGuild(activating.accountId()).orElse(null);
            if (!account.get().discordId().equals(checkedContext.discordId())
                    || !Objects.equals(checkedContext.activeGuild(), currentGuild)) {
                return true;
            }
            var now = Timestamp.from(clock.instant());
            int updated = db.update("""
                    UPDATE streamer_link
                    SET state = 'DEACTIVATING', deadline = NULL, retry_at = NULL,
                        failures = 0, problem = NULL, updated_at = ?
                    WHERE binding_id = ? AND state = 'ACTIVATING'
                    """, now, activating.bindingId());
            if (updated == 1) {
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        activating.accountId(), account.get().discordId(), activating.twitchUserId(), null,
                        activating.bindingId(), activating.operation(), outcome));
                return true;
            }
            return false;
        }));
    }

    private boolean activate(LinkRow activating) {
        // Recheck active guild authority on every activation attempt (including after restart or retry).
        var context = readTx.execute(_ -> readPromotionContext(activating.accountId()));
        if (context == null) {
            return false;
        }
        var check = verifyActiveGuild(context);
        switch (check) {
            case GuildCheck.Unavailable _ -> {
                recordFailure(activating, "DISCORD_UNAVAILABLE");
                return false;
            }
            case GuildCheck.Denied(var outcome) -> {
                return cancelActivating(activating, context, outcome);
            }
            case GuildCheck.Allowed _ -> {
                // Authority confirmed; continue to lifecycle hooks.
            }
        }
        var binding = activating.toBinding();
        try {
            for (var hook : hooks) {
                hook.activate(binding);
            }
        } catch (RuntimeException failure) {
            log.warn("streamer_activation_failed bindingId={} twitchUserId={}",
                    activating.bindingId(), activating.twitchUserId(), failure);
            recordFailure(activating, "ACTIVATION_FAILED");
            return false;
        }
        return Boolean.TRUE.equals(writeTx.execute(_ -> {
            var account = lockAccount(activating.accountId());
            if (account.isEmpty()) {
                return false;
            }
            var currentGuild = findActiveGuild(activating.accountId()).orElse(null);
            if (!account.get().discordId().equals(context.discordId())
                    || !Objects.equals(context.activeGuild(), currentGuild)) {
                return true;
            }
            var now = Timestamp.from(clock.instant());
            int updated = db.update("""
                    UPDATE streamer_link
                    SET state = 'ACTIVE', deadline = NULL, retry_at = NULL, failures = 0, problem = NULL, updated_at = ?
                    WHERE binding_id = ? AND state = 'ACTIVATING'
                    """, now, activating.bindingId());
            if (updated == 1) {
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        activating.accountId(), account.get().discordId(), activating.twitchUserId(), null,
                        activating.bindingId(), "ACTIVATE", "COMPLETE"));
                events.publishEvent(new StreamerLinks.StreamerActivated(binding));
                return true;
            }
            return false;
        }));
    }

    private GuildCheck verifyActiveGuild(PromotionContext context) {
        var activeGuild = context.activeGuild();
        if (activeGuild == null) {
            return new GuildCheck.Allowed();
        }
        return switch (guildDirectory.inspect(activeGuild.guildId(), activeGuild.applicationId())) {
            case GuildDirectory.LookupResult.Unavailable _ -> new GuildCheck.Unavailable();
            case GuildDirectory.LookupResult.Absent _ -> new GuildCheck.Denied("BOT_ABSENT");
            case GuildDirectory.LookupResult.Present(var guild) -> guild.ownerId().equals(context.discordId())
                    ? new GuildCheck.Allowed()
                    : new GuildCheck.Denied("OWNERSHIP_LOST");
        };
    }

    private void recordFailure(LinkRow link, String reason) {
        long delaySeconds = Math.min(MAX_BACKOFF_SECONDS, 2L << Math.min(link.failures(), MAX_BACKOFF_SHIFT));
        var now = clock.instant();
        writeTx.executeWithoutResult(_ -> db.update("""
                UPDATE streamer_link
                SET problem = ?, retry_at = ?, failures = failures + 1, updated_at = ?
                WHERE binding_id = ? AND state = ?
                """, reason, Timestamp.from(now.plusSeconds(delaySeconds)), Timestamp.from(now),
                link.bindingId(), link.state().name()));
    }

    private List<LinkRow> loadLinks(UUID accountId) {
        return db.query("""
                SELECT l.binding_id, l.account_id, l.twitch_user_id, i.login, l.grant_id,
                       l.state, l.operation, l.deadline, l.retry_at, l.failures
                FROM streamer_link l
                JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
                WHERE l.account_id = ?
                """, (rs, _) -> new LinkRow(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getString(4),
                rs.getObject(5, UUID.class),
                LinkState.valueOf(rs.getString(6)),
                rs.getString(7),
                rs.getTimestamp(8) == null ? null : rs.getTimestamp(8).toInstant(),
                rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant(),
                rs.getInt(10)), accountId);
    }

    private Optional<AccountRow> lockAccount(UUID accountId) {
        return db.query(
                "SELECT id, discord_id FROM dashboard_account WHERE id = ? FOR UPDATE",
                (rs, _) -> new AccountRow(rs.getObject(1, UUID.class), rs.getString(2)),
                accountId).stream().findFirst();
    }

    private boolean lockActiveSession(TwitchActor actor) {
        var version = db.query(
                "SELECT discord_login_version FROM dashboard_account WHERE id = ? FOR UPDATE",
                (rs, _) -> rs.getLong(1), actor.accountId()).stream().findFirst().orElse(null);
        if (version == null || version != actor.loginVersion()) {
            return false;
        }
        Boolean valid = db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM dashboard_session s
                    JOIN dashboard_account a ON a.id = s.account_id
                    WHERE s.id = ? AND s.account_id = ? AND s.login_version = ?
                      AND a.discord_login_version = ? AND s.expires_at > ?
                )
                """, Boolean.class, actor.sessionId(), actor.accountId(), actor.loginVersion(),
                actor.loginVersion(), Timestamp.from(clock.instant()));
        return Boolean.TRUE.equals(valid);
    }

    private @Nullable PromotionContext readPromotionContext(UUID accountId) {
        var discordId = db.query(
                "SELECT discord_id FROM dashboard_account WHERE id = ?",
                (rs, _) -> rs.getString(1), accountId).stream().findFirst().orElse(null);
        if (discordId == null) {
            return null;
        }
        return new PromotionContext(discordId, findActiveGuild(accountId).orElse(null));
    }

    enum LinkState { ACTIVE, DEACTIVATING, PENDING_ACTIVATION, ACTIVATING }

    private enum AbandonResult { DONE, NEEDS_TEARDOWN, CONFLICT, NOT_FOUND, STALE_SESSION }

    private sealed interface GuildCheck {
        record Allowed() implements GuildCheck {}
        record Unavailable() implements GuildCheck {}
        record Denied(String outcome) implements GuildCheck {}
    }

    record ActiveGuild(String guildId, @Nullable String applicationId) {
    }

    private record AccountRow(UUID id, String discordId) {
    }

    private record PendingRow(UUID bindingId, String twitchUserId, UUID grantId, LinkState state, String operation) {
    }

    private record PromotionContext(String discordId, @Nullable ActiveGuild activeGuild) {
    }

    private record LinkRow(UUID bindingId, UUID accountId, String twitchUserId, String twitchLogin, UUID grantId,
                           LinkState state, String operation, @Nullable Instant deadline,
                           @Nullable Instant retryAt, int failures) {
        StreamerBinding toBinding() {
            return new StreamerBinding(bindingId, accountId, twitchUserId, twitchLogin, grantId);
        }
    }
}
