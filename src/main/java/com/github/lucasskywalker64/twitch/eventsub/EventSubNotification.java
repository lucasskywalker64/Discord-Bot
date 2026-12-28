package com.github.lucasskywalker64.twitch.eventsub;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

public record EventSubNotification(
        String messageId,
        Instant messageTimestamp,
        String subscriptionId,
        String subscriptionType,
        String subscriptionVersion,
        Map<String, String> condition,
        JsonNode event
) {
    public EventSubNotification {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(messageTimestamp, "messageTimestamp");
        Objects.requireNonNull(subscriptionId, "subscriptionId");
        Objects.requireNonNull(subscriptionType, "subscriptionType");
        Objects.requireNonNull(subscriptionVersion, "subscriptionVersion");
        condition = Map.copyOf(condition);
        Objects.requireNonNull(event, "event");
    }
}
