package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.dashboard.DashboardTokens;
import com.github.lucasskywalker64.dashboard.DiscordOAuthClient;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

@Service
@Transactional(timeout = 5)
public class TranscriptReaderSessions {

    public static final Duration SESSION_LIFETIME = Duration.ofHours(12);
    public static final String AUTHORITY = "TRANSCRIPT_READER";

    private static final RowMapper<Principal> PRINCIPAL_MAPPER = (rs, _) -> new Principal(
            rs.getString("id"),
            rs.getString("discord_id"),
            rs.getString("discord_username"),
            rs.getTimestamp("authenticated_at").toInstant()
    );

    private final JdbcTemplate db;
    private final Clock clock;

    public TranscriptReaderSessions(JdbcTemplate db, Clock clock) {
        this.db = Objects.requireNonNull(db, "db");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public String createSession(DiscordOAuthClient.Identity identity) {
        return createSession(identity, null);
    }

    public String createSession(DiscordOAuthClient.Identity identity, @Nullable String previousSessionId) {
        Objects.requireNonNull(identity, "identity");
        if (previousSessionId != null) {
            db.update("DELETE FROM transcript_reader_session WHERE id = ?", previousSessionId);
        }
        Instant now = clock.instant();
        db.update("DELETE FROM transcript_reader_session WHERE expires_at <= ?", Timestamp.from(now));
        String token = DashboardTokens.create();
        String id = DashboardTokens.hash(token);
        Instant expiresAt = now.plus(SESSION_LIFETIME);
        db.update("""
                INSERT INTO transcript_reader_session (id, discord_id, discord_username, authenticated_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, identity.id(), identity.username(), Timestamp.from(now), Timestamp.from(expiresAt));
        return token;
    }

    @Transactional(readOnly = true, timeout = 5)
    public Optional<Principal> authenticate(@Nullable String token) {
        if (token == null || !DashboardTokens.valid(token)) {
            return Optional.empty();
        }
        String id = DashboardTokens.hash(token);
        Instant now = clock.instant();
        return db.query("""
                SELECT id, discord_id, discord_username, authenticated_at
                FROM transcript_reader_session
                WHERE id = ? AND expires_at > ?
                """, PRINCIPAL_MAPPER, id, Timestamp.from(now)).stream().findFirst();
    }

    public void revoke(String sessionId) {
        db.update("DELETE FROM transcript_reader_session WHERE id = ?", sessionId);
    }

    public record Principal(
            String sessionId,
            String discordId,
            String discordUsername,
            Instant authenticatedAt
    ) {
    }
}
