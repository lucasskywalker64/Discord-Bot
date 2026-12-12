package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static com.github.lucasskywalker64.dashboard.GuildEnrollments.conflict;

@Service
public class GuildReleases {
    private final GuildEnrollments guilds;
    private final DiscordGuilds discord;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final DashboardAccountRepository accounts;

    GuildReleases(GuildEnrollments guilds, DiscordGuilds discord, JdbcTemplate db, TransactionTemplate tx,
                  Clock clock, DashboardAccountRepository accounts) {
        this.guilds = guilds;
        this.discord = discord;
        this.db = db;
        this.tx = tx;
        this.clock = clock;
        this.accounts = accounts;
    }

    record ProofTarget(String guild, UUID enrollment, @Nullable UUID request) {}
    record Request(UUID id, String guild, String status, @Nullable String reason) {}
    public record Review(UUID id, String guild, String requesterDiscord, String enrolledDiscord) {}

    List<Request> requests(Principal user) {
        return db.query("""
                SELECT id,guild_id,status,CASE WHEN status='REJECTED' THEN reason END
                FROM guild_release WHERE requester=? AND login_version=? ORDER BY requested_at DESC
                """, (rs, _) -> new Request(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getString(4)), user.accountId(), user.loginVersion());
    }

    public List<Review> pending() {
        return db.query("""
                SELECT r.id,r.guild_id,r.requester_discord,a.discord_id FROM guild_release r
                JOIN guild_claim c USING(enrollment) JOIN dashboard_account a ON a.id=c.account_id
                JOIN dashboard_account b ON b.id=r.requester AND b.discord_login_version=r.login_version
                WHERE r.status='PENDING' AND c.state IN ('ACTIVE','SUSPENDED') ORDER BY r.requested_at
                """, (rs, _) -> new Review(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4)));
    }

    ProofTarget request(Principal user, String guild) {
        return db.query("""
                SELECT enrollment FROM guild_claim JOIN session_guild USING(guild_id)
                WHERE session_id=? AND guild_id=? AND account_id<>? AND state IN ('ACTIVE','SUSPENDED')
                """, (rs, _) -> new ProofTarget(guild, rs.getObject(1, UUID.class), null),
                user.sessionId(), guild, user.accountId()).stream().findFirst().orElseThrow(GuildEnrollments::conflict);
    }

    ProofTarget approved(Principal user, UUID request) {
        return db.query("""
                SELECT guild_id,enrollment FROM guild_release
                WHERE id=? AND requester=? AND login_version=? AND status='APPROVED'
                """, (rs, _) -> new ProofTarget(rs.getString(1), rs.getObject(2, UUID.class), request),
                request, user.accountId(), user.loginVersion()).stream().findFirst().orElseThrow(GuildEnrollments::conflict);
    }

    void prove(Principal user, ProofTarget target) {
        tx.executeWithoutResult(_ -> {
            lockAccounts(user.accountId(), target.enrollment());
            guilds.lock(user);
            UUID holder = holder(target.enrollment());
            if (holder.equals(user.accountId())) throw conflict();
            if (target.request() == null) {
                db.update("""
                        INSERT INTO guild_release(enrollment,guild_id,requester,requester_discord,login_version,
                                                  requested_at,status) VALUES (?,?,?,?,?,?,'PENDING')
                        ON CONFLICT DO NOTHING
                        """, target.enrollment(), target.guild(), user.accountId(), user.discord().id(),
                        user.loginVersion(), Timestamp.from(clock.instant()));
            } else {
                if (db.update("""
                        UPDATE guild_release SET status='RELEASING' WHERE id=? AND status='APPROVED'
                        AND enrollment=? AND requester=? AND login_version=?
                        """, target.request(), target.enrollment(), user.accountId(), user.loginVersion()) != 1) {
                    throw conflict();
                }
                release(holder, target.enrollment());
            }
        });
        if (target.request() != null) guilds.refresh();
    }

    public void review(UUID id, boolean approve, String reason, String administrator) {
        var request = db.query("""
                SELECT r.guild_id,enrollment,requester,r.login_version,requester_discord,c.application_id
                FROM guild_release r JOIN guild_claim c USING(enrollment) WHERE id=? AND status='PENDING'
                """, (rs, _) -> new Pending(rs.getString(1), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4), rs.getString(5), rs.getString(6)), id)
                .stream().findFirst().orElseThrow(GuildEnrollments::conflict);
        String owner = approve ? discord.checkedOwner(request.guild(), request.application()) : null;
        if (owner != null && !owner.equals(request.discord())) throw conflict();
        String status = !approve ? "REJECTED" : owner == null ? "APPROVED" : "RELEASING";
        tx.executeWithoutResult(_ -> {
            lockAccounts(request.requester(), request.enrollment());
            var requester = accounts.lock(request.requester()).orElseThrow();
            if (requester.loginVersion != request.version()) throw conflict();
            UUID holder = holder(request.enrollment());
            if (db.update("""
                    UPDATE guild_release SET status=?,reason=?,reviewer=?,reviewed_at=? WHERE id=? AND status='PENDING'
                    """, status, reason, administrator, Timestamp.from(clock.instant()), id) != 1) throw conflict();
            if (owner != null) release(holder, request.enrollment());
        });
        if (owner != null) guilds.refresh();
    }

    private void lockAccounts(UUID requester, UUID enrollment) {
        // Reciprocal requests must take both account locks in the same order, before locking the claim.
        var ids = db.queryForList("""
                SELECT id FROM dashboard_account
                WHERE id=? OR id=(SELECT account_id FROM guild_claim WHERE enrollment=?)
                ORDER BY id FOR UPDATE
                """, UUID.class, requester, enrollment);
        if (ids.size() != 2) throw conflict();
    }

    private UUID holder(UUID enrollment) {
        return db.query("""
                SELECT account_id FROM guild_claim WHERE enrollment=? AND state IN ('ACTIVE','SUSPENDED') FOR UPDATE
                """,
                (rs, _) -> rs.getObject(1, UUID.class), enrollment)
                .stream().findFirst().orElseThrow(GuildEnrollments::conflict);
    }

    private void release(UUID account, UUID enrollment) {
        var current = guilds.claims(account).current();
        if (current == null || !current.enrollment().equals(enrollment) || current.state().equals("LEAVING")) {
            throw conflict();
        }
        guilds.leave(account, current, null, "RELEASE");
    }

    private record Pending(String guild, UUID enrollment, UUID requester, long version, String discord,
                           String application) {}
}
