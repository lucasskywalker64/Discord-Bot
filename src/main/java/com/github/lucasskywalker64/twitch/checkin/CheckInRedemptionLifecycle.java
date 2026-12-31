package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerBinding;
import com.github.lucasskywalker64.twitch.StreamerLifecycleHook;
import com.github.lucasskywalker64.twitch.StreamerLinks;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class CheckInRedemptionLifecycle implements StreamerLifecycleHook, ChatLifecycleHook {

    private static final Logger log = LoggerFactory.getLogger(CheckInRedemptionLifecycle.class);
    private static final int SUB_SYNC_PAGE_SIZE = 500;

    private final CheckInRewardRepository rewards;
    private final TwitchChatOutboxRepository outbox;
    private final EventSubSubscriptionRepository subscriptions;
    private final InstallationConfigurationService installation;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate requiresNewWriteTx;
    private final Clock clock;

    public CheckInRedemptionLifecycle(CheckInRewardRepository rewards,
                                      TwitchChatOutboxRepository outbox,
                                      EventSubSubscriptionRepository subscriptions,
                                      InstallationConfigurationService installation,
                                      PlatformTransactionManager transactionManager,
                                      Clock clock) {
        this.rewards = rewards;
        this.outbox = outbox;
        this.subscriptions = subscriptions;
        this.installation = installation;
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(5);
        this.requiresNewWriteTx = new TransactionTemplate(transactionManager);
        this.requiresNewWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.requiresNewWriteTx.setTimeout(5);
        this.clock = clock;
    }

    @Override
    public void activate(StreamerBinding binding) {
        ensureSubscriptionIfEligible(binding.twitchUserId(), binding.grantId());
    }

    @Override
    public void deactivate(StreamerBinding binding) {
        Instant now = clock.instant();
        writeTx.executeWithoutResult(_ -> {
            outbox.cancelForStreamerBinding(binding.bindingId(), "STREAMER_DEACTIVATED", now);
            subscriptions.markUndesired(
                    CheckInConstants.EVENT_REDEMPTION_ADD,
                    Map.of("broadcaster_user_id", binding.twitchUserId()),
                    now);
        });
    }

    @Override
    public void onCleared(ChatBinding previous) {
        Instant now = clock.instant();
        writeTx.executeWithoutResult(_ ->
                outbox.cancelForChatAssignment(previous.assignmentId(), "CHAT_ASSIGNMENT_CLEARED", now));
    }

    @TransactionalEventListener
    public void onStreamerGrantReauthorized(StreamerLinks.GrantReauthorized event) {
        try {
            ensureSubscriptionIfEligible(event.twitchUserId(), event.grantId(), requiresNewWriteTx);
        } catch (RuntimeException failure) {
            log.warn("Check-in EventSub sync after streamer reauthorization failed broadcasterId={}",
                    event.twitchUserId(), failure);
        }
    }

    public void ensureSubscriptionIfEligible(String broadcasterUserId, UUID grantId) {
        ensureSubscriptionIfEligible(broadcasterUserId, grantId, writeTx);
    }

    private void ensureSubscriptionIfEligible(String broadcasterUserId, UUID grantId, TransactionTemplate tx) {
        var settings = installation.twitchEventSubSettings();
        if (!settings.enabled() || settings.clientId() == null) {
            return;
        }
        String activeClientId = settings.clientId();
        Instant now = clock.instant();
        tx.executeWithoutResult(_ -> {
            var healthOpt = rewards.findGrantHealth(grantId);
            if (healthOpt.isEmpty()) {
                return;
            }
            if (isEligible(healthOpt.get(), activeClientId)) {
                subscriptions.ensureDesired(
                        CheckInConstants.EVENT_REDEMPTION_ADD,
                        CheckInConstants.EVENT_VERSION_1,
                        broadcasterUserId,
                        Map.of("broadcaster_user_id", broadcasterUserId),
                        now);
            }
        });
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.redemption-sub-sync-interval-ms:5000}")
    public void reconcileDesiredSubscriptions() {
        reconcileDesiredSubscriptions(SUB_SYNC_PAGE_SIZE);
    }

    void reconcileDesiredSubscriptions(int pageSize) {
        try {
            var settings = installation.twitchEventSubSettings();
            if (!settings.enabled() || settings.clientId() == null) {
                return;
            }
            String activeClientId = settings.clientId();
            Instant now = clock.instant();

            String afterMissing = "";
            while (true) {
                final String cursor = afterMissing;
                List<CheckInRewardRepository.GrantHealthRow> page = Objects.requireNonNull(writeTx.execute(_ -> {
                    var candidates = rewards.findMissingRedemptionSubCandidates(activeClientId, cursor, pageSize);
                    for (var row : candidates) {
                        if (isEligible(row, activeClientId)) {
                            subscriptions.ensureDesired(
                                    CheckInConstants.EVENT_REDEMPTION_ADD,
                                    CheckInConstants.EVENT_VERSION_1,
                                    row.twitchUserId(),
                                    Map.of("broadcaster_user_id", row.twitchUserId()),
                                    now);
                        }
                    }
                    return candidates;
                }));
                if (page.size() < pageSize) {
                    break;
                }
                afterMissing = page.getLast().twitchUserId();
            }

            String afterDesired = "";
            while (true) {
                final String cursor = afterDesired;
                List<CheckInRewardRepository.GrantHealthRow> page = Objects.requireNonNull(writeTx.execute(_ -> {
                    var candidates = rewards.findDesiredRedemptionSubCandidates(cursor, pageSize);
                    for (var row : candidates) {
                        if (!isEligible(row, activeClientId)) {
                            subscriptions.markUndesired(
                                    CheckInConstants.EVENT_REDEMPTION_ADD,
                                    Map.of("broadcaster_user_id", row.twitchUserId()),
                                    now);
                        }
                    }
                    return candidates;
                }));
                if (page.size() < pageSize) {
                    break;
                }
                afterDesired = page.getLast().twitchUserId();
            }
        } catch (RuntimeException failure) {
            log.warn("Check-in EventSub subscription convergence failed", failure);
        }
    }

    private static boolean isEligible(CheckInRewardRepository.GrantHealthRow row, String activeClientId) {
        if (row.grantStatus() != TwitchGrants.Status.ACTIVE) {
            return false;
        }
        if (activeClientId != null && !Objects.equals(row.grantClientId(), activeClientId)) {
            return false;
        }
        return TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(row.scopes());
    }
}
