package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.discord.DiscordLifecycle;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

@Service
class GuildEnrollments {
    private final DashboardAccounts accounts;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DiscordGuilds discord;
    private final DiscordLifecycle gateway;
    private final ConfiguredGuilds routing;
    private final Clock clock;

    GuildEnrollments(DashboardAccounts accounts, JdbcTemplate db, TransactionTemplate tx,
                     DiscordGuilds discord, ConfiguredGuilds routing, DiscordLifecycle gateway, Clock clock) {
        this.gateway = gateway;
        this.accounts = accounts;
        this.db = db;
        this.tx = tx;
        this.discord = discord;
        this.routing = routing;
        this.clock = clock;
    }

    record Claim(String id, UUID enrollment, String state, boolean needsProof, @Nullable String problem) {}
    record Preparation(String id, UUID attempt, String invite, @Nullable UUID source) {}

    @Nullable Claim claim(UUID account, boolean destination) {
        return db.query("""
                SELECT guild_id, enrollment, state, login_version <> discord_login_version, problem
                FROM guild_claim JOIN dashboard_account ON id=account_id
                WHERE account_id=? AND (state='RESERVED')=?
                """, (rs, _) -> new Claim(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                destination && rs.getBoolean(4), rs.getString(5)), account, destination)
                .stream().findFirst().orElse(null);
    }

    @Nullable Preparation preparation(Principal user) {
        return db.query("SELECT guild_id, attempt, source FROM guild_preparation WHERE account_id=? AND login_version=?",
                (rs, _) -> new Preparation(rs.getString(1), rs.getObject(2, UUID.class),
                        discord.invite(rs.getString(1)), rs.getObject(3, UUID.class)), user.accountId(), user.loginVersion())
                .stream().findFirst().orElse(null);
    }

