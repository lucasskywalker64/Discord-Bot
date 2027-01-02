package com.github.lucasskywalker64.guild;

import org.jspecify.annotations.Nullable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.NativeQuery;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GuildConfigurationRepository extends JpaRepository<GuildConfiguration, String> {
    record Membership(String id, UUID enrollment, UUID account, String discordId) {}

    record ClaimInfo(String guildId, UUID enrollment, String state, @Nullable String applicationId) {}

    record MemberCountTarget(String guildId, UUID enrollment, String channelId) {}

    @NativeQuery("""
            SELECT g.guild_id, c.enrollment, g.member_count_voice_channel_id
            FROM guild_configuration g
            JOIN guild_claim c USING (guild_id)
            WHERE c.state = 'ACTIVE'
              AND g.member_count_voice_channel_id IS NOT NULL
              AND g.guild_id > :afterGuildId
            ORDER BY g.guild_id
            LIMIT :limit
            """)
    List<MemberCountTarget> activeMemberCountTargets(String afterGuildId, int limit);

    @NativeQuery("""
            SELECT g.member_count_voice_channel_id
            FROM guild_configuration g
            JOIN guild_claim c USING (guild_id)
            WHERE g.guild_id = :guildId AND c.enrollment = :enrollment
              AND c.state = 'ACTIVE' AND g.member_count_voice_channel_id IS NOT NULL
            """)
    Optional<String> findActiveMemberCountChannel(String guildId, UUID enrollment);

    @NativeQuery("""
            SELECT guild_id, enrollment, account_id, a.discord_id FROM guild_configuration
            JOIN guild_claim USING (guild_id) JOIN dashboard_account a ON a.id=account_id
            WHERE state='ACTIVE'
            """)
    List<Membership> active();

    @NativeQuery("SELECT id FROM dashboard_account WHERE discord_id=:actor FOR UPDATE")
    Optional<UUID> lockOwner(String actor);

    @NativeQuery("""
            SELECT EXISTS (
                SELECT 1 FROM dashboard_account a
                JOIN dashboard_session s ON s.account_id=a.id
                WHERE a.id=:account AND a.discord_login_version=:loginVersion
                  AND s.id=:sessionId AND s.login_version=a.discord_login_version AND s.expires_at>:now
            )
            """)
    boolean hasActiveDashboardSession(UUID account, long loginVersion, String sessionId, Instant now);

    @NativeQuery("""
            SELECT a.id FROM dashboard_account a
            WHERE a.id=:account AND a.discord_login_version=:loginVersion
              AND EXISTS (
                  SELECT 1 FROM dashboard_session s
                  WHERE s.id=:sessionId AND s.account_id=a.id
                    AND s.login_version=a.discord_login_version AND s.expires_at>:now
              )
            FOR UPDATE OF a
            """)
    Optional<UUID> lockDashboardAccount(UUID account, long loginVersion, String sessionId, Instant now);

    @NativeQuery("""
            SELECT guild_id, enrollment, state, application_id
            FROM guild_claim
            WHERE account_id=:account AND guild_id=:guildId
            """)
    Optional<ClaimInfo> findClaim(UUID account, String guildId);

    @NativeQuery("""
            SELECT guild_id, enrollment, state, application_id
            FROM guild_claim
            WHERE account_id=:account AND guild_id=:guildId
            FOR UPDATE
            """)
    Optional<ClaimInfo> lockClaim(UUID account, String guildId);

    @NativeQuery("""
            SELECT application_id FROM guild_claim
            WHERE guild_id=:guildId AND enrollment=:enrollment AND state='ACTIVE'
            """)
    Optional<String> findActiveApplicationId(String guildId, UUID enrollment);

    @NativeQuery("""
            SELECT c.enrollment FROM guild_claim c JOIN guild_configuration g USING (guild_id)
            WHERE c.guild_id = :guildId AND c.enrollment = :enrollment AND c.state = 'ACTIVE'
            FOR UPDATE OF c, g
            """)
    Optional<UUID> lockActiveEnrollment(String guildId, UUID enrollment);

    @NativeQuery("""
            SELECT g.* FROM guild_configuration g JOIN guild_claim c USING (guild_id)
            WHERE g.guild_id=:guildId AND c.state='ACTIVE' AND c.account_id=:account AND c.enrollment=:enrollment
            FOR UPDATE OF c, g
            """)
    Optional<GuildConfiguration> owned(String guildId, UUID account, UUID enrollment);
}
