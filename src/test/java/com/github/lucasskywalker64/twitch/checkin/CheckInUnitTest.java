package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.PostAction;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.ActiveBroadcasterBinding;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.CheckInRewardRecord;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckInUnitTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    @Test
    void formatsOrdinaryCountMessageWithSingularPluralAndLengthCap() {
        assertEquals("@Alice has redeemed \"Daily Check-In\" 1 time!",
                CheckInConstants.formatOrdinaryCountMessage("Alice", "Daily Check-In", 1));
        assertEquals("@Alice has redeemed \"Daily Check-In\" 2 times!",
                CheckInConstants.formatOrdinaryCountMessage("Alice", "Daily Check-In", 2));

        String longTitle = "R".repeat(600);
        String truncated = CheckInConstants.formatOrdinaryCountMessage("Alice", longTitle, 12);
        assertTrue(truncated.length() <= CheckInConstants.MAX_CHAT_MESSAGE_LENGTH);
        assertTrue(truncated.startsWith("@Alice has redeemed \""));
        assertTrue(truncated.endsWith("...\" 12 times!"));
    }

    @Test
    void redemptionHookCanOverrideChatMessageOrClaimHandling() {
        var rewards = mock(CheckInRewardRepository.class);
        var redemptions = mock(TwitchRedemptionRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var worker = mock(TwitchChatOutboxWorker.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId)));
        when(rewards.findByBroadcasterAndReward("5001", "reward-1"))
                .thenReturn(Optional.of(new CheckInRewardRecord("5001", "reward-1", "Check In", 5, 7, 1)));
        when(redemptions.recordAndIncrement(any(), eq(NOW))).thenReturn(OptionalInt.of(5));
        when(rewards.findChatAssignmentId(accountId, bindingId)).thenReturn(Optional.of(chatId));
        when(outbox.enqueue(eq("red-1"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice earned VIP!"), eq(NOW), any())).thenReturn(true);

        CheckInRedemptionHook customHook = ctx -> ctx.newCount() % ctx.requiredCount() == 0
                ? new PostAction.CustomMessage("@" + ctx.redeemerUserName() + " earned VIP!")
                : new PostAction.DefaultReply();

        var handler = new CheckInRedemptionEventHandler(rewards, redemptions, outbox, worker,
                List.of(customHook), clock);
        handler.handle(sampleNotification("red-1"));

        verify(outbox).enqueue(eq("red-1"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice earned VIP!"), eq(NOW), any());
        verify(worker).triggerAsync();

        // Handled hook suppresses default outbox enqueue cleanly.
        var outbox2 = mock(TwitchChatOutboxRepository.class);
        var worker2 = mock(TwitchChatOutboxWorker.class);
        var handler2 = new CheckInRedemptionEventHandler(rewards, redemptions, outbox2, worker2,
                List.of(_ -> new PostAction.Handled()), clock);
        handler2.handle(sampleNotification("red-2"));
        verify(outbox2, never()).enqueue(any(), any(), any(), any(), any(), any(), any(), any());
        verify(worker2, never()).triggerAsync();
    }

    private static EventSubNotification sampleNotification(String redemptionId) {
        var event = JSON.readTree("""
                {
                  "id": "%s",
                  "broadcaster_user_id": "5001",
                  "broadcaster_user_login": "streamer_one",
                  "user_id": "9001",
                  "user_login": "alice",
                  "user_name": "Alice",
                  "reward": { "id": "reward-1", "title": "Check In", "cost": 100 },
                  "redeemed_at": "2026-12-30T12:00:00Z"
                }
                """.formatted(redemptionId));
        return new EventSubNotification("msg-" + redemptionId, NOW, "sub-1",
                CheckInConstants.EVENT_REDEMPTION_ADD, "1",
                Map.of("broadcaster_user_id", "5001"), event);
    }
}
