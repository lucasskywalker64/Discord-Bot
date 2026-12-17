package com.github.lucasskywalker64.twitch;

/**
 * Extension seam for streamer-scoped provider subscriptions and background work.
 *
 * <p>Implementations must be idempotent per {@link StreamerBinding#bindingId()}: durable retries may
 * invoke {@link #activate(StreamerBinding)} or {@link #deactivate(StreamerBinding)} more than once for
 * the same binding after partial failures or interruptions. {@link #deactivate(StreamerBinding)} must
 * also clean up safely when called for a binding whose activation only partially completed.
 */
public interface StreamerLifecycleHook {
    default void deactivate(StreamerBinding binding) {
    }

    default void activate(StreamerBinding binding) {
    }
}
