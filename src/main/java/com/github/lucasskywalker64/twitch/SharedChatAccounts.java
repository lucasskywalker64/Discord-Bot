package com.github.lucasskywalker64.twitch;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatMode;
import com.github.lucasskywalker64.twitch.ChatLifecycleHook.ChatBinding;
import com.github.lucasskywalker64.twitch.StreamerLinks.CapabilityView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class SharedChatAccounts {
    private static final Logger log = LoggerFactory.getLogger(SharedChatAccounts.class);
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;

    private final InstallationConfigurationService installation;
    private final TwitchGrants grants;
    private final List<ChatLifecycleHook> hooks;
    private final JdbcTemplate db;
    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final Clock clock;

    public SharedChatAccounts(InstallationConfigurationService installation, TwitchGrants grants,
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

    public AdminSharedChatView adminOverview() {
        var settings = installation.twitchOAuthSettings();
        boolean twitchAvailable = settings.enabled() && settings.clientId() != null && settings.clientSecret() != null;
        String activeClientId = twitchAvailable ? settings.clientId() : null;
        return Objects.requireNonNull(readTx.execute(_ -> {
            var current = loadDetail();
            if (current.isEmpty()) {
                return new AdminSharedChatView(twitchAvailable, false, false, null, null,
                        false, null, List.of(), 0);
            }
            var row = current.get();
            var health = evaluateHealth(row, activeClientId);
            int consumers = countConsumers();
            return new AdminSharedChatView(twitchAvailable, true, row.enabled(), row.userId(), row.login(),
                    health.reauthRequired(), health.reason(), health.capabilities(), consumers);
        }));
    }

    public PublicSharedChatView publicOverview() {
        var settings = installation.twitchOAuthSettings();
        boolean twitchAvailable = settings.enabled() && settings.clientId() != null && settings.clientSecret() != null;
        String activeClientId = twitchAvailable ? settings.clientId() : null;
        return Objects.requireNonNull(readTx.execute(_ -> {
            var current = loadDetail();
            if (current.isEmpty()) {
                return new PublicSharedChatView(false, false, false, null, null, false);
            }
            var row = current.get();
            var health = evaluateHealth(row, activeClientId);
            boolean available = twitchAvailable && row.enabled() && !health.reauthRequired();
            return new PublicSharedChatView(true, row.enabled(), available, row.userId(), row.login(),
                    health.reauthRequired());
        }));
    }

    public @Nullable SharedIdentity currentIdentity() {
        return readTx.execute(_ -> loadDetail()
                .map(row -> new SharedIdentity(row.userId(), row.login(), row.enabled()))
                .orElse(null));
    }

    public AdminOutcome provision(String adminUsername, VerifiedTwitchGrant verified, long expectedRevision) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!matchesTwitchRevision(expectedRevision)) {
                return new AdminOutcome.SettingsChanged();
            }
            if (lockCurrent() != null) {
                return new AdminOutcome.Conflict("ALREADY_CONFIGURED",
                        "An administrator-provided chat account is already configured. Use Replace or Reauthorize.");
            }
            if (!TwitchCapability.allSatisfiedBy(TwitchCapability.chatCapabilities(), verified.scopes())) {
                return new AdminOutcome.Conflict("CHAT_MISSING_SCOPES",
                        "Twitch did not grant the required chat sending permission.");
            }
            UUID grantId = grants.upsertInstallationGrant(verified);
            var now = Timestamp.from(clock.instant());
            db.update("""
                    INSERT INTO shared_chat_account (id, twitch_user_id, grant_id, enabled, updated_at)
                    VALUES (1, ?, ?, TRUE, ?)
                    """, verified.userId(), grantId, now);
            SharedChatAudit.record(db, clock.instant(), new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.ADMIN, adminUsername, verified.userId(), null, grantId,
                    0, "PROVISION", "COMPLETE"));
            return new AdminOutcome.Succeeded();
        }));
    }

    public AdminOutcome reauthorize(String adminUsername, String expectedUserId,
                                    VerifiedTwitchGrant verified, long expectedRevision) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            if (!matchesTwitchRevision(expectedRevision)) {
                return new AdminOutcome.SettingsChanged();
            }
            var current = lockCurrent();
            if (current == null) {
                return new AdminOutcome.Conflict("NOT_CONFIGURED",
                        "No administrator-provided chat account is configured.");
            }
            if (!current.userId().equals(expectedUserId)) {
                return new AdminOutcome.Conflict("CHANGED",
                        "The administrator-provided chat account changed. Reload and try again.");
            }
            if (!current.userId().equals(verified.userId())) {
                return new AdminOutcome.Conflict("MISMATCHED_REAUTH",
                        "Sign in with the same Twitch account to reauthorize the administrator-provided chat account.");
            }
            if (!TwitchCapability.allSatisfiedBy(TwitchCapability.chatCapabilities(), verified.scopes())) {
                return new AdminOutcome.Conflict("CHAT_MISSING_SCOPES",
                        "Twitch did not grant the required chat sending permission.");
            }
            UUID grantId = grants.upsertInstallationGrant(verified);
            db.update("UPDATE shared_chat_account SET updated_at = ? WHERE id = 1",
                    Timestamp.from(clock.instant()));
            int consumers = countConsumers();
            SharedChatAudit.record(db, clock.instant(), new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.ADMIN, adminUsername, verified.userId(), current.userId(), grantId,
                    consumers, "REAUTHORIZE", "COMPLETE"));
            return new AdminOutcome.Succeeded();
        }));
    }

    public AdminOutcome replace(String adminUsername, String expectedCurrentUserId,
                                VerifiedTwitchGrant verified, long expectedRevision) {
        var result = Objects.requireNonNull(writeTx.execute(_ -> {
            if (!matchesTwitchRevision(expectedRevision)) {
                return new ReplaceResult(new AdminOutcome.SettingsChanged(), List.of());
            }
            var current = lockCurrent();
            if (current == null) {
                return new ReplaceResult(new AdminOutcome.Conflict("NOT_CONFIGURED",
                        "No administrator-provided chat account is configured."), List.of());
            }
            if (!current.userId().equals(expectedCurrentUserId)) {
                return new ReplaceResult(new AdminOutcome.Conflict("CHANGED",
                        "The administrator-provided chat account changed. Reload and try again."), List.of());
            }
            if (current.userId().equals(verified.userId())) {
                return new ReplaceResult(new AdminOutcome.Conflict("SAME_IDENTITY",
                        "That Twitch account is already configured. Use Reauthorize instead."), List.of());
            }
            if (!TwitchCapability.allSatisfiedBy(TwitchCapability.chatCapabilities(), verified.scopes())) {
                return new ReplaceResult(new AdminOutcome.Conflict("CHAT_MISSING_SCOPES",
                        "Twitch did not grant the required chat sending permission."), List.of());
            }

            UUID newGrantId = grants.upsertInstallationGrant(verified);
            var now = Timestamp.from(clock.instant());
            List<ConsumerRow> consumers = db.query("""
                    SELECT c.assignment_id, c.account_id, a.discord_id, c.streamer_binding_id,
                           c.twitch_user_id, i.login, c.grant_id
                    FROM chat_assignment c
                    JOIN dashboard_account a ON a.id = c.account_id
                    JOIN twitch_identity i ON i.twitch_user_id = c.twitch_user_id
                    WHERE c.mode = 'SHARED'
                    ORDER BY c.account_id ASC
                    FOR UPDATE OF c
                    """, (rs, _) -> new ConsumerRow(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    rs.getString(3),
                    rs.getObject(4, UUID.class),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getObject(7, UUID.class)));

            db.update("""
                    UPDATE shared_chat_account
                    SET twitch_user_id = ?, grant_id = ?, updated_at = ?
                    WHERE id = 1
                    """, verified.userId(), newGrantId, now);

            List<HookTransition> transitions = new ArrayList<>(consumers.size());
            for (var consumer : consumers) {
                UUID newAssignmentId = UUID.randomUUID();
                db.update("""
                        UPDATE chat_assignment
                        SET assignment_id = ?, twitch_user_id = ?, grant_id = ?, updated_at = ?
                        WHERE assignment_id = ?
                        """, newAssignmentId, verified.userId(), newGrantId, now, consumer.assignmentId());
                var cleared = new ChatBinding(consumer.assignmentId(), consumer.accountId(),
                        consumer.streamerBindingId(), ChatMode.SHARED,
                        consumer.twitchUserId(), consumer.twitchLogin(), consumer.grantId());
                var assigned = new ChatBinding(newAssignmentId, consumer.accountId(),
                        consumer.streamerBindingId(), ChatMode.SHARED,
                        verified.userId(), verified.login(), newGrantId);
                transitions.add(new HookTransition(cleared, assigned));
            }

            if (!current.grantId().equals(newGrantId)) {
                grants.deleteInstallationGrant(current.grantId());
            }
            SharedChatAudit.record(db, clock.instant(), new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.ADMIN, adminUsername, verified.userId(), current.userId(), newGrantId,
                    consumers.size(), "REPLACE", "COMPLETE"));
            return new ReplaceResult(new AdminOutcome.Succeeded(), transitions);
        }));
        notifyTransitions(result.transitions());
        return result.outcome();
    }

    public AdminOutcome setEnabled(String adminUsername, boolean enabled, String expectedUserId) {
        return Objects.requireNonNull(writeTx.execute(_ -> {
            var config = readTwitchConfigForShare();
            var current = lockCurrent();
            if (current == null) {
                return new AdminOutcome.Conflict("NOT_CONFIGURED",
                        "No administrator-provided chat account is configured.");
            }
            if (!current.userId().equals(expectedUserId)) {
                return new AdminOutcome.Conflict("CHANGED",
                        "The administrator-provided chat account changed. Reload and try again.");
            }
            if (enabled) {
                if (!config.enabled() || config.clientId() == null) {
                    return new AdminOutcome.Conflict("TWITCH_DISABLED",
                            "Enable Twitch settings before enabling the administrator-provided chat account.");
                }
                var detail = loadDetail().orElse(null);
                if (detail == null) {
                    return new AdminOutcome.Conflict("NOT_CONFIGURED",
                            "No administrator-provided chat account is configured.");
                }
                var health = evaluateHealth(detail, config.clientId());
                if (health.reauthRequired()) {
                    return new AdminOutcome.Conflict("REAUTHORIZATION_REQUIRED",
                            "Reauthorize or replace the administrator-provided chat account before enabling it.");
                }
            }
            db.update("UPDATE shared_chat_account SET enabled = ?, updated_at = ? WHERE id = 1",
                    enabled, Timestamp.from(clock.instant()));
            int consumers = countConsumers();
            SharedChatAudit.record(db, clock.instant(), new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.ADMIN, adminUsername, current.userId(), null, current.grantId(),
                    consumers, enabled ? "ENABLE" : "DISABLE", "COMPLETE"));
            return new AdminOutcome.Succeeded();
        }));
    }

    public AdminOutcome remove(String adminUsername, String expectedUserId) {
        var result = Objects.requireNonNull(writeTx.execute(_ -> {
            var current = lockCurrent();
            if (current == null) {
                return new RemoveResult(new AdminOutcome.Conflict("NOT_CONFIGURED",
                        "No administrator-provided chat account is configured."), List.of());
            }
            if (!current.userId().equals(expectedUserId)) {
                return new RemoveResult(new AdminOutcome.Conflict("CHANGED",
                        "The administrator-provided chat account changed. Reload and try again."), List.of());
            }
            List<ConsumerRow> consumers = db.query("""
                    SELECT c.assignment_id, c.account_id, a.discord_id, c.streamer_binding_id,
                           c.twitch_user_id, i.login, c.grant_id
                    FROM chat_assignment c
                    JOIN dashboard_account a ON a.id = c.account_id
                    JOIN twitch_identity i ON i.twitch_user_id = c.twitch_user_id
                    WHERE c.mode = 'SHARED'
                    ORDER BY c.account_id ASC
                    FOR UPDATE OF c
                    """, (rs, _) -> new ConsumerRow(
                    rs.getObject(1, UUID.class),
                    rs.getObject(2, UUID.class),
                    rs.getString(3),
                    rs.getObject(4, UUID.class),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getObject(7, UUID.class)));

            var now = clock.instant();
            List<ChatBinding> cleared = new ArrayList<>(consumers.size());
            if (!consumers.isEmpty()) {
                db.update("DELETE FROM chat_assignment WHERE mode = 'SHARED'");
                for (var consumer : consumers) {
                    TwitchAudit.record(db, now, new TwitchAudit.Entry(
                            consumer.accountId(), consumer.discordId(), consumer.twitchUserId(), null,
                            consumer.assignmentId(), "CHAT_CLEAR", "ADMIN_SHARED_REMOVED"));
                    cleared.add(new ChatBinding(consumer.assignmentId(), consumer.accountId(),
                            consumer.streamerBindingId(), ChatMode.SHARED,
                            consumer.twitchUserId(), consumer.twitchLogin(), consumer.grantId()));
                }
            }
            db.update("DELETE FROM shared_chat_account WHERE id = 1");
            grants.deleteInstallationGrant(current.grantId());
            SharedChatAudit.record(db, now, new SharedChatAudit.Entry(
                    SharedChatAudit.ActorType.ADMIN, adminUsername, current.userId(), null, current.grantId(),
                    consumers.size(), "REMOVE", "COMPLETE"));
            return new RemoveResult(new AdminOutcome.Succeeded(), cleared);
        }));
        for (var binding : result.cleared()) {
            notifyCleared(binding);
        }
        return result.outcome();
    }

    private void notifyTransitions(List<HookTransition> transitions) {
        for (var transition : transitions) {
            notifyCleared(transition.cleared());
            notifyAssigned(transition.assigned());
        }
    }

    private void notifyCleared(ChatBinding cleared) {
        for (var hook : hooks) {
            try {
                hook.onCleared(cleared);
            } catch (RuntimeException failure) {
                log.warn("twitch_shared_chat_hook_clear_failed assignmentId={}", cleared.assignmentId(), failure);
            }
        }
    }

    private void notifyAssigned(ChatBinding assigned) {
        for (var hook : hooks) {
            try {
                hook.onAssigned(assigned);
            } catch (RuntimeException failure) {
                log.warn("twitch_shared_chat_hook_assign_failed assignmentId={}", assigned.assignmentId(), failure);
            }
        }
    }

    private Optional<DetailRow> loadDetail() {
        return db.query("""
                SELECT s.twitch_user_id, i.login, s.grant_id, s.enabled,
                       g.twitch_client_id, g.scopes, g.status, g.status_reason
                FROM shared_chat_account s
                JOIN twitch_identity i ON i.twitch_user_id = s.twitch_user_id
                JOIN twitch_grant g ON g.id = s.grant_id
                WHERE s.id = 1
                """, (rs, _) -> new DetailRow(
                rs.getString(1),
                rs.getString(2),
                rs.getObject(3, UUID.class),
                rs.getBoolean(4),
                rs.getString(5),
                TwitchCapability.parseScopes(rs.getString(6)),
                TwitchGrants.Status.valueOf(rs.getString(7)),
                rs.getString(8))).stream().findFirst();
    }

    private @Nullable LockedCurrent lockCurrent() {
        return db.query("""
                SELECT twitch_user_id, grant_id, enabled
                FROM shared_chat_account
                WHERE id = 1
                FOR UPDATE
                """, (rs, _) -> new LockedCurrent(
                rs.getString(1), rs.getObject(2, UUID.class), rs.getBoolean(3)))
                .stream().findFirst().orElse(null);
    }

    private int countConsumers() {
        Integer count = db.queryForObject(
                "SELECT COUNT(*) FROM chat_assignment WHERE mode = 'SHARED'", Integer.class);
        return count == null ? 0 : count;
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

    private TwitchConfigState readTwitchConfigForShare() {
        return db.query("""
                SELECT twitch_enabled, twitch_client_id
                FROM installation_configuration
                WHERE id = 1
                FOR SHARE
                """, (rs, _) -> new TwitchConfigState(rs.getBoolean(1), rs.getString(2)))
                .stream().findFirst().orElse(new TwitchConfigState(false, null));
    }

    static Health evaluateHealth(DetailRow row, @Nullable String currentClientId) {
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
        if (reauthRequired && effectiveReason == null) {
            effectiveReason = "MISSING_SCOPES";
        }
        return new Health(reauthRequired, effectiveReason, capabilities);
    }

    public sealed interface AdminOutcome {
        record Succeeded() implements AdminOutcome {}
        record SettingsChanged() implements AdminOutcome {}
        record Conflict(String code, String message) implements AdminOutcome {}
    }

    public record SharedIdentity(String userId, String login, boolean enabled) {
    }

    public record AdminSharedChatView(boolean twitchAvailable, boolean configured, boolean enabled,
                                      @Nullable String userId, @Nullable String login,
                                      boolean reauthorizationRequired, @Nullable String reauthorizationReason,
                                      List<CapabilityView> capabilities, int consumerCount) {
    }

    public record PublicSharedChatView(boolean configured, boolean enabled, boolean available,
                                       @Nullable String userId, @Nullable String login,
                                       boolean reauthorizationRequired) {
    }

    record Health(boolean reauthRequired, @Nullable String reason, List<CapabilityView> capabilities) {
    }

    record DetailRow(String userId, String login, UUID grantId, boolean enabled,
                     String grantClientId, Set<String> scopes,
                     TwitchGrants.Status grantStatus, @Nullable String grantStatusReason) {
    }

    private record LockedCurrent(String userId, UUID grantId, boolean enabled) {
    }

    private record TwitchConfigState(boolean enabled, @Nullable String clientId) {
    }

    private record ConsumerRow(UUID assignmentId, UUID accountId, String discordId, UUID streamerBindingId,
                               String twitchUserId, String twitchLogin, UUID grantId) {
    }

    private record HookTransition(ChatBinding cleared, ChatBinding assigned) {
    }

    private record ReplaceResult(AdminOutcome outcome, List<HookTransition> transitions) {
    }

    private record RemoveResult(AdminOutcome outcome, List<ChatBinding> cleared) {
    }
}
