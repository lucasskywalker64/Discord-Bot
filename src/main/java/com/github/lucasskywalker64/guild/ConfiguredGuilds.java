package com.github.lucasskywalker64.guild;

import com.github.lucasskywalker64.guild.GuildConfigurationRepository.Membership;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class ConfiguredGuilds {

    private final GuildConfigurationRepository repository;
    private volatile Map<String, UUID> guildIds = Map.of();
    private final Map<String, UUID> removals = new ConcurrentHashMap<>();
    private final Set<Activation> activations = new HashSet<>();
    private volatile boolean reloadRequired;

    public ConfiguredGuilds(GuildConfigurationRepository repository) {
        this.repository = repository;
        refresh();
    }

    public boolean contains(String guildId) {
        return enrollment(guildId) != null;
    }

    public @Nullable UUID enrollment(String guildId) {
        var id = guildIds.get(guildId);
        return !reloadRequired && id != null && !id.equals(removals.get(guildId)) ? id : null;
    }

    // Cover the time between Discord's membership check and publication of the committed route.
    // Gateway callbacks share only this in-memory lock, never the lock around the database reload.
    public Activation watch(String guild, UUID enrollment) {
        synchronized (activations) {
            var activation = new Activation(guild, enrollment);
            activations.add(activation);
            return activation;
        }
    }

    public final class Activation implements AutoCloseable {
        private final String guild;
        private final UUID enrollment;
        private boolean removed;
        private boolean committed;

        private Activation(String guild, UUID enrollment) {
            this.guild = guild;
            this.enrollment = enrollment;
        }

        public void committed() {
            synchronized (activations) {
                committed = true;
                if (removed) removals.put(guild, enrollment);
            }
        }

        @Override
        public void close() {
            synchronized (activations) {
                if (!committed) activations.remove(this);
            }
        }
    }

    public boolean removed(String guildId) {
        synchronized (activations) {
            var enrollment = guildIds.get(guildId);
            for (var activation : activations) {
                if (activation.guild.equals(guildId)) {
                    activation.removed = true;
                    if (activation.committed) enrollment = activation.enrollment;
                }
            }
            return enrollment != null && !enrollment.equals(removals.put(guildId, enrollment));
        }
    }

    public Map<String, UUID> removals() {
        return Map.copyOf(removals);
    }

    public boolean reloadRequired() {
        return reloadRequired;
    }

    public Map<String, UUID> snapshot() {
        return guildIds;
    }

    // Blocking: call outside gateway callbacks, after configuration transactions commit.
    public synchronized void refresh() {
        try {
            var next = repository.active().stream()
                    .collect(Collectors.toUnmodifiableMap(Membership::getId, Membership::getEnrollment));
            synchronized (activations) {
                for (var activation : activations) {
                    if (activation.removed && activation.enrollment.equals(next.get(activation.guild))) {
                        removals.put(activation.guild, activation.enrollment);
                    }
                }
                guildIds = next;
                removals.entrySet().removeIf(entry -> !entry.getValue().equals(next.get(entry.getKey())));
                activations.removeIf(activation -> activation.committed);
                reloadRequired = false;
            }
        } catch (RuntimeException failure) {
            // Remember enrollment IDs for leave events while disabling all dispatch.
            reloadRequired = true;
            throw failure;
        }
    }
}
