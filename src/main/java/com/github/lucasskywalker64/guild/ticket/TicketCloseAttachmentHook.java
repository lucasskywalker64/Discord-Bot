package com.github.lucasskywalker64.guild.ticket;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptCaptureGateway;

@FunctionalInterface
public interface TicketCloseAttachmentHook {

    void archiveBeforeDeletion(TicketRecord ticket, TranscriptCaptureGateway.CaptureOutcome.Captured captured);
}
