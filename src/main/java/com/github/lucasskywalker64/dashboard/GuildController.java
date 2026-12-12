package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.discord.GuildCommandRegistration;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds")
class GuildController {
    private final JdbcTemplate db;
    private final GuildEnrollments guilds;
    private final GuildReleases releases;
    private final GuildCommandRegistration commands;
    private final DiscordGuilds discord;

    GuildController(JdbcTemplate db, GuildEnrollments guilds, GuildReleases releases,
                    GuildCommandRegistration commands, DiscordGuilds discord) {
        this.commands = commands;
        this.discord = discord;
        this.releases = releases;
        this.db = db;
        this.guilds = guilds;
    }

    @GetMapping
    View guilds(@AuthenticationPrincipal Principal principal) {
        var owned = db.query("""
                SELECT s.guild_id, s.name, c.account_id IS NOT NULL AND c.account_id <> ?, c.state='RESERVED'
                FROM session_guild s LEFT JOIN guild_claim c USING(guild_id) WHERE session_id=? ORDER BY name
                """, (rs, _) -> new Owned(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4)),
                principal.accountId(), principal.sessionId());
        var claims = guilds.claims(principal.accountId());
        var current = claims.current();
        var destination = claims.destination();
        boolean missing = current != null && current.state().equals("ACTIVE") && guilds.missing(current.id());
        var invite = destination != null ? discord.invite(destination.id())
                : missing ? discord.invite(current.id()) : null;
        var notice = db.query("""
                SELECT outcome FROM guild_audit WHERE account_id=? AND action<>'LEAVE' ORDER BY id DESC LIMIT 1
                """,
                (rs, _) -> rs.getString(1), principal.accountId()).stream().findFirst().orElse(null);
        return new View(owned, current, guilds.preparation(principal), destination, releases.requests(principal),
                current != null && commands.ready(current.id()), missing, invite, notice);
    }

    @PostMapping("/retry")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void retry(@AuthenticationPrincipal Principal user, @RequestParam UUID enrollment) {
        guilds.retry(user, enrollment);
    }

    @PostMapping("/prepare")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void prepare(@AuthenticationPrincipal Principal user, @RequestParam String id) {
        guilds.prepare(user, id);
    }

    @PostMapping("/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@AuthenticationPrincipal Principal user, @RequestParam UUID attempt) {
        guilds.cancel(user, attempt);
    }

    @PostMapping("/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void confirm(@AuthenticationPrincipal Principal user, @RequestParam UUID attempt) {
        guilds.confirm(user, attempt);
    }

    @PostMapping("/abandon")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void abandon(@AuthenticationPrincipal Principal user, @RequestParam UUID enrollment) {
        guilds.abandon(user, enrollment);
    }

    @PostMapping("/reconfirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reconfirm(@AuthenticationPrincipal Principal user, @RequestParam UUID enrollment) {
        guilds.reconfirm(user, enrollment);
    }

    @PostMapping("/detach")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void detach(@AuthenticationPrincipal Principal user, @RequestParam String id, @RequestParam UUID enrollment) {
        guilds.detach(user, id, enrollment);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}

    @ExceptionHandler(DashboardAccounts.StaleSession.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    void stale() {}

    @ExceptionHandler(RestClientException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    void unavailable() {}

    record View(List<Owned> owned, GuildEnrollments.@Nullable Claim current,
                GuildEnrollments.@Nullable Preparation preparation, GuildEnrollments.@Nullable Claim destination,
                List<GuildReleases.Request> requests, boolean ready, boolean missing, @Nullable String invite, @Nullable String notice) {}
    record Owned(String id, String name, boolean occupied, boolean reserved) {}
}
