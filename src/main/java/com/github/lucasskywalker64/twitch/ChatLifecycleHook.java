package com.github.lucasskywalker64.twitch;

import java.util.UUID;

/**
 * Extension seam for chat-scoped listeners or runtime state that must react when a chat assignment
 * is created, switched, or cleared.
 */
public interface ChatLifecycleHook {
    default void onCleared(ChatBinding previous) {
    }

    default void onAssigned(ChatBinding current) {
    }

    record ChatBinding(UUID assignmentId, UUID accountId, UUID streamerBindingId, ChatAssignments.ChatMode mode,
                       String twitchUserId, String twitchLogin, UUID grantId) {
    }
}
