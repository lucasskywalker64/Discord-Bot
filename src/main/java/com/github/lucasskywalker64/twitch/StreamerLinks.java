package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.StreamerProgress.ActiveGuild;
import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class StreamerLinks {
    static final Duration RESERVATION_LIFETIME = Duration.ofHours(24);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final Set<String> TERMINAL_CANCELLATION_OUTCOMES = Set.of("OWNERSHIP_LOST", "BOT_ABSENT", "EXPIRED");

    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final StreamerProgress progress;
    private final GuildDirectory guildDirectory;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;

    public StreamerLinks(InstallationConfigurationService installation, TwitchGrants grants,
                         StreamerProgress progress, GuildDirectory guildDirectory,
                         ApplicationEventPublisher events, JdbcTemplate db,
                         PlatformTransactionManager transactionManager, Clock clock) {
        this.installation = installation;
        this.grants = grants;
        this.progress = progress;
        this.guildDirectory = guildDirectory;
        this.events = events;
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public StreamerOverview overview(TwitchActor actor) {
        return overview(actor.accountId());
    }

    public StreamerOverview overview(UUID accountId) {
        var settings = installation.twitchOAuthSettings();
        boolean available = settings.enabled() && settings.callbackUrl() != null;
        String activeClientId = settings.enabled() ? settings.clientId() : null;
        return Objects.requireNonNull(readTx.execute(_ -> {
            var rows = loadDetails(accountId);
            var current = rows.stream()
                    .filter(row -> row.state() == StreamerProgress.LinkState.ACTIVE
                            || row.state() == StreamerProgress.LinkState.DEACTIVATING)
                    .findFirst()
                    .map(row -> toLinkView(row, activeClientId))
                    .orElse(null);
            var pending = rows.stream()
                    .filter(row -> row.state() == StreamerProgress.LinkState.PENDING_ACTIVATION
                            || row.state() == StreamerProgress.LinkState.ACTIVATING)
                    .findFirst()
                    .map(row -> toLinkView(row, activeClientId))
                    .orElse(null);
            CancellationView lastCancellation = current == null && pending == null
                    ? loadLatestCancellation(accountId) : null;
            return new StreamerOverview(available, current, pending, lastCancellation);
        }));
    }

    public @Nullable IdentityView currentActiveIdentity(UUID accountId) {
        return readTx.execute(_ -> db.query("""
                SELECT l.binding_id, l.twitch_user_id, i.login
                FROM streamer_link l
                JOIN twitch_identity i ON i.twitch_user_id = l.twitch_user_id
                WHERE l.account_id = ? AND l.state = 'ACTIVE'
                """, (rs, _) -> new IdentityView(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                accountId).stream().findFirst().orElse(null));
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

    public LinkAuthority checkLinkAuthority(TwitchActor actor) {
        var activeGuild = readTx.execute(_ -> {
            if (!hasActiveSession(actor)) {
                return Optional.<ActiveGuild>empty();
            }
            return progress.findActiveGuild(actor.accountId());
        });
        if (activeGuild == null || activeGuild.isEmpty()) {
            return new LinkAuthority.Allowed(null);
        }
        var guild = activeGuild.get();
        return switch (guildDirectory.inspect(guild.guildId(), guild.applicationId())) {
            case GuildDirectory.LookupResult.Absent _ -> new LinkAuthority.BotAbsent();
            case GuildDirectory.LookupResult.Unavailable _ -> new LinkAuthority.DiscordUnavailable();
            case GuildDirectory.LookupResult.Present(var view) -> view.ownerId().equals(actor.discordId())
                    ? new LinkAuthority.Allowed(guild)
                    : new LinkAuthority.NotGuildOwner();
        };
    }

    public CommitOutcome commitFirstLink(TwitchActor actor, VerifiedTwitchGrant verified, long expectedRevision) {
        var authority = checkLinkAuthority(actor);
        if (!(authority instanceof LinkAuthority.Allowed(var checkedGuild))) {
            return mapAuthorityFailure(authority);
        }
        CommitOutcome outcome;
        try {
            outcome = Objects.requireNonNull(writeTx.execute(_ -> {
                if (!lockActiveSession(actor)) {
                    return new CommitOutcome.StaleSession();
                }
                if (!matchesTwitchRevision(expectedRevision)) {
                    return new CommitOutcome.SettingsChanged();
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
                            (binding_id, account_id, twitch_user_id, grant_id, state, operation, deadline,
                             retry_at, failures, problem, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'PENDING_ACTIVATION', 'LINK', ?, NULL, 0, NULL, ?, ?)
                        """, bindingId, actor.accountId(), verified.userId(), grantId, deadline, now, now);
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        actor.accountId(), actor.discordId(), verified.userId(), null,
                        bindingId, "LINK", "CONFIRMED"));
                return new CommitOutcome.Succeeded(bindingId);
            }));
        } catch (DataIntegrityViolationException _) {
            return new CommitOutcome.Occupied();
        }
        if (outcome instanceof CommitOutcome.Succeeded) {
            progress.safeAdvance(actor.accountId());
        }
        return outcome;
    }

    public CommitOutcome commitReauthorize(TwitchActor actor, VerifiedTwitchGrant verified,
                                           UUID expectedBindingId, long expectedRevision) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return new CommitOutcome.StaleSession();
            }
            if (!matchesTwitchRevision(expectedRevision)) {
                return new CommitOutcome.SettingsChanged();
            }
            var current = lockActiveLink(actor.accountId());
            if (current == null) {
                return new CommitOutcome.Conflict("NO_ACTIVE_LINK", "No active Twitch streamer is linked to reauthorize.");
            }
            if (!current.bindingId().equals(expectedBindingId)) {
                return new CommitOutcome.Conflict("LINK_CHANGED",
                        "Your Twitch streamer link changed. Reload and try again.");
            }
            if (!current.twitchUserId().equals(verified.userId())) {
                return new CommitOutcome.Conflict("MISMATCHED_REAUTH",
                        "Sign in with the same Twitch account to reauthorize your current streamer.");
            }
            Boolean sharedWithChat = db.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM chat_assignment WHERE account_id = ? AND grant_id = ?)",
                    Boolean.class, actor.accountId(), current.grantId());
            if (Boolean.TRUE.equals(sharedWithChat)
                    && !TwitchCapability.allSatisfiedBy(TwitchCapability.streamerAndChatCapabilities(),
                            verified.scopes())) {
                return new CommitOutcome.Conflict("MISSING_SCOPES",
                        "Reauthorizing a Twitch account used for both streamer and chat requires streamer and chat permissions.");
            }
            UUID grantId = grants.upsertAccountGrant(actor.accountId(), verified);
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    actor.accountId(), actor.discordId(), verified.userId(), verified.userId(),
                    current.bindingId(), "REAUTHORIZE", "COMPLETE"));
            events.publishEvent(new GrantReauthorized(verified.userId(), grantId));
            return new CommitOutcome.Succeeded(current.bindingId());
        }));
    }

    public CommitOutcome commitReplacement(TwitchActor actor, VerifiedTwitchGrant verified,
                                           UUID expectedBindingId, long expectedRevision) {
        var authority = checkLinkAuthority(actor);
        if (!(authority instanceof LinkAuthority.Allowed(var checkedGuild))) {
            return mapAuthorityFailure(authority);
        }
        CommitOutcome outcome;
        try {
            outcome = Objects.requireNonNull(writeTx.execute(_ -> {
                if (!lockActiveSession(actor)) {
                    return new CommitOutcome.StaleSession();
                }
                if (!matchesTwitchRevision(expectedRevision)) {
                    return new CommitOutcome.SettingsChanged();
                }
                if (!Objects.equals(checkedGuild, progress.findActiveGuild(actor.accountId()).orElse(null))) {
                    return new CommitOutcome.Conflict("GUILD_CHANGED",
                            "Your managed guild changed. Reload and try again.");
                }
                var current = lockActiveLink(actor.accountId());
                if (current == null) {
                    return new CommitOutcome.Conflict("NO_ACTIVE_LINK",
                            "No active Twitch streamer is linked to replace.");
                }
                if (!current.bindingId().equals(expectedBindingId)) {
                    return new CommitOutcome.Conflict("LINK_CHANGED",
                            "Your Twitch streamer link changed. Reload and try again.");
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
                            (binding_id, account_id, twitch_user_id, grant_id, state, operation, deadline,
                             retry_at, failures, problem, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'PENDING_ACTIVATION', 'REPLACE', ?, NULL, 0, NULL, ?, ?)
                        """, newBindingId, actor.accountId(), verified.userId(), newGrantId, deadline, now, now);
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        actor.accountId(), actor.discordId(), verified.userId(), current.twitchUserId(),
                        newBindingId, "REPLACE", "CONFIRMED"));
                return new CommitOutcome.Succeeded(newBindingId);
            }));
        } catch (DataIntegrityViolationException _) {
            return new CommitOutcome.Occupied();
        }
        if (outcome instanceof CommitOutcome.Succeeded) {
            progress.safeAdvance(actor.accountId());
        }
        return outcome;
    }

    public ActionOutcome detach(TwitchActor actor, UUID expectedBindingId) {
        ActionOutcome outcome = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return ActionOutcome.STALE_SESSION;
            }
            var current = lockActiveLink(actor.accountId());
            if (current == null) {
                return ActionOutcome.NOT_FOUND;
            }
            if (!current.bindingId().equals(expectedBindingId)) {
                return ActionOutcome.CONFLICT;
            }
            var now = Timestamp.from(clock.instant());
            db.update("""
                    UPDATE streamer_link
                    SET state = 'DEACTIVATING', retry_at = NULL, failures = 0, problem = NULL, updated_at = ?
                    WHERE binding_id = ? AND state = 'ACTIVE'
                    """, now, current.bindingId());
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    actor.accountId(), actor.discordId(), current.twitchUserId(), null,
                    current.bindingId(), "DETACH", "STARTED"));
            return ActionOutcome.OK;
        }));
        if (outcome == ActionOutcome.OK) {
            progress.safeAdvance(actor.accountId());
        }
        return outcome;
    }

    public ActionOutcome abandonPending(TwitchActor actor, UUID expectedBindingId) {
        return progress.abandonPending(actor, expectedBindingId);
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
            progress.safeAdvance(actor.accountId());
        }
        return outcome;
    }

    private boolean matchesTwitchRevision(long expectedRevision) {
        Boolean matches = db.query("""
                SELECT twitch_enabled, twitch_oauth_revision
                FROM installation_configuration
                WHERE id = 1
                FOR SHARE
                """, (rs, _) -> rs.getBoolean(1) && rs.getLong(2) == expectedRevision)
                .stream().findFirst().orElse(false);
        return Boolean.TRUE.equals(matches);
    }

    private @Nullable ActiveLinkRow lockActiveLink(UUID accountId) {
        return db.query("""
                SELECT binding_id, twitch_user_id, grant_id
                FROM streamer_link
                WHERE account_id = ? AND state = 'ACTIVE'
                FOR UPDATE
                """, (rs, _) -> new ActiveLinkRow(
                        rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)),
                accountId).stream().findFirst().orElse(null);
    }

    private @Nullable CancellationView loadLatestCancellation(UUID accountId) {
        var latest = db.query("""
                SELECT action, outcome, occurred_at
                FROM twitch_audit
                WHERE account_id = ?
                  AND action IN ('LINK', 'REPLACE', 'DETACH', 'ACTIVATE')
                ORDER BY id DESC
                LIMIT 1
                """, (rs, _) -> new CancellationView(
                rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()), accountId)
                .stream().findFirst().orElse(null);
        if (latest == null) {
            return null;
        }
        boolean linkOrReplace = "LINK".equals(latest.operation()) || "REPLACE".equals(latest.operation());
        return linkOrReplace && TERMINAL_CANCELLATION_OUTCOMES.contains(latest.reason()) ? latest : null;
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
        List<CapabilityView> capabilities = TwitchCapability.streamerCapabilities().stream()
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

    private static CommitOutcome mapAuthorityFailure(LinkAuthority check) {
        return switch (check) {
            case LinkAuthority.NotGuildOwner _ -> new CommitOutcome.Forbidden("NOT_GUILD_OWNER",
                    "Only the current Discord guild owner can change the enrolled guild's Twitch streamer.");
            case LinkAuthority.BotAbsent _ -> new CommitOutcome.Conflict("BOT_ABSENT",
                    "Bot is not installed in your enrolled guild. Invite it again or detach the guild first.");
            case LinkAuthority.DiscordUnavailable _ -> new CommitOutcome.Unavailable("DISCORD_UNAVAILABLE",
                    "Discord is temporarily unavailable. Try again.");
            case LinkAuthority.Allowed _ -> throw new IllegalStateException("Unexpected allowed check");
        };
    }

    public enum ActionOutcome { OK, NOT_FOUND, CONFLICT, STALE_SESSION }

    public sealed interface LinkAuthority {
        record Allowed(@Nullable ActiveGuild activeGuild) implements LinkAuthority {}
        record NotGuildOwner() implements LinkAuthority {}
        record BotAbsent() implements LinkAuthority {}
        record DiscordUnavailable() implements LinkAuthority {}
    }

    public sealed interface CommitOutcome {
        record Succeeded(UUID bindingId) implements CommitOutcome {}
        record Occupied() implements CommitOutcome {}
        record SettingsChanged() implements CommitOutcome {}
        record StaleSession() implements CommitOutcome {}
        record Forbidden(String code, String message) implements CommitOutcome {}
        record Conflict(String code, String message) implements CommitOutcome {}
        record Unavailable(String code, String message) implements CommitOutcome {}
    }

    public record GrantReauthorized(String twitchUserId, UUID grantId) {
    }

    public record StreamerActivated(StreamerBinding binding) {
    }

    public record IdentityView(UUID bindingId, String userId, String login) {
    }

    public record CapabilityView(String id, String label, boolean ready) {
    }

    public record CancellationView(String operation, String reason, Instant occurredAt) {
    }

    public record LinkView(UUID bindingId, String userId, String login, String state, boolean reauthorizationRequired,
                           @Nullable String reauthorizationReason, @Nullable String problem,
                           @Nullable Instant deadline, List<CapabilityView> capabilities) {
    }

    public record StreamerOverview(boolean twitchAvailable, @Nullable LinkView current, @Nullable LinkView pending,
                                   @Nullable CancellationView lastCancellation) {
    }

    private record ActiveLinkRow(UUID bindingId, String twitchUserId, UUID grantId) {
    }

    private record LinkDetailRow(UUID bindingId, String twitchUserId, String twitchLogin,
                                 StreamerProgress.LinkState state, @Nullable Instant deadline,
                                 @Nullable String problem, String grantClientId, Set<String> scopes,
                                 TwitchGrants.Status grantStatus, @Nullable String grantStatusReason) {
    }
}
