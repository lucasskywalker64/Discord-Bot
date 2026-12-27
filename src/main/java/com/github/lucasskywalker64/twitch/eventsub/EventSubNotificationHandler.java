package com.github.lucasskywalker64.twitch.eventsub;

public interface EventSubNotificationHandler {

    boolean supports(String subscriptionType);

    void handle(EventSubNotification notification);
}
