package com.github.lucasskywalker64.twitch.shoutout;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository.ClaimInfo;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Conflict;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Forbidden;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Unavailable;
import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.StreamerLinks;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.checkin.CheckInGuildDirectory;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class ShoutoutSettings {

    private static final Logger log = LoggerFactory.getLogger(ShoutoutSettings.class);
    private static final Pattern LOGIN = Pattern.compile("[a-z0-9_]{1,25}");

    private final GuildConfigurationRepository configurations;
    private final ConfiguredGuilds configuredGuilds;
    private final StreamerLinks streamers;
    private final ChatAssignments chat;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;

    public ShoutoutSettings(GuildConfigurationRepository configurations, ConfiguredGuilds configuredGuilds,
                            StreamerLinks streamers, ChatAssignments chat, JdbcTemplate db,
                            PlatformTransactionManager transactions, Clock clock) {
        this.configurations = configurations;
        this.configuredGuilds = configuredGuilds;
        this.streamers = streamers;
        this.chat = chat;
        this.db = db;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    public GuildOperationOutcome<View> execute(GuildActor actor, String guildId, CheckInGuildDirectory directory,
                                               Operation operation, List<String> names, boolean confirmed) {
        try {
            DashboardAccess access = actor instanceof GuildActor.Dashboard dashboard
                    ? dashboardAccess(dashboard, guildId) : new DashboardAccess(null, null);
            if (access.rejection() != null) {
                return access.rejection();
            }
            var expectedClaim = access.claim();
            var lookup = directory.inspect(guildId, expectedClaim == null ? null : expectedClaim.applicationId());
            if (lookup instanceof CheckInGuildDirectory.LookupResult.Unavailable) {
                return new Unavailable<>(Unavailable.Reason.DISCORD, "discord_unavailable",
                        "Discord could not verify guild ownership. Try again shortly.");
            }
            if (!(lookup instanceof CheckInGuildDirectory.LookupResult.Present(var guild))) {
                return new Conflict<>(Conflict.Reason.BOT_ABSENT, "bot_absent",
                        "Invite the bot to manage shoutouts for this guild.");
            }
            boolean isOwner = guild.ownerId().equals(actor.discordId());
            if (!isOwner && (actor instanceof GuildActor.Dashboard || !guild.isAdministrator(actor.discordId()))) {
                return new Forbidden<>(Forbidden.Reason.NOT_AUTHORIZED, "not_authorized",
                        "You do not have permission to manage shoutouts for this guild.");
            }
            return tx.execute(_ -> apply(actor, guildId, guild.ownerId(), expectedClaim, operation, names, confirmed));
        } catch (DataAccessException | TransactionException failure) {
            log.warn("Shoutout configuration failed guildId={}", guildId, failure);
            return new Unavailable<>(Unavailable.Reason.STORAGE, "storage_unavailable",
                    "Shoutout settings are temporarily unavailable.");
        }
    }

    private DashboardAccess dashboardAccess(GuildActor.Dashboard dashboard, String guildId) {
        return Objects.requireNonNull(tx.execute(_ -> {
            if (!configurations.hasActiveDashboardSession(
                    dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant())) {
                return new DashboardAccess(null, staleSession());
            }
            var claim = configurations.findClaim(dashboard.accountId(), guildId).orElse(null);
            if (claim == null || !"ACTIVE".equals(claim.state())) {
                return new DashboardAccess(null, notEnrolled());
            }
            return new DashboardAccess(claim, null);
        }));
    }

    private GuildOperationOutcome<View> apply(GuildActor actor, String guildId, String liveOwnerId,
                                              @Nullable ClaimInfo expectedClaim, Operation operation,
                                              List<String> rawNames, boolean confirmed) {
        UUID accountId;
        if (actor instanceof GuildActor.Dashboard dashboard) {
            accountId = configurations.lockDashboardAccount(
                    dashboard.accountId(), dashboard.loginVersion(), dashboard.sessionId(), clock.instant()).orElse(null);
            if (accountId == null) {
                return staleSession();
            }
        } else {
            accountId = configurations.lockOwner(liveOwnerId).orElse(null);
            if (accountId == null) {
                return notEnrolled();
            }
        }
        var claim = configurations.lockClaim(accountId, guildId).orElse(null);
        if (claim == null || !"ACTIVE".equals(claim.state())
                || (actor instanceof GuildActor.Discord discord && !claim.enrollment().equals(discord.enrollment()))
                || configurations.owned(guildId, accountId, claim.enrollment()).isEmpty()) {
            return notEnrolled();
        }
        if (expectedClaim != null && !expectedClaim.equals(claim)) {
            return new Conflict<>(Conflict.Reason.STALE_ENROLLMENT, "stale_enrollment",
                    "Guild enrollment changed. Reload and try again.");
        }
        if (actor instanceof GuildActor.Discord && configuredGuilds.missing(guildId)) {
            return new Conflict<>(Conflict.Reason.BOT_ABSENT, "bot_absent",
                    "Invite the bot to manage shoutouts for this guild.");
        }

        var overview = streamers.overview(accountId);
        var streamer = overview.current();
        if (streamer == null || !"ACTIVE".equals(streamer.state())) {
            return operation == Operation.DISPLAY && actor instanceof GuildActor.Dashboard
                    ? new GuildOperationOutcome.Success<>(new View(false, false, false, null, "NOT_CONFIGURED", List.of()))
                    : new Conflict<>(Conflict.Reason.NOT_CONFIGURED, "streamer_required",
                            "Connect an active primary Twitch streamer to manage shoutouts.");
        }

        if (operation == Operation.REMOVE_ALL) {
            if (!confirmed) {
                return new GuildOperationOutcome.ValidationFailed<>("confirmation_required",
                        "Confirm that you want to remove all shoutout names.");
            }
            db.update("DELETE FROM twitch_auto_shoutout WHERE account_id = ?", accountId);
        } else if (operation != Operation.DISPLAY) {
            var names = new LinkedHashSet<String>();
            for (String raw : rawNames) {
                String name = normalize(raw);
                if (name == null) {
                    return invalidNames();
                }
                if (!names.add(name) && operation == Operation.ADD) {
                    return duplicateNames();
                }
            }
            if (names.isEmpty()) {
                return invalidNames();
            }
            if (operation == Operation.ADD && list(accountId).stream().anyMatch(names::contains)) {
                return duplicateNames();
            }
            for (String name : names) {
                if (operation == Operation.ADD) {
                    db.update("INSERT INTO twitch_auto_shoutout (account_id, chatter_login) VALUES (?, ?)", accountId, name);
                } else {
                    db.update("DELETE FROM twitch_auto_shoutout WHERE account_id = ? AND chatter_login = ?", accountId, name);
                }
            }
        }

        var assignment = chat.overview(accountId);
        String chatStatus = assignment == null ? "NOT_CONFIGURED"
                : assignment.disabledByAdministrator() || !overview.twitchAvailable() ? "PAUSED"
                : assignment.reauthorizationRequired() ? "REAUTHORIZATION_REQUIRED" : "READY";
        return new GuildOperationOutcome.Success<>(new View(true,
                ready(streamer, TwitchCapability.CHAT_READ), ready(streamer, TwitchCapability.RAID_SHOUTOUTS),
                assignment == null ? null : assignment.mode(), chatStatus, list(accountId)));
    }

    private List<String> list(UUID accountId) {
        return db.queryForList("""
                SELECT chatter_login FROM twitch_auto_shoutout WHERE account_id = ? ORDER BY chatter_login
                """, String.class, accountId);
    }

    private static boolean ready(StreamerLinks.LinkView streamer, TwitchCapability capability) {
        return streamer.capabilities().stream().anyMatch(view -> view.id().equals(capability.name()) && view.ready());
    }

    static @Nullable String normalize(@Nullable String name) {
        if (name == null) {
            return null;
        }
        String normalized = name.strip().toLowerCase(Locale.ROOT);
        return LOGIN.matcher(normalized).matches() ? normalized : null;
    }

    private static GuildOperationOutcome<View> duplicateNames() {
        return new Conflict<>(Conflict.Reason.ALREADY_CONFIGURED, "duplicate_names",
                "A shoutout name is duplicated or already configured. Remove duplicates and try again.");
    }

    private static GuildOperationOutcome<View> invalidNames() {
        return new GuildOperationOutcome.ValidationFailed<>("invalid_names", "Enter valid Twitch logins.");
    }

    private static GuildOperationOutcome<View> notEnrolled() {
        return new Forbidden<>(Forbidden.Reason.NOT_ENROLLED, "not_enrolled",
                "The current guild owner must have an active enrollment.");
    }

    private static GuildOperationOutcome<View> staleSession() {
        return new GuildOperationOutcome.Unauthenticated<>("stale_session", "Sign in again to manage shoutouts.");
    }

    private record DashboardAccess(@Nullable ClaimInfo claim, @Nullable GuildOperationOutcome<View> rejection) {}

    public enum Operation { DISPLAY, ADD, REMOVE, REMOVE_ALL }

    public record View(boolean streamerLinked, boolean chatReadReady, boolean raidShoutoutsReady,
                       @Nullable String chatMode, String chatStatus, List<String> names) {}
}
