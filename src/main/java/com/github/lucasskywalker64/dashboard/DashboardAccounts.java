package com.github.lucasskywalker64.dashboard;

import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Transactional(timeout = 5)
class DashboardAccounts {
    static final Duration SESSION_LIFETIME = Duration.ofHours(12);
    static final String AUTHORITY = "DASHBOARD_ACCOUNT";
    private static final Duration RECENT_AUTHENTICATION = Duration.ofMinutes(10);

    private final DashboardAccountRepository accounts;
    private final DashboardSessionRepository sessions;
    private final Clock clock;

    private final JdbcTemplate db;

    DashboardAccounts(DashboardAccountRepository accounts, DashboardSessionRepository sessions, Clock clock, JdbcTemplate db) {
        this.db = db;
        this.accounts = accounts;
        this.sessions = sessions;
        this.clock = clock;
    }

    String signIn(DiscordOAuthClient.Profile profile) {
        var identity = profile.identity();
        var now = clock.instant();
        var account = accounts.signIn(UUID.randomUUID(), identity.id(), identity.username());
        sessions.deleteExpired(now);
        return createSession(account, null, now, profile.owned());
    }

    Optional<String> reauthenticate(Principal principal, DiscordOAuthClient.Profile profile) {
        var identity = profile.identity();
        if (!principal.discord().id().equals(identity.id())) {
            return Optional.empty();
        }
        var now = clock.instant();
        var account = lockCurrentAccount(principal, now);
        account.discordUsername = identity.username();
        return Optional.of(createSession(account, principal, now, profile.owned()));
    }

    String replaceDiscord(Principal principal, DiscordOAuthClient.Identity identity) {
        var now = clock.instant();
        if (!recent(principal)) {
            throw new ReauthenticationRequired();
        }
        var account = lockCurrentAccount(principal, now);
        if (!account.discordId.equals(identity.id())) {
            account.changeDiscord(identity);
        } else {
            account.discordUsername = identity.username();
        }
        accounts.flush();
        return createSession(account, principal, now, List.of());
    }

    String generateRecoveryCode(Principal principal) {
        if (!recent(principal)) {
            throw new ReauthenticationRequired();
        }
        var account = lockCurrentAccount(principal, clock.instant());
        String code = DashboardRecovery.CredentialKind.SAVED_CODE.newToken();
        account.recoveryCodeHash = DashboardTokens.hash(code);
        return code;
    }

    boolean recent(Principal principal) {
        return clock.instant().isBefore(principal.authenticatedAt().plus(RECENT_AUTHENTICATION));
    }

    @Transactional(readOnly = true)
    Optional<Principal> authenticate(@Nullable String token) {
        if (token == null || !DashboardTokens.valid(token)) {
            return Optional.empty();
        }
        return sessions.findCurrent(DashboardTokens.hash(token), clock.instant()).map(session ->
                new Principal(session.id, session.account.id, session.loginVersion, session.authenticatedAt,
                        new DiscordOAuthClient.Identity(session.account.discordId, session.account.discordUsername),
                        session.account.recoveryCodeHash != null));
    }

    void logout(Principal principal) {
        sessions.revoke(principal.sessionId());
    }

    DashboardAccount lockCurrentAccount(Principal principal, Instant now) {
        var account = accounts.lock(principal.accountId()).orElseThrow(StaleSession::new);
        if (account.loginVersion != principal.loginVersion()
                || sessions.findCurrent(principal.sessionId(), now).isEmpty()) {
            throw new StaleSession();
        }
        return account;
    }

    boolean refresh(Principal principal, DiscordOAuthClient.Profile profile) {
        if (!principal.discord().id().equals(profile.identity().id())) {
            return false;
        }
        lockCurrentAccount(principal, clock.instant());
        db.update("DELETE FROM session_guild WHERE session_id=?", principal.sessionId());
        cache(principal.sessionId(), profile.owned());
        return true;
    }

    private void cache(String session, List<DiscordOAuthClient.Guild> owned) {
        for (var guild : owned) {
            db.update("INSERT INTO session_guild VALUES (?,?,?)", session, guild.id(), guild.name());
        }
    }

    private String createSession(DashboardAccount account, @Nullable Principal previous, Instant now,
                                 List<DiscordOAuthClient.Guild> owned) {
        if (previous != null) {
            sessions.revoke(previous.sessionId());
        }
        String token = DashboardTokens.create();
        var session = sessions.saveAndFlush(new DashboardSession(DashboardTokens.hash(token), account, now,
                now.plus(SESSION_LIFETIME)));
        cache(session.id, owned);
        return token;
    }

    record Principal(String sessionId, UUID accountId, long loginVersion, Instant authenticatedAt,
                     DiscordOAuthClient.Identity discord, boolean hasRecoveryCode) {
    }

    static final class StaleSession extends RuntimeException {
    }

    static final class ReauthenticationRequired extends RuntimeException {
    }
}
