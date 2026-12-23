package com.github.lucasskywalker64.guild.ticket;

import java.util.Optional;
import java.util.UUID;

public interface TicketDiscordGateway {

    boolean hasCategory(String categoryId);

    boolean hasSupportRole(String supportRoleId);

    boolean hasTextChannel(String channelId);

    Optional<String> findCorrelatedChannel(String categoryId, String channelName,
                                           UUID correlationId, String openerId);

    ChannelCreateResult createTicketChannel(String categoryId, String channelName,
                                            UUID correlationId, String openerId, String supportRoleId);

    IntroPostResult ensureIntroPosted(String channelId, String openerId, String supportRoleId, String introDescription);

    void deleteChannelBestEffort(String channelId);

    void logTicketCreated(String logChannelId, int ticketNumber, String openerId);

    sealed interface ChannelCreateResult {
        record Created(String channelId) implements ChannelCreateResult {}

        record DefiniteFailure(String message) implements ChannelCreateResult {}

        record AmbiguousFailure() implements ChannelCreateResult {}
    }

    sealed interface IntroPostResult {
        record Posted(boolean openerAlreadyMessaged) implements IntroPostResult {}

        record Failed() implements IntroPostResult {}
    }
}
