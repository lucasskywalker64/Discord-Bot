package com.github.lucasskywalker64.guild;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.NativeQuery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GuildConfigurationRepository extends JpaRepository<GuildConfiguration, String> {
    interface Membership {
        String getId();
        UUID getEnrollment();
    }

    @NativeQuery("""
            SELECT guild_id AS id, enrollment FROM guild_configuration
            JOIN guild_claim USING (guild_id) WHERE state='ACTIVE'
            """)
    List<Membership> active();

    @NativeQuery("""
            SELECT g.* FROM guild_configuration g JOIN guild_claim c USING (guild_id)
            JOIN dashboard_account a ON a.id=c.account_id
            WHERE g.guild_id=:guildId AND c.state='ACTIVE' AND a.discord_id=:actor AND c.enrollment=:enrollment
            FOR UPDATE OF g, c, a
            """)
    Optional<GuildConfiguration> owned(String guildId, String actor, UUID enrollment);
}
