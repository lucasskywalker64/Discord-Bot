package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.ChannelMembersHttpResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.VipMutationHttpResult;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.ActiveStreamerAuth;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.GrantTask;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.ManagedVipRecord;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.ReconciliationTarget;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.RemovalPermit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

@Service
public class TwitchVipWorker {

    private static final Logger log = LoggerFactory.getLogger(TwitchVipWorker.class);
    private static final int BATCH_SIZE = 20;
    private static final int RECONCILE_PAGE_SIZE = 100;
    private static final int MAX_IMMEDIATE_PASSES = 4;
    private static final long MAX_TRANSIENT_BACKOFF_SECONDS = 300L;
    private static final int SUBJECT_LOCK_STRIPES = 256;

    public static final String MSG_VIP_SLOTS_FULL =
            "Your Twitch channel has no available VIP slots. Free a VIP slot before new check-in VIPs can be granted.";
    public static final String MSG_FORBIDDEN =
            "Twitch denied VIP management permissions for this channel. Reauthorize your primary Twitch streamer and try again.";
    public static final String MSG_MISSING_CAPABILITY =
            "Primary Twitch streamer is missing the VIP management permissions (channel:manage:vips, moderation:read). Reauthorize to grant and expire check-in VIPs.";
    public static final String MSG_REAUTH_REQUIRED =
            "Primary Twitch streamer authorization expired or was revoked. Reauthorize to grant and expire check-in VIPs.";

    private final TwitchVipRepository repository;
    private final TwitchChatOutboxRepository outbox;
    private final TwitchChatOutboxWorker outboxWorker;
    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final TwitchHelixClient helix;
    private final Executor executor;
    private final TransactionTemplate writeTx;
    private final Clock clock;
    private final ReentrantLock[] subjectLocks;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean rerunRequested = new AtomicBoolean();

    public TwitchVipWorker(TwitchVipRepository repository,
                           TwitchChatOutboxRepository outbox,
                           TwitchChatOutboxWorker outboxWorker,
                           InstallationConfigurationService installation,
                           TwitchGrants grants,
                           TwitchHelixClient helix,
                           @Qualifier("guildSettingsExecutor") Executor executor,
                           PlatformTransactionManager transactionManager,
                           Clock clock) {
        this.repository = repository;
        this.outbox = outbox;
        this.outboxWorker = outboxWorker;
        this.installation = installation;
        this.grants = grants;
        this.helix = helix;
        this.executor = executor;
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(5);
        this.clock = clock;
        this.subjectLocks = new ReentrantLock[SUBJECT_LOCK_STRIPES];
        for (int i = 0; i < SUBJECT_LOCK_STRIPES; i++) {
            this.subjectLocks[i] = new ReentrantLock();
        }
    }

    @Scheduled(initialDelayString = "${dashboard.twitch.vip-worker-initial-delay-ms:${dashboard.twitch.vip-worker-interval-ms:2000}}",
            fixedDelayString = "${dashboard.twitch.vip-worker-interval-ms:2000}")
    public void scheduledPass() {
        processOnce();
    }

    public void triggerAsync() {
        executor.execute(this::processOnce);
    }

    public void processOnce() {
        if (!running.compareAndSet(false, true)) {
            rerunRequested.set(true);
            return;
        }
        try {
            int passes = 0;
            do {
                rerunRequested.set(false);
                drainOnce();
                passes++;
            } while (rerunRequested.get() && passes < MAX_IMMEDIATE_PASSES);
        } catch (RuntimeException failure) {
            log.warn("Twitch VIP worker pass failed", failure);
        } finally {
            running.set(false);
        }
    }

