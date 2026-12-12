package com.github.lucasskywalker64.guild;

import com.github.lucasskywalker64.guild.GuildConfigurationRepository.Membership;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class ConfiguredGuilds {

    private final GuildConfigurationRepository repository;
    private volatile Map<String, UUID> guildIds = Map.of();
    private final Map<String, UUID> removals = new ConcurrentHashMap<>();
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

    public void removed(String guildId) {
        var enrollment = guildIds.get(guildId);
        if (enrollment != null) removals.put(guildId, enrollment);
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
            guildIds = repository.active().stream()
                    .collect(Collectors.toUnmodifiableMap(Membership::getId, Membership::getEnrollment));
            removals.entrySet().removeIf(entry -> !entry.getValue().equals(guildIds.get(entry.getKey())));
            reloadRequired = false;
        } catch (RuntimeException failure) {
            // Remember enrollment IDs for leave events while disabling all dispatch.
            reloadRequired = true;
            throw failure;
        }
    }
}
