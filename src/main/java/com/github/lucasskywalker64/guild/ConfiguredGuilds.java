package com.github.lucasskywalker64.guild;

import com.github.lucasskywalker64.guild.GuildConfigurationRepository.Membership;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class ConfiguredGuilds {

    private final GuildConfigurationRepository repository;
    private volatile Map<String, Membership> guilds = Map.of();
    private final Map<String, Boolean> membership = new ConcurrentHashMap<>();
    private volatile boolean reloadRequired;

    public ConfiguredGuilds(GuildConfigurationRepository repository) {
        this.repository = repository;
        refresh();
    }

    public boolean contains(String guildId) {
        return enrollment(guildId) != null;
    }

    public @Nullable UUID enrollment(String guildId) {
        if (reloadRequired || !Boolean.TRUE.equals(membership.get(guildId))) return null;
        var guild = guilds.get(guildId);
        return guild == null ? null : guild.enrollment();
    }

    public boolean missing(String guildId) {
        return Boolean.FALSE.equals(membership.get(guildId));
    }

    // Membership is independent of enrollment. An invitation can precede the database commit.
    public @Nullable Boolean membership(String guildId, boolean installed) {
        return membership.put(guildId, installed);
    }

    public void resetMembership() {
        membership.clear();
    }

    public void unavailable(String guildId) {
        membership.remove(guildId);
    }

    public boolean reloadRequired() {
        return reloadRequired;
    }

    public Map<String, Membership> snapshot() {
        return guilds;
    }

    // Blocking: call outside gateway callbacks, after configuration transactions commit.
    public synchronized void refresh() {
        try {
            guilds = repository.active().stream()
                    .collect(Collectors.toUnmodifiableMap(Membership::id, guild -> guild));
            reloadRequired = false;
        } catch (RuntimeException failure) {
            reloadRequired = true;
            throw failure;
        }
    }
}
