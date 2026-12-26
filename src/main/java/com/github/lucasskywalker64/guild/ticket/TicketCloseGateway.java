package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

public interface TicketCloseGateway {

    void logTicketClosed(String logChannelId, TicketRecord ticket,
                         @Nullable String transcriptUrl, boolean channelAlreadyDeleted);

    void sendOpenerCloseDm(TicketRecord ticket, @Nullable String transcriptUrl, boolean channelAlreadyDeleted);

    ChannelDeleteResult deleteTicketChannel(String channelId);

    sealed interface ChannelDeleteResult {
        record Deleted() implements ChannelDeleteResult {}

        record AlreadyAbsent() implements ChannelDeleteResult {}

        record MissingPermissions() implements ChannelDeleteResult {}

        record Unavailable() implements ChannelDeleteResult {}
    }
}
