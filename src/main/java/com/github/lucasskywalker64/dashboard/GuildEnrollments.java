package com.github.lucasskywalker64.dashboard;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.discord.DiscordLifecycle;
import com.github.lucasskywalker64.discord.DiscordListener;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.ticket.TicketRepository;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationRepository;
import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository;
import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
class GuildEnrollments {
    private static final Logger log = LoggerFactory.getLogger(GuildEnrollments.class);

    private final DashboardAccounts accounts;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DiscordGuilds discord;
    private final DiscordLifecycle gateway;
    private final ConfiguredGuilds routing;
    private final TicketRepository tickets;
    private final TwitchNotificationRepository twitchNotifications;
    private final YouTubeNotificationsRepository youtubeNotifications;
    private final Clock clock;
    private final ExecutorService membershipAudit = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("guild-membership-audit").factory());

    GuildEnrollments(DashboardAccounts accounts, JdbcTemplate db, TransactionTemplate tx,
                     DiscordGuilds discord, ConfiguredGuilds routing, DiscordLifecycle gateway,
                     TicketRepository tickets, TwitchNotificationRepository twitchNotifications,
                     YouTubeNotificationsRepository youtubeNotifications, Clock clock) {
        this.gateway = gateway;
        this.accounts = accounts;
        this.db = db;
        this.tx = tx;
        this.discord = discord;
        this.routing = routing;
        this.tickets = tickets;
        this.twitchNotifications = twitchNotifications;
        this.youtubeNotifications = youtubeNotifications;
        this.clock = clock;
    }

    record Claim(String id, UUID enrollment, String state, boolean needsProof, @Nullable String problem,
                 @JsonIgnore String application) {}
    record Preparation(String id, UUID attempt, String invite, @Nullable UUID source) {}

    record Claims(@Nullable Claim current, @Nullable Claim destination) {}

    Claims claims(UUID account) {
        var claims = db.query("""
                SELECT guild_id, enrollment, state, login_version <> discord_login_version, problem, application_id
                FROM guild_claim JOIN dashboard_account ON id=account_id WHERE account_id=?
                """, (rs, _) -> new Claim(rs.getString(1), rs.getObject(2, UUID.class), rs.getString(3),
                "RESERVED".equals(rs.getString(3)) && rs.getBoolean(4), rs.getString(5), rs.getString(6)), account);
        Claim current = null;
        Claim destination = null;
        for (var claim : claims) {
            if (claim.state().equals("RESERVED")) destination = claim;
            else current = claim;
        }
        return new Claims(current, destination);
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
            var claims = claims(user.accountId());
            var current = claims.current();
            if (current != null && current.id().equals(guild) && current.state().equals("ACTIVE")) return;
            var pending = preparation(user);
            if (pending != null && pending.id().equals(guild)) return;
            if (pending != null || claims.destination() != null || Boolean.TRUE.equals(db.queryForObject(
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
            var claims = claims(user.accountId());
            var current = claims.current();
            if (current != null && current.enrollment().equals(attempt) && current.state().equals("ACTIVE")) return;
            var destination = claims.destination();
            if (destination != null && destination.enrollment().equals(attempt)) return;
            throw conflict();
        }
        var access = discord.lookup(selected.id());
        verifyOwner(user, access.owner());
        var application = access.application();
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            var current = claims(user.accountId()).current();
            if (!selected.equals(preparation(user))
                    || !Objects.equals(selected.source(), activeSource(current))
                    || current != null && current.state().equals("LEAVING")) throw conflict();
            db.update("DELETE FROM guild_preparation WHERE account_id=?", user.accountId());
            if (current != null) {
                db.update("""
                        INSERT INTO guild_claim(guild_id, account_id, enrollment, state, login_version, deadline,
                                                verified_owner, application_id)
                        VALUES (?,?,?,'RESERVED',?,?,?,?)
                        """, selected.id(), user.accountId(), attempt, user.loginVersion(), deadline(),
                        user.discord().id(), application);
                leave(user.accountId(), current, selected.id(), "REPLACE");
                return;
            }
            db.update("""
                    INSERT INTO guild_claim(guild_id, account_id, enrollment, state, login_version, application_id)
                    VALUES (?,?,?,'ACTIVE',?,?)
                    """, selected.id(), user.accountId(), attempt, user.loginVersion(), application);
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
            var destination = claims(user.accountId()).destination();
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
        var destination = claims(user.accountId()).destination();
        if (destination == null || !destination.enrollment().equals(enrollment)) throw conflict();
        recent(user);
        verifyOwner(user, destination);
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            if (db.update("""
                    UPDATE guild_claim SET login_version=?, verified_owner=?, verification=verification+1,
                        retry_at=NULL, failures=0, problem=NULL
                    WHERE enrollment=? AND state='RESERVED' AND deadline>?
                    """, user.loginVersion(), user.discord().id(), enrollment, Timestamp.from(clock.instant())) != 1) {
                throw conflict();
            }
        });
    }

    void detach(Principal user, String guild, UUID enrollment) {
        tx.executeWithoutResult(_ -> {
            lock(user);
            recent(user);
            var current = claims(user.accountId()).current();
            if (current == null || !current.id().equals(guild) || !enrollment.equals(activeSource(current))) {
                throw forbidden();
            }
            leave(user.accountId(), current, null, "DETACH");
        });
        refresh();
    }

    void leave(UUID account, Claim current, @Nullable String destination, String action) {
        db.update("UPDATE guild_claim SET state='LEAVING' WHERE enrollment=?", current.enrollment());
        twitchNotifications.detachGuild(current.id(), clock.instant());
        youtubeNotifications.detachGuild(current.id(), clock.instant());
        db.update("DELETE FROM guild_configuration WHERE guild_id=?", current.id());
        tickets.detachGuildTickets(current.id());
        db.update("DELETE FROM guild_preparation WHERE account_id=?", account);
        audit(account, current.id(), destination, action, "LEAVING");
    }

    void retryRefresh() {
        if (routing.reloadRequired()) refresh();
    }

    boolean missing(String guild) {
        return routing.missing(guild);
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
        gateway.discardStaleCommands();
        routing.snapshot().forEach((id, guild) -> {
            var old = previous.get(id);
            if (recovering || old == null || !guild.enrollment().equals(old.enrollment())) gateway.refreshCommands(id);
        });
    }

    @EventListener
    void membershipChanged(DiscordListener.MembershipChanged event) {
        var observed = Timestamp.from(clock.instant());
        membershipAudit.execute(() -> recordMembership(event, observed));
    }

    private void recordMembership(DiscordListener.MembershipChanged event, Timestamp observed) {
        var id = UUID.randomUUID();
        var guild = event.membership();
        // Retry in order on the audit thread. A lost commit response must not duplicate the event.
        for (int delay = 1; ; delay = Math.min(5, delay * 2)) {
            try {
                db.update("""
                        INSERT INTO guild_audit(event_id,occurred_at,account_id,discord_id,guild_id,action,outcome)
                        VALUES (?,?,?,?,?,?,?) ON CONFLICT (event_id) DO NOTHING
                        """, id, observed, guild.account(), guild.discordId(), guild.id(),
                        event.installed() ? "RESUME" : "SUSPEND", event.installed() ? "REINSTALLED" : "REMOVED");
                return;
            } catch (DataAccessException failure) {
                if (membershipAudit.isShutdown()) {
                    log.error("Could not save membership event {} during shutdown", id, failure);
                    return;
                }
                log.warn("Could not save membership event {}, retrying in {} seconds", id, delay, failure);
                try {
                    Thread.sleep(Duration.ofSeconds(delay));
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @PreDestroy
    void flushAudit() {
        membershipAudit.close();
    }

    void retry(Principal user, UUID enrollment) {
        var current = claims(user.accountId()).current();
        if (current == null || !current.enrollment().equals(enrollment)) throw forbidden();
        if (!current.state().equals("ACTIVE")) throw conflict();
        verifyOwner(user, current);
        if (!gateway.refreshCommands(current.id())) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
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

    private void verifyOwner(Principal user, Claim claim) {
        verifyOwner(user, discord.checkedOwner(claim.id(), claim.application()));
    }

    private void verifyOwner(Principal user, @Nullable String owner) {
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
