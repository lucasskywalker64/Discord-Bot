package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class TwitchGrants {
    private static final Logger log = LoggerFactory.getLogger(TwitchGrants.class);
    private static final Duration REFRESH_BUFFER = Duration.ofMinutes(15);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final int BATCH_LIMIT = 100;

    private final InstallationConfigurationService installation;
    private final TwitchOAuthClient client;
    private final List<TwitchGrantConsumer> consumers;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;
    private final ConcurrentHashMap<UUID, ReentrantLock> grantLocks = new ConcurrentHashMap<>();

    public TwitchGrants(InstallationConfigurationService installation, TwitchOAuthClient client,
                        List<TwitchGrantConsumer> consumers, JdbcTemplate db,
                        PlatformTransactionManager transactionManager, Clock clock) {
        this.installation = installation;
        this.client = client;
        this.consumers = List.copyOf(consumers);
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public TokenResult accessToken(UUID grantId) {
        return resolveAccessToken(grantId, null);
    }

    public TokenResult forceRefresh(UUID grantId, String rejectedAccessToken) {
        return resolveAccessToken(grantId, Objects.requireNonNull(rejectedAccessToken));
    }

    public TokenResult verifyRejectedToken(UUID grantId, String rejectedAccessToken) {
        Objects.requireNonNull(rejectedAccessToken);
        if (!isEnabled(installation.twitchOAuthSettings())) {
            return new TokenResult.Paused("TWITCH_DISABLED");
        }
        var lock = grantLocks.computeIfAbsent(grantId, _ -> new ReentrantLock());
        lock.lock();
        boolean missing = false;
        try {
            var settings = installation.twitchOAuthSettings();
            if (!isEnabled(settings)) {
                return new TokenResult.Paused("TWITCH_DISABLED");
            }
            var loaded = readTx.execute(_ -> loadGrant(grantId));
            if (loaded == null || loaded.isEmpty()) {
                missing = true;
                return new TokenResult.NotFound();
            }
            var grant = loaded.get();
            if (!Objects.equals(grant.twitchClientId(), settings.clientId())) {
                return markReauthorizationRequired(grant, settings, "CLIENT_CHANGED");
            }
            if (grant.status() == Status.REAUTHORIZATION_REQUIRED) {
                return new TokenResult.ReauthorizationRequired(
                        grant.statusReason() == null ? "REVOKED" : grant.statusReason());
            }
            if (!Objects.equals(grant.accessToken(), rejectedAccessToken)) {
                return grant.expiresAt().isAfter(clock.instant())
                        ? new TokenResult.Available(grant.twitchClientId(), grant.accessToken(), grant.scopes())
                        : new TokenResult.TemporarilyUnavailable();
            }
            try {
                var validated = client.validate(rejectedAccessToken);
                if (!Objects.equals(validated.clientId(), settings.clientId())
                        || !Objects.equals(validated.userId(), grant.twitchUserId())) {
                    return markReauthorizationRequired(grant, settings, "IDENTITY_MISMATCH");
                }
                persistValidation(grant, validated);
                return new TokenResult.Available(settings.clientId(), grant.accessToken(), validated.scopes());
            } catch (TwitchOAuthClient.PermanentRejection _) {
                return markReauthorizationRequired(grant, settings, "REVOKED");
            } catch (TwitchOAuthClient.TransientFailure failure) {
                log.warn("twitch_grant_rejected_token_validation_failed grantId={}", grantId, failure);
                return new TokenResult.TemporarilyUnavailable();
            }
        } finally {
            if (missing && !lock.hasQueuedThreads()) {
                grantLocks.remove(grantId, lock);
            }
            lock.unlock();
        }
    }

    private TokenResult resolveAccessToken(UUID grantId, @Nullable String rejectedAccessToken) {
        if (!isEnabled(installation.twitchOAuthSettings())) {
            return new TokenResult.Paused("TWITCH_DISABLED");
        }
        var lock = grantLocks.computeIfAbsent(grantId, _ -> new ReentrantLock());
        lock.lock();
        boolean missing = false;
        try {
            var settings = installation.twitchOAuthSettings();
            if (!isEnabled(settings)) {
                return new TokenResult.Paused("TWITCH_DISABLED");
            }
            var loaded = readTx.execute(_ -> loadGrant(grantId));
            if (loaded == null || loaded.isEmpty()) {
                missing = true;
                return new TokenResult.NotFound();
            }
            var grant = loaded.get();
            if (!Objects.equals(grant.twitchClientId(), settings.clientId())) {
                return markReauthorizationRequired(grant, settings, "CLIENT_CHANGED");
            }
            if (grant.status() == Status.REAUTHORIZATION_REQUIRED) {
                return new TokenResult.ReauthorizationRequired(
                        grant.statusReason() == null ? "REVOKED" : grant.statusReason());
            }
            boolean canReuseCached = rejectedAccessToken == null
                    ? grant.expiresAt().isAfter(clock.instant().plus(REFRESH_BUFFER))
                    : (!Objects.equals(grant.accessToken(), rejectedAccessToken)
                            && grant.expiresAt().isAfter(clock.instant()));
            if (canReuseCached) {
                return new TokenResult.Available(grant.twitchClientId(), grant.accessToken(), grant.scopes());
            }
            return refreshLocked(settings, grant);
        } finally {
            if (missing && !lock.hasQueuedThreads()) {
                grantLocks.remove(grantId, lock);
            }
            lock.unlock();
        }
    }

    @Scheduled(initialDelayString = "${dashboard.twitch.validate-initial-delay-ms:60000}",
            fixedDelayString = "${dashboard.twitch.validate-interval-ms:3600000}")
    public void validateActiveGrants() {
        if (!isEnabled(installation.twitchOAuthSettings())) {
            return;
        }
        UUID cursor = null;
        while (true) {
            UUID after = cursor;
            List<UUID> batch = readTx.execute(_ -> after == null
                    ? db.query("""
                            SELECT id FROM twitch_grant
                            WHERE status = 'ACTIVE'
                            ORDER BY id ASC
                            LIMIT ?
                            """, (rs, _) -> rs.getObject(1, UUID.class), BATCH_LIMIT)
                    : db.query("""
                            SELECT id FROM twitch_grant
                            WHERE status = 'ACTIVE' AND id > ?
                            ORDER BY id ASC
                            LIMIT ?
                            """, (rs, _) -> rs.getObject(1, UUID.class), after, BATCH_LIMIT));
            if (batch == null || batch.isEmpty()) {
                return;
            }
            for (UUID grantId : batch) {
                if (!validateGrant(grantId)) {
                    return;
                }
            }
            if (batch.size() < BATCH_LIMIT) {
                return;
            }
            cursor = batch.getLast();
        }
    }

    UUID upsertAccountGrant(UUID accountId, VerifiedTwitchGrant verified) {
        var now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO twitch_identity (twitch_user_id, login, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (twitch_user_id) DO UPDATE
                    SET login = EXCLUDED.login, updated_at = EXCLUDED.updated_at
                """, verified.userId(), verified.login(), now);

        UUID existing = db.query("""
                SELECT id FROM twitch_grant
                WHERE owner_type = 'ACCOUNT' AND account_id = ? AND twitch_user_id = ?
                FOR UPDATE
                """, (rs, _) -> rs.getObject(1, UUID.class), accountId, verified.userId())
                .stream().findFirst().orElse(null);

        String scopes = TwitchCapability.formatScopes(verified.scopes());
        Timestamp expiresAt = Timestamp.from(verified.expiresAt());
        if (existing != null) {
            db.update("""
                    UPDATE twitch_grant
                    SET twitch_client_id = ?, access_token = ?, refresh_token = ?, expires_at = ?,
                        scopes = ?, status = 'ACTIVE', status_reason = NULL, last_validated_at = ?,
                        updated_at = ?, version = version + 1
                    WHERE id = ?
                    """, verified.clientId(), verified.accessToken(), verified.refreshToken(), expiresAt,
                    scopes, now, now, existing);
            return existing;
        }
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO twitch_grant
                    (id, owner_type, account_id, twitch_user_id, twitch_client_id, access_token, refresh_token,
                     expires_at, scopes, status, status_reason, last_validated_at, updated_at, version)
                VALUES (?, 'ACCOUNT', ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', NULL, ?, ?, 0)
                """, id, accountId, verified.userId(), verified.clientId(), verified.accessToken(),
                verified.refreshToken(), expiresAt, scopes, now, now);
        return id;
    }

    UUID upsertInstallationGrant(VerifiedTwitchGrant verified) {
        var now = Timestamp.from(clock.instant());
        db.update("""
                INSERT INTO twitch_identity (twitch_user_id, login, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (twitch_user_id) DO UPDATE
                    SET login = EXCLUDED.login, updated_at = EXCLUDED.updated_at
                """, verified.userId(), verified.login(), now);

        UUID existing = db.query("""
                SELECT id FROM twitch_grant
                WHERE owner_type = 'INSTALLATION' AND twitch_user_id = ?
                FOR UPDATE
                """, (rs, _) -> rs.getObject(1, UUID.class), verified.userId())
                .stream().findFirst().orElse(null);

        String scopes = TwitchCapability.formatScopes(verified.scopes());
        Timestamp expiresAt = Timestamp.from(verified.expiresAt());
        if (existing != null) {
            db.update("""
                    UPDATE twitch_grant
                    SET twitch_client_id = ?, access_token = ?, refresh_token = ?, expires_at = ?,
                        scopes = ?, status = 'ACTIVE', status_reason = NULL, last_validated_at = ?,
                        updated_at = ?, version = version + 1
                    WHERE id = ?
                    """, verified.clientId(), verified.accessToken(), verified.refreshToken(), expiresAt,
                    scopes, now, now, existing);
            return existing;
        }
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO twitch_grant
                    (id, owner_type, account_id, twitch_user_id, twitch_client_id, access_token, refresh_token,
                     expires_at, scopes, status, status_reason, last_validated_at, updated_at, version)
                VALUES (?, 'INSTALLATION', NULL, ?, ?, ?, ?, ?, ?, 'ACTIVE', NULL, ?, ?, 0)
                """, id, verified.userId(), verified.clientId(), verified.accessToken(),
                verified.refreshToken(), expiresAt, scopes, now, now);
        return id;
    }

    boolean deleteIfUnused(UUID grantId) {
        Boolean inStreamerLink = db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM streamer_link WHERE grant_id = ?)", Boolean.class, grantId);
        if (Boolean.TRUE.equals(inStreamerLink)) {
            return false;
        }
        for (var consumer : consumers) {
            if (consumer.isGrantInUse(grantId)) {
                return false;
            }
        }
        Integer deleted = db.execute((ConnectionCallback<Integer>) connection -> {
            Savepoint savepoint = connection.setSavepoint();
            try (var statement = connection.prepareStatement(
                    "DELETE FROM twitch_grant WHERE id = ? AND owner_type = 'ACCOUNT'")) {
                DataSourceUtils.applyTransactionTimeout(statement, db.getDataSource());
                statement.setObject(1, grantId);
                int count = statement.executeUpdate();
                connection.releaseSavepoint(savepoint);
                return count;
            } catch (SQLException ex) {
                if (ex.getSQLState() != null && ex.getSQLState().startsWith("23")) {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                    return 0;
                }
                throw ex;
            }
        });
        if (deleted != null && deleted > 0) {
            evictLockAfterCommit(grantId);
            return true;
        }
        return false;
    }

    boolean deleteInstallationGrant(UUID grantId) {
        int deleted = db.update("DELETE FROM twitch_grant WHERE id = ? AND owner_type = 'INSTALLATION'", grantId);
        if (deleted > 0) {
            evictLockAfterCommit(grantId);
            return true;
        }
        return false;
    }

    private boolean validateGrant(UUID grantId) {
        var lock = grantLocks.computeIfAbsent(grantId, _ -> new ReentrantLock());
        lock.lock();
        boolean missing = false;
        try {
            var settings = installation.twitchOAuthSettings();
            if (!isEnabled(settings)) {
                return false;
            }
            var loaded = readTx.execute(_ -> loadGrant(grantId));
            if (loaded == null || loaded.isEmpty()) {
                missing = true;
                return true;
            }
            var grant = loaded.get();
            if (grant.status() != Status.ACTIVE) {
                return true;
            }
            if (!Objects.equals(grant.twitchClientId(), settings.clientId())) {
                markReauthorizationRequired(grant, settings, "CLIENT_CHANGED");
                return true;
            }
            if (!grant.expiresAt().isAfter(clock.instant().plus(REFRESH_BUFFER))) {
                refreshLocked(settings, grant);
                return true;
            }
            try {
                var validated = client.validate(grant.accessToken());
                if (!Objects.equals(validated.clientId(), settings.clientId())
                        || !Objects.equals(validated.userId(), grant.twitchUserId())) {
                    markReauthorizationRequired(grant, settings, "IDENTITY_MISMATCH");
                    return true;
                }
                persistValidation(grant, validated);
            } catch (TwitchOAuthClient.PermanentRejection _) {
                refreshLocked(settings, grant);
            } catch (TwitchOAuthClient.TransientFailure failure) {
                log.warn("twitch_grant_validation_transient_failure grantId={}", grantId, failure);
            }
            return true;
        } finally {
            if (missing && !lock.hasQueuedThreads()) {
                grantLocks.remove(grantId, lock);
            }
            lock.unlock();
        }
    }

    private TokenResult refreshLocked(TwitchOAuthSettings settings, StoredGrant grant) {
        try {
            var refreshed = client.refresh(settings, grant.refreshToken());
            Set<String> effectiveScopes = refreshed.scopes() != null ? refreshed.scopes() : grant.scopes();
            boolean scopesShrank = !effectiveScopes.containsAll(grant.scopes());
            var now = Timestamp.from(clock.instant());
            TokenResult outcome = writeTx.execute(_ -> {
                String discordId = lockAccountDiscordId(grant.accountId());
                int updated = db.update("""
                        UPDATE twitch_grant
                        SET access_token = ?, refresh_token = ?, expires_at = ?, scopes = ?,
                            status = 'ACTIVE', status_reason = NULL, last_validated_at = ?,
                            updated_at = ?, version = version + 1
                        WHERE id = ? AND twitch_client_id = ? AND version = ?
                        """, refreshed.accessToken(), refreshed.refreshToken(), Timestamp.from(refreshed.expiresAt()),
                        TwitchCapability.formatScopes(effectiveScopes), now, now,
                        grant.id(), settings.clientId(), grant.version());
                if (updated == 1) {
                    if (scopesShrank) {
                        auditGrantEvent(grant, discordId, "SCOPES_CHANGED", "PARTIAL");
                    }
                    var revisionState = readTwitchRevisionState();
                    if (!revisionState.enabled()) {
                        return new TokenResult.Paused("TWITCH_DISABLED");
                    }
                    if (revisionState.revision() != settings.revision()) {
                        return new TokenResult.TemporarilyUnavailable();
                    }
                    return new TokenResult.Available(settings.clientId(), refreshed.accessToken(), effectiveScopes);
                }
                return loadGrant(grant.id())
                        .map(latest -> toTokenResult(latest, settings.clientId()))
                        .orElseGet(TokenResult.NotFound::new);
            });
            return Objects.requireNonNull(outcome);
        } catch (TwitchOAuthClient.PermanentRejection _) {
            return markReauthorizationRequired(grant, settings, "REVOKED");
        } catch (TwitchOAuthClient.TransientFailure failure) {
            log.warn("twitch_grant_refresh_transient_failure grantId={}", grant.id(), failure);
            return new TokenResult.TemporarilyUnavailable();
        }
    }

    private void persistValidation(StoredGrant grant, TwitchOAuthClient.ValidatedToken validated) {
        var now = clock.instant();
        var ts = Timestamp.from(now);
        boolean scopesShrank = !validated.scopes().containsAll(grant.scopes());
        writeTx.executeWithoutResult(_ -> {
            String discordId = lockAccountDiscordId(grant.accountId());
            int updated = db.update("""
                    UPDATE twitch_grant
                    SET scopes = ?, expires_at = ?, last_validated_at = ?, updated_at = ?, version = version + 1
                    WHERE id = ? AND status = 'ACTIVE' AND version = ?
                    """, TwitchCapability.formatScopes(validated.scopes()),
                    Timestamp.from(now.plusSeconds(validated.expiresInSeconds())), ts, ts,
                    grant.id(), grant.version());
            if (updated == 1) {
                db.update("UPDATE twitch_identity SET login = ?, updated_at = ? WHERE twitch_user_id = ?",
                        validated.login(), ts, grant.twitchUserId());
                if (scopesShrank) {
                    auditGrantEvent(grant, discordId, "SCOPES_CHANGED", "PARTIAL");
                }
            }
        });
    }

    private TokenResult markReauthorizationRequired(StoredGrant grant, TwitchOAuthSettings settings, String reason) {
        var ts = Timestamp.from(clock.instant());
        return Objects.requireNonNull(writeTx.execute(_ -> {
            String discordId = lockAccountDiscordId(grant.accountId());
            if (!matchesTwitchRevision(settings.revision())) {
                return new TokenResult.TemporarilyUnavailable();
            }
            int updated = db.update("""
                    UPDATE twitch_grant
                    SET status = 'REAUTHORIZATION_REQUIRED', status_reason = ?, updated_at = ?, version = version + 1
                    WHERE id = ? AND status = 'ACTIVE' AND version = ?
                    """, reason, ts, grant.id(), grant.version());
            if (updated == 1) {
                auditGrantEvent(grant, discordId, "GRANT_INVALIDATED", reason);
                return new TokenResult.ReauthorizationRequired(reason);
            }
            return loadGrant(grant.id())
                    .map(latest -> toTokenResult(latest, settings.clientId()))
                    .orElseGet(TokenResult.NotFound::new);
        }));
    }

    private static boolean isEnabled(TwitchOAuthSettings settings) {
        return settings.enabled() && settings.clientId() != null && settings.clientSecret() != null;
    }

    private boolean matchesTwitchRevision(long expectedRevision) {
        var state = readTwitchRevisionState();
        return state.enabled() && state.revision() == expectedRevision;
    }

    private RevisionState readTwitchRevisionState() {
        return db.query("""
                SELECT twitch_enabled, twitch_oauth_revision
                FROM installation_configuration
                WHERE id = 1
                FOR SHARE
                """, (rs, _) -> new RevisionState(rs.getBoolean(1), rs.getLong(2)))
                .stream().findFirst().orElse(new RevisionState(false, -1L));
    }

    private @Nullable String lockAccountDiscordId(@Nullable UUID accountId) {
        if (accountId == null) {
            return null;
        }
        return db.query(
                "SELECT discord_id FROM dashboard_account WHERE id = ? FOR UPDATE",
                (rs, _) -> rs.getString(1), accountId).stream().findFirst().orElse(null);
    }

    private void auditGrantEvent(StoredGrant grant, @Nullable String discordId, String action, String outcome) {
        if (grant.accountId() != null && discordId != null) {
            auditGrantChange(grant.accountId(), discordId, grant.twitchUserId(), action, outcome);
        } else if (grant.accountId() == null) {
            Integer consumers = db.queryForObject(
                    "SELECT COUNT(*) FROM chat_assignment WHERE mode = 'SHARED' AND grant_id = ?",
                    Integer.class, grant.id());
            SharedChatAudit.record(db, clock.instant(), new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.SYSTEM, null, grant.twitchUserId(), null, grant.id(),
                    consumers == null ? 0 : consumers, action, outcome));
        }
    }

    private void auditGrantChange(UUID accountId, String discordId, String twitchUserId,
                                  String action, String outcome) {
        UUID bindingId = db.query(
                "SELECT binding_id FROM streamer_link WHERE account_id = ? AND twitch_user_id = ?",
                (rs, _) -> rs.getObject(1, UUID.class), accountId, twitchUserId).stream().findFirst().orElse(null);
        if (bindingId == null) {
            bindingId = db.query(
                    "SELECT assignment_id FROM chat_assignment WHERE account_id = ? AND twitch_user_id = ?",
                    (rs, _) -> rs.getObject(1, UUID.class), accountId, twitchUserId).stream().findFirst().orElse(null);
        }
        TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                accountId, discordId, twitchUserId, null, bindingId, action, outcome));
    }

    private void evictLockAfterCommit(UUID grantId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    grantLocks.remove(grantId);
                }
            });
        } else {
            grantLocks.remove(grantId);
        }
    }

    private static TokenResult toTokenResult(StoredGrant grant, String currentClientId) {
        if (!Objects.equals(grant.twitchClientId(), currentClientId)) {
            return new TokenResult.ReauthorizationRequired("CLIENT_CHANGED");
        }
        if (grant.status() == Status.REAUTHORIZATION_REQUIRED) {
            return new TokenResult.ReauthorizationRequired(
                    grant.statusReason() == null ? "REVOKED" : grant.statusReason());
        }
        return new TokenResult.Available(grant.twitchClientId(), grant.accessToken(), grant.scopes());
    }

    private Optional<StoredGrant> loadGrant(UUID grantId) {
        return db.query("""
                SELECT id, account_id, twitch_user_id, twitch_client_id, access_token, refresh_token,
                       expires_at, scopes, status, status_reason, version
                FROM twitch_grant
                WHERE id = ?
                """, (rs, _) -> new StoredGrant(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getTimestamp(7).toInstant(),
                TwitchCapability.parseScopes(rs.getString(8)),
                Status.valueOf(rs.getString(9)),
                rs.getString(10),
                rs.getLong(11)), grantId).stream().findFirst();
    }

    public enum Status { ACTIVE, REAUTHORIZATION_REQUIRED }

    public sealed interface TokenResult {
        record Available(String clientId, String accessToken, Set<String> scopes) implements TokenResult {
            @Override
            public String toString() {
                return "Available[clientId=" + clientId + ", scopes=" + scopes + "]";
            }
        }

        record Paused(String reason) implements TokenResult {}

        record ReauthorizationRequired(String reason) implements TokenResult {}

        record NotFound() implements TokenResult {}

        record TemporarilyUnavailable() implements TokenResult {}
    }

    private record RevisionState(boolean enabled, long revision) {
    }

    private record StoredGrant(UUID id, @Nullable UUID accountId, String twitchUserId, String twitchClientId,
                               String accessToken, String refreshToken, Instant expiresAt, Set<String> scopes,
                               Status status, @Nullable String statusReason, long version) {
    }
}
