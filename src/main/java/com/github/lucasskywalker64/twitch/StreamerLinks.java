package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.StreamerProgress.ActiveGuild;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class StreamerLinks {
    static final Duration RESERVATION_LIFETIME = Duration.ofHours(24);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final StreamerProgress progress;
    private final GuildDirectory guildDirectory;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;

    public StreamerLinks(InstallationConfigurationService installation, TwitchGrants grants,
                         StreamerProgress progress, GuildDirectory guildDirectory, JdbcTemplate db,
                         PlatformTransactionManager transactionManager, Clock clock) {
        this.installation = installation;
        this.grants = grants;
        this.progress = progress;
        this.guildDirectory = guildDirectory;
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public StreamerOverview overview(TwitchActor actor) {
        var settings = installation.twitchOAuthSettings();
        boolean available = settings.enabled() && settings.callbackUrl() != null;
        return Objects.requireNonNull(readTx.execute(_ -> {
            var rows = loadDetails(actor.accountId());
            var current = rows.stream()
                    .filter(row -> row.state() == StreamerProgress.LinkState.ACTIVE
                            || row.state() == StreamerProgress.LinkState.DEACTIVATING)
                    .findFirst()
                    .map(row -> toLinkView(row, settings.clientId()))
                    .orElse(null);
            var pending = rows.stream()
                    .filter(row -> row.state() == StreamerProgress.LinkState.PENDING_ACTIVATION
                            || row.state() == StreamerProgress.LinkState.ACTIVATING)
                    .findFirst()
                    .map(row -> toLinkView(row, settings.clientId()))
                    .orElse(null);
            return new StreamerOverview(available, current, pending);
        }));
    }

    public @Nullable IdentityView currentActiveIdentity(UUID accountId) {
        return readTx.execute(_ -> db.query("""
                SELECT l.twitch_user_id, i.login
                FROM streamer_link l
                JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
                WHERE l.account_id = ? AND l.state = 'ACTIVE'
                """, (rs, _) -> new IdentityView(rs.getString(1), rs.getString(2)), accountId)
                .stream().findFirst().orElse(null));
    }

    public boolean isOccupiedByAnotherAccount(UUID accountId, String twitchUserId) {
        Boolean occupied = readTx.execute(_ -> db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM streamer_link
                    WHERE twitch_user_id = ? AND account_id <> ?
                )
                """, Boolean.class, twitchUserId, accountId));
        return Boolean.TRUE.equals(occupied);
    }

    public boolean hasDeactivatingOrPending(UUID accountId) {
        Boolean busy = readTx.execute(_ -> db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM streamer_link
                    WHERE account_id = ? AND state IN ('DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')
                )
                """, Boolean.class, accountId));
        return Boolean.TRUE.equals(busy);
    }

    public boolean isCurrentBinding(UUID bindingId) {
        Boolean active = readTx.execute(_ -> db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM streamer_link
                    WHERE binding_id = ? AND state = 'ACTIVE'
                )
                """, Boolean.class, bindingId));
        return Boolean.TRUE.equals(active);
    }

    public PairingCheck checkPairingAuthority(TwitchActor actor) {
        var activeGuild = readTx.execute(_ -> {
            if (!hasActiveSession(actor)) {
                return Optional.<ActiveGuild>empty();
            }
            return progress.findActiveGuild(actor.accountId());
        });
        if (activeGuild == null || activeGuild.isEmpty()) {
            return new PairingCheck.Allowed(null);
        }
        var guild = activeGuild.get();
        return switch (guildDirectory.inspect(guild.guildId(), guild.applicationId())) {
            case GuildDirectory.LookupResult.Absent _ -> new PairingCheck.BotAbsent();
            case GuildDirectory.LookupResult.Unavailable _ -> new PairingCheck.DiscordUnavailable();
            case GuildDirectory.LookupResult.Present(var view) -> view.ownerId().equals(actor.discordId())
                    ? new PairingCheck.Allowed(guild)
                    : new PairingCheck.NotGuildOwner();
        };
    }

    public CommitOutcome commitFirstLink(TwitchActor actor, VerifiedTwitchGrant verified) {
        var authority = checkPairingAuthority(actor);
        if (!(authority instanceof PairingCheck.Allowed(var checkedGuild))) {
            return mapAuthorityFailure(authority);
        }
        CommitOutcome outcome;
        try {
            outcome = Objects.requireNonNull(writeTx.execute(_ -> {
                if (!lockActiveSession(actor)) {
                    return new CommitOutcome.StaleSession();
                }
                if (!Objects.equals(checkedGuild, progress.findActiveGuild(actor.accountId()).orElse(null))) {
                    return new CommitOutcome.Conflict("GUILD_CHANGED",
                            "Your managed guild changed. Reload and try again.");
                }
                Boolean hasAny = db.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM streamer_link WHERE account_id = ?)",
                        Boolean.class, actor.accountId());
                if (Boolean.TRUE.equals(hasAny)) {
                    return new CommitOutcome.Conflict("ALREADY_LINKED",
                            "A Twitch streamer is already linked or changing on this account.");
                }
                UUID grantId = grants.upsertAccountGrant(actor.accountId(), verified);
                UUID bindingId = UUID.randomUUID();
                var now = Timestamp.from(clock.instant());
                var deadline = Timestamp.from(clock.instant().plus(RESERVATION_LIFETIME));
                db.update("""
                        INSERT INTO streamer_link
                            (binding_id, account_id, twitch_user_id, grant_id, state, deadline, retry_at, failures,
                             problem, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'ACTIVATING', ?, NULL, 0, NULL, ?, ?)
                        """, bindingId, actor.accountId(), verified.userId(), grantId, deadline, now, now);
                audit(actor, verified.userId(), null, bindingId, "LINK", "CONFIRMED");
                return new CommitOutcome.Succeeded(bindingId);
            }));
        } catch (DataIntegrityViolationException _) {
            return new CommitOutcome.Occupied();
        }
        if (outcome instanceof CommitOutcome.Succeeded) {
            progress.tryAdvance(actor.accountId());
        }
        return outcome;
    }

    public CommitOutcome commitReauthorize(TwitchActor actor, VerifiedTwitchGrant verified) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return new CommitOutcome.StaleSession();
            }
            var current = db.query("""
                    SELECT binding_id, twitch_user_id
                    FROM streamer_link
                    WHERE account_id = ? AND state = 'ACTIVE'
                    FOR UPDATE
                    """, (rs, _) -> new BindingIdentity(rs.getObject(1, UUID.class), rs.getString(2)),
                    actor.accountId()).stream().findFirst().orElse(null);
            if (current == null) {
                return new CommitOutcome.Conflict("NO_ACTIVE_LINK", "No active Twitch streamer is linked to reauthorize.");
            }
            if (!current.twitchUserId().equals(verified.userId())) {
                return new CommitOutcome.Conflict("MISMATCHED_REAUTH",
                        "Sign in with the same Twitch account to reauthorize your current streamer.");
            }
            grants.upsertAccountGrant(actor.accountId(), verified);
            audit(actor, verified.userId(), verified.userId(), current.bindingId(), "REAUTHORIZE", "COMPLETE");
            return new CommitOutcome.Succeeded(current.bindingId());
        }));
    }

    public CommitOutcome commitReplacement(TwitchActor actor, VerifiedTwitchGrant verified) {
        var authority = checkPairingAuthority(actor);
        if (!(authority instanceof PairingCheck.Allowed(var checkedGuild))) {
            return mapAuthorityFailure(authority);
        }
        CommitOutcome outcome;
        try {
            outcome = Objects.requireNonNull(writeTx.execute(_ -> {
                if (!lockActiveSession(actor)) {
                    return new CommitOutcome.StaleSession();
                }
                if (!Objects.equals(checkedGuild, progress.findActiveGuild(actor.accountId()).orElse(null))) {
                    return new CommitOutcome.Conflict("GUILD_CHANGED",
                            "Your managed guild changed. Reload and try again.");
                }
                var current = db.query("""
                        SELECT binding_id, twitch_user_id
                        FROM streamer_link
                        WHERE account_id = ? AND state = 'ACTIVE'
                        FOR UPDATE
                        """, (rs, _) -> new BindingIdentity(rs.getObject(1, UUID.class), rs.getString(2)),
                        actor.accountId()).stream().findFirst().orElse(null);
                if (current == null) {
                    return new CommitOutcome.Conflict("NO_ACTIVE_LINK",
                            "No active Twitch streamer is linked to replace.");
                }
                if (current.twitchUserId().equals(verified.userId())) {
                    return new CommitOutcome.Conflict("SAME_IDENTITY",
                            "That Twitch account is already linked. Use Reauthorize instead.");
                }
                Boolean hasPending = db.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM streamer_link
                            WHERE account_id = ? AND state IN ('PENDING_ACTIVATION', 'ACTIVATING')
                        )
                        """, Boolean.class, actor.accountId());
                if (Boolean.TRUE.equals(hasPending)) {
                    return new CommitOutcome.Conflict("REPLACEMENT_IN_PROGRESS",
                            "A Twitch replacement is already in progress.");
                }
                UUID newGrantId = grants.upsertAccountGrant(actor.accountId(), verified);
                UUID newBindingId = UUID.randomUUID();
                var now = Timestamp.from(clock.instant());
                var deadline = Timestamp.from(clock.instant().plus(RESERVATION_LIFETIME));
                db.update("""
                        UPDATE streamer_link
                        SET state = 'DEACTIVATING', retry_at = NULL, failures = 0, problem = NULL, updated_at = ?
                        WHERE binding_id = ? AND state = 'ACTIVE'
                        """, now, current.bindingId());
                db.update("""
                        INSERT INTO streamer_link
                            (binding_id, account_id, twitch_user_id, grant_id, state, deadline, retry_at, failures,
                             problem, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'PENDING_ACTIVATION', ?, NULL, 0, NULL, ?, ?)
                        """, newBindingId, actor.accountId(), verified.userId(), newGrantId, deadline, now, now);
                audit(actor, verified.userId(), current.twitchUserId(), newBindingId, "REPLACE", "CONFIRMED");
                return new CommitOutcome.Succeeded(newBindingId);
            }));
        } catch (DataIntegrityViolationException _) {
            return new CommitOutcome.Occupied();
        }
        if (outcome instanceof CommitOutcome.Succeeded) {
            progress.tryAdvance(actor.accountId());
        }
        return outcome;
    }

    public ActionOutcome detach(TwitchActor actor) {
        ActionOutcome outcome = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return ActionOutcome.STALE_SESSION;
            }
            var current = db.query("""
                    SELECT binding_id, twitch_user_id
                    FROM streamer_link
                    WHERE account_id = ? AND state = 'ACTIVE'
                    FOR UPDATE
                    """, (rs, _) -> new BindingIdentity(rs.getObject(1, UUID.class), rs.getString(2)),
                    actor.accountId()).stream().findFirst().orElse(null);
            if (current == null) {
                return ActionOutcome.NOT_FOUND;
            }
            var now = Timestamp.from(clock.instant());
            db.update("""
                    UPDATE streamer_link
                    SET state = 'DEACTIVATING', retry_at = NULL, failures = 0, problem = NULL, updated_at = ?
                    WHERE binding_id = ? AND state = 'ACTIVE'
                    """, now, current.bindingId());
            audit(actor, current.twitchUserId(), null, current.bindingId(), "DETACH", "STARTED");
            return ActionOutcome.OK;
        }));
        if (outcome == ActionOutcome.OK) {
            progress.tryAdvance(actor.accountId());
        }
        return outcome;
    }

    public ActionOutcome abandonPending(TwitchActor actor) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return ActionOutcome.STALE_SESSION;
            }
            var pending = db.query("""
                    SELECT binding_id, twitch_user_id, grant_id
                    FROM streamer_link
                    WHERE account_id = ? AND state IN ('PENDING_ACTIVATION', 'ACTIVATING')
                    FOR UPDATE
                    """, (rs, _) -> new PendingIdentity(
                    rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)),
                    actor.accountId()).stream().findFirst().orElse(null);
            if (pending == null) {
                return ActionOutcome.NOT_FOUND;
            }
            db.update("DELETE FROM streamer_link WHERE binding_id = ?", pending.bindingId());
            grants.deleteIfUnused(pending.grantId());
            audit(actor, pending.twitchUserId(), null, pending.bindingId(), "REPLACE", "ABANDONED");
            return ActionOutcome.OK;
        }));
    }

    public ActionOutcome retryProgress(TwitchActor actor) {
        ActionOutcome outcome = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return ActionOutcome.STALE_SESSION;
            }
            int updated = db.update("""
                    UPDATE streamer_link
                    SET retry_at = NULL, updated_at = ?
                    WHERE account_id = ? AND state IN ('DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')
                    """, Timestamp.from(clock.instant()), actor.accountId());
            return updated > 0 ? ActionOutcome.OK : ActionOutcome.NOT_FOUND;
        }));
        if (outcome == ActionOutcome.OK) {
            progress.tryAdvance(actor.accountId());
        }
        return outcome;
    }

    private List<LinkDetailRow> loadDetails(UUID accountId) {
        return db.query("""
                SELECT l.binding_id, l.twitch_user_id, i.login, l.state, l.deadline, l.problem,
                       g.twitch_client_id, g.scopes, g.status, g.status_reason
                FROM streamer_link l
                JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
                JOIN twitch_grant g ON g.id = l.grant_id
                WHERE l.account_id = ?
                """, (rs, _) -> new LinkDetailRow(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                StreamerProgress.LinkState.valueOf(rs.getString(4)),
                rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant(),
                rs.getString(6),
                rs.getString(7),
                TwitchCapability.parseScopes(rs.getString(8)),
                TwitchGrants.Status.valueOf(rs.getString(9)),
                rs.getString(10)), accountId);
    }

    private static LinkView toLinkView(LinkDetailRow row, @Nullable String currentClientId) {
        boolean clientMismatch = currentClientId != null && !Objects.equals(row.grantClientId(), currentClientId);
        TwitchGrants.Status effectiveGrantStatus = clientMismatch
                ? TwitchGrants.Status.REAUTHORIZATION_REQUIRED : row.grantStatus();
        String effectiveReason = clientMismatch ? "CLIENT_CHANGED" : row.grantStatusReason();
        boolean grantHealthy = effectiveGrantStatus == TwitchGrants.Status.ACTIVE;
        List<CapabilityView> capabilities = Arrays.stream(TwitchCapability.values())
                .map(cap -> new CapabilityView(cap.name(), cap.label(),
                        grantHealthy && cap.isSatisfiedBy(row.scopes())))
                .toList();
        boolean reauthRequired = !grantHealthy || capabilities.stream().anyMatch(cap -> !cap.ready());
        return new LinkView(row.bindingId(), row.twitchUserId(), row.twitchLogin(), row.state().name(),
                reauthRequired, effectiveReason, row.problem(), row.deadline(), capabilities);
    }

    private boolean hasActiveSession(TwitchActor actor) {
        Boolean valid = db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM dashboard_session s
                    JOIN dashboard_account a ON a.id = s.account_id
                    WHERE s.id = ? AND s.account_id = ? AND s.login_version = ?
                      AND a.discord_login_version = ? AND s.expires_at > ?
                )
                """, Boolean.class, actor.sessionId(), actor.accountId(), actor.loginVersion(),
                actor.loginVersion(), Timestamp.from(clock.instant()));
        return Boolean.TRUE.equals(valid);
    }

    private boolean lockActiveSession(TwitchActor actor) {
        var version = db.query(
                "SELECT discord_login_version FROM dashboard_account WHERE id = ? FOR UPDATE",
                (rs, _) -> rs.getLong(1), actor.accountId()).stream().findFirst().orElse(null);
        if (version == null || version != actor.loginVersion()) {
            return false;
        }
        return hasActiveSession(actor);
    }

    private void audit(TwitchActor actor, @Nullable String twitchUserId, @Nullable String previousTwitchUserId,
                       @Nullable UUID bindingId, String action, String outcome) {
        db.update("""
                INSERT INTO twitch_audit
                    (occurred_at, account_id, discord_id, twitch_user_id, previous_twitch_user_id, binding_id, action, outcome)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, Timestamp.from(clock.instant()), actor.accountId(), actor.discordId(), twitchUserId,
                previousTwitchUserId, bindingId, action, outcome);
    }

    private static CommitOutcome mapAuthorityFailure(PairingCheck check) {
        return switch (check) {
            case PairingCheck.NotGuildOwner _ -> new CommitOutcome.Forbidden("NOT_GUILD_OWNER",
                    "Only the current Discord guild owner can change the enrolled guild's Twitch streamer.");
            case PairingCheck.BotAbsent _ -> new CommitOutcome.Conflict("BOT_ABSENT",
                    "Bot is not installed in your enrolled guild. Invite it again or detach the guild first.");
            case PairingCheck.DiscordUnavailable _ -> new CommitOutcome.Unavailable("DISCORD_UNAVAILABLE",
                    "Discord is temporarily unavailable. Try again.");
            case PairingCheck.Allowed _ -> throw new IllegalStateException("Unexpected allowed check");
        };
    }

    public enum ActionOutcome { OK, NOT_FOUND, STALE_SESSION }

    public sealed interface PairingCheck {
        record Allowed(@Nullable ActiveGuild activeGuild) implements PairingCheck {}
        record NotGuildOwner() implements PairingCheck {}
        record BotAbsent() implements PairingCheck {}
        record DiscordUnavailable() implements PairingCheck {}
    }

    public sealed interface CommitOutcome {
        record Succeeded(UUID bindingId) implements CommitOutcome {}
        record Occupied() implements CommitOutcome {}
        record StaleSession() implements CommitOutcome {}
        record Forbidden(String code, String message) implements CommitOutcome {}
        record Conflict(String code, String message) implements CommitOutcome {}
        record Unavailable(String code, String message) implements CommitOutcome {}
    }

    public record IdentityView(String userId, String login) {
    }

    public record CapabilityView(String id, String label, boolean ready) {
    }

    public record LinkView(UUID bindingId, String userId, String login, String state, boolean reauthorizationRequired,
                           @Nullable String reauthorizationReason, @Nullable String problem,
                           @Nullable Instant deadline, List<CapabilityView> capabilities) {
    }

    public record StreamerOverview(boolean twitchAvailable, @Nullable LinkView current, @Nullable LinkView pending) {
    }

    private record BindingIdentity(UUID bindingId, String twitchUserId) {
    }

    private record PendingIdentity(UUID bindingId, String twitchUserId, UUID grantId) {
    }

    private record LinkDetailRow(UUID bindingId, String twitchUserId, String twitchLogin,
                                 StreamerProgress.LinkState state, @Nullable Instant deadline,
                                 @Nullable String problem, String grantClientId, Set<String> scopes,
                                 TwitchGrants.Status grantStatus, @Nullable String grantStatusReason) {
    }
}
