package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook.ChatBinding;
import com.github.lucasskywalker64.twitch.StreamerLinks.ActionOutcome;
import com.github.lucasskywalker64.twitch.StreamerLinks.CapabilityView;
import com.github.lucasskywalker64.twitch.StreamerLinks.CommitOutcome;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ChatAssignments implements StreamerLifecycleHook {
    private static final Logger log = LoggerFactory.getLogger(ChatAssignments.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final List<ChatLifecycleHook> hooks;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;

    public ChatAssignments(InstallationConfigurationService installation, TwitchGrants grants,
                           List<ChatLifecycleHook> hooks, JdbcTemplate db,
                           PlatformTransactionManager transactionManager, Clock clock) {
        this.installation = installation;
        this.grants = grants;
        this.hooks = List.copyOf(hooks);
        this.db = db;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        this.clock = clock;
    }

    public @Nullable ChatAssignmentView overview(UUID accountId) {
        var settings = installation.twitchOAuthSettings();
        String activeClientId = settings.enabled() ? settings.clientId() : null;
        return readTx.execute(_ -> loadDetail(accountId)
                .map(row -> toView(row, activeClientId))
                .orElse(null));
    }

    public @Nullable ChatIdentityView currentAssignment(UUID accountId) {
        return readTx.execute(_ -> db.query("""
                SELECT c.assignment_id, c.streamer_binding_id, c.mode,
                       c.twitch_user_id, sender.login,
                       s.twitch_user_id, channel.login
                FROM chat_assignment c
                JOIN streamer_link s ON s.binding_id = c.streamer_binding_id
                JOIN twitch_identity sender ON sender.twitch_user_id = c.twitch_user_id
                JOIN twitch_identity channel ON channel.twitch_user_id = s.twitch_user_id
                WHERE c.account_id = ? AND s.state = 'ACTIVE'
                """, (rs, _) -> new ChatIdentityView(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                ChatMode.valueOf(rs.getString(3)),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7)), accountId).stream().findFirst().orElse(null));
    }

    public boolean usesSharedGrantWithStreamer(UUID accountId) {
        Boolean shared = readTx.execute(_ -> db.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                    FROM chat_assignment c
                    JOIN streamer_link s ON s.binding_id = c.streamer_binding_id
                    WHERE c.account_id = ? AND s.state = 'ACTIVE' AND c.grant_id = s.grant_id
                )
                """, Boolean.class, accountId));
        return Boolean.TRUE.equals(shared);
    }

    public CommitOutcome commitAssignment(TwitchActor actor, ChatMode mode, UUID expectedStreamerBindingId,
                                          @Nullable UUID expectedPreviousAssignmentId,
                                          VerifiedTwitchGrant verified, long expectedRevision) {
        var result = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return new CommitResult(new CommitOutcome.StaleSession(), null, null);
            }
            if (!matchesTwitchRevision(expectedRevision)) {
                return new CommitResult(new CommitOutcome.SettingsChanged(), null, null);
            }
            Boolean transitioning = db.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM streamer_link
                        WHERE account_id = ? AND state IN ('DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')
                    )
                    """, Boolean.class, actor.accountId());
            if (Boolean.TRUE.equals(transitioning)) {
                return new CommitResult(new CommitOutcome.Conflict("STREAMER_TRANSITIONING",
                        "Wait for the primary Twitch streamer transition to finish before changing chat."),
                        null, null);
            }
            var activeStreamer = lockActiveStreamer(actor.accountId());
            if (activeStreamer == null || !activeStreamer.bindingId().equals(expectedStreamerBindingId)) {
                return new CommitResult(new CommitOutcome.Conflict("STREAMER_CHANGED",
                        "Your active primary Twitch streamer changed. Reload and try again."), null, null);
            }
            if (mode == ChatMode.STREAMER) {
                if (!activeStreamer.twitchUserId().equals(verified.userId())) {
                    return new CommitResult(new CommitOutcome.Conflict("CHAT_STREAMER_MISMATCH",
                            "Sign in with your connected primary Twitch streamer to use streamer chat."),
                            null, null);
                }
                if (!TwitchCapability.allSatisfiedBy(TwitchCapability.streamerAndChatCapabilities(),
                        verified.scopes())) {
                    return new CommitResult(new CommitOutcome.Conflict("CHAT_MISSING_SCOPES",
                            "Twitch did not grant all required streamer and chat permissions."), null, null);
                }
            } else {
                if (activeStreamer.twitchUserId().equals(verified.userId())) {
                    return new CommitResult(new CommitOutcome.Conflict("CHAT_SAME_AS_STREAMER",
                            "That Twitch account is your connected streamer. Choose Streamer chat instead."),
                            null, null);
                }
                if (!TwitchCapability.allSatisfiedBy(TwitchCapability.chatCapabilities(), verified.scopes())) {
                    return new CommitResult(new CommitOutcome.Conflict("CHAT_MISSING_SCOPES",
                            "Twitch did not grant the required chat sending permission."), null, null);
                }
            }
            var existing = lockAssignment(actor.accountId());
            boolean previousMatches = expectedPreviousAssignmentId == null
                    ? existing == null
                    : (existing != null && existing.assignmentId().equals(expectedPreviousAssignmentId));
            if (!previousMatches) {
                return new CommitResult(new CommitOutcome.Conflict("CHAT_CHANGED",
                        "Your Twitch chat assignment changed. Reload and try again."), null, null);
            }
            if (existing != null && mode == ChatMode.PRIVATE && existing.mode() == ChatMode.PRIVATE
                    && existing.twitchUserId().equals(verified.userId())) {
                return new CommitResult(new CommitOutcome.Conflict("CHAT_SAME_IDENTITY",
                        "That Twitch account is already assigned for private chat. Use Reauthorize instead."),
                        null, null);
            }

            UUID newGrantId = grants.upsertAccountGrant(actor.accountId(), verified);
            UUID newAssignmentId = UUID.randomUUID();
            var now = Timestamp.from(clock.instant());
            ChatBinding previousBinding = existing == null ? null : existing.toBinding();
            if (existing != null) {
                db.update("DELETE FROM chat_assignment WHERE assignment_id = ?", existing.assignmentId());
            }
            db.update("""
                    INSERT INTO chat_assignment
                        (assignment_id, account_id, streamer_binding_id, mode, twitch_user_id, grant_id,
                         created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, newAssignmentId, actor.accountId(), activeStreamer.bindingId(), mode.name(),
                    verified.userId(), newGrantId, now, now);
            if (existing != null && !existing.grantId().equals(newGrantId)) {
                grants.deleteIfUnused(existing.grantId());
            }
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    actor.accountId(), actor.discordId(), verified.userId(),
                    existing == null ? null : existing.twitchUserId(),
                    newAssignmentId, existing == null ? "CHAT_ASSIGN" : "CHAT_SWITCH", mode.name()));
            var assigned = new ChatBinding(newAssignmentId, actor.accountId(), activeStreamer.bindingId(),
                    mode, verified.userId(), verified.login(), newGrantId);
            return new CommitResult(new CommitOutcome.Succeeded(newAssignmentId), previousBinding, assigned);
        }));
        notifyHooks(result.cleared(), result.assigned());
        return result.outcome();
    }

    public CommitOutcome commitReauthorize(TwitchActor actor, UUID expectedAssignmentId,
                                           VerifiedTwitchGrant verified, long expectedRevision) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return new CommitOutcome.StaleSession();
            }
            if (!matchesTwitchRevision(expectedRevision)) {
                return new CommitOutcome.SettingsChanged();
            }
            var existing = lockAssignment(actor.accountId());
            if (existing == null) {
                return new CommitOutcome.Conflict("NO_CHAT_ASSIGNMENT",
                        "No Twitch chat assignment exists to reauthorize.");
            }
            if (!existing.assignmentId().equals(expectedAssignmentId)) {
                return new CommitOutcome.Conflict("CHAT_CHANGED",
                        "Your Twitch chat assignment changed. Reload and try again.");
            }
            var activeStreamer = lockActiveStreamer(actor.accountId());
            if (activeStreamer == null || !activeStreamer.bindingId().equals(existing.streamerBindingId())) {
                return new CommitOutcome.Conflict("STREAMER_CHANGED",
                        "Your active primary Twitch streamer changed. Reload and try again.");
            }
            if (!existing.twitchUserId().equals(verified.userId())) {
                return new CommitOutcome.Conflict("MISMATCHED_REAUTH",
                        "Sign in with the same Twitch account to reauthorize your chat assignment.");
            }
            var required = existing.mode() == ChatMode.STREAMER
                    ? TwitchCapability.streamerAndChatCapabilities()
                    : TwitchCapability.chatCapabilities();
            if (!TwitchCapability.allSatisfiedBy(required, verified.scopes())) {
                return new CommitOutcome.Conflict("CHAT_MISSING_SCOPES",
                        "Twitch did not grant all required permissions for this chat account.");
            }
            grants.upsertAccountGrant(actor.accountId(), verified);
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    actor.accountId(), actor.discordId(), verified.userId(), verified.userId(),
                    existing.assignmentId(), "CHAT_REAUTHORIZE", "COMPLETE"));
            return new CommitOutcome.Succeeded(existing.assignmentId());
        }));
    }

    public ActionOutcome detach(TwitchActor actor, UUID expectedAssignmentId) {
        var result = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!lockActiveSession(actor)) {
                return new DetachResult(ActionOutcome.STALE_SESSION, null);
            }
            var existing = lockAssignment(actor.accountId());
            if (existing == null) {
                return new DetachResult(ActionOutcome.NOT_FOUND, null);
            }
            if (!existing.assignmentId().equals(expectedAssignmentId)) {
                return new DetachResult(ActionOutcome.CONFLICT, null);
            }
            db.update("DELETE FROM chat_assignment WHERE assignment_id = ?", existing.assignmentId());
            grants.deleteIfUnused(existing.grantId());
            TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                    actor.accountId(), actor.discordId(), existing.twitchUserId(), null,
                    existing.assignmentId(), "CHAT_DETACH", "COMPLETE"));
            return new DetachResult(ActionOutcome.OK, existing.toBinding());
        }));
        notifyHooks(result.cleared(), null);
        return result.outcome();
    }

    @Override
    public void deactivate(StreamerBinding binding) {
        var cleared = writeTx.execute(_ -> {
            String discordId = db.query(
                    "SELECT discord_id FROM dashboard_account WHERE id = ? FOR UPDATE",
                    (rs, _) -> rs.getString(1), binding.accountId()).stream().findFirst().orElse(null);
            var existing = db.query("""
                    SELECT c.assignment_id, c.account_id, c.streamer_binding_id, c.mode,
                           c.twitch_user_id, i.login, c.grant_id
                    FROM chat_assignment c
                    JOIN twitch_identity i ON i.twitch_user_id = c.twitch_user_id
                    WHERE c.streamer_binding_id = ?
                    FOR UPDATE OF c
                    """, (rs, _) -> new StoredAssignment(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    rs.getObject(3, UUID.class),
                    ChatMode.valueOf(rs.getString(4)),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getObject(7, UUID.class)), binding.bindingId()).stream().findFirst().orElse(null);
            if (existing == null) {
                return null;
            }
            db.update("DELETE FROM chat_assignment WHERE assignment_id = ?", existing.assignmentId());
            grants.deleteIfUnused(existing.grantId());
            if (discordId != null) {
                TwitchAudit.record(db, clock.instant(), new TwitchAudit.Entry(
                        existing.accountId(), discordId, existing.twitchUserId(), null,
                        existing.assignmentId(), "CHAT_CLEAR", "STREAMER_TEARDOWN"));
            }
            return existing.toBinding();
        });
        notifyHooks(cleared, null);
    }

    private void notifyHooks(@Nullable ChatBinding cleared, @Nullable ChatBinding assigned) {
        if (cleared != null) {
            for (var hook : hooks) {
                try {
                    hook.onCleared(cleared);
                } catch (RuntimeException failure) {
                    log.warn("twitch_chat_hook_clear_failed assignmentId={}", cleared.assignmentId(), failure);
                }
            }
        }
        if (assigned != null) {
            for (var hook : hooks) {
                try {
                    hook.onAssigned(assigned);
                } catch (RuntimeException failure) {
                    log.warn("twitch_chat_hook_assign_failed assignmentId={}", assigned.assignmentId(), failure);
                }
            }
        }
    }

    private Optional<DetailRow> loadDetail(UUID accountId) {
        return db.query("""
                SELECT c.assignment_id, c.streamer_binding_id, c.mode,
                       c.twitch_user_id, sender.login,
                       s.twitch_user_id, channel.login,
                       g.twitch_client_id, g.scopes, g.status, g.status_reason
                FROM chat_assignment c
                JOIN streamer_link s ON s.binding_id = c.streamer_binding_id
                JOIN twitch_identity sender ON sender.twitch_user_id = c.twitch_user_id
                JOIN twitch_identity channel ON channel.twitch_user_id = s.twitch_user_id
                JOIN twitch_grant g ON g.id = c.grant_id
                WHERE c.account_id = ? AND s.state = 'ACTIVE'
                """, (rs, _) -> new DetailRow(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                ChatMode.valueOf(rs.getString(3)),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getString(8),
                TwitchCapability.parseScopes(rs.getString(9)),
                TwitchGrants.Status.valueOf(rs.getString(10)),
                rs.getString(11)), accountId).stream().findFirst();
    }

    private static ChatAssignmentView toView(DetailRow row, @Nullable String currentClientId) {
        boolean clientMismatch = currentClientId != null && !Objects.equals(row.grantClientId(), currentClientId);
        TwitchGrants.Status effectiveStatus = clientMismatch
                ? TwitchGrants.Status.REAUTHORIZATION_REQUIRED : row.grantStatus();
        String effectiveReason = clientMismatch ? "CLIENT_CHANGED" : row.grantStatusReason();
        boolean grantHealthy = effectiveStatus == TwitchGrants.Status.ACTIVE;
        List<CapabilityView> capabilities = TwitchCapability.chatCapabilities().stream()
                .map(cap -> new CapabilityView(cap.name(), cap.label(),
                        grantHealthy && cap.isSatisfiedBy(row.scopes())))
                .toList();
        boolean reauthRequired = !grantHealthy || capabilities.stream().anyMatch(cap -> !cap.ready());
        return new ChatAssignmentView(row.assignmentId(), row.streamerBindingId(), row.mode().name(),
                row.senderUserId(), row.senderLogin(), row.channelUserId(), row.channelLogin(),
                reauthRequired, effectiveReason, capabilities);
    }

    private @Nullable ActiveStreamerRow lockActiveStreamer(UUID accountId) {
        return db.query("""
                SELECT binding_id, twitch_user_id, grant_id
                FROM streamer_link
                WHERE account_id = ? AND state = 'ACTIVE'
                FOR UPDATE
                """, (rs, _) -> new ActiveStreamerRow(
                rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)),
                accountId).stream().findFirst().orElse(null);
    }

    private @Nullable StoredAssignment lockAssignment(UUID accountId) {
        return db.query("""
                SELECT c.assignment_id, c.account_id, c.streamer_binding_id, c.mode,
                       c.twitch_user_id, i.login, c.grant_id
                FROM chat_assignment c
                JOIN twitch_identity i ON i.twitch_user_id = c.twitch_user_id
                WHERE c.account_id = ?
                FOR UPDATE OF c
                """, (rs, _) -> new StoredAssignment(
                rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class),
                ChatMode.valueOf(rs.getString(4)),
                rs.getString(5),
                rs.getString(6),
                rs.getObject(7, UUID.class)), accountId).stream().findFirst().orElse(null);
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

    private boolean lockActiveSession(TwitchActor actor) {
        var version = db.query(
                "SELECT discord_login_version FROM dashboard_account WHERE id = ? FOR UPDATE",
                (rs, _) -> rs.getLong(1), actor.accountId()).stream().findFirst().orElse(null);
        if (version == null || version != actor.loginVersion()) {
            return false;
        }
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

    public enum ChatMode { STREAMER, PRIVATE }

    public record ChatIdentityView(UUID assignmentId, UUID streamerBindingId, ChatMode mode,
                                   String userId, String login, String channelUserId, String channelLogin) {
    }

    public record ChatAssignmentView(UUID assignmentId, UUID streamerBindingId, String mode,
                                     String userId, String login, String channelUserId, String channelLogin,
                                     boolean reauthorizationRequired, @Nullable String reauthorizationReason,
                                     List<CapabilityView> capabilities) {
    }

    private record ActiveStreamerRow(UUID bindingId, String twitchUserId, UUID grantId) {
    }

    private record StoredAssignment(UUID assignmentId, UUID accountId, UUID streamerBindingId, ChatMode mode,
                                    String twitchUserId, String twitchLogin, UUID grantId) {
        ChatBinding toBinding() {
            return new ChatBinding(assignmentId, accountId, streamerBindingId, mode,
                    twitchUserId, twitchLogin, grantId);
        }
    }

    private record DetailRow(UUID assignmentId, UUID streamerBindingId, ChatMode mode,
                             String senderUserId, String senderLogin,
                             String channelUserId, String channelLogin,
                             String grantClientId, Set<String> scopes,
                             TwitchGrants.Status grantStatus, @Nullable String grantStatusReason) {
    }

    private record CommitResult(CommitOutcome outcome, @Nullable ChatBinding cleared, @Nullable ChatBinding assigned) {
    }

    private record DetachResult(ActionOutcome outcome, @Nullable ChatBinding cleared) {
    }
}
