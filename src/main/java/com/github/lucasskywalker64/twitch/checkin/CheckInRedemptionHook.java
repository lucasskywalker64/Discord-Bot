package com.github.lucasskywalker64.twitch.checkin;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Extension seam invoked inside the redemption transaction after a check-in redemption has been
 * deduplicated and counted atomically. Enables #73 (VIP granting and VIP-earned chat responses)
 * to plug in without duplicating EventSub ingestion, deduplication, or counting.
 */
public interface CheckInRedemptionHook {

    PostAction onCheckInCounted(CheckInRedemptionContext context);

    record CheckInRedemptionContext(
            String redemptionId,
            UUID accountId,
            UUID streamerBindingId,
            @Nullable UUID chatAssignmentId,
            String broadcasterUserId,
            String rewardId,
            String rewardTitle,
            boolean vipEnabled,
            int requiredCount,
            int durationDays,
            String redeemerUserId,
            @Nullable String redeemerUserLogin,
            String redeemerUserName,
            int newCount,
            Instant redeemedAt
    ) {
        public CheckInRedemptionContext {
            Objects.requireNonNull(redemptionId, "redemptionId");
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(streamerBindingId, "streamerBindingId");
            Objects.requireNonNull(broadcasterUserId, "broadcasterUserId");
            Objects.requireNonNull(rewardId, "rewardId");
            Objects.requireNonNull(rewardTitle, "rewardTitle");
            Objects.requireNonNull(redeemerUserId, "redeemerUserId");
            Objects.requireNonNull(redeemerUserName, "redeemerUserName");
            Objects.requireNonNull(redeemedAt, "redeemedAt");
        }
    }

    sealed interface PostAction {
        /** Enqueue the standard ordinary check-in count chat message. */
        record DefaultReply() implements PostAction {}

        /** Enqueue a custom chat message (for example, a VIP-earned variant) through the durable outbox. */
        record CustomMessage(String message) implements PostAction {
            public CustomMessage {
                Objects.requireNonNull(message, "message");
            }
        }

        /** The hook took ownership of post-redemption delivery (for example, async VIP grant before chat). */
        record Handled() implements PostAction {}
    }
}
