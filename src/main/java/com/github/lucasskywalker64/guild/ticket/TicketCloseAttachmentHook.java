package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@FunctionalInterface
public interface TicketCloseAttachmentHook {

    ArchiveResult archiveBeforeDeletion(
            TicketRecord ticket,
            TranscriptCaptureGateway.CaptureOutcome.@Nullable Captured captured,
            TranscriptCaptureGateway captureGateway,
            BooleanSupplier keepAlive,
            Supplier<Instant> activeLease
    );

    enum ArchiveResult {
        COMPLETED,
        ABORTED
    }
}
