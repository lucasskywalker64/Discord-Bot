package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchGrants;
import com.github.lucasskywalker64.twitch.TwitchGrants.TokenResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.ChannelMembersHttpResult;
import com.github.lucasskywalker64.twitch.TwitchHelixClient.VipMutationHttpResult;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.CheckInRedemptionContext;
import com.github.lucasskywalker64.twitch.checkin.CheckInRedemptionHook.PostAction;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.ActiveStreamerAuth;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.GrantTask;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.ManagedVipRecord;
import com.github.lucasskywalker64.twitch.checkin.TwitchVipRepository.RemovalPermit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TwitchVipLifecycleUnitTest {

    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    @Test
    void formatsProductionVipEarnedMessageWithSingularPluralAndLengthCap() {
        assertEquals("@Alice has reached 5 Daily Check-In redeems and earned VIP for 7 days!",
                CheckInConstants.formatVipEarnedMessage("Alice", "Daily Check-In", 5, 7));
        assertEquals("@Alice has reached 1 Daily Check-In redeems and earned VIP for 1 day!",
                CheckInConstants.formatVipEarnedMessage("Alice", "Daily Check-In", 1, 1));

        String truncated = CheckInConstants.formatVipEarnedMessage("Alice", "R".repeat(600), 10, 3);
        assertTrue(truncated.length() <= CheckInConstants.MAX_CHAT_MESSAGE_LENGTH);
        assertTrue(truncated.startsWith("@Alice has reached 10 "));
        assertTrue(truncated.endsWith("... redeems and earned VIP for 3 days!"));
    }

    @Test
    void hookSkipsDisabledNonMultipleAndBroadcasterButPersistsQualifyingRedemption() {
        var repo = mock(TwitchVipRepository.class);
        var worker = mock(TwitchVipWorker.class);
        var hook = new TwitchVipRedemptionHook(repo, worker, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();

        // VIP disabled -> DefaultReply
        assertInstanceOf(PostAction.DefaultReply.class, hook.onCheckInCounted(new CheckInRedemptionContext(
                "r-disabled", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                false, 5, 7, "u1", "alice", "Alice", 5, NOW)));
        // Non-multiple -> DefaultReply
        assertInstanceOf(PostAction.DefaultReply.class, hook.onCheckInCounted(new CheckInRedemptionContext(
                "r-nonmult", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                true, 5, 7, "u1", "alice", "Alice", 4, NOW)));
        // Broadcaster -> DefaultReply
        assertInstanceOf(PostAction.DefaultReply.class, hook.onCheckInCounted(new CheckInRedemptionContext(
                "r-broadcaster", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                true, 5, 7, "5001", "streamer", "Streamer", 5, NOW)));

        verify(repo, never()).insertPendingTaskIfAbsent(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), any());

        // Qualifying non-broadcaster redemption -> persists pending intent and returns Handled
        when(repo.insertPendingTaskIfAbsent(eq("r-ok"), eq(accountId), eq(bindingId), eq(chatId),
                eq("5001"), eq("rew-1"), eq("Check In"), eq("u1"), eq("Alice"), eq(5), eq(7), eq(NOW)))
                .thenReturn(true);
        assertInstanceOf(PostAction.Handled.class, hook.onCheckInCounted(new CheckInRedemptionContext(
                "r-ok", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                true, 5, 7, "u1", "alice", "Alice", 5, NOW)));
        verify(worker).triggerAsync();
    }

    @Test
    void uncertainGrantAdoptsOnlyWhenPrecheckConfirmedNotVipAndFollowUpConfirmsVip() {
        var repo = mock(TwitchVipRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var outboxWorker = mock(TwitchChatOutboxWorker.class);
        var installation = mockInstallation();
        var grants = mock(TwitchGrants.class);
        var helix = mock(TwitchHelixClient.class);
        var txManager = mockTxManager();
        Clock clock = Clock.fixed(NOW.plusSeconds(10), ZoneOffset.UTC);

        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        Set<String> scopes = Set.copyOf(TwitchCapability.primaryStreamerScopes());
        var activeStreamer = new ActiveStreamerAuth(
                bindingId, accountId, "5001", grantId, "client-1", scopes, TwitchGrants.Status.ACTIVE);

        when(repo.findDueReconciliations(any(), anyInt())).thenReturn(List.of());
        when(repo.claimDueExpirations(any(), any(), anyInt())).thenReturn(List.of());
        when(repo.findActiveStreamerByBroadcaster("5001")).thenReturn(Optional.of(activeStreamer));
        when(grants.accessToken(grantId)).thenReturn(new TokenResult.Available("client-1", "tok-1", scopes));

        // 1. Valid UNCERTAIN_GRANT with precheckNotVip=true + follow-up confirms VIP -> adopts ownership!
        var validUncertain = new GrantTask("red-uncertain", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                "u1", "Alice", 5, 7, TwitchVipRepository.TASK_UNCERTAIN_GRANT, true, NOW, true, 1, NOW);
        when(repo.claimDueTasks(any(), any(), anyInt())).thenReturn(List.of(validUncertain));
        when(helix.getChannelVips(eq("client-1"), eq("tok-1"), eq("5001"), eq(List.of("u1")), any()))
                .thenReturn(new ChannelMembersHttpResult.Ok(Set.of("u1")));

        var worker = new TwitchVipWorker(repo, outbox, outboxWorker, installation, grants, helix,
                Runnable::run, txManager, clock);
        worker.processOnce();

        verify(repo).upsertGrantedVip(eq("5001"), eq("u1"), eq("Alice"),
                eq(NOW), eq(NOW.plus(Duration.ofDays(7))), eq(NOW.plusSeconds(10)));
        verify(repo).markTaskTerminal(eq("red-uncertain"), eq(TwitchVipRepository.TASK_COMPLETED),
                eq(null), eq(null), eq(true), eq(NOW.plusSeconds(10)));
        verify(helix, never()).addChannelVip(any(), any(), any(), any(), any());
        verify(outbox, never()).enqueue(any(), any(), any(), any(), any(), any(), any(), any());

        // 2. UNCERTAIN_GRANT without precheckNotVip=true -> MUST NOT adopt; resets to PENDING instead.
        var unverified = new GrantTask("red-unverified", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                "u2", "Bob", 5, 7, TwitchVipRepository.TASK_UNCERTAIN_GRANT, false, null, true, 1, NOW);
        when(repo.claimDueTasks(any(), any(), anyInt())).thenReturn(List.of(unverified));
        worker.processOnce();

        verify(repo, never()).upsertGrantedVip(eq("5001"), eq("u2"), any(), any(), any(), any());
        verify(repo).resetToPendingAndRetry(eq("red-unverified"), eq(1), eq(NOW.plusSeconds(10)),
                eq(null), eq(null), eq(false), eq(NOW.plusSeconds(10)));
    }

    @Test
    void permanentFailureReportsDashboardErrorSendsOrdinaryReplyOnceAndSkipsBacklog() {
        var repo = mock(TwitchVipRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var outboxWorker = mock(TwitchChatOutboxWorker.class);
        var installation = mockInstallation();
        var grants = mock(TwitchGrants.class);
        var helix = mock(TwitchHelixClient.class);
        var txManager = mockTxManager();
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        UUID accountId = UUID.randomUUID();
        UUID bindingId = UUID.randomUUID();
        UUID grantId = UUID.randomUUID();
        UUID chatId = UUID.randomUUID();
        Set<String> scopes = Set.copyOf(TwitchCapability.primaryStreamerScopes());
        var activeStreamer = new ActiveStreamerAuth(
                bindingId, accountId, "5001", grantId, "client-1", scopes, TwitchGrants.Status.ACTIVE);

        var task = new GrantTask("red-full", accountId, bindingId, chatId, "5001", "rew-1", "Check In",
                "u1", "Alice", 5, 7, TwitchVipRepository.TASK_PENDING, false, null, false, 0, NOW);
        when(repo.findDueReconciliations(any(), anyInt())).thenReturn(List.of());
        when(repo.claimDueExpirations(any(), any(), anyInt())).thenReturn(List.of());
        when(repo.claimDueTasks(any(), any(), anyInt())).thenReturn(List.of(task));
        when(repo.findActiveStreamerByBroadcaster("5001")).thenReturn(Optional.of(activeStreamer));
        when(repo.findManagedVip("5001", "u1")).thenReturn(Optional.empty());
        when(repo.markPrecheckUncertain("red-full", NOW, NOW)).thenReturn(true);
        when(grants.accessToken(grantId)).thenReturn(new TokenResult.Available("client-1", "tok-1", scopes));
        when(helix.getChannelVips(eq("client-1"), eq("tok-1"), eq("5001"), anyCollection(), any()))
                .thenReturn(new ChannelMembersHttpResult.Ok(Set.of()));
        when(helix.getChannelModerators(eq("client-1"), eq("tok-1"), eq("5001"), anyCollection(), any()))
                .thenReturn(new ChannelMembersHttpResult.Ok(Set.of()));
        when(helix.addChannelVip(eq("client-1"), eq("tok-1"), eq("5001"), eq("u1"), any()))
                .thenReturn(new VipMutationHttpResult.VipSlotsFull("broadcaster does not have any VIP slots available"));
        when(outbox.enqueue(eq("red-full"), eq(accountId), eq(bindingId), eq(chatId), eq("5001"),
                eq("@Alice has redeemed \"Check In\" 5 times!"), eq(NOW), any())).thenReturn(true);

        var worker = new TwitchVipWorker(repo, outbox, outboxWorker, installation, grants, helix,
                Runnable::run, txManager, clock);
        worker.processOnce();

        verify(repo).recordBroadcasterFailure("5001", TwitchVipRepository.FAILURE_VIP_SLOTS_FULL,
                TwitchVipWorker.MSG_VIP_SLOTS_FULL, NOW);
        verify(repo).markTaskTerminal("red-full", TwitchVipRepository.TASK_FAILED,
                TwitchVipRepository.FAILURE_VIP_SLOTS_FULL, TwitchVipWorker.MSG_VIP_SLOTS_FULL, true, NOW);
        verify(repo, never()).resetToPendingAndRetry(anyString(), anyInt(), any(), any(), any(), anyBoolean(), any());
        verify(outboxWorker).triggerAsync();
    }

    @Test
    void preRemovalRecheckPreservesConcurrentExtensionWithoutCallingTwitchDelete() {
        var repo = mock(TwitchVipRepository.class);
        var outbox = mock(TwitchChatOutboxRepository.class);
        var outboxWorker = mock(TwitchChatOutboxWorker.class);
        var installation = mockInstallation();
        var grants = mock(TwitchGrants.class);
        var helix = mock(TwitchHelixClient.class);
        var txManager = mockTxManager();
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        var expired = new ManagedVipRecord("5001", "u1", "Alice", TwitchVipRepository.VIP_ACTIVE,
                NOW.minus(Duration.ofDays(7)), NOW, 1, 0, null, null, null);
        when(repo.beginRemovalIfStillExpired(eq("5001"), eq("u1"), eq(NOW), any()))
                .thenReturn(new RemovalPermit.Extended());

        var worker = new TwitchVipWorker(repo, outbox, outboxWorker, installation, grants, helix,
                Runnable::run, txManager, clock);
        assertTrue(worker.expireVip(expired));
        verify(helix, never()).removeChannelVip(any(), any(), any(), any(), any());
    }

    private static InstallationConfigurationService mockInstallation() {
        var installation = mock(InstallationConfigurationService.class);
        when(installation.twitchOAuthSettings()).thenReturn(new TwitchOAuthSettings(
                true, "client-1", "secret-1", "https://example.com/oauth/twitch/callback", 1L));
        return installation;
    }

    private static PlatformTransactionManager mockTxManager() {
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return txManager;
    }
}
