package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.Action;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.RewardChoice;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInList;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchEventSubSettings;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.PostAction;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.CatalogStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ChatStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ConfiguredRewardView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerState;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerSummary;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.ActiveBroadcasterBinding;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.CheckInRewardRecord;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.RedemptionSubscriptionRow;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.MessageEmbed;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        var installation = mockInstallation("client-1");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId, NOW,
                        "client-1", Set.copyOf(TwitchCapability.primaryStreamerScopes()), TwitchGrants.Status.ACTIVE)));
        when(rewards.findRedemptionSubscription("5001"))
                .thenReturn(Optional.of(new RedemptionSubscriptionRow(true, "sub-1", "client-1")));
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
                installation, List.of(customHook), clock);
        handler.handle(sampleNotification("red-1", "sub-1", NOW));

        verify(outbox).enqueue(eq("red-1"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice earned VIP!"), eq(NOW), any());
        verify(worker).triggerAsync();

        var outbox2 = mock(TwitchChatOutboxRepository.class);
        var worker2 = mock(TwitchChatOutboxWorker.class);
        var handler2 = new CheckInRedemptionEventHandler(rewards, redemptions, outbox2, worker2,
                installation, List.of(_ -> new PostAction.Handled()), clock);
        handler2.handle(sampleNotification("red-2", "sub-1", NOW));
        verify(outbox2, never()).enqueue(any(), any(), any(), any(), any(), any(), any(), any());
        verify(worker2, never()).triggerAsync();
    }

    @Test
    void rejectsRedemptionAfterClientReplacementStaleSubscriptionOrPreActivationTimestamp() {
        var rewards = mock(CheckInRewardRepository.class);
        var redemptions = mock(TwitchRedemptionRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var worker = mock(TwitchChatOutboxWorker.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();

        // 1. Twitch client ID replaced -> old grant client mismatch rejected.
        var installationReplaced = mockInstallation("client-new");
        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId, NOW,
                        "client-old", Set.copyOf(TwitchCapability.primaryStreamerScopes()), TwitchGrants.Status.ACTIVE)));
        var handlerReplaced = new CheckInRedemptionEventHandler(rewards, redemptions, outbox, worker,
                installationReplaced, List.of(), clock);
        handlerReplaced.handle(sampleNotification("red-client", "sub-1", NOW));
        verify(redemptions, never()).recordAndIncrement(any(), any());

        // 2. Stale subscription ID from prior binding rejected.
        var installation = mockInstallation("client-1");
        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId, NOW,
                        "client-1", Set.copyOf(TwitchCapability.primaryStreamerScopes()), TwitchGrants.Status.ACTIVE)));
        when(rewards.findRedemptionSubscription("5001"))
                .thenReturn(Optional.of(new RedemptionSubscriptionRow(true, "sub-new", "client-1")));
        var handler = new CheckInRedemptionEventHandler(rewards, redemptions, outbox, worker,
                installation, List.of(), clock);
        handler.handle(sampleNotification("red-sub", "sub-old", NOW));
        verify(redemptions, never()).recordAndIncrement(any(), any());

        // 3. Delayed redemption from before current binding activated is rejected.
        handler.handle(sampleNotification("red-old-ts", "sub-new", NOW.minusSeconds(30)));
        verify(redemptions, never()).recordAndIncrement(any(), any());
    }

    @Test
    void supportsMoreThan25RewardsInDiscordSelectMenusAndEmbedsAndIsolatesPromptCapacityPerGuild() {
        List<RewardChoice> choices = new ArrayList<>();
        List<ConfiguredRewardView> configured = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            String id = "rew-" + i;
            String title = "Check-In Reward " + i + " " + "X".repeat(30);
            choices.add(new RewardChoice(id, title, "100 pts", 5, 7, 1));
            configured.add(new ConfiguredRewardView(id, title, 5, 7, 1, false, true, false));
        }

        // Embeds split cleanly at 25 fields and respect Discord's 6,000-character total cap.
        var view = new SettingsView("111", UUID.randomUUID(), true, StreamerState.ACTIVE,
                new StreamerSummary(UUID.randomUUID(), "5001", "streamer_a", false, null, true),
                ChatStatus.READY, null, SubscriptionSyncStatus.ACTIVE, null,
                CatalogStatus.AVAILABLE, null, List.of(), configured);
        List<MessageEmbed> embeds = TwitchCheckInList.buildEmbeds(view);
        assertEquals(2, embeds.size());
        assertEquals(25, embeds.get(0).getFields().size());
        assertEquals(10, embeds.get(1).getFields().size());
        int totalLength = embeds.stream().mapToInt(MessageEmbed::getLength).sum();
        assertTrue(totalLength <= MessageEmbed.EMBED_MAX_LENGTH_BOT, "Total embed length: " + totalLength);

        // Select prompts split across 2 ActionRows so all 35 rewards are reachable in Discord.
        var handler = new TwitchCheckInInteractionHandler(
                mock(CheckInRewardHandler.class), Runnable::run, Clock.fixed(NOW, ZoneOffset.UTC));
        var rows = handler.createSelectPrompt(Action.EDIT, "111", "101",
                UUID.randomUUID(), UUID.randomUUID(), choices, "Choose reward");
        assertEquals(2, rows.size());
        var menu1 = (StringSelectMenu) rows.get(0).getComponents().getFirst();
        var menu2 = (StringSelectMenu) rows.get(1).getComponents().getFirst();
        assertEquals(25, menu1.getOptions().size());
        assertEquals(10, menu2.getOptions().size());
        assertEquals("rew-35", menu2.getOptions().getLast().getValue());

        // Exhausting prompts from guild 999 cannot block guild 111.
        for (int actor = 1; actor <= 40; actor++) {
            handler.createSelectPrompt(Action.ADD, "999", "actor-" + actor,
                    UUID.randomUUID(), UUID.randomUUID(), choices.subList(0, 1), "Choose");
        }
        var guild111Rows = handler.createSelectPrompt(Action.ADD, "111", "101",
                UUID.randomUUID(), UUID.randomUUID(), choices.subList(0, 1), "Choose");
        assertFalse(guild111Rows.isEmpty());
    }

    private static InstallationConfigurationService mockInstallation(String clientId) {
        var installation = mock(InstallationConfigurationService.class);
        when(installation.twitchEventSubSettings()).thenReturn(new TwitchEventSubSettings(
                true, clientId, "secret", "https://example.com/api/webhooks/twitch", "wh-secret", 1L));
        return installation;
    }

    private static EventSubNotification sampleNotification(String redemptionId, String subscriptionId, Instant redeemedAt) {
        var event = JSON.readTree("""
                {
                  "id": "%s",
                  "broadcaster_user_id": "5001",
                  "broadcaster_user_login": "streamer_one",
                  "user_id": "9001",
                  "user_login": "alice",
                  "user_name": "Alice",
                  "reward": { "id": "reward-1", "title": "Check In", "cost": 100 },
                  "redeemed_at": "%s"
                }
                """.formatted(redemptionId, redeemedAt));
        return new EventSubNotification("msg-" + redemptionId, NOW, subscriptionId,
                CheckInConstants.EVENT_REDEMPTION_ADD, "1",
                Map.of("broadcaster_user_id", "5001"), event);
    }
}
