package com.github.lucasskywalker64.twitch.checkin;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;

@Component
public class TwitchVipRedemptionHook implements CheckInRedemptionHook {

    private final TwitchVipRepository repository;
    private final TwitchVipWorker worker;
    private final Clock clock;

    public TwitchVipRedemptionHook(TwitchVipRepository repository, TwitchVipWorker worker, Clock clock) {
        this.repository = repository;
        this.worker = worker;
        this.clock = clock;
    }

    @Override
    public PostAction onCheckInCounted(CheckInRedemptionContext context) {
        if (!context.vipEnabled()) {
            return new PostAction.DefaultReply();
        }
        if (context.newCount() <= 0 || context.newCount() % context.requiredCount() != 0) {
            return new PostAction.DefaultReply();
        }
        if (context.broadcasterUserId().equals(context.redeemerUserId())) {
            return new PostAction.DefaultReply();
        }

        boolean persisted = repository.insertPendingTaskIfAbsent(
                context.redemptionId(),
                context.accountId(),
                context.streamerBindingId(),
                context.chatAssignmentId(),
                context.broadcasterUserId(),
                context.rewardId(),
                context.rewardTitle(),
                context.redeemerUserId(),
                context.redeemerUserName(),
                context.newCount(),
                context.durationDays(),
                clock.instant());
        if (persisted) {
            triggerWorkerAfterCommit();
        }
        return new PostAction.Handled();
    }

    private void triggerWorkerAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    worker.triggerAsync();
                }
            });
        } else {
            worker.triggerAsync();
        }
    }
}