    public boolean reconcileBroadcaster(String broadcasterUserId) {
        Instant now = clock.instant();
        var authCheck = resolveActiveAuth(broadcasterUserId);
        if (authCheck instanceof AuthOutcome.Inactive) {
            return false;
        }
        if (authCheck instanceof AuthOutcome.TwitchDisabled) {
            writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                    broadcasterUserId, now.plus(Duration.ofSeconds(30)), null, null, now));
            return false;
        }
        if (authCheck instanceof AuthOutcome.PermanentFailure(var code, var message)) {
            writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                    broadcasterUserId, now.plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF), code, message, now));
            return false;
        }
        ActiveStreamerAuth streamer = ((AuthOutcome.Ready) authCheck).streamer();

        // 1. Reconcile any persisted UNCERTAIN_GRANT rows for this broadcaster first.
        List<GrantTask> uncertain = repository.findUncertainGrantsForBroadcaster(broadcasterUserId, BATCH_SIZE);
        for (GrantTask task : uncertain) {
            if (!reconcileUncertainGrantTask(task, streamer)) {
                writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                        broadcasterUserId, clock.instant().plusSeconds(10), null, null, clock.instant()));
                return false;
            }
        }

        // 2. Reconcile all retained managed VIPs against live Twitch VIP status in batches of 100.
        String afterUserId = "";
        boolean anyTransientFailure = false;
        while (true) {
            List<ManagedVipRecord> page = repository.findManagedVipsByBroadcasterPage(
                    broadcasterUserId, afterUserId, RECONCILE_PAGE_SIZE);
            if (page.isEmpty()) {
                break;
            }
            List<String> userIds = page.stream().map(ManagedVipRecord::twitchUserId).toList();
            MemberQueryOutcome queryOutcome = queryChannelVips(streamer, userIds);
            switch (queryOutcome) {
                case MemberQueryOutcome.Ok(var presentVips) -> {
                    Instant checkNow = clock.instant();
                    for (ManagedVipRecord vip : page) {
                        if (!presentVips.contains(vip.twitchUserId())) {
                            clearAbsentManagedVip(vip);
                        } else if (!vip.expiresAt().isAfter(checkNow)) {
                            boolean removed = expireVip(vip);
                            if (!removed) {
                                anyTransientFailure = true;
                            }
                        } else {
                            // Unexpired and still present on Twitch: resume clean scheduling.
                            writeTx.executeWithoutResult(_ -> repository.resetUnexpiredScheduleForUser(
                                    broadcasterUserId, vip.twitchUserId(), checkNow));
                        }
                    }
                }
                case MemberQueryOutcome.Transient(var retryDelay) -> {
                    Instant retryAt = clock.instant().plus(retryDelay);
                    writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                            broadcasterUserId, retryAt, null, null, clock.instant()));
                    return false;
                }
                case MemberQueryOutcome.Permanent(var code, var message) -> {
                    Instant retryAt = clock.instant().plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF);
                    writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                            broadcasterUserId, retryAt, code, message, clock.instant()));
                    return false;
                }
                case MemberQueryOutcome.Inactive _ -> {
                    return false;
                }
            }
            if (page.size() < RECONCILE_PAGE_SIZE) {
                break;
            }
            afterUserId = page.getLast().twitchUserId();
        }

        Instant doneAt = clock.instant();
        if (anyTransientFailure) {
            writeTx.executeWithoutResult(_ -> repository.scheduleReconciliationRetry(
                    broadcasterUserId, doneAt.plusSeconds(10), null, null, doneAt));
            return false;
        }
        writeTx.executeWithoutResult(_ -> {
            repository.markReconciled(broadcasterUserId, doneAt);
            repository.clearPermissionFailure(broadcasterUserId, doneAt);
        });
        return true;
    }

    private void drainOnce() {
        Instant now = clock.instant();
        writeTx.executeWithoutResult(_ ->
                repository.pruneTerminalTasksBefore(now.minus(CheckInConstants.VIP_TASK_TERMINAL_RETENTION)));

        List<ReconciliationTarget> reconciliations = repository.findDueReconciliations(now, BATCH_SIZE);
        for (ReconciliationTarget target : reconciliations) {
            try {
                reconcileBroadcaster(target.broadcasterUserId());
            } catch (RuntimeException failure) {
                log.warn("Twitch VIP reconciliation failed broadcasterId={}", target.broadcasterUserId(), failure);
            }
        }

        Instant taskNow = clock.instant();
        List<GrantTask> claimedTasks = Objects.requireNonNull(writeTx.execute(_ ->
                repository.claimDueTasks(taskNow, taskNow.plus(CheckInConstants.VIP_TASK_LEASE), BATCH_SIZE)));
        for (GrantTask task : claimedTasks) {
            try {
                processGrantTask(task);
            } catch (RuntimeException failure) {
                log.warn("Twitch VIP grant task failed redemptionId={}", task.redemptionId(), failure);
            }
        }

        Instant expiryNow = clock.instant();
        List<ManagedVipRecord> claimedExpirations = Objects.requireNonNull(writeTx.execute(_ ->
                repository.claimDueExpirations(expiryNow, expiryNow.plus(CheckInConstants.VIP_TASK_LEASE), BATCH_SIZE)));
        for (ManagedVipRecord vip : claimedExpirations) {
            try {
                expireVip(vip);
            } catch (RuntimeException failure) {
                log.warn("Twitch VIP expiration failed broadcasterId={} userId={}",
                        vip.broadcasterUserId(), vip.twitchUserId(), failure);
            }
        }
    }

    private void processGrantTask(GrantTask task) {
        ReentrantLock lock = lockFor(task.broadcasterUserId(), task.twitchUserId());
        lock.lock();
        try {
            processGrantTaskLocked(task);
        } finally {
            lock.unlock();
        }
    }

    private void processGrantTaskLocked(GrantTask task) {
        Instant now = clock.instant();
        if (task.broadcasterUserId().equals(task.twitchUserId())) {
            finishTaskWithOrdinaryReply(task, TwitchVipRepository.TASK_SKIPPED, "BROADCASTER", null, now);
            return;
        }

        var authCheck = resolveActiveAuth(task.broadcasterUserId());
        switch (authCheck) {
            case AuthOutcome.Inactive _ -> {
                if (TwitchVipRepository.TASK_PENDING.equals(task.state())) {
                    writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                            task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                            "STREAMER_INACTIVE", "Streamer link is no longer active.", false, now));
                } else {
                    // UNCERTAIN_GRANT stays paused until original streamer returns.
                    writeTx.executeWithoutResult(_ -> repository.keepUncertainAndRetry(
                            task.redemptionId(), task.attempts(), now.plusSeconds(30), null, null, false, now));
                }
                return;
            }
            case AuthOutcome.TwitchDisabled _ -> {
                deferGrantTask(task, Duration.ofSeconds(30), TwitchVipRepository.FAILURE_TWITCH_DISABLED,
                        "Twitch integration is currently disabled.", false, now);
                return;
            }
            case AuthOutcome.PermanentFailure(var code, var message) -> {
                if (TwitchVipRepository.TASK_UNCERTAIN_GRANT.equals(task.state())) {
                    // Keep reconciling uncertain grants once permissions return.
                    writeTx.executeWithoutResult(_ -> {
                        boolean enqueued = enqueueOrdinaryReplyIfEligible(task, now);
                        repository.recordBroadcasterFailure(task.broadcasterUserId(), code, message, now);
                        repository.keepUncertainAndRetry(
                                task.redemptionId(), task.attempts() + 1,
                                now.plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF),
                                code, message, enqueued, now);
                    });
                } else {
                    failGrantPermanently(task, code, message, now);
                }
                return;
            }
            case AuthOutcome.Ready(var streamer) -> {
                if (TwitchVipRepository.TASK_UNCERTAIN_GRANT.equals(task.state())) {
                    reconcileUncertainGrantTaskLocked(task, streamer);
                    return;
                }
                if (!task.streamerBindingId().equals(streamer.bindingId())) {
                    writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                            task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                            "STREAMER_BINDING_CHANGED", "Streamer binding changed before grant.", false, now));
                    return;
                }
                executePendingGrantLocked(task, streamer);
            }
        }
    }

    private boolean reconcileUncertainGrantTask(GrantTask task, ActiveStreamerAuth streamer) {
        ReentrantLock lock = lockFor(task.broadcasterUserId(), task.twitchUserId());
        lock.lock();
        try {
            return reconcileUncertainGrantTaskLocked(task, streamer);
        } finally {
            lock.unlock();
        }
    }

    private boolean reconcileUncertainGrantTaskLocked(GrantTask task, ActiveStreamerAuth streamer) {
        Instant now = clock.instant();
        // Enforce all three accepted conditions:
        // (a) fresh pre-request check confirmed viewer was NOT VIP,
        // (b) matching persisted UNCERTAIN_GRANT exists for same streamer & viewer,
        // (c) follow-up check confirms viewer is now VIP.
        if (!task.precheckNotVip() || task.precheckCheckedAt() == null) {
            if (!task.streamerBindingId().equals(streamer.bindingId())) {
                writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                        task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                        "STREAMER_BINDING_CHANGED", "Stale grant task without verified precheck.", false, now));
                return true;
            }
            writeTx.executeWithoutResult(_ -> repository.resetToPendingAndRetry(
                    task.redemptionId(), task.attempts(), now, null, null, false, now));
            return true;
        }

        MemberQueryOutcome vipCheck = queryChannelVips(streamer, List.of(task.twitchUserId()));
        return switch (vipCheck) {
            case MemberQueryOutcome.Ok(var presentVips) -> {
                Instant checkNow = clock.instant();
                if (presentVips.contains(task.twitchUserId())) {
                    Instant grantedAt = task.precheckCheckedAt();
                    Instant expiresAt = grantedAt.plus(Duration.ofDays(task.durationDays()));
                    writeTx.executeWithoutResult(_ -> {
                        boolean enqueued = enqueueOrdinaryReplyIfEligible(task, checkNow);
                        repository.upsertGrantedVip(
                                task.broadcasterUserId(), task.twitchUserId(), task.twitchUserName(),
                                grantedAt, expiresAt, checkNow);
                        repository.markTaskTerminal(
                                task.redemptionId(), TwitchVipRepository.TASK_COMPLETED,
                                null, null, enqueued, checkNow);
                        repository.clearBroadcasterFailure(task.broadcasterUserId(), checkNow);
                    });
                    yield true;
                }
                // Follow-up confirms viewer is NOT VIP: the lost POST never took effect.
                if (!task.streamerBindingId().equals(streamer.bindingId())) {
                    writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                            task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                            "STREAMER_BINDING_CHANGED", "Uncertain grant did not apply before disconnect.",
                            false, checkNow));
                    yield true;
                }
                // Retry grant from scratch (never sends VIP-earned reply because it is not prompt).
                executeFreshGrantAfterNotVipConfirmedLocked(task, streamer);
                yield true;
            }
            case MemberQueryOutcome.Transient(var delay) -> {
                Instant retryAt = clock.instant().plus(delay);
                writeTx.executeWithoutResult(_ -> {
                    boolean enqueued = enqueueOrdinaryReplyIfEligible(task, clock.instant());
                    repository.keepUncertainAndRetry(
                            task.redemptionId(), task.attempts() + 1, retryAt,
                            TwitchVipRepository.FAILURE_TRANSIENT, "Waiting to verify uncertain VIP grant.",
                            enqueued, clock.instant());
                });
                yield false;
            }
            case MemberQueryOutcome.Permanent(var code, var message) -> {
                Instant retryAt = clock.instant().plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF);
                writeTx.executeWithoutResult(_ -> {
                    boolean enqueued = enqueueOrdinaryReplyIfEligible(task, clock.instant());
                    repository.recordBroadcasterFailure(task.broadcasterUserId(), code, message, clock.instant());
                    repository.keepUncertainAndRetry(
                            task.redemptionId(), task.attempts() + 1, retryAt,
                            code, message, enqueued, clock.instant());
                });
                yield false;
            }
            case MemberQueryOutcome.Inactive _ -> false;
        };
    }

    private void executePendingGrantLocked(GrantTask task, ActiveStreamerAuth streamer) {
        MemberQueryOutcome vipCheck = queryChannelVips(streamer, List.of(task.twitchUserId()));
        switch (vipCheck) {
            case MemberQueryOutcome.Transient(var delay) -> {
                deferGrantTask(task, delay, TwitchVipRepository.FAILURE_TRANSIENT,
                        "Could not verify current Twitch VIP status.", true, clock.instant());
                return;
            }
            case MemberQueryOutcome.Permanent(var code, var message) -> {
                failGrantPermanently(task, code, message, clock.instant());
                return;
            }
            case MemberQueryOutcome.Inactive _ -> {
                writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                        task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                        "STREAMER_INACTIVE", "Streamer link became inactive.", false, clock.instant()));
                return;
            }
            case MemberQueryOutcome.Ok(var presentVips) -> {
                boolean currentlyVip = presentVips.contains(task.twitchUserId());
                if (currentlyVip) {
                    handleAlreadyVipOnTwitchLocked(task);
                    return;
                }
                // Viewer is NOT VIP on Twitch. If we had an active managed VIP row, it was manually removed!
                ManagedVipRecord staleManaged = repository.findManagedVip(
                        task.broadcasterUserId(), task.twitchUserId()).orElse(null);
                if (staleManaged != null) {
                    if (TwitchVipRepository.VIP_REMOVING.equals(staleManaged.state())) {
                        deferGrantTask(task, Duration.ofSeconds(2), null,
                                "Waiting for in-flight VIP removal.", false, clock.instant());
                        return;
                    }
                    // Clear manually removed grant before evaluating fresh eligibility for this threshold.
                    writeTx.executeWithoutResult(_ -> repository.deleteManagedVipIfVersionMatches(
                            staleManaged.broadcasterUserId(), staleManaged.twitchUserId(), staleManaged.version()));
                }
                executeFreshGrantAfterNotVipConfirmedLocked(task, streamer);
            }
        }
    }

    private void handleAlreadyVipOnTwitchLocked(GrantTask task) {
        Instant now = clock.instant();
        ManagedVipRecord managed = repository.findManagedVip(
                task.broadcasterUserId(), task.twitchUserId()).orElse(null);
        if (managed == null) {
            // Unmanaged VIP: never adopt and never remove.
            finishTaskWithOrdinaryReply(task, TwitchVipRepository.TASK_SKIPPED, "UNMANAGED_VIP", null, now);
            return;
        }
        if (TwitchVipRepository.VIP_REMOVING.equals(managed.state())) {
            deferGrantTask(task, Duration.ofSeconds(2), null,
                    "Waiting for concurrent VIP expiration check.", false, now);
            return;
        }
        Boolean extended = writeTx.execute(_ -> {
            var updated = repository.extendIfActive(
                    task.broadcasterUserId(), task.twitchUserId(), task.twitchUserName(), task.durationDays(), now);
            if (updated.isEmpty()) {
                return false;
            }
            boolean enqueued = enqueueReplyForSuccess(task, now);
            repository.markTaskTerminal(
                    task.redemptionId(), TwitchVipRepository.TASK_COMPLETED, null, null, enqueued, now);
            repository.clearBroadcasterFailure(task.broadcasterUserId(), now);
            return true;
        });
        if (!Boolean.TRUE.equals(extended)) {
            deferGrantTask(task, Duration.ofSeconds(2), null,
                    "Retrying VIP extension after concurrent update.", false, clock.instant());
        }
    }

    private void executeFreshGrantAfterNotVipConfirmedLocked(GrantTask task, ActiveStreamerAuth streamer) {
        MemberQueryOutcome modCheck = queryChannelModerators(streamer, List.of(task.twitchUserId()));
        switch (modCheck) {
            case MemberQueryOutcome.Transient(var delay) -> {
                deferGrantTask(task, delay, TwitchVipRepository.FAILURE_TRANSIENT,
                        "Could not verify channel moderator status.", true, clock.instant());
                return;
            }
            case MemberQueryOutcome.Permanent(var code, var message) -> {
                failGrantPermanently(task, code, message, clock.instant());
                return;
            }
            case MemberQueryOutcome.Inactive _ -> {
                writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                        task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                        "STREAMER_INACTIVE", "Streamer link became inactive.", false, clock.instant()));
                return;
            }
            case MemberQueryOutcome.Ok(var moderators) -> {
                if (moderators.contains(task.twitchUserId())) {
                    finishTaskWithOrdinaryReply(task, TwitchVipRepository.TASK_SKIPPED,
                            "CHANNEL_MODERATOR", null, clock.instant());
                    return;
                }
            }
        }

        // Persist precheck_not_vip=TRUE and state=UNCERTAIN_GRANT BEFORE calling POST /helix/channels/vips.
        Instant precheckAt = clock.instant();
        Boolean marked = writeTx.execute(_ -> {
            var currentStreamer = repository.findActiveStreamerByBroadcaster(task.broadcasterUserId());
            if (currentStreamer.isEmpty() || !currentStreamer.get().bindingId().equals(task.streamerBindingId())) {
                repository.markTaskTerminal(task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                        "STREAMER_BINDING_CHANGED", "Streamer binding changed before VIP grant.", false, precheckAt);
                return false;
            }
            return repository.markPrecheckUncertain(task.redemptionId(), precheckAt, precheckAt);
        });
        if (!Boolean.TRUE.equals(marked)) {
            return;
        }

        MutationOutcome addOutcome = callAddChannelVip(streamer, task.twitchUserId());
        Instant afterCall = clock.instant();
        switch (addOutcome) {
            case MutationOutcome.Succeeded _ -> {
                Instant expiresAt = afterCall.plus(Duration.ofDays(task.durationDays()));
                writeTx.executeWithoutResult(_ -> {
                    boolean enqueued = enqueueReplyForSuccess(task, afterCall);
                    repository.upsertGrantedVip(
                            task.broadcasterUserId(), task.twitchUserId(), task.twitchUserName(),
                            afterCall, expiresAt, afterCall);
                    repository.markTaskTerminal(
                            task.redemptionId(), TwitchVipRepository.TASK_COMPLETED, null, null, enqueued, afterCall);
                    repository.clearBroadcasterFailure(task.broadcasterUserId(), afterCall);
                });
            }
            case MutationOutcome.Ambiguous _ -> {
                // Keep UNCERTAIN_GRANT with precheck_not_vip=TRUE for follow-up reconciliation!
                Duration delay = transientBackoff(task.attempts() + 1);
                writeTx.executeWithoutResult(_ -> {
                    boolean enqueued = enqueueOrdinaryReplyIfEligible(task, afterCall);
                    repository.keepUncertainAndRetry(
                            task.redemptionId(), task.attempts() + 1, afterCall.plus(delay),
                            TwitchVipRepository.FAILURE_TRANSIENT, "VIP grant response lost; reconciling.",
                            enqueued, afterCall);
                });
            }
            case MutationOutcome.Transient(var delay, var reason) -> {
                // Definite pre-dispatch failure: reset precheck_not_vip=FALSE and retry cleanly.
                deferGrantTask(task, delay, TwitchVipRepository.FAILURE_TRANSIENT, reason, true, afterCall);
            }
            case MutationOutcome.PermanentFailure(var code, var message) -> {
                failGrantPermanently(task, code, message, afterCall);
            }
            case MutationOutcome.SkipIneligible(var code) -> {
                finishTaskWithOrdinaryReply(task, TwitchVipRepository.TASK_SKIPPED, code, null, afterCall);
            }
            case MutationOutcome.Inactive _ -> {
                writeTx.executeWithoutResult(_ -> repository.markTaskTerminal(
                        task.redemptionId(), TwitchVipRepository.TASK_CANCELLED,
                        "STREAMER_INACTIVE", "Streamer link became inactive.", false, afterCall));
            }
        }
    }

    boolean expireVip(ManagedVipRecord vip) {
        ReentrantLock lock = lockFor(vip.broadcasterUserId(), vip.twitchUserId());
        lock.lock();
        try {
            return expireVipLocked(vip.broadcasterUserId(), vip.twitchUserId());
        } finally {
            lock.unlock();
        }
    }

    private boolean expireVipLocked(String broadcasterUserId, String twitchUserId) {
        Instant now = clock.instant();
        RemovalPermit permit = Objects.requireNonNull(writeTx.execute(_ ->
                repository.beginRemovalIfStillExpired(
                        broadcasterUserId, twitchUserId, now, now.plus(CheckInConstants.VIP_TASK_LEASE))));

        return switch (permit) {
            case RemovalPermit.AlreadyCleared _, RemovalPermit.Extended _, RemovalPermit.DeferredForGrant _ -> true;
            case RemovalPermit.BroadcasterInactive _ -> false;
            case RemovalPermit.Proceed(var lockedVersion, var attempts, var streamer) -> {
                var authCheck = checkAuthForStreamer(streamer);
                if (authCheck instanceof AuthOutcome.TwitchDisabled) {
                    writeTx.executeWithoutResult(_ -> repository.deferRemoval(
                            broadcasterUserId, twitchUserId, lockedVersion,
                            now.plusSeconds(30), TwitchVipRepository.FAILURE_TWITCH_DISABLED,
                            "Twitch integration is currently disabled.", now));
                    yield false;
                }
                if (authCheck instanceof AuthOutcome.PermanentFailure(var code, var message)) {
                    writeTx.executeWithoutResult(_ -> {
                        repository.recordBroadcasterFailure(broadcasterUserId, code, message, now);
                        repository.deferRemoval(
                                broadcasterUserId, twitchUserId, lockedVersion,
                                now.plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF), code, message, now);
                    });
                    yield false;
                }

                MutationOutcome removal = callRemoveChannelVip(streamer, twitchUserId);
                Instant afterCall = clock.instant();
                yield switch (removal) {
                    case MutationOutcome.Succeeded _ -> {
                        writeTx.executeWithoutResult(_ -> {
                            repository.completeRemovalIfMatching(
                                    broadcasterUserId, twitchUserId, lockedVersion, afterCall);
                            repository.clearBroadcasterFailure(broadcasterUserId, afterCall);
                        });
                        yield true;
                    }
                    case MutationOutcome.SkipIneligible _ -> {
                        writeTx.executeWithoutResult(_ -> {
                            repository.completeRemovalIfMatching(
                                    broadcasterUserId, twitchUserId, lockedVersion, afterCall);
                            repository.clearPermissionFailure(broadcasterUserId, afterCall);
                        });
                        yield true;
                    }
                    case MutationOutcome.Transient(var delay, var reason) -> {
                        Duration effectiveDelay = delay != null ? delay : transientBackoff(attempts + 1);
                        writeTx.executeWithoutResult(_ -> repository.deferRemoval(
                                broadcasterUserId, twitchUserId, lockedVersion,
                                afterCall.plus(effectiveDelay), TwitchVipRepository.FAILURE_TRANSIENT,
                                reason, afterCall));
                        yield false;
                    }
                    case MutationOutcome.PermanentFailure(var code, var message) -> {
                        writeTx.executeWithoutResult(_ -> {
                            repository.recordBroadcasterFailure(broadcasterUserId, code, message, afterCall);
                            repository.deferRemoval(
                                    broadcasterUserId, twitchUserId, lockedVersion,
                                    afterCall.plus(CheckInConstants.VIP_PERMISSION_RETRY_BACKOFF),
                                    code, message, afterCall);
                        });
                        yield false;
                    }
                    case MutationOutcome.Inactive _ -> {
                        writeTx.executeWithoutResult(_ -> repository.deferRemoval(
                                broadcasterUserId, twitchUserId, lockedVersion,
                                afterCall.plusSeconds(30), null, null, afterCall));
                        yield false;
                    }
                    case MutationOutcome.Ambiguous _ -> {
                        writeTx.executeWithoutResult(_ -> repository.deferRemoval(
                                broadcasterUserId, twitchUserId, lockedVersion,
                                afterCall.plus(transientBackoff(attempts + 1)),
                                TwitchVipRepository.FAILURE_TRANSIENT, "VIP removal response unconfirmed.", afterCall));
                        yield false;
                    }
                };
            }
        };
    }

    private void clearAbsentManagedVip(ManagedVipRecord vip) {
        ReentrantLock lock = lockFor(vip.broadcasterUserId(), vip.twitchUserId());
        lock.lock();
        try {
            writeTx.executeWithoutResult(_ -> repository.deleteManagedVipIfVersionMatches(
                    vip.broadcasterUserId(), vip.twitchUserId(), vip.version()));
        } finally {
            lock.unlock();
        }
    }

    private void finishTaskWithOrdinaryReply(GrantTask task,
                                             String terminalState,
                                             @Nullable String failureCode,
                                             @Nullable String lastError,
                                             Instant now) {
        writeTx.executeWithoutResult(_ -> {
            boolean enqueued = enqueueOrdinaryReplyIfEligible(task, now);
            repository.markTaskTerminal(
                    task.redemptionId(), terminalState, failureCode, lastError, enqueued, now);
        });
    }

    private void failGrantPermanently(GrantTask task, String failureCode, String failureMessage, Instant now) {
        writeTx.executeWithoutResult(_ -> {
            boolean enqueued = enqueueOrdinaryReplyIfEligible(task, now);
            repository.recordBroadcasterFailure(task.broadcasterUserId(), failureCode, failureMessage, now);
            repository.markTaskTerminal(
                    task.redemptionId(), TwitchVipRepository.TASK_FAILED,
                    failureCode, failureMessage, enqueued, now);
        });
    }

    private void deferGrantTask(GrantTask task,
                                Duration delay,
                                @Nullable String failureCode,
                                @Nullable String lastError,
                                boolean countAttempt,
                                Instant now) {
        int nextAttempts = countAttempt ? task.attempts() + 1 : task.attempts();
        Instant nextAttemptAt = now.plus(delay);
        if (nextAttemptAt.isAfter(task.createdAt().plus(CheckInConstants.VIP_GRANT_RETRY_TTL))) {
            writeTx.executeWithoutResult(_ -> {
                boolean enqueued = enqueueOrdinaryReplyIfEligible(task, now);
                repository.markTaskTerminal(
                        task.redemptionId(), TwitchVipRepository.TASK_FAILED,
                        failureCode != null ? failureCode : TwitchVipRepository.FAILURE_TRANSIENT,
                        "VIP grant retry window expired after temporary Twitch failures.", enqueued, now);
            });
            return;
        }
        writeTx.executeWithoutResult(_ -> {
            boolean enqueued = enqueueOrdinaryReplyIfEligible(task, now);
            repository.resetToPendingAndRetry(
                    task.redemptionId(), nextAttempts, nextAttemptAt,
                    failureCode, lastError, enqueued, now);
        });
    }

    private boolean enqueueReplyForSuccess(GrantTask task, Instant now) {
        if (task.chatReplyEnqueued()) {
            return true;
        }
        boolean prompt = TwitchVipRepository.TASK_PENDING.equals(task.state())
                && task.attempts() == 0
                && !now.isAfter(task.createdAt().plus(CheckInConstants.VIP_PROMPT_ANNOUNCEMENT_WINDOW));
        String message = prompt
                ? CheckInConstants.formatVipEarnedMessage(
                        task.twitchUserName(), task.rewardTitle(), task.redemptionCount(), task.durationDays())
                : CheckInConstants.formatOrdinaryCountMessage(
                        task.twitchUserName(), task.rewardTitle(), task.redemptionCount());
        return enqueueChatMessage(task, message, now);
    }

    private boolean enqueueOrdinaryReplyIfEligible(GrantTask task, Instant now) {
        if (task.chatReplyEnqueued()) {
            return true;
        }
        String message = CheckInConstants.formatOrdinaryCountMessage(
                task.twitchUserName(), task.rewardTitle(), task.redemptionCount());
        return enqueueChatMessage(task, message, now);
    }

    private boolean enqueueChatMessage(GrantTask task, String message, Instant now) {
        if (task.chatAssignmentId() == null) {
            return true;
        }
        Instant expiresAt = task.createdAt().plus(CheckInConstants.CHAT_OUTBOX_TTL);
        if (now.isAfter(expiresAt)) {
            return true;
        }
        boolean queued = outbox.enqueue(
                task.redemptionId(),
                task.accountId(),
                task.streamerBindingId(),
                task.chatAssignmentId(),
                task.broadcasterUserId(),
                message,
                now,
                expiresAt);
        if (queued) {
            triggerOutboxAfterCommit();
        }
        return true;
    }

    private void triggerOutboxAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    outboxWorker.triggerAsync();
                }
            });
        } else {
            outboxWorker.triggerAsync();
        }
    }

    private AuthOutcome resolveActiveAuth(String broadcasterUserId) {
        var streamerOpt = repository.findActiveStreamerByBroadcaster(broadcasterUserId);
        if (streamerOpt.isEmpty()) {
            return new AuthOutcome.Inactive();
        }
        return checkAuthForStreamer(streamerOpt.get());
    }

    private AuthOutcome checkAuthForStreamer(ActiveStreamerAuth streamer) {
        var settings = installation.twitchOAuthSettings();
        if (!settings.enabled() || settings.clientId() == null || settings.clientSecret() == null) {
            return new AuthOutcome.TwitchDisabled();
        }
        if (!Objects.equals(streamer.grantClientId(), settings.clientId())
                || streamer.grantStatus() != TwitchGrants.Status.ACTIVE) {
            return new AuthOutcome.PermanentFailure(TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
        }
        if (!TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(streamer.scopes())) {
            return new AuthOutcome.PermanentFailure(
                    TwitchVipRepository.FAILURE_MISSING_CAPABILITY, MSG_MISSING_CAPABILITY);
        }
        return new AuthOutcome.Ready(streamer);
    }

    private MemberQueryOutcome queryChannelVips(ActiveStreamerAuth streamer, Collection<String> userIds) {
        return queryChannelMembers(streamer,
                token -> helix.getChannelVips(
                        token.clientId(), token.accessToken(), streamer.broadcasterUserId(), userIds, clock));
    }

    private MemberQueryOutcome queryChannelModerators(ActiveStreamerAuth streamer, Collection<String> userIds) {
        return queryChannelMembers(streamer,
                token -> helix.getChannelModerators(
                        token.clientId(), token.accessToken(), streamer.broadcasterUserId(), userIds, clock));
    }

    private MemberQueryOutcome queryChannelMembers(
            ActiveStreamerAuth streamer,
            Function<TokenResult.Available, ChannelMembersHttpResult> call) {
        return executeWithTokenRefresh(
                streamer,
                call,
                result -> result instanceof ChannelMembersHttpResult.Unauthorized,
                this::mapMemberHttpResult,
                tokenFailure -> switch (tokenFailure) {
                    case TokenResult.Paused _ -> new MemberQueryOutcome.Transient(Duration.ofSeconds(30));
                    case TokenResult.TemporarilyUnavailable _ ->
                            new MemberQueryOutcome.Transient(Duration.ofSeconds(4));
                    case TokenResult.NotFound _ -> new MemberQueryOutcome.Inactive();
                    case TokenResult.ReauthorizationRequired _ -> new MemberQueryOutcome.Permanent(
                            TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
                    case TokenResult.Available _ -> new MemberQueryOutcome.Permanent(
                            TwitchVipRepository.FAILURE_MISSING_CAPABILITY, MSG_MISSING_CAPABILITY);
                },
                new MemberQueryOutcome.Inactive(),
                new MemberQueryOutcome.Transient(Duration.ofSeconds(4)));
    }

    private MutationOutcome callAddChannelVip(ActiveStreamerAuth streamer, String userId) {
        return executeWithTokenRefresh(
                streamer,
                token -> helix.addChannelVip(
                        token.clientId(), token.accessToken(), streamer.broadcasterUserId(), userId, clock),
                result -> result instanceof VipMutationHttpResult.Unauthorized,
                this::mapAddHttpResult,
                this::mapTokenFailureToMutation,
                new MutationOutcome.Inactive(),
                new MutationOutcome.Transient(Duration.ofSeconds(4), "Twitch temporarily rejected token."));
    }

    private MutationOutcome callRemoveChannelVip(ActiveStreamerAuth streamer, String userId) {
        return executeWithTokenRefresh(
                streamer,
                token -> helix.removeChannelVip(
                        token.clientId(), token.accessToken(), streamer.broadcasterUserId(), userId, clock),
                result -> result instanceof VipMutationHttpResult.Unauthorized,
                this::mapRemoveHttpResult,
                this::mapTokenFailureToMutation,
                new MutationOutcome.Inactive(),
                new MutationOutcome.Transient(Duration.ofSeconds(4), "Twitch temporarily rejected token."));
    }

    private <H, O> O executeWithTokenRefresh(ActiveStreamerAuth streamer,
                                             Function<TokenResult.Available, H> call,
                                             Predicate<H> isUnauthorized,
                                             Function<H, O> mapResult,
                                             Function<TokenResult, O> mapTokenFailure,
                                             O inactiveOutcome,
                                             O transientAfterVerify) {
        var token = grants.accessToken(streamer.grantId());
        if (!(token instanceof TokenResult.Available available)) {
            return mapTokenFailure.apply(token);
        }
        if (!TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(available.scopes())) {
            return mapTokenFailure.apply(available);
        }

        H first = call.apply(available);
        if (!isUnauthorized.test(first)) {
            return mapResult.apply(first);
        }

        var refreshed = grants.forceRefresh(streamer.grantId(), available.accessToken());
        if (!(refreshed instanceof TokenResult.Available refreshedAvailable)) {
            return mapTokenFailure.apply(refreshed);
        }
        if (!TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(refreshedAvailable.scopes())) {
            return mapTokenFailure.apply(refreshedAvailable);
        }
        if (!isBindingStillActive(streamer)) {
            return inactiveOutcome;
        }

        H retry = call.apply(refreshedAvailable);
        if (!isUnauthorized.test(retry)) {
            return mapResult.apply(retry);
        }

        var verified = grants.verifyRejectedToken(streamer.grantId(), refreshedAvailable.accessToken());
        if (verified instanceof TokenResult.Available(_, _, var verifiedScopes)) {
            return TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(verifiedScopes)
                    ? transientAfterVerify
                    : mapTokenFailure.apply(verified);
        }
        return mapTokenFailure.apply(verified);
    }

    private boolean isBindingStillActive(ActiveStreamerAuth streamer) {
        return repository.findActiveStreamerByBroadcaster(streamer.broadcasterUserId())
                .map(current -> current.bindingId().equals(streamer.bindingId()))
                .orElse(false);
    }

    private MemberQueryOutcome mapMemberHttpResult(ChannelMembersHttpResult result) {
        return switch (result) {
            case ChannelMembersHttpResult.Ok(var present) -> new MemberQueryOutcome.Ok(present);
            case ChannelMembersHttpResult.Forbidden _ ->
                    new MemberQueryOutcome.Permanent(TwitchVipRepository.FAILURE_FORBIDDEN, MSG_FORBIDDEN);
            case ChannelMembersHttpResult.RateLimited(var retryAfter, var resetAt) ->
                    new MemberQueryOutcome.Transient(computeRateLimitDelay(retryAfter, resetAt));
            case ChannelMembersHttpResult.TransientFailure _ ->
                    new MemberQueryOutcome.Transient(Duration.ofSeconds(4));
            case ChannelMembersHttpResult.Unauthorized _ ->
                    new MemberQueryOutcome.Permanent(TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
        };
    }

    private MutationOutcome mapAddHttpResult(VipMutationHttpResult result) {
        return switch (result) {
            case VipMutationHttpResult.Succeeded _ -> new MutationOutcome.Succeeded();
            case VipMutationHttpResult.VipSlotsFull _ ->
                    new MutationOutcome.PermanentFailure(TwitchVipRepository.FAILURE_VIP_SLOTS_FULL, MSG_VIP_SLOTS_FULL);
            case VipMutationHttpResult.Forbidden _ ->
                    new MutationOutcome.PermanentFailure(TwitchVipRepository.FAILURE_FORBIDDEN, MSG_FORBIDDEN);
            case VipMutationHttpResult.AlreadyModerator _ ->
                    new MutationOutcome.SkipIneligible("CHANNEL_MODERATOR");
            case VipMutationHttpResult.AlreadyVip _ ->
                    new MutationOutcome.SkipIneligible("UNMANAGED_VIP");
            case VipMutationHttpResult.NotVip _ ->
                    new MutationOutcome.SkipIneligible("NOT_VIP");
            case VipMutationHttpResult.Rejected(var status, _) ->
                    new MutationOutcome.PermanentFailure(
                            TwitchVipRepository.FAILURE_REJECTED,
                            "Twitch rejected the VIP request (HTTP " + status + ").");
            case VipMutationHttpResult.RateLimited(var retryAfter, var resetAt) ->
                    new MutationOutcome.Transient(computeRateLimitDelay(retryAfter, resetAt), "Twitch rate limit reached.");
            case VipMutationHttpResult.TransientFailure(var message) ->
                    new MutationOutcome.Transient(Duration.ofSeconds(4), message);
            case VipMutationHttpResult.Ambiguous _ -> new MutationOutcome.Ambiguous();
            case VipMutationHttpResult.Unauthorized _ ->
                    new MutationOutcome.PermanentFailure(TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
        };
    }

    private MutationOutcome mapRemoveHttpResult(VipMutationHttpResult result) {
        return switch (result) {
            case VipMutationHttpResult.Succeeded _ -> new MutationOutcome.Succeeded();
            case VipMutationHttpResult.NotVip _ -> new MutationOutcome.SkipIneligible("NOT_VIP");
            case VipMutationHttpResult.Forbidden _ ->
                    new MutationOutcome.PermanentFailure(TwitchVipRepository.FAILURE_FORBIDDEN, MSG_FORBIDDEN);
            case VipMutationHttpResult.RateLimited(var retryAfter, var resetAt) ->
                    new MutationOutcome.Transient(computeRateLimitDelay(retryAfter, resetAt), "Twitch rate limit reached.");
            case VipMutationHttpResult.TransientFailure(var message) ->
                    new MutationOutcome.Transient(Duration.ofSeconds(4), message);
            case VipMutationHttpResult.Ambiguous _ -> new MutationOutcome.Ambiguous();
            case VipMutationHttpResult.Unauthorized _ ->
                    new MutationOutcome.PermanentFailure(TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
            case VipMutationHttpResult.Rejected(var status, _) ->
                    new MutationOutcome.PermanentFailure(
                            TwitchVipRepository.FAILURE_REJECTED,
                            "Twitch rejected the VIP removal request (HTTP " + status + ").");
            case VipMutationHttpResult.VipSlotsFull _,
                 VipMutationHttpResult.AlreadyModerator _,
                 VipMutationHttpResult.AlreadyVip _ -> new MutationOutcome.SkipIneligible("NOT_VIP");
        };
    }

    private MutationOutcome mapTokenFailureToMutation(TokenResult token) {
        return switch (token) {
            case TokenResult.Paused _ -> new MutationOutcome.Transient(
                    Duration.ofSeconds(30), "Twitch integration is currently disabled.");
            case TokenResult.TemporarilyUnavailable _ -> new MutationOutcome.Transient(
                    Duration.ofSeconds(4), "Twitch is temporarily unavailable.");
            case TokenResult.NotFound _ -> new MutationOutcome.Inactive();
            case TokenResult.ReauthorizationRequired _ -> new MutationOutcome.PermanentFailure(
                    TwitchVipRepository.FAILURE_REAUTH_REQUIRED, MSG_REAUTH_REQUIRED);
            case TokenResult.Available _ -> new MutationOutcome.PermanentFailure(
                    TwitchVipRepository.FAILURE_MISSING_CAPABILITY, MSG_MISSING_CAPABILITY);
        };
    }

    private Duration computeRateLimitDelay(@Nullable Duration retryAfter, @Nullable Instant resetAt) {
        if (retryAfter != null && retryAfter.isPositive()) {
            return retryAfter;
        }
        if (resetAt != null) {
            Duration untilReset = Duration.between(clock.instant(), resetAt);
            if (untilReset.isPositive()) {
                return untilReset;
            }
        }
        return Duration.ofSeconds(5);
    }

    private static Duration transientBackoff(int attempts) {
        long seconds = Math.min(MAX_TRANSIENT_BACKOFF_SECONDS, 2L << Math.min(Math.max(0, attempts), 7));
        return Duration.ofSeconds(seconds);
    }

    private ReentrantLock lockFor(String broadcasterUserId, String twitchUserId) {
        int stripe = Math.floorMod(Objects.hash(broadcasterUserId, twitchUserId), SUBJECT_LOCK_STRIPES);
        return subjectLocks[stripe];
    }

    private sealed interface AuthOutcome {
        record Ready(ActiveStreamerAuth streamer) implements AuthOutcome {}
        record Inactive() implements AuthOutcome {}
        record TwitchDisabled() implements AuthOutcome {}
        record PermanentFailure(String code, String message) implements AuthOutcome {}
    }

    private sealed interface MemberQueryOutcome {
        record Ok(Set<String> presentUserIds) implements MemberQueryOutcome {}
        record Transient(Duration retryDelay) implements MemberQueryOutcome {}
        record Permanent(String code, String message) implements MemberQueryOutcome {}
        record Inactive() implements MemberQueryOutcome {}
    }

    private sealed interface MutationOutcome {
        record Succeeded() implements MutationOutcome {}
        record Ambiguous() implements MutationOutcome {}
        record Transient(@Nullable Duration retryDelay, String reason) implements MutationOutcome {}
        record PermanentFailure(String code, String message) implements MutationOutcome {}
        record SkipIneligible(String code) implements MutationOutcome {}
        record Inactive() implements MutationOutcome {}
    }
}
