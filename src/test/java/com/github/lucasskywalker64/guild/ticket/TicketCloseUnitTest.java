package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TicketCloseUnitTest {

    private static final String GUILD_ID = "100";
    private static final String CHANNEL_ID = "700";
    private static final String OPENER_ID = "9001";

    @Test
    void closeUnansweredTicketReturnsStorageUnavailableWhenChannelLookupFails() {
        var tickets = mock(TicketRepository.class);
        var service = createService(tickets, Clock.fixed(Instant.parse("2026-12-21T12:00:00Z"), ZoneOffset.UTC));
        UUID ticketId = UUID.randomUUID();
        when(tickets.findChannelIdById(ticketId)).thenThrow(new QueryTimeoutException("db read timed out"));

        var outcome = service.closeUnansweredTicket(
                ticketId, "Inactivity", mock(TicketCloseGateway.class), mock(TranscriptCaptureGateway.class));

        assertInstanceOf(TicketService.CloseOutcome.StorageUnavailable.class, outcome);
        verify(tickets, never()).findGuildIdById(any());
        verify(tickets, never()).findByIdForUpdate(any());
    }

    @Test
    void captureKeepAliveStorageErrorRollsBackClosingAndReturnsStorageUnavailable() {
        var tickets = mock(TicketRepository.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var nowRef = new AtomicReference<>(start);
        var service = createService(tickets, mutableClock(nowRef));
        var config = sampleConfig();
        UUID ticketId = UUID.randomUUID();
        Instant leaseUntil = start.plus(TicketConstants.CLOSE_LEASE);

        var openTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.OPEN,
                UUID.randomUUID(), null, start, null, start, start, null, null,
                null, null, null, null, false, false, false, false, null, false);
        var closingTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.CLOSING,
                openTicket.correlationId(), leaseUntil, start, null, start, start, null, null,
                OPENER_ID, "Done", TicketStatus.OPEN, start, false, false, false, false, null, false);

        when(tickets.findActiveConfigurationForShare(GUILD_ID)).thenReturn(Optional.of(config));
        when(tickets.findByGuildAndChannelForUpdate(GUILD_ID, CHANNEL_ID)).thenReturn(Optional.of(openTicket));
        when(tickets.startClosing(any())).thenReturn(Optional.of(closingTicket));
        when(tickets.extendHeldCloseLease(eq(ticketId), eq(leaseUntil), any()))
                .thenThrow(new QueryTimeoutException("renewal timed out"));
        when(tickets.rollbackPreRetentionClose(ticketId, leaseUntil)).thenReturn(true);

        TranscriptCaptureGateway captureGateway = keepAliveCapture(keepAlive -> {
            nowRef.set(start.plus(Duration.ofSeconds(45)));
            assertFalse(keepAlive.getAsBoolean());
            return new TranscriptCaptureGateway.CaptureOutcome.Aborted();
        });

        var actor = new TicketCloseActor(OPENER_ID, false, false, Set.of(), true);
        var outcome = service.closeTicket(
                GUILD_ID, CHANNEL_ID, "Done", actor, mock(TicketCloseGateway.class), captureGateway);

        assertInstanceOf(TicketService.CloseOutcome.StorageUnavailable.class, outcome);
        verify(tickets).rollbackPreRetentionClose(ticketId, leaseUntil);
    }

    @Test
    void captureKeepAliveLeaseLossReturnsInProgressWithoutRollingBack() {
        var tickets = mock(TicketRepository.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var nowRef = new AtomicReference<>(start);
        var service = createService(tickets, mutableClock(nowRef));
        var config = sampleConfig();
        UUID ticketId = UUID.randomUUID();
        Instant leaseUntil = start.plus(TicketConstants.CLOSE_LEASE);

        var openTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.OPEN,
                UUID.randomUUID(), null, start, null, start, start, null, null,
                null, null, null, null, false, false, false, false, null, false);
        var closingTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.CLOSING,
                openTicket.correlationId(), leaseUntil, start, null, start, start, null, null,
                OPENER_ID, "Done", TicketStatus.OPEN, start, false, false, false, false, null, false);

        when(tickets.findActiveConfigurationForShare(GUILD_ID)).thenReturn(Optional.of(config));
        when(tickets.findByGuildAndChannelForUpdate(GUILD_ID, CHANNEL_ID)).thenReturn(Optional.of(openTicket));
        when(tickets.startClosing(any())).thenReturn(Optional.of(closingTicket));
        when(tickets.extendHeldCloseLease(eq(ticketId), eq(leaseUntil), any())).thenReturn(false);

        TranscriptCaptureGateway captureGateway = keepAliveCapture(keepAlive -> {
            nowRef.set(start.plus(Duration.ofSeconds(45)));
            assertFalse(keepAlive.getAsBoolean());
            return new TranscriptCaptureGateway.CaptureOutcome.Aborted();
        });

        var actor = new TicketCloseActor(OPENER_ID, false, false, Set.of(), true);
        var outcome = service.closeTicket(
                GUILD_ID, CHANNEL_ID, "Done", actor, mock(TicketCloseGateway.class), captureGateway);

        assertInstanceOf(TicketService.CloseOutcome.InProgress.class, outcome);
        verify(tickets, never()).rollbackPreRetentionClose(any(), any());
    }

    @Test
    void closeUnansweredTicketDoesNotTakeOverExpiredManualClose() {
        var tickets = mock(TicketRepository.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var service = createService(tickets, Clock.fixed(start, ZoneOffset.UTC));
        UUID ticketId = UUID.randomUUID();
        var manualClosing = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.CLOSING,
                UUID.randomUUID(), start.minusSeconds(120), start.minus(Duration.ofHours(73)),
                start.minus(Duration.ofHours(1)), null, start.minusSeconds(180), null, null,
                "9003", "Staff closing", TicketStatus.PENDING, start.minusSeconds(180),
                false, false, false, false, null, false);

        when(tickets.findChannelIdById(ticketId)).thenReturn(Optional.of(CHANNEL_ID));
        when(tickets.findGuildIdById(ticketId)).thenReturn(Optional.of(GUILD_ID));
        when(tickets.findActiveConfigurationForShare(GUILD_ID)).thenReturn(Optional.of(sampleConfig()));
        when(tickets.findByIdForUpdate(ticketId)).thenReturn(Optional.of(manualClosing));

        var outcome = service.closeUnansweredTicket(
                ticketId, mock(TicketCloseGateway.class), mock(TranscriptCaptureGateway.class));

        assertInstanceOf(TicketService.CloseOutcome.InProgress.class, outcome);
        verify(tickets, never()).renewCloseLease(any(), any(), any());
    }

    @Test
    void historyReconciliationStorageFailureRollsBackWithoutRetainingOrDeleting() {
        var tickets = mock(TicketRepository.class);
        Instant start = Instant.parse("2026-12-21T12:00:00Z");
        var service = createService(tickets, Clock.fixed(start, ZoneOffset.UTC));
        UUID ticketId = UUID.randomUUID();
        Instant leaseUntil = start.plus(TicketConstants.CLOSE_LEASE);
        var pendingTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.PENDING,
                UUID.randomUUID(), null, start.minus(Duration.ofHours(72)), start, null, null, null, null,
                null, null, null, null, false, false, false, false, null, false);
        var closingTicket = new TicketRecord(
                ticketId, GUILD_ID, 1, OPENER_ID, CHANNEL_ID, TicketStatus.CLOSING,
                pendingTicket.correlationId(), leaseUntil, pendingTicket.createdAt(), start, null, start, null, null,
                null, TicketConstants.AUTO_CLOSE_REASON, TicketStatus.PENDING, start,
                false, false, false, false, null, false);

        when(tickets.findChannelIdById(ticketId)).thenReturn(Optional.of(CHANNEL_ID));
        when(tickets.findGuildIdById(ticketId)).thenReturn(Optional.of(GUILD_ID));
        when(tickets.findActiveConfigurationForShare(GUILD_ID)).thenReturn(Optional.of(sampleConfig()));
        when(tickets.findByIdForUpdate(ticketId)).thenReturn(Optional.of(pendingTicket));
        when(tickets.startClosing(any())).thenReturn(Optional.of(closingTicket));
        when(tickets.reopenPreRetentionAutoClose(eq(ticketId), eq(leaseUntil), any()))
                .thenThrow(new QueryTimeoutException("reopen timed out"));
        when(tickets.rollbackPreRetentionClose(ticketId, leaseUntil)).thenReturn(true);

        var closeGateway = mock(TicketCloseGateway.class);
        TranscriptCaptureGateway captureGateway = (_, _, _, _) -> new TranscriptCaptureGateway.CaptureOutcome.Captured(
                "ticket-1", "300", "999",
                java.util.List.of(new com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Message(
                        "2001", OPENER_ID, "Opener", null, false, start.minusSeconds(30), null,
                        com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ContentFormat.MARKDOWN,
                        "I replied offline", com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions.EMPTY,
                        null, java.util.List.of(), java.util.List.of(), null)),
                Set.of());

        var outcome = service.closeUnansweredTicket(ticketId, closeGateway, captureGateway);

        assertInstanceOf(TicketService.CloseOutcome.StorageUnavailable.class, outcome);
        verify(tickets).rollbackPreRetentionClose(ticketId, leaseUntil);
        verify(closeGateway, never()).deleteTicketChannel(any());
    }

    @SuppressWarnings("unchecked")
    private static TicketService createService(TicketRepository tickets, Clock clock) {
        var configuredGuilds = mock(ConfiguredGuilds.class);
        when(configuredGuilds.contains(GUILD_ID)).thenReturn(true);
        ObjectProvider<TicketCloseAttachmentHook> attachmentHookProvider = mock(ObjectProvider.class);
        when(attachmentHookProvider.getIfAvailable(any()))
                .thenReturn((_, _, _, _, _) -> TicketCloseAttachmentHook.ArchiveResult.COMPLETED);
        PlatformTransactionManager txManager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {}

            @Override
            protected void doCommit(DefaultTransactionStatus status) {}

            @Override
            protected void doRollback(DefaultTransactionStatus status) {}
        };
        return new TicketService(
                tickets,
                configuredGuilds,
                mock(TranscriptService.class),
                mock(InstallationConfigurationService.class),
                attachmentHookProvider,
                txManager,
                clock);
    }

    private static TicketConfiguration sampleConfig() {
        return new TicketConfiguration(GUILD_ID, "400", "500", "600", 3, 72, null, null, null, 1);
    }

    private static Clock mutableClock(AtomicReference<Instant> nowRef) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };
    }

    private static TranscriptCaptureGateway keepAliveCapture(
            java.util.function.Function<BooleanSupplier, TranscriptCaptureGateway.CaptureOutcome> handler) {
        return new TranscriptCaptureGateway() {
            @Override
            public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                          @Nullable Instant cutoffAt) {
                throw new AssertionError("Expected 5-arg capture with keepAlive");
            }

            @Override
            public CaptureOutcome capture(String guildId, String channelId, int ticketNumber,
                                          @Nullable Instant cutoffAt, BooleanSupplier keepAlive) {
                return handler.apply(keepAlive);
            }
        };
    }
}
