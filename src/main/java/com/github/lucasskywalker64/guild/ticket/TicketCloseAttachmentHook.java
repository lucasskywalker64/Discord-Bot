package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;
import org.jspecify.annotations.Nullable;

import java.util.function.BooleanSupplier;

@FunctionalInterface
public interface TicketCloseAttachmentHook {

    ArchiveResult archiveBeforeDeletion(
            TicketRecord ticket,
            TranscriptCaptureGateway.CaptureOutcome.@Nullable Captured captured,
            TranscriptCaptureGateway captureGateway,
            BooleanSupplier keepAlive
    );

    enum ArchiveResult {
        COMPLETED,
        ABORTED
    }
}
