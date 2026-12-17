package com.github.lucasskywalker64.twitch;

public interface StreamerLifecycleHook {
    default void deactivate(StreamerBinding binding) {
    }

    default void activate(StreamerBinding binding) {
    }
}
