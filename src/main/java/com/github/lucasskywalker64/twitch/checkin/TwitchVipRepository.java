package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class TwitchVipRepository {

    public static final String TASK_PENDING = "PENDING";
    public static final String TASK_UNCERTAIN_GRANT = "UNCERTAIN_GRANT";
    public static final String TASK_COMPLETED = "COMPLETED";
    public static final String TASK_SKIPPED = "SKIPPED";
    public static final String TASK_FAILED = "FAILED";
    public static final String TASK_CANCELLED = "CANCELLED";

    public static final String VIP_ACTIVE = "ACTIVE";
    public static final String VIP_REMOVING = "REMOVING";

    public static final String FAILURE_MISSING_CAPABILITY = "MISSING_CAPABILITY";
    public static final String FAILURE_REAUTH_REQUIRED = "REAUTHORIZATION_REQUIRED";
    public static final String FAILURE_VIP_SLOTS_FULL = "VIP_SLOTS_FULL";
    public static final String FAILURE_FORBIDDEN = "FORBIDDEN";
    public static final String FAILURE_REJECTED = "REJECTED";
    public static final String FAILURE_TRANSIENT = "TRANSIENT_ERROR";
    public static final String FAILURE_TWITCH_DISABLED = "TWITCH_DISABLED";

    private static final String SELECT_TASK = """
            SELECT redemption_id, account_id, streamer_binding_id, chat_assignment_id,
                   broadcaster_user_id, reward_id, reward_title, twitch_user_id, twitch_user_name,
                   redemption_count, duration_days, state, precheck_not_vip, precheck_checked_at,
                   chat_reply_enqueued, attempts, created_at
            FROM twitch_vip_grant_task
            """;

    private static final String SELECT_VIP = """
            SELECT broadcaster_user_id, twitch_user_id, twitch_user_name, state,
                   granted_at, expires_at, version, attempts, next_attempt_at,
                   failure_code, last_error
            FROM twitch_managed_vip
            """;

    private final JdbcTemplate db;

    public TwitchVipRepository(JdbcTemplate db) {
        this.db = db;
    }

    public boolean insertPendingTaskIfAbsent(String redemptionId,
                                             UUID accountId,
                                             UUID streamerBindingId,
                                             @Nullable UUID chatAssignmentId,
                                             String broadcasterUserId,
                                             String rewardId,
                                             String rewardTitle,
                                             String twitchUserId,
                                             String twitchUserName,
                                             int redemptionCount,
                                             int durationDays,
                                             Instant now) {
        Timestamp ts = Timestamp.from(now);
        int inserted = db.update("""
                INSERT INTO twitch_vip_grant_task (
                    redemption_id, account_id, streamer_binding_id, chat_assignment_id,
                    broadcaster_user_id, reward_id, reward_title, twitch_user_id, twitch_user_name,
                    redemption_count, duration_days, state, precheck_not_vip, precheck_checked_at,
                    chat_reply_enqueued, attempts, next_attempt_at, lease_until,
                    failure_code, last_error, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', FALSE, NULL,
                          FALSE, 0, ?, NULL, NULL, NULL, ?, ?)
                ON CONFLICT (redemption_id) DO NOTHING
                """,
                redemptionId,
                accountId,
                streamerBindingId,
                chatAssignmentId,
                broadcasterUserId,
                rewardId,
                truncate(rewardTitle, CheckInConstants.MAX_REWARD_TITLE_LENGTH),
                twitchUserId,
                truncate(twitchUserName, 128),
                redemptionCount,
                durationDays,
                ts,
                ts,
                ts);
        return inserted == 1;
    }

    public List<GrantTask> claimDueTasks(Instant now, Instant leaseUntil, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseTs = Timestamp.from(leaseUntil);
        return db.query("""
                WITH ranked AS (
                    SELECT DISTINCT ON (t.broadcaster_user_id, t.twitch_user_id)
                           t.redemption_id, t.next_attempt_at, t.created_at
                    FROM twitch_vip_grant_task t
                    JOIN streamer_link l
                      ON l.twitch_user_id = t.broadcaster_user_id AND l.state = 'ACTIVE'
                    WHERE t.state IN ('PENDING', 'UNCERTAIN_GRANT')
                      AND t.next_attempt_at <= ?
                      AND (t.lease_until IS NULL OR t.lease_until <= ?)
                      AND NOT EXISTS (
                          SELECT 1 FROM twitch_vip_grant_task active_lease
                          WHERE active_lease.broadcaster_user_id = t.broadcaster_user_id
                            AND active_lease.twitch_user_id = t.twitch_user_id
                            AND active_lease.state IN ('PENDING', 'UNCERTAIN_GRANT')
                            AND active_lease.lease_until > ?
                      )
                    ORDER BY t.broadcaster_user_id, t.twitch_user_id, t.created_at ASC, t.redemption_id ASC
                ), due AS (
                    SELECT t.redemption_id
                    FROM twitch_vip_grant_task t
                    JOIN ranked r ON r.redemption_id = t.redemption_id
                    ORDER BY r.next_attempt_at ASC, r.created_at ASC
                    LIMIT ?
                    FOR UPDATE OF t SKIP LOCKED
                )
                UPDATE twitch_vip_grant_task t
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE t.redemption_id = due.redemption_id
                RETURNING t.redemption_id, t.account_id, t.streamer_binding_id, t.chat_assignment_id,
                          t.broadcaster_user_id, t.reward_id, t.reward_title, t.twitch_user_id,
                          t.twitch_user_name, t.redemption_count, t.duration_days, t.state,
                          t.precheck_not_vip, t.precheck_checked_at, t.chat_reply_enqueued,
                          t.attempts, t.created_at
                """, (rs, _) -> readTask(rs), nowTs, nowTs, nowTs, limit, leaseTs, nowTs);
    }

    public List<GrantTask> findUncertainGrantsForBroadcaster(String broadcasterUserId, int limit) {
        return db.query(SELECT_TASK + """
                WHERE broadcaster_user_id = ? AND state = 'UNCERTAIN_GRANT'
                ORDER BY created_at ASC, redemption_id ASC
                LIMIT ?
                """, (rs, _) -> readTask(rs), broadcasterUserId, limit);
    }

    public boolean markPrecheckUncertain(String redemptionId, Instant checkedAt, Instant now) {
        return db.update("""
                UPDATE twitch_vip_grant_task
                SET state = 'UNCERTAIN_GRANT', precheck_not_vip = TRUE,
                    precheck_checked_at = ?, updated_at = ?
                WHERE redemption_id = ? AND state IN ('PENDING', 'UNCERTAIN_GRANT')
                """, Timestamp.from(checkedAt), Timestamp.from(now), redemptionId) == 1;
    }

    public void resetToPendingAndRetry(String redemptionId,
                                       int nextAttempts,
                                       Instant nextAttemptAt,
                                       @Nullable String failureCode,
                                       @Nullable String lastError,
                                       boolean chatReplyEnqueued,
                                       Instant now) {
        db.update("""
                UPDATE twitch_vip_grant_task
                SET state = 'PENDING', precheck_not_vip = FALSE, precheck_checked_at = NULL,
                    attempts = ?, next_attempt_at = ?, lease_until = NULL,
                    failure_code = ?, last_error = ?,
                    chat_reply_enqueued = (chat_reply_enqueued OR ?),
                    updated_at = ?
                WHERE redemption_id = ? AND state IN ('PENDING', 'UNCERTAIN_GRANT')
                """,
                nextAttempts,
                Timestamp.from(nextAttemptAt),
                failureCode,
                truncateNullable(lastError, 250),
                chatReplyEnqueued,
                Timestamp.from(now),
                redemptionId);
    }

    public void keepUncertainAndRetry(String redemptionId,
                                      int nextAttempts,
                                      Instant nextAttemptAt,
                                      @Nullable String failureCode,
                                      @Nullable String lastError,
                                      boolean chatReplyEnqueued,
                                      Instant now) {
        db.update("""
                UPDATE twitch_vip_grant_task
                SET attempts = ?, next_attempt_at = ?, lease_until = NULL,
                    failure_code = ?, last_error = ?,
                    chat_reply_enqueued = (chat_reply_enqueued OR ?),
                    updated_at = ?
                WHERE redemption_id = ? AND state = 'UNCERTAIN_GRANT'
                """,
                nextAttempts,
                Timestamp.from(nextAttemptAt),
                failureCode,
                truncateNullable(lastError, 250),
                chatReplyEnqueued,
                Timestamp.from(now),
                redemptionId);
    }

    public void markTaskTerminal(String redemptionId,
                                 String state,
                                 @Nullable String failureCode,
                                 @Nullable String lastError,
                                 boolean chatReplyEnqueued,
                                 Instant now) {
        db.update("""
                UPDATE twitch_vip_grant_task
                SET state = ?, lease_until = NULL, failure_code = ?, last_error = ?,
                    chat_reply_enqueued = (chat_reply_enqueued OR ?),
                    updated_at = ?
                WHERE redemption_id = ? AND state IN ('PENDING', 'UNCERTAIN_GRANT')
                """,
                state,
                failureCode,
                truncateNullable(lastError, 250),
                chatReplyEnqueued,
                Timestamp.from(now),
                redemptionId);
    }

    public void cancelPendingTasksForBinding(UUID streamerBindingId, String reason, Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                UPDATE twitch_vip_grant_task
                SET state = 'CANCELLED', lease_until = NULL, last_error = ?, updated_at = ?
                WHERE streamer_binding_id = ? AND state = 'PENDING'
                """, truncate(reason, 250), ts, streamerBindingId);
    }

    public void releaseLeasesForBroadcaster(String broadcasterUserId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                UPDATE twitch_vip_grant_task
                SET lease_until = NULL, updated_at = ?
                WHERE broadcaster_user_id = ? AND state IN ('PENDING', 'UNCERTAIN_GRANT')
                """, ts, broadcasterUserId);
        db.update("""
                UPDATE twitch_managed_vip
                SET state = 'ACTIVE', lease_until = NULL, updated_at = ?
                WHERE broadcaster_user_id = ?
                """, ts, broadcasterUserId);
    }

    public void releaseAllLeasesOnStartup(Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                UPDATE twitch_vip_grant_task
                SET lease_until = NULL, updated_at = ?
                WHERE state IN ('PENDING', 'UNCERTAIN_GRANT') AND lease_until IS NOT NULL
                """, ts);
        db.update("""
                UPDATE twitch_managed_vip
                SET lease_until = NULL, updated_at = ?
                WHERE lease_until IS NOT NULL
                """, ts);
    }

    public void pruneTerminalTasksBefore(Instant cutoff) {
        db.update("""
                DELETE FROM twitch_vip_grant_task
                WHERE state NOT IN ('PENDING', 'UNCERTAIN_GRANT') AND updated_at < ?
                """, Timestamp.from(cutoff));
    }

    public Optional<ManagedVipRecord> findManagedVip(String broadcasterUserId, String twitchUserId) {
        return db.query(SELECT_VIP + """
                WHERE broadcaster_user_id = ? AND twitch_user_id = ?
                """, (rs, _) -> readVip(rs), broadcasterUserId, twitchUserId).stream().findFirst();
    }

    public Optional<ManagedVipRecord> lockManagedVip(String broadcasterUserId, String twitchUserId) {
        return db.query(SELECT_VIP + """
                WHERE broadcaster_user_id = ? AND twitch_user_id = ?
                FOR UPDATE
                """, (rs, _) -> readVip(rs), broadcasterUserId, twitchUserId).stream().findFirst();
    }

    public List<ManagedVipRecord> findManagedVipsByBroadcasterPage(String broadcasterUserId,
                                                                   String afterUserId,
                                                                   int limit) {
        return db.query(SELECT_VIP + """
                WHERE broadcaster_user_id = ? AND twitch_user_id > ?
                ORDER BY twitch_user_id ASC
                LIMIT ?
                """, (rs, _) -> readVip(rs), broadcasterUserId, afterUserId, limit);
    }

    public void upsertGrantedVip(String broadcasterUserId,
                                 String twitchUserId,
                                 String twitchUserName,
                                 Instant grantedAt,
                                 Instant expiresAt,
                                 Instant now) {
        Timestamp grantedTs = Timestamp.from(grantedAt);
        Timestamp expiresTs = Timestamp.from(expiresAt);
        Timestamp nowTs = Timestamp.from(now);
        db.update("""
                INSERT INTO twitch_managed_vip (
                    broadcaster_user_id, twitch_user_id, twitch_user_name, state,
                    granted_at, expires_at, version, attempts, next_attempt_at, lease_until,
                    failure_code, last_error, created_at, updated_at
                ) VALUES (?, ?, ?, 'ACTIVE', ?, ?, 1, 0, NULL, NULL, NULL, NULL, ?, ?)
                ON CONFLICT (broadcaster_user_id, twitch_user_id) DO UPDATE SET
                    twitch_user_name = EXCLUDED.twitch_user_name,
                    state = 'ACTIVE',
                    expires_at = GREATEST(twitch_managed_vip.expires_at, EXCLUDED.expires_at),
                    version = twitch_managed_vip.version + 1,
                    attempts = 0,
                    next_attempt_at = NULL,
                    lease_until = NULL,
                    failure_code = NULL,
                    last_error = NULL,
                    updated_at = EXCLUDED.updated_at
                """, broadcasterUserId, twitchUserId, truncate(twitchUserName, 128),
                grantedTs, expiresTs, nowTs, nowTs);
    }

    public Optional<Instant> extendIfActive(String broadcasterUserId,
                                            String twitchUserId,
                                            String twitchUserName,
                                            int durationDays,
                                            Instant now) {
        var existingOpt = lockManagedVip(broadcasterUserId, twitchUserId);
        if (existingOpt.isEmpty() || !VIP_ACTIVE.equals(existingOpt.get().state())) {
            return Optional.empty();
        }
        var existing = existingOpt.get();
        Instant base = existing.expiresAt().isAfter(now) ? existing.expiresAt() : now;
        Instant newExpiry = base.plus(Duration.ofDays(durationDays));
        db.update("""
                UPDATE twitch_managed_vip
                SET twitch_user_name = ?, expires_at = ?, version = version + 1,
                    attempts = 0, next_attempt_at = NULL, lease_until = NULL,
                    failure_code = NULL, last_error = NULL, updated_at = ?
                WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                """, truncate(twitchUserName, 128), Timestamp.from(newExpiry), Timestamp.from(now),
                broadcasterUserId, twitchUserId, existing.version());
        return Optional.of(newExpiry);
    }

    public List<ManagedVipRecord> claimDueExpirations(Instant now, Instant leaseUntil, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseTs = Timestamp.from(leaseUntil);
        return db.query("""
                WITH due AS (
                    SELECT v.broadcaster_user_id, v.twitch_user_id
                    FROM twitch_managed_vip v
                    JOIN streamer_link l
                      ON l.twitch_user_id = v.broadcaster_user_id AND l.state = 'ACTIVE'
                    WHERE (v.state = 'REMOVING' OR v.expires_at <= ?)
                      AND (v.next_attempt_at IS NULL OR v.next_attempt_at <= ?)
                      AND (v.lease_until IS NULL OR v.lease_until <= ?)
                      AND NOT EXISTS (
                          SELECT 1 FROM twitch_vip_grant_task t
                          WHERE t.broadcaster_user_id = v.broadcaster_user_id
                            AND t.twitch_user_id = v.twitch_user_id
                            AND t.state IN ('PENDING', 'UNCERTAIN_GRANT')
                      )
                    ORDER BY v.expires_at ASC, v.twitch_user_id ASC
                    LIMIT ?
                    FOR UPDATE OF v SKIP LOCKED
                )
                UPDATE twitch_managed_vip v
                SET lease_until = ?, updated_at = ?
                FROM due
                WHERE v.broadcaster_user_id = due.broadcaster_user_id
                  AND v.twitch_user_id = due.twitch_user_id
                RETURNING v.broadcaster_user_id, v.twitch_user_id, v.twitch_user_name, v.state,
                          v.granted_at, v.expires_at, v.version, v.attempts, v.next_attempt_at,
                          v.failure_code, v.last_error
                """, (rs, _) -> readVip(rs), nowTs, nowTs, nowTs, limit, leaseTs, nowTs);
    }

    public RemovalPermit beginRemovalIfStillExpired(String broadcasterUserId,
                                                    String twitchUserId,
                                                    Instant now,
                                                    Instant leaseUntil) {
        var existingOpt = lockManagedVip(broadcasterUserId, twitchUserId);
        if (existingOpt.isEmpty()) {
            return new RemovalPermit.AlreadyCleared();
        }
        var existing = existingOpt.get();
        if (existing.expiresAt().isAfter(now)) {
            db.update("""
                    UPDATE twitch_managed_vip
                    SET state = 'ACTIVE', lease_until = NULL, updated_at = ?
                    WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                    """, Timestamp.from(now), broadcasterUserId, twitchUserId, existing.version());
            return new RemovalPermit.Extended();
        }
        if (hasActiveGrantTaskForSubject(broadcasterUserId, twitchUserId)) {
            db.update("""
                    UPDATE twitch_managed_vip
                    SET state = 'ACTIVE', lease_until = NULL, next_attempt_at = ?, updated_at = ?
                    WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                    """, Timestamp.from(now.plusSeconds(5)), Timestamp.from(now),
                    broadcasterUserId, twitchUserId, existing.version());
            return new RemovalPermit.DeferredForGrant();
        }
        var activeStreamerOpt = findActiveStreamerByBroadcaster(broadcasterUserId);
        if (activeStreamerOpt.isEmpty()) {
            db.update("""
                    UPDATE twitch_managed_vip
                    SET state = 'ACTIVE', lease_until = NULL, updated_at = ?
                    WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                    """, Timestamp.from(now), broadcasterUserId, twitchUserId, existing.version());
            return new RemovalPermit.BroadcasterInactive();
        }
        int nextVersion = existing.version() + 1;
        db.update("""
                UPDATE twitch_managed_vip
                SET state = 'REMOVING', lease_until = ?, version = ?, updated_at = ?
                WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                """, Timestamp.from(leaseUntil), nextVersion, Timestamp.from(now),
                broadcasterUserId, twitchUserId, existing.version());
        return new RemovalPermit.Proceed(nextVersion, existing.attempts(), activeStreamerOpt.get());
    }

    public boolean completeRemovalIfMatching(String broadcasterUserId,
                                             String twitchUserId,
                                             int expectedVersion,
                                             Instant now) {
        return db.update("""
                DELETE FROM twitch_managed_vip
                WHERE broadcaster_user_id = ? AND twitch_user_id = ?
                  AND version = ? AND expires_at <= ?
                """, broadcasterUserId, twitchUserId, expectedVersion, Timestamp.from(now)) == 1;
    }

    public void deferRemoval(String broadcasterUserId,
                             String twitchUserId,
                             int expectedVersion,
                             Instant nextAttemptAt,
                             @Nullable String failureCode,
                             @Nullable String lastError,
                             Instant now) {
        db.update("""
                UPDATE twitch_managed_vip
                SET state = 'ACTIVE', attempts = attempts + 1, next_attempt_at = ?,
                    lease_until = NULL, failure_code = ?, last_error = ?, updated_at = ?
                WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                """, Timestamp.from(nextAttemptAt), failureCode, truncateNullable(lastError, 250),
                Timestamp.from(now), broadcasterUserId, twitchUserId, expectedVersion);
    }

    public boolean deleteManagedVipIfVersionMatches(String broadcasterUserId,
                                                    String twitchUserId,
                                                    int expectedVersion) {
        return db.update("""
                DELETE FROM twitch_managed_vip
                WHERE broadcaster_user_id = ? AND twitch_user_id = ? AND version = ?
                """, broadcasterUserId, twitchUserId, expectedVersion) == 1;
    }

    public void resetExpiryScheduleForBroadcaster(String broadcasterUserId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                UPDATE twitch_managed_vip
                SET next_attempt_at = NULL, lease_until = NULL, updated_at = ?
                WHERE broadcaster_user_id = ?
                """, ts, broadcasterUserId);
    }

    public void resetUnexpiredScheduleForUser(String broadcasterUserId, String twitchUserId, Instant now) {
        db.update("""
                UPDATE twitch_managed_vip
                SET next_attempt_at = NULL, attempts = 0, failure_code = NULL, last_error = NULL, updated_at = ?
                WHERE broadcaster_user_id = ? AND twitch_user_id = ?
                  AND state = 'ACTIVE' AND expires_at > ?
                """, Timestamp.from(now), broadcasterUserId, twitchUserId, Timestamp.from(now));
    }

    public boolean hasActiveGrantTaskForSubject(String broadcasterUserId, String twitchUserId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM twitch_vip_grant_task
                    WHERE broadcaster_user_id = ? AND twitch_user_id = ?
                      AND state IN ('PENDING', 'UNCERTAIN_GRANT')
                )
                """, Boolean.class, broadcasterUserId, twitchUserId));
    }

    public boolean hasRetainedWorkForBroadcaster(String broadcasterUserId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM twitch_managed_vip WHERE broadcaster_user_id = ?
                ) OR EXISTS (
                    SELECT 1 FROM twitch_vip_grant_task
                    WHERE broadcaster_user_id = ? AND state = 'UNCERTAIN_GRANT'
                )
                """, Boolean.class, broadcasterUserId, broadcasterUserId));
    }

    public void requestReconciliation(String broadcasterUserId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                INSERT INTO twitch_vip_broadcaster_status (
                    broadcaster_user_id, reconcile_requested_at, reconcile_retry_at,
                    reconcile_attempts, updated_at
                ) VALUES (?, ?, ?, 0, ?)
                ON CONFLICT (broadcaster_user_id) DO UPDATE SET
                    reconcile_requested_at = COALESCE(twitch_vip_broadcaster_status.reconcile_requested_at, EXCLUDED.reconcile_requested_at),
                    reconcile_retry_at = EXCLUDED.reconcile_retry_at,
                    reconcile_attempts = 0,
                    updated_at = EXCLUDED.updated_at
                """, broadcasterUserId, ts, ts, ts);
    }

    public List<ReconciliationTarget> findDueReconciliations(Instant now, int limit) {
        Timestamp nowTs = Timestamp.from(now);
        return db.query("""
                SELECT s.broadcaster_user_id, s.reconcile_attempts
                FROM twitch_vip_broadcaster_status s
                JOIN streamer_link l
                  ON l.twitch_user_id = s.broadcaster_user_id AND l.state = 'ACTIVE'
                WHERE s.reconcile_requested_at IS NOT NULL
                  AND (s.reconcile_retry_at IS NULL OR s.reconcile_retry_at <= ?)
                ORDER BY s.reconcile_requested_at ASC, s.broadcaster_user_id ASC
                LIMIT ?
                """, (rs, _) -> new ReconciliationTarget(rs.getString(1), rs.getInt(2)), nowTs, limit);
    }

    public void markReconciled(String broadcasterUserId, Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                UPDATE twitch_vip_broadcaster_status
                SET reconcile_requested_at = NULL, reconcile_retry_at = NULL,
                    reconcile_attempts = 0, last_reconciled_at = ?, updated_at = ?
                WHERE broadcaster_user_id = ?
                """, ts, ts, broadcasterUserId);
    }

    public void scheduleReconciliationRetry(String broadcasterUserId,
                                            Instant retryAt,
                                            @Nullable String failureCode,
                                            @Nullable String failureMessage,
                                            Instant now) {
        Timestamp ts = Timestamp.from(now);
        Timestamp retryTs = Timestamp.from(retryAt);
        if (failureCode != null) {
            db.update("""
                    UPDATE twitch_vip_broadcaster_status
                    SET reconcile_attempts = reconcile_attempts + 1,
                        reconcile_retry_at = ?,
                        last_failure_code = ?,
                        last_failure_message = ?,
                        last_failure_at = ?,
                        updated_at = ?
                    WHERE broadcaster_user_id = ?
                    """, retryTs, failureCode, truncateNullable(failureMessage, 250), ts, ts, broadcasterUserId);
        } else {
            db.update("""
                    UPDATE twitch_vip_broadcaster_status
                    SET reconcile_attempts = reconcile_attempts + 1,
                        reconcile_retry_at = ?,
                        updated_at = ?
                    WHERE broadcaster_user_id = ?
                    """, retryTs, ts, broadcasterUserId);
        }
    }

    public void recordBroadcasterFailure(String broadcasterUserId,
                                         String failureCode,
                                         String failureMessage,
                                         Instant now) {
        Timestamp ts = Timestamp.from(now);
        db.update("""
                INSERT INTO twitch_vip_broadcaster_status (
                    broadcaster_user_id, last_failure_code, last_failure_message,
                    last_failure_at, updated_at
                ) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (broadcaster_user_id) DO UPDATE SET
                    last_failure_code = EXCLUDED.last_failure_code,
                    last_failure_message = EXCLUDED.last_failure_message,
                    last_failure_at = EXCLUDED.last_failure_at,
                    updated_at = EXCLUDED.updated_at
                """, broadcasterUserId, failureCode, truncate(failureMessage, 250), ts, ts);
    }

    public void clearBroadcasterFailure(String broadcasterUserId, Instant now) {
        db.update("""
                UPDATE twitch_vip_broadcaster_status
                SET last_failure_code = NULL, last_failure_message = NULL,
                    last_failure_at = NULL, updated_at = ?
                WHERE broadcaster_user_id = ?
                """, Timestamp.from(now), broadcasterUserId);
    }

    public void clearPermissionFailure(String broadcasterUserId, Instant now) {
        db.update("""
                UPDATE twitch_vip_broadcaster_status
                SET last_failure_code = NULL, last_failure_message = NULL,
                    last_failure_at = NULL, updated_at = ?
                WHERE broadcaster_user_id = ?
                  AND last_failure_code IN ('MISSING_CAPABILITY', 'REAUTHORIZATION_REQUIRED', 'FORBIDDEN')
                """, Timestamp.from(now), broadcasterUserId);
    }

    public Optional<ActiveStreamerAuth> findActiveStreamerByBroadcaster(String broadcasterUserId) {
        return db.query("""
                SELECT l.binding_id, l.account_id, l.twitch_user_id, l.grant_id,
                       g.twitch_client_id, g.scopes, g.status
                FROM streamer_link l
                JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.twitch_user_id = ? AND l.state = 'ACTIVE'
                """, (rs, _) -> new ActiveStreamerAuth(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getString(3),
                rs.getObject(4, UUID.class),
                rs.getString(5),
                TwitchCapability.parseScopes(rs.getString(6)),
                TwitchGrants.Status.valueOf(rs.getString(7))), broadcasterUserId).stream().findFirst();
    }

    public BroadcasterVipSummary summarizeForBroadcaster(String broadcasterUserId,
                                                         UUID activeBindingId,
                                                         Instant now) {
        Integer activeVipCount = db.queryForObject("""
                SELECT COUNT(*) FROM twitch_managed_vip
                WHERE broadcaster_user_id = ?
                """, Integer.class, broadcasterUserId);
        Integer pendingGrantRetries = db.queryForObject("""
                SELECT COUNT(*) FROM twitch_vip_grant_task
                WHERE broadcaster_user_id = ?
                  AND ((state = 'PENDING' AND streamer_binding_id = ? AND attempts > 0)
                       OR state = 'UNCERTAIN_GRANT')
                """, Integer.class, broadcasterUserId, activeBindingId);
        Integer pendingExpiryRetries = db.queryForObject("""
                SELECT COUNT(*) FROM twitch_managed_vip
                WHERE broadcaster_user_id = ?
                  AND expires_at <= ?
                  AND (attempts > 0 OR failure_code IS NOT NULL)
                """, Integer.class, broadcasterUserId, Timestamp.from(now));

        StatusRow statusRow = db.query("""
                SELECT reconcile_requested_at, last_failure_code, last_failure_message, last_failure_at
                FROM twitch_vip_broadcaster_status
                WHERE broadcaster_user_id = ?
                """, (rs, _) -> new StatusRow(
                rs.getTimestamp(1) != null,
                rs.getString(2),
                rs.getString(3),
                rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant()),
                broadcasterUserId).stream().findFirst().orElse(new StatusRow(false, null, null, null));

        return new BroadcasterVipSummary(
                activeVipCount == null ? 0 : activeVipCount,
                pendingGrantRetries == null ? 0 : pendingGrantRetries,
                pendingExpiryRetries == null ? 0 : pendingExpiryRetries,
                statusRow.reconcilePending(),
                statusRow.lastFailureCode(),
                statusRow.lastFailureMessage(),
                statusRow.lastFailureAt());
    }

    private static GrantTask readTask(ResultSet rs) throws SQLException {
        Timestamp checkedAt = rs.getTimestamp(14);
        return new GrantTask(
                rs.getString(1),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                rs.getObject(4, UUID.class),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                rs.getString(9),
                rs.getInt(10),
                rs.getInt(11),
                rs.getString(12),
                rs.getBoolean(13),
                checkedAt == null ? null : checkedAt.toInstant(),
                rs.getBoolean(15),
                rs.getInt(16),
                rs.getTimestamp(17).toInstant());
    }

    private static ManagedVipRecord readVip(ResultSet rs) throws SQLException {
        Timestamp nextAttempt = rs.getTimestamp(9);
        return new ManagedVipRecord(
                rs.getString(1),
                rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                rs.getTimestamp(5).toInstant(),
                rs.getTimestamp(6).toInstant(),
                rs.getInt(7),
                rs.getInt(8),
                nextAttempt == null ? null : nextAttempt.toInstant(),
                rs.getString(10),
                rs.getString(11));
    }

    private static String truncate(String value, int maxLength) {
        String trimmed = value.strip();
        return trimmed.length() <= maxLength ? trimmed : trimmed.substring(0, maxLength);
    }

    private static @Nullable String truncateNullable(@Nullable String value, int maxLength) {
        return value == null ? null : truncate(value, maxLength);
    }

    public record GrantTask(
            String redemptionId,
            UUID accountId,
            UUID streamerBindingId,
            @Nullable UUID chatAssignmentId,
            String broadcasterUserId,
            String rewardId,
            String rewardTitle,
            String twitchUserId,
            String twitchUserName,
            int redemptionCount,
            int durationDays,
            String state,
            boolean precheckNotVip,
            @Nullable Instant precheckCheckedAt,
            boolean chatReplyEnqueued,
            int attempts,
            Instant createdAt
    ) {}

    public record ManagedVipRecord(
            String broadcasterUserId,
            String twitchUserId,
            String twitchUserName,
            String state,
            Instant grantedAt,
            Instant expiresAt,
            int version,
            int attempts,
            @Nullable Instant nextAttemptAt,
            @Nullable String failureCode,
            @Nullable String lastError
    ) {}

    public record ActiveStreamerAuth(
            UUID bindingId,
            UUID accountId,
            String broadcasterUserId,
            UUID grantId,
            String grantClientId,
            Set<String> scopes,
            TwitchGrants.Status grantStatus
    ) {}

    public record ReconciliationTarget(String broadcasterUserId, int attempts) {}

    public record BroadcasterVipSummary(
            int activeManagedVipCount,
            int pendingGrantRetries,
            int pendingExpirationRetries,
            boolean reconcilePending,
            @Nullable String lastFailureCode,
            @Nullable String lastFailureMessage,
            @Nullable Instant lastFailureAt
    ) {}

    private record StatusRow(
            boolean reconcilePending,
            @Nullable String lastFailureCode,
            @Nullable String lastFailureMessage,
            @Nullable Instant lastFailureAt
    ) {}

    public sealed interface RemovalPermit {
        record Proceed(int lockedVersion, int attempts, ActiveStreamerAuth streamer) implements RemovalPermit {}
        record Extended() implements RemovalPermit {}
        record DeferredForGrant() implements RemovalPermit {}
        record BroadcasterInactive() implements RemovalPermit {}
        record AlreadyCleared() implements RemovalPermit {}
    }
}
