package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.Action;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler.RewardChoice;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInList;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchEventSubSettings;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchChatSender;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.PostAction;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.CatalogStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ChatStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ConfiguredRewardView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerState;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.StreamerSummary;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatus;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.VipStatusView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.ActiveBroadcasterBinding;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.CheckInRewardRecord;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.GrantHealthRow;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardRepository.RedemptionSubscriptionRow;
import com.github.lucasskywalker64.twitch.checkin.TwitchChatOutboxRepository.OutboxEntry;
import com.github.lucasskywalker64.twitch.eventsub.EventSubNotification;
import com.github.lucasskywalker64.twitch.eventsub.EventSubSubscriptionRepository;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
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
        when(rewards.lockReward("5001", "reward-1"))
                .thenReturn(Optional.of(new CheckInRewardRecord(
                        "5001", "reward-1", "Check In", TrackingMode.CHECK_IN, true, 5, 7, 1, NOW, NOW)));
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

        // FIRST always uses ordinary chat. A delivery from before the switch to check-in counts
        // normally, but cannot trigger a check-in hook that was configured later.
        var hook = mock(CheckInRedemptionHook.class);
        var ordinaryHandler = new CheckInRedemptionEventHandler(rewards, redemptions, outbox, worker,
                installation, List.of(hook), clock);
        when(rewards.lockReward("5001", "reward-1"))
                .thenReturn(Optional.of(new CheckInRewardRecord(
                        "5001", "reward-1", "Check In", TrackingMode.FIRST, false, null, null, 2, NOW, NOW)));
        ordinaryHandler.handle(sampleNotification("red-first", "sub-1", NOW));
        verify(outbox).enqueue(eq("red-first"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice has redeemed \"Check In\" 5 times!"), eq(NOW), any());

        when(rewards.lockReward("5001", "reward-1"))
                .thenReturn(Optional.of(new CheckInRewardRecord(
                        "5001", "reward-1", "Check In", TrackingMode.CHECK_IN, true, 5, 7, 3, NOW, NOW.plusSeconds(1))));
        ordinaryHandler.handle(sampleNotification("red-late", "sub-1", NOW));
        verify(outbox).enqueue(eq("red-late"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice has redeemed \"Check In\" 5 times!"), eq(NOW), any());
        verify(hook, never()).onCheckInCounted(any());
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
        when(rewards.lockReward("5001", "reward-1"))
                .thenReturn(Optional.of(new CheckInRewardRecord(
                        "5001", "reward-1", "Check In", TrackingMode.CHECK_IN, true, 5, 7, 1, NOW, NOW)));
        when(redemptions.recordAndIncrement(any(), any())).thenReturn(OptionalInt.of(1));

        // 1. Twitch client ID replaced -> old grant client mismatch rejected (all other guards valid).
        var installationReplaced = mockInstallation("client-new");
        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId, NOW,
                        "client-old", Set.copyOf(TwitchCapability.primaryStreamerScopes()), TwitchGrants.Status.ACTIVE)));
        when(rewards.findRedemptionSubscription("5001"))
                .thenReturn(Optional.of(new RedemptionSubscriptionRow(true, "sub-1", "client-new")));
        var handlerReplaced = new CheckInRedemptionEventHandler(rewards, redemptions, outbox, worker,
                installationReplaced, List.of(), clock);
        handlerReplaced.handle(sampleNotification("red-client", "sub-1", NOW));
        verify(redemptions, never()).recordAndIncrement(any(), any());

        // 2. Stale subscription client ID rejected even when grant matches current client.
        when(rewards.lockActiveStreamerByBroadcaster("5001"))
                .thenReturn(Optional.of(new ActiveBroadcasterBinding(bindingId, accountId, grantId, NOW,
                        "client-new", Set.copyOf(TwitchCapability.primaryStreamerScopes()), TwitchGrants.Status.ACTIVE)));
        when(rewards.findRedemptionSubscription("5001"))
                .thenReturn(Optional.of(new RedemptionSubscriptionRow(true, "sub-1", "client-old")));
        handlerReplaced.handle(sampleNotification("red-sub-client", "sub-1", NOW));
        verify(redemptions, never()).recordAndIncrement(any(), any());

        // 3. Stale subscription ID from prior binding rejected (all other guards valid).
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

        // 4. Delayed redemption from before current binding activated is rejected (all other guards valid).
        handler.handle(sampleNotification("red-old-ts", "sub-new", NOW.minusSeconds(30)));
        verify(redemptions, never()).recordAndIncrement(any(), any());

        // Positive control: identical fixture with valid client, subscription ID, and timestamp IS counted.
        handler.handle(sampleNotification("red-valid", "sub-new", NOW));
        verify(redemptions).recordAndIncrement(any(), eq(NOW));
    }

    @Test
    void outboxWorkerIsolatesPerEntryRuntimeExceptions() {
        var repo = mock(TwitchChatOutboxRepository.class);
        var sender = mock(TwitchChatSender.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        var entry1 = new OutboxEntry(id1, "red-1", accountId, bindingId, chatId, "5001",
                "first", 0, NOW.plusSeconds(300));
        var entry2 = new OutboxEntry(id2, "red-2", accountId, bindingId, chatId, "5001",
                "second", 0, NOW.plusSeconds(300));
        when(repo.claimDue(any(), any(), eq(20))).thenReturn(List.of(entry1, entry2));
        when(sender.sendForBinding(accountId, bindingId, chatId, "first"))
                .thenThrow(new IllegalStateException("simulated failure"));
        when(sender.sendForBinding(accountId, bindingId, chatId, "second"))
                .thenReturn(new TwitchChatSender.SendResult.Sent("msg-2", "5001", "5001"));

        var worker = new TwitchChatOutboxWorker(repo, sender, Runnable::run, txManager, clock);
        worker.processOnce();

        verify(repo).markSent(id2, NOW);
        verify(repo, never()).markSent(eq(id1), any());
    }

    @Test
    void reconcileDesiredSubscriptionsPaginatesWithoutDroppingHealthyStreamersBeyondFirstPage() {
        var rewards = mock(CheckInRewardRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var subscriptions = mock(EventSubSubscriptionRepository.class);
        var installation = mockInstallation("client-1");
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        Set<String> validScopes = Set.copyOf(TwitchCapability.primaryStreamerScopes());
        // Missing candidates paginated across 2 pages of size 2:
        // Page 1 has broadcaster 1001 (missing scope) and 1002 (eligible) -> cursor advances to "1002".
        // Page 2 has broadcaster 1003 (eligible) -> must be ensured desired!
        when(rewards.findMissingRedemptionSubCandidates("client-1", "", 2)).thenReturn(List.of(
                new GrantHealthRow("1001", "client-1", Set.of(), TwitchGrants.Status.ACTIVE),
                new GrantHealthRow("1002", "client-1", validScopes, TwitchGrants.Status.ACTIVE)));
        when(rewards.findMissingRedemptionSubCandidates("client-1", "1002", 2)).thenReturn(List.of(
                new GrantHealthRow("1003", "client-1", validScopes, TwitchGrants.Status.ACTIVE)));

        // Desired candidates paginated across 2 pages of size 2:
        // Page 1: 2001 (ineligible: no active link) and 2002 (healthy).
        // Page 2: 2003 (healthy, beyond page 1) -> must NOT be marked undesired!
        when(rewards.findDesiredRedemptionSubCandidates("", 2)).thenReturn(List.of(
                new GrantHealthRow("2001", null, Set.of(), null),
                new GrantHealthRow("2002", "client-1", validScopes, TwitchGrants.Status.ACTIVE)));
        when(rewards.findDesiredRedemptionSubCandidates("2002", 2)).thenReturn(List.of(
                new GrantHealthRow("2003", "client-1", validScopes, TwitchGrants.Status.ACTIVE)));

        var lifecycle = new CheckInRedemptionLifecycle(rewards, outbox, subscriptions, installation, txManager, clock);
        lifecycle.reconcileDesiredSubscriptions(2);

        verify(subscriptions, never()).ensureDesired(any(), any(), eq("1001"), any(), any());
        verify(subscriptions).ensureDesired(CheckInConstants.EVENT_REDEMPTION_ADD, CheckInConstants.EVENT_VERSION_1,
                "1002", Map.of("broadcaster_user_id", "1002"), NOW);
        verify(subscriptions).ensureDesired(CheckInConstants.EVENT_REDEMPTION_ADD, CheckInConstants.EVENT_VERSION_1,
                "1003", Map.of("broadcaster_user_id", "1003"), NOW);
        verify(subscriptions).markUndesired(CheckInConstants.EVENT_REDEMPTION_ADD,
                Map.of("broadcaster_user_id", "2001"), NOW);
        verify(subscriptions, never()).markUndesired(CheckInConstants.EVENT_REDEMPTION_ADD,
                Map.of("broadcaster_user_id", "2002"), NOW);
        verify(subscriptions, never()).markUndesired(CheckInConstants.EVENT_REDEMPTION_ADD,
                Map.of("broadcaster_user_id", "2003"), NOW);
    }

    @Test
    void reservesModalCapacityFor32DistinctPickersAndAllows10DigitInputs() {
        var handler = new TwitchCheckInInteractionHandler(
                mock(CheckInRewardHandler.class), Runnable::run, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID enrollment = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        var bigChoice = new RewardChoice("rew-big", "Big Reward", "100 pts",
                TrackingMode.CHECK_IN, true, 1_000_000_000, 1_000_000_000, 1);

        String lastCustomId = null;
        for (int actor = 1; actor <= 32; actor++) {
            var rows = handler.createSelectPrompt(Action.EDIT, TrackingMode.CHECK_IN, null, "111", "actor-" + actor,
                    enrollment, bindingId, List.of(bigChoice), "Choose");
            assertEquals(1, rows.size());
            lastCustomId = ((StringSelectMenu) rows.getFirst().getComponents().getFirst()).getCustomId();
        }

        // All 32 picker slots are full in guild 111, yet an existing picker can still open its modal.
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn("111");
        when(guild.getOwnerIdLong()).thenReturn(1L);
        var user = mock(User.class);
        when(user.getId()).thenReturn("actor-32");
        var member = mock(Member.class);
        when(member.hasPermission(Permission.ADMINISTRATOR)).thenReturn(true);
        var selectEvent = mock(StringSelectInteractionEvent.class);
        when(selectEvent.getComponentId()).thenReturn(lastCustomId);
        when(selectEvent.getGuild()).thenReturn(guild);
        when(selectEvent.getUser()).thenReturn(user);
        when(selectEvent.getMember()).thenReturn(member);
        when(selectEvent.getValues()).thenReturn(List.of("rew-big"));
        var modalAction = mock(ModalCallbackAction.class);
        when(selectEvent.replyModal(any(Modal.class))).thenReturn(modalAction);

        assertTrue(handler.handleStringSelect(selectEvent, enrollment));
        var modalCaptor = ArgumentCaptor.forClass(Modal.class);
        verify(selectEvent).replyModal(modalCaptor.capture());
        Modal modal = modalCaptor.getValue();
        List<TextInput> inputs = modal.getComponents().stream()
                .map(c -> (TextInput) ((Label) c).getChild())
                .toList();
        assertEquals(2, inputs.size());
        assertEquals(10, inputs.get(0).getMaxLength());
        assertEquals(10, inputs.get(1).getMaxLength());
        assertEquals("1000000000", inputs.get(0).getValue());
        assertEquals("1000000000", inputs.get(1).getValue());
    }

    @Test
    void supportsMoreThan25RewardsInDiscordSelectMenusAndEmbedsAndIsolatesPromptCapacityPerGuild() {
        List<RewardChoice> choices = new ArrayList<>();
        List<ConfiguredRewardView> configured = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            String id = "rew-" + i;
            String title = "Check-In Reward " + i + " " + "X".repeat(30);
            choices.add(new RewardChoice(id, title, "100 pts", TrackingMode.CHECK_IN, true, 5, 7, 1));
            configured.add(new ConfiguredRewardView(id, title, TrackingMode.CHECK_IN, true, 5, 7, 1, false, true, false));
        }

        // Embeds split cleanly at 25 fields and respect Discord's 6,000-character total cap.
        var view = new SettingsView("111", UUID.randomUUID(), true, StreamerState.ACTIVE,
                new StreamerSummary(UUID.randomUUID(), "5001", "streamer_a", false, null, true, true),
                ChatStatus.READY, null, SubscriptionSyncStatus.ACTIVE, null,
                CatalogStatus.AVAILABLE, null,
                new VipStatusView(VipStatus.READY, null, 0, 0, 0, null, null, null),
                List.of(), configured);
        List<MessageEmbed> embeds = TwitchCheckInList.buildEmbeds(view);
        assertEquals(2, embeds.size());
        assertEquals(25, embeds.get(0).getFields().size());
        assertEquals(10, embeds.get(1).getFields().size());
        int totalLength = embeds.stream().mapToInt(MessageEmbed::getLength).sum();
        assertTrue(totalLength <= MessageEmbed.EMBED_MAX_LENGTH_BOT, "Total embed length: " + totalLength);

        // Select prompts split across 2 ActionRows so all 35 rewards are reachable in Discord.
        var handler = new TwitchCheckInInteractionHandler(
                mock(CheckInRewardHandler.class), Runnable::run, Clock.fixed(NOW, ZoneOffset.UTC));
        var rows = handler.createSelectPrompt(Action.EDIT, TrackingMode.CHECK_IN, null, "111", "101",
                UUID.randomUUID(), UUID.randomUUID(), choices, "Choose reward");
        assertEquals(2, rows.size());
        var menu1 = (StringSelectMenu) rows.get(0).getComponents().getFirst();
        var menu2 = (StringSelectMenu) rows.get(1).getComponents().getFirst();
        assertEquals(25, menu1.getOptions().size());
        assertEquals(10, menu2.getOptions().size());
        assertEquals("rew-35", menu2.getOptions().getLast().getValue());

        // Exhausting prompts from guild 999 cannot block guild 111.
        for (int actor = 1; actor <= 40; actor++) {
            handler.createSelectPrompt(Action.ADD, TrackingMode.CHECK_IN, null, "999", "actor-" + actor,
                    UUID.randomUUID(), UUID.randomUUID(), choices.subList(0, 1), "Choose");
        }
        var guild111Rows = handler.createSelectPrompt(Action.ADD, TrackingMode.CHECK_IN, null, "111", "101",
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
