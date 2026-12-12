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
                        long version, int failures) {}

    // One worker owns outbound departures. Never hold a database lock during a Discord call.
    @Scheduled(fixedDelay = 1000)
    void resume() {
        guilds.reconcileRemovals();
        var now = Timestamp.from(clock.instant());
        var work = db.query("""
                SELECT account_id, guild_id, enrollment, state='LEAVING', deadline<=?, login_version, failures
                FROM guild_claim c JOIN dashboard_account a ON a.id=c.account_id
                WHERE deadline<=? OR ((retry_at IS NULL OR retry_at<=?) AND
                    (state='LEAVING' OR (state='RESERVED' AND login_version=a.discord_login_version)))
                ORDER BY deadline NULLS LAST
                """, (rs, _) -> new Work(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getBoolean(4), rs.getBoolean(5), rs.getLong(6), rs.getInt(7)), now, now, now);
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
        discord.leave(item.guild());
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
        String owner = discord.owner(item.guild());
        if (owner == null) {
            retry(item, "INVITE_REQUIRED");
            return;
        }
        boolean activated = Boolean.TRUE.equals(tx.execute(_ -> {
            var account = accounts.lock(item.account()).orElseThrow();
            if (account.loginVersion != item.version()) return false;
            if (!owner.equals(account.discordId)) {
                guilds.releaseReservation(item.account(), item.guild(), item.enrollment(), "OWNERSHIP_LOST");
                return false;
            }
            // A stalled departure must not hold a reservation after an ownership transfer.
            if (guilds.claim(item.account(), false) != null) {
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
        if (activated) guilds.refresh();
    }

    private void retry(Work item, String reason) {
        long seconds = Math.min(300, 2L << Math.min(item.failures(), 8));
        db.update("""
                UPDATE guild_claim SET problem=?,retry_at=?,failures=failures+1
                WHERE enrollment=? AND state IN ('LEAVING','RESERVED') AND login_version=?
                """, reason, Timestamp.from(clock.instant().plusSeconds(seconds)), item.enrollment(), item.version());
    }
}
