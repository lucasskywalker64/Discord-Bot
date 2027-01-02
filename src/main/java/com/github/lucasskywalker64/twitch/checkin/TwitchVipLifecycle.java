package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.StreamerBinding;
import com.github.lucasskywalker64.twitch.StreamerLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerLinks;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;

@Service
@DependsOnDatabaseInitialization
public class TwitchVipLifecycle implements StreamerLifecycleHook {

    private static final Logger log = LoggerFactory.getLogger(TwitchVipLifecycle.class);

    private final TwitchVipRepository repository;
    private final CheckInRewardRepository rewards;
    private final TwitchVipWorker worker;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate requiresNewWriteTx;
    private final Clock clock;

    public TwitchVipLifecycle(TwitchVipRepository repository,
                              CheckInRewardRepository rewards,
                              TwitchVipWorker worker,
                              PlatformTransactionManager transactionManager,
                              Clock clock) {
        this.repository = repository;
        this.rewards = rewards;
        this.worker = worker;
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(5);
        this.requiresNewWriteTx = new TransactionTemplate(transactionManager);
        this.requiresNewWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewWriteTx.setTimeout(5);
        this.clock = clock;
    }

    @PostConstruct
    void recoverInterruptedLeases() {
        writeTx.executeWithoutResult(_ -> repository.releaseAllLeasesOnStartup(clock.instant()));
    }

    @Override
    public void deactivate(StreamerBinding binding) {
        Instant now = clock.instant();
        writeTx.executeWithoutResult(_ -> {
            repository.cancelPendingTasksForBinding(binding.bindingId(), "STREAMER_DEACTIVATED", now);
            repository.releaseLeasesForBroadcaster(binding.twitchUserId(), now);
        });
    }

    @Override
    public void activate(StreamerBinding binding) {
        Instant now = clock.instant();
        writeTx.executeWithoutResult(_ -> {
            if (repository.hasRetainedWorkForBroadcaster(binding.twitchUserId())) {
                repository.requestReconciliation(binding.twitchUserId(), now);
                repository.resetExpiryScheduleForBroadcaster(binding.twitchUserId(), now);
            }
        });
    }

    @TransactionalEventListener
    public void onStreamerActivated(StreamerLinks.StreamerActivated event) {
        try {
            if (repository.hasRetainedWorkForBroadcaster(event.binding().twitchUserId())) {
                worker.triggerAsync();
            }
        } catch (RuntimeException failure) {
            log.warn("Twitch VIP reconciliation trigger after activation failed broadcasterId={}",
                    event.binding().twitchUserId(), failure);
        }
    }

    @TransactionalEventListener
    public void onStreamerGrantReauthorized(StreamerLinks.GrantReauthorized event) {
        try {
            boolean shouldTrigger = Boolean.TRUE.equals(requiresNewWriteTx.execute(_ -> {
                var healthOpt = rewards.findGrantHealth(event.grantId());
                if (healthOpt.isEmpty() || !TwitchCapability.VIP_MANAGEMENT.isSatisfiedBy(healthOpt.get().scopes())) {
                    return false;
                }
                Instant now = clock.instant();
                repository.clearPermissionFailure(event.twitchUserId(), now);
                if (repository.hasRetainedWorkForBroadcaster(event.twitchUserId())) {
                    repository.requestReconciliation(event.twitchUserId(), now);
                    repository.resetExpiryScheduleForBroadcaster(event.twitchUserId(), now);
                    return true;
                }
                return false;
            }));
            if (shouldTrigger) {
                worker.triggerAsync();
            }
        } catch (RuntimeException failure) {
            log.warn("Twitch VIP recovery after streamer reauthorization failed broadcasterId={}",
                    event.twitchUserId(), failure);
        }
    }
}