    void prepare(Principal user, String guild) {
        tx.executeWithoutResult(_ -> {
            lock(user);
            if (!Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT FROM session_guild WHERE session_id=? AND guild_id=?)",
                    Boolean.class, user.sessionId(), guild))) {
                throw forbidden();
            }
            var current = claim(user.accountId(), false);
            if (current != null && current.id().equals(guild) && current.state().equals("ACTIVE")) return;
            var pending = preparation(user);
            if (pending != null && pending.id().equals(guild)) return;
            if (pending != null || claim(user.accountId(), true) != null || Boolean.TRUE.equals(db.queryForObject(
                    "SELECT EXISTS(SELECT FROM guild_claim WHERE guild_id=?)", Boolean.class, guild))) {
                throw conflict();
            }
            db.update("""
                    INSERT INTO guild_preparation(account_id, guild_id, login_version, source) VALUES (?,?,?,?)
                    ON CONFLICT(account_id) DO UPDATE SET guild_id=excluded.guild_id, login_version=excluded.login_version,
                    attempt=excluded.attempt, source=excluded.source
                    """, user.accountId(), guild, user.loginVersion(), activeSource(current));
        });
    }

    private static @Nullable UUID activeSource(@Nullable Claim current) {
        return current == null || current.state().equals("LEAVING") ? null : current.enrollment();
    }

    void cancel(Principal user, UUID attempt) {
        tx.executeWithoutResult(_ -> {
            lock(user);
            if (db.update("DELETE FROM guild_preparation WHERE account_id=? AND attempt=? AND login_version=?",
                    user.accountId(), attempt, user.loginVersion()) != 1) throw conflict();
        });
    }

    void confirm(Principal user, UUID attempt) {
        recent(user);
        var selected = preparation(user);
        if (selected == null || !selected.attempt().equals(attempt)) {
            var current = claim(user.accountId(), false);
            if (current != null && current.enrollment().equals(attempt) && current.state().equals("ACTIVE")) return;
            var destination = claim(user.accountId(), true);
            if (destination != null && destination.enrollment().equals(attempt)) return;
            throw conflict();
        }
        verifyOwner(user, selected.id());
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            var current = claim(user.accountId(), false);
            if (!selected.equals(preparation(user))
                    || !Objects.equals(selected.source(), activeSource(current))
                    || current != null && current.state().equals("LEAVING")) throw conflict();
            db.update("DELETE FROM guild_preparation WHERE account_id=?", user.accountId());
            if (current != null) {
                db.update("""
                        INSERT INTO guild_claim(guild_id, account_id, enrollment, state, login_version, deadline)
                        VALUES (?,?,?,'RESERVED',?,?)
                        """, selected.id(), user.accountId(), attempt, user.loginVersion(), deadline());
                leave(user.accountId(), current, selected.id(), "REPLACE");
                return;
            }
            db.update("""
                    INSERT INTO guild_claim(guild_id, account_id, enrollment, state, login_version)
                    VALUES (?,?,?,'ACTIVE',?)
                    """, selected.id(), user.accountId(), attempt, user.loginVersion());
            activate(user.accountId(), selected.id());
        });
        refresh();
    }

    Timestamp deadline() {
        return Timestamp.from(clock.instant().plus(Duration.ofDays(1)));
    }

    void abandon(Principal user, UUID enrollment) {
        tx.executeWithoutResult(_ -> {
            lock(user);
            var destination = claim(user.accountId(), true);
            if (destination == null || !destination.enrollment().equals(enrollment)) throw conflict();
            releaseReservation(user.accountId(), destination.id(), enrollment, "ABANDONED");
        });
    }

    void releaseReservation(UUID account, String guild, UUID enrollment, String reason) {
        if (db.update("DELETE FROM guild_claim WHERE enrollment=? AND state='RESERVED'", enrollment) == 1) {
            audit(account, guild, null, "REPLACE", reason);
        }
    }

    void reconfirm(Principal user, UUID enrollment) {
        var destination = claim(user.accountId(), true);
        if (destination == null || !destination.enrollment().equals(enrollment)) throw conflict();
        recent(user);
        verifyOwner(user, destination.id());
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            if (db.update("""
                    UPDATE guild_claim SET login_version=?, retry_at=NULL, failures=0, problem=NULL
                    WHERE enrollment=? AND state='RESERVED' AND deadline>?
                    """, user.loginVersion(), enrollment, Timestamp.from(clock.instant())) != 1) throw conflict();
        });
    }

    void detach(Principal user, String guild, UUID enrollment) {
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            var current = claim(user.accountId(), false);
            if (current == null || !current.id().equals(guild) || !enrollment.equals(activeSource(current))) {
                throw forbidden();
            }
            leave(user.accountId(), current, null, "DETACH");
        });
        refresh();
    }

    void leave(UUID account, Claim current, @Nullable String destination, String action) {
        db.update("UPDATE guild_claim SET state='LEAVING' WHERE enrollment=?", current.enrollment());
        db.update("DELETE FROM guild_configuration WHERE guild_id=?", current.id());
        db.update("DELETE FROM guild_preparation WHERE account_id=?", account);
        audit(account, current.id(), destination, action, "LEAVING");
    }

    synchronized void refresh() {
        var previous = routing.snapshot();
        boolean recovering = routing.reloadRequired();
        try {
            routing.refresh();
        } catch (RuntimeException _) {
            // Routing fails closed. The progress worker retries without repeating enrollment.
            return;
        }
        routing.snapshot().forEach((id, enrollment) -> {
            if (recovering || !enrollment.equals(previous.get(id))) gateway.refreshCommands(id);
        });
    }

    void reconcileRemovals() {
        var removed = routing.removals();
        if (!removed.isEmpty()) {
            tx.executeWithoutResult(_ -> removed.forEach((guild, enrollment) -> {
                var ids = db.query("""
                        UPDATE guild_claim SET state='SUSPENDED' WHERE enrollment=? AND state='ACTIVE'
                        RETURNING account_id
                        """, (rs, _) -> rs.getObject(1, UUID.class), enrollment);
                ids.forEach(account -> audit(account, guild, null, "SUSPEND", "REMOVED"));
            }));
        }
        if (!removed.isEmpty() || routing.reloadRequired()) refresh();
    }

    void retry(Principal user, UUID enrollment, boolean reconnect) {
        var current = claim(user.accountId(), false);
        if (current == null || !current.enrollment().equals(enrollment)) throw forbidden();
        if (reconnect) {
            recent(user);
            verifyOwner(user, current.id());
            tx.executeWithoutResult(_ -> {
                lock(user);
                if (db.update("UPDATE guild_claim SET state='ACTIVE' WHERE enrollment=? AND state='SUSPENDED'",
                        enrollment) != 1) throw conflict();
                audit(user.accountId(), current.id(), null, "RECONNECT", "ACTIVE");
            });
            refresh();
        } else if (current.state().equals("ACTIVE")) {
            verifyOwner(user, current.id());
            gateway.refreshCommands(current.id());
        } else {
            throw conflict();
        }
    }

    void activate(UUID account, String guild) {
        db.update("INSERT INTO guild_configuration(guild_id) VALUES (?) ON CONFLICT DO NOTHING", guild);
        audit(account, guild, null, "ENROLL", "ACTIVE");
    }

    void audit(UUID account, String guild, @Nullable String destination, String action, String outcome) {
        db.update("""
                INSERT INTO guild_audit(occurred_at,account_id,discord_id,guild_id,destination,action,outcome)
                SELECT ?,id,discord_id,?,?,?,? FROM dashboard_account WHERE id=?
                """, Timestamp.from(clock.instant()), guild, destination, action, outcome, account);
    }

    void lock(Principal user) {
        accounts.lockCurrentAccount(user, clock.instant());
    }

    void recent(Principal user) {
        if (!accounts.recent(user)) throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED);
    }

    void verifyOwner(Principal user, String guild) {
        var owner = discord.owner(guild);
        if (owner == null) throw conflict();
        if (!owner.equals(user.discord().id())) throw forbidden();
    }

    static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT);
    }
}
