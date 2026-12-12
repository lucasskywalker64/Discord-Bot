package com.github.lucasskywalker64.guild;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.NativeQuery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GuildConfigurationRepository extends JpaRepository<GuildConfiguration, String> {
    record Membership(String id, UUID enrollment, UUID account, String discordId) {}

    @NativeQuery("""
            SELECT guild_id, enrollment, account_id, a.discord_id FROM guild_configuration
            JOIN guild_claim USING (guild_id) JOIN dashboard_account a ON a.id=account_id
            WHERE state='ACTIVE'
            """)
    List<Membership> active();

    @NativeQuery("SELECT id FROM dashboard_account WHERE discord_id=:actor FOR UPDATE")
    Optional<UUID> lockOwner(String actor);

    @NativeQuery("""
            SELECT g.* FROM guild_configuration g JOIN guild_claim c USING (guild_id)
            WHERE g.guild_id=:guildId AND c.state='ACTIVE' AND c.account_id=:account AND c.enrollment=:enrollment
            FOR UPDATE OF c, g
            """)
    Optional<GuildConfiguration> owned(String guildId, UUID account, UUID enrollment);
}
