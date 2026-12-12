package com.github.lucasskywalker64.dashboard;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;

@Component
@EnableScheduling
class GuildProgress {
    private final GuildEnrollments guilds;
    private final DiscordGuilds discord;
    private final DashboardAccountRepository accounts;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;

    GuildProgress(GuildEnrollments guilds, DiscordGuilds discord, DashboardAccountRepository accounts,
                  JdbcTemplate db, TransactionTemplate tx, Clock clock) {
        this.guilds = guilds;
        this.discord = discord;
        this.accounts = accounts;
        this.db = db;
        this.tx = tx;
        this.clock = clock;
    }

    private record Work(UUID account, String guild, UUID enrollment, boolean leaving, boolean expired,
                        long version, int failures, long verification, String verifiedOwner, String application) {}

    // One worker owns outbound departures. Never hold a database lock during a Discord call.
    @Scheduled(fixedDelay = 1000)
    void resume() {
        guilds.reconcileRemovals();
        var now = Timestamp.from(clock.instant());
        var work = db.query("""
                SELECT account_id, guild_id, enrollment, state='LEAVING', deadline<=?, login_version, failures,
                       verification, verified_owner, application_id
                FROM guild_claim
                WHERE deadline<=? OR ((retry_at IS NULL OR retry_at<=?) AND
                    state IN ('LEAVING','RESERVED'))
                ORDER BY deadline NULLS LAST
                """, (rs, _) -> new Work(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getBoolean(4), rs.getBoolean(5), rs.getLong(6), rs.getInt(7), rs.getLong(8), rs.getString(9),
                rs.getString(10)),
                now, now, now);
        for (var item : work) {
            try {
                if (item.expired()) {
                    tx.executeWithoutResult(_ -> guilds.releaseReservation(item.account(), item.guild(),
                            item.enrollment(), "EXPIRED"));
                } else if (item.leaving()) {
                    depart(item);
                } else {
                    checkDestination(item);
                }
            } catch (RestClientException _) {
                retry(item, "DISCORD_UNAVAILABLE");
            }
        }
    }

    private void depart(Work item) {
        discord.leave(item.guild(), item.application());
        tx.executeWithoutResult(_ -> {
            accounts.lock(item.account()).orElseThrow();
            if (db.update("DELETE FROM guild_claim WHERE enrollment=? AND state='LEAVING'", item.enrollment()) == 1) {
                db.update("""
                        UPDATE guild_release SET status='RESOLVED'
                        WHERE enrollment=? AND status IN ('PENDING','APPROVED','RELEASING')
                        """, item.enrollment());
                guilds.audit(item.account(), item.guild(), null, "LEAVE", "COMPLETE");
                db.update("""
                        UPDATE guild_claim SET deadline=?,retry_at=NULL WHERE account_id=? AND state='RESERVED'
                        AND login_version=(SELECT discord_login_version FROM dashboard_account WHERE id=?)
                        AND deadline>?
                        """, guilds.deadline(), item.account(), item.account(), Timestamp.from(clock.instant()));
            }
        });
    }

    private void checkDestination(Work item) {
        try (var activation = guilds.watch(item.guild(), item.enrollment())) {
            String owner = discord.checkedOwner(item.guild(), item.application());
            if (owner == null) {
                retry(item, "INVITE_REQUIRED");
            } else if (activate(item, owner)) {
                guilds.publish(activation);
            }
        }
    }

    private boolean activate(Work item, String owner) {
        return Boolean.TRUE.equals(tx.execute(_ -> {
            var account = accounts.lock(item.account()).orElseThrow();
            var deadline = db.query("""
                    SELECT deadline FROM guild_claim WHERE enrollment=? AND state='RESERVED' AND verification=?
                    FOR UPDATE
                    """, (rs, _) -> rs.getTimestamp(1), item.enrollment(), item.verification()).stream().findFirst();
            if (deadline.isEmpty()) return false;
            if (!deadline.get().toInstant().isAfter(clock.instant())) {
                guilds.releaseReservation(item.account(), item.guild(), item.enrollment(), "EXPIRED");
                return false;
            }
            boolean needsProof = account.loginVersion != item.version();
            if (!owner.equals(account.discordId) && !(needsProof && owner.equals(item.verifiedOwner()))) {
                guilds.releaseReservation(item.account(), item.guild(), item.enrollment(), "OWNERSHIP_LOST");
                return false;
            }
            // A stalled departure must not hold a reservation after an ownership transfer.
            if (needsProof || guilds.claims(item.account()).current() != null) {
                db.update("""
                        UPDATE guild_claim SET retry_at=?, problem=NULL WHERE enrollment=? AND state='RESERVED'
                        """, Timestamp.from(clock.instant().plusSeconds(30)), item.enrollment());
                return false;
            }
            if (db.update("""
                    UPDATE guild_claim SET state='ACTIVE',deadline=NULL,retry_at=NULL,problem=NULL,failures=0
                    WHERE enrollment=? AND state='RESERVED' AND deadline>? AND login_version=?
                    """, item.enrollment(), Timestamp.from(clock.instant()), item.version()) == 1) {
                guilds.activate(item.account(), item.guild());
                return true;
            }
            return false;
        }));
    }

    private void retry(Work item, String reason) {
        long seconds = Math.min(300, 2L << Math.min(item.failures(), 8));
        db.update("""
                UPDATE guild_claim SET problem=?,retry_at=?,failures=failures+1
                WHERE enrollment=? AND state IN ('LEAVING','RESERVED') AND verification=?
                """, reason, Timestamp.from(clock.instant().plusSeconds(seconds)), item.enrollment(), item.verification());
    }
}
