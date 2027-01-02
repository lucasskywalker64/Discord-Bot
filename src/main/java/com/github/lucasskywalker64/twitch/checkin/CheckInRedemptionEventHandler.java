package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.CheckInRedemptionContext;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.PostAction;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import com.github.lucasskywalker64.twitch.checkin.TwitchRedemptionRepository.RedemptionEvent;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotificationHandler;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.UUID;

@Component
public class CheckInRedemptionEventHandler implements EventSubNotificationHandler {

    private final CheckInRewardRepository rewards;
    private final TwitchRedemptionRepository redemptions;
    private final TwitchChatOutboxRepository outbox;
    private final TwitchChatOutboxWorker outboxWorker;
    private final InstallationConfigurationService installation;
    private final List<CheckInRedemptionHook> hooks;
    private final Clock clock;

    public CheckInRedemptionEventHandler(CheckInRewardRepository rewards,
                                         TwitchRedemptionRepository redemptions,
                                         TwitchChatOutboxRepository outbox,
                                         TwitchChatOutboxWorker outboxWorker,
                                         InstallationConfigurationService installation,
                                         List<CheckInRedemptionHook> hooks,
                                         Clock clock) {
        this.rewards = rewards;
        this.redemptions = redemptions;
        this.outbox = outbox;
        this.outboxWorker = outboxWorker;
        this.installation = installation;
        this.hooks = List.copyOf(hooks);
        this.clock = clock;
    }

    @Override
    public boolean supports(String subscriptionType) {
        return CheckInConstants.EVENT_REDEMPTION_ADD.equals(subscriptionType);
    }

    @Override
    public void handle(EventSubNotification notification) {
        JsonNode event = notification.event();
        String redemptionId = text(event, "id");
        String broadcasterUserId = text(event, "broadcaster_user_id");
        String userId = text(event, "user_id");
        String userLogin = text(event, "user_login");
        String userName = text(event, "user_name");
        if (userName == null) {
            userName = userLogin;
        }
        JsonNode rewardNode = event.path("reward");
        String rewardId = rewardNode.isObject() ? text(rewardNode, "id") : null;
        String eventRewardTitle = rewardNode.isObject() ? text(rewardNode, "title") : null;
        if (redemptionId == null || broadcasterUserId == null || userId == null
                || userName == null || rewardId == null) {
            return;
        }

        String conditionBroadcaster = notification.condition().get("broadcaster_user_id");
        if (conditionBroadcaster != null && !conditionBroadcaster.equals(broadcasterUserId)) {
            return;
        }

        var settings = installation.twitchEventSubSettings();
        if (!settings.enabled() || settings.clientId() == null || settings.clientId().isBlank()) {
            return;
        }

        var activeBindingOpt = rewards.lockActiveStreamerByBroadcaster(broadcasterUserId);
        if (activeBindingOpt.isEmpty()) {
            return;
        }
        var activeBinding = activeBindingOpt.get();
        if (activeBinding.grantStatus() != TwitchGrants.Status.ACTIVE
                || !Objects.equals(activeBinding.grantClientId(), settings.clientId())
                || !TwitchCapability.CHANNEL_POINT_REDEMPTIONS.isSatisfiedBy(activeBinding.scopes())) {
            return;
        }

        var subOpt = rewards.findRedemptionSubscription(broadcasterUserId);
        if (subOpt.isEmpty() || !subOpt.get().desired()) {
            return;
        }
        var sub = subOpt.get();
        if (sub.remoteSubscriptionId() != null
                && (!sub.remoteSubscriptionId().equals(notification.subscriptionId())
                        || !Objects.equals(sub.twitchClientId(), settings.clientId()))) {
            return;
        }

        Instant redeemedAt = parseInstantOr(text(event, "redeemed_at"), notification.messageTimestamp());
        if (redeemedAt.isBefore(activeBinding.activatedAt())) {
            return;
        }

        var configuredOpt = rewards.lockReward(broadcasterUserId, rewardId);
        if (configuredOpt.isEmpty()) {
            return;
        }
        var configured = configuredOpt.get();
        if (redeemedAt.isBefore(configured.createdAt())) {
            return;
        }

        Instant now = clock.instant();
        String rewardTitle = eventRewardTitle != null ? eventRewardTitle : configured.rewardTitle();

        String normalizedUserLogin = userLogin == null ? null : userLogin.toLowerCase(Locale.ROOT);

        OptionalInt counted = redemptions.recordAndIncrement(new RedemptionEvent(
                redemptionId,
                broadcasterUserId,
                rewardId,
                rewardTitle,
                userId,
                normalizedUserLogin,
                userName,
                redeemedAt), now);
        if (counted.isEmpty()) {
            return;
        }

        if (eventRewardTitle != null && !eventRewardTitle.equals(configured.rewardTitle())) {
            rewards.updateTitleIfChanged(broadcasterUserId, rewardId, eventRewardTitle, now);
        }

        int newCount = counted.getAsInt();
        UUID chatAssignmentId = rewards.findChatAssignmentId(activeBinding.accountId(), activeBinding.bindingId())
                .orElse(null);

        // A delayed delivery can count without invoking a check-in configured after it was redeemed.
        String messageToSend;
        if (configured.mode() == TrackingMode.CHECK_IN && !redeemedAt.isBefore(configured.modeChangedAt())) {
            var context = new CheckInRedemptionContext(
                    redemptionId,
                    activeBinding.accountId(),
                    activeBinding.bindingId(),
                    chatAssignmentId,
                    broadcasterUserId,
                    rewardId,
                    rewardTitle,
                    configured.vipEnabled(),
                    Objects.requireNonNull(configured.requiredCount()),
                    Objects.requireNonNull(configured.durationDays()),
                    userId,
                    normalizedUserLogin,
                    userName,
                    newCount,
                    redeemedAt);
            messageToSend = resolveMessage(context);
        } else {
            messageToSend = CheckInConstants.formatOrdinaryCountMessage(userName, rewardTitle, newCount);
        }
        if (messageToSend == null || chatAssignmentId == null) {
            return;
        }

        boolean queued = outbox.enqueue(
                redemptionId,
                activeBinding.accountId(),
                activeBinding.bindingId(),
                chatAssignmentId,
                broadcasterUserId,
                messageToSend,
                now,
                now.plus(CheckInConstants.CHAT_OUTBOX_TTL));
        if (queued) {
            triggerDeliveryAfterCommit();
        }
    }

    private @Nullable String resolveMessage(CheckInRedemptionContext context) {
        for (var hook : hooks) {
            PostAction action = hook.onCheckInCounted(context);
            switch (action) {
                case PostAction.Handled _ -> {
                    return null;
                }
                case PostAction.CustomMessage(var message) -> {
                    return message;
                }
                case PostAction.DefaultReply _ -> {
                    // Continue checking remaining hooks.
                }
            }
        }
        return CheckInConstants.formatOrdinaryCountMessage(
                context.redeemerUserName(), context.rewardTitle(), context.newCount());
    }

    private void triggerDeliveryAfterCommit() {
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

    private static @Nullable String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString()) {
            return null;
        }
        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Instant parseInstantOr(@Nullable String raw, Instant fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException _) {
            return fallback;
        }
    }
}
