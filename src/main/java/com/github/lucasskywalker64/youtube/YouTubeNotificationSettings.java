package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Conflict;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Forbidden;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Success;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Unauthenticated;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.Unavailable;
import com.github.lucasskywalker64.guild.GuildOperationOutcome.ValidationFailed;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory.GuildEmoji;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory.GuildView;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory.NotificationChannel;
import com.github.lucasskywalker64.guild.NotificationGuildDirectory.PingRole;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
public class YouTubeNotificationSettings {

    public static final int MAX_MESSAGE_LENGTH = 1900;
    private static final Pattern DISCORD_ID = Pattern.compile("[0-9]{1,20}");

    private final GuildConfigurationRepository configurations;
    private final ConfiguredGuilds routing;
    private final YouTubeNotificationsRepository repository;
    private final InstallationConfigurationService installation;
    private final YouTubeProvider provider;
    private final TransactionTemplate tx;
    private final Clock clock;

    YouTubeNotificationSettings(GuildConfigurationRepository configurations, ConfiguredGuilds routing,
                                YouTubeNotificationsRepository repository, InstallationConfigurationService installation,
                                YouTubeProvider provider, PlatformTransactionManager transactions, Clock clock) {
        this.configurations = configurations;
        this.routing = routing;
        this.repository = repository;
        this.installation = installation;
        this.provider = provider;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    public record Access(GuildActor actor, String guildId, @Nullable UUID expectedEnrollment) {}

    public record Fields(@Nullable String destinationId, @Nullable String message, @Nullable String roleId,
                         boolean roleSpecified) {
        public Fields(@Nullable String destinationId, @Nullable String message, @Nullable String roleId) {
            this(destinationId, message, roleId, roleId != null);
        }
    }

    public record Follow(String channelId, String name, String destinationId, String message, @Nullable String roleId,
                         int version, String status, @Nullable String problem, boolean uncertainDelivery) {}

    public record View(String guildId, UUID enrollment, boolean configured, List<Follow> follows,
                       List<NotificationChannel> channels, List<PingRole> roles, List<GuildEmoji> emojis) {}

    public GuildOperationOutcome<View> list(Access access, NotificationGuildDirectory directory) {
        return operate(access, directory, (authorized, guild) -> locked(access, authorized, () -> view(authorized, guild)));
    }

    public GuildOperationOutcome<View> add(Access access, NotificationGuildDirectory directory,
                                          String name, Fields fields) {
        String input = name.strip();
        if (input.isEmpty() || input.length() > 100 || input.codePoints().anyMatch(Character::isWhitespace)) {
            return new ValidationFailed<>("invalid_source", "Enter a YouTube @handle, legacy username, or channel ID.");
        }
        if (fields.destinationId() == null) {
            return new ValidationFailed<>("missing_fields", "A destination channel is required.");
        }
        String message = normalizeMessage(fields.message());
        String roleId = normalizeRole(fields.roleId());
        var normalized = new Fields(fields.destinationId(), message, roleId, true);
        return operate(access, directory, (authorized, guild) -> {
            var invalid = validate(access.guildId(), normalized, guild);
            if (invalid != null) return invalid;
            var setup = installation.youTubeSettings();
            if (!setup.ready()) {
                return new Unavailable<>(Unavailable.Reason.YOUTUBE, "youtube_unconfigured", "Ask the installation administrator to configure YouTube.");
            }
            var channel = provider.findChannel(input, setup.apiKey()).orElse(null);
            if (channel == null) return new ValidationFailed<>("unknown_youtube_channel", "YouTube could not find that channel.");
            var id = UUID.randomUUID();
            var callbackId = UUID.randomUUID();
            String secret = YouTubeSubscriptions.newSecret();
            return locked(access, authorized, () -> {
                var currentSetup = installation.youTubeSettings();
                if (!currentSetup.ready()) {
                    return new Unavailable<>(Unavailable.Reason.YOUTUBE, "youtube_unconfigured",
                            "Ask the installation administrator to configure YouTube.");
                }
                var source = new YouTubeNotificationsRepository.NewSource(id, callbackId, access.guildId(),
                        authorized.enrollment(), channel.id(), channel.name(), normalized.destinationId(),
                        normalized.message(), normalized.roleId(), currentSetup.webhookUrl() + "/" + callbackId, secret);
                return repository.add(source, clock.instant()) ? view(authorized, guild)
                        : new Conflict<>(Conflict.Reason.ALREADY_CONFIGURED, "already_followed", "This guild already follows that YouTube channel.");
            });
        });
    }

    public GuildOperationOutcome<View> edit(Access access, NotificationGuildDirectory directory,
                                           String target, @Nullable Integer version, Fields fields) {
        if (fields.destinationId() == null && fields.message() == null && !fields.roleSpecified()) {
            return new ValidationFailed<>("no_changes", "Choose a destination, message, or ping role to change.");
        }
        var normalized = new Fields(fields.destinationId(),
                fields.message() == null ? null : normalizeMessage(fields.message()),
                normalizeRole(fields.roleId()), fields.roleSpecified());
        return operate(access, directory, (authorized, guild) -> {
            var invalid = validate(access.guildId(), normalized, guild);
            if (invalid != null) return invalid;
            return locked(access, authorized, () -> {
                var source = repository.findTarget(access.guildId(), authorized.enrollment(), target.strip()).orElse(null);
                if (source == null) return unknownSource();
                int expectedVersion = version == null ? source.version() : version;
                String destination = normalized.destinationId() == null ? source.destinationId() : normalized.destinationId();
                String message = normalized.message() == null ? source.message() : normalized.message();
                String role = normalized.roleSpecified() ? normalized.roleId() : source.roleId();
                if (!YouTubeDeliveryWorker.fitsDiscordLimit(access.guildId(), role, message)) {
                    return renderedMessageTooLong();
                }
                boolean edited = repository.edit(source.id(), expectedVersion, destination, message, role);
                return edited ? view(authorized, guild) : new Conflict<>(Conflict.Reason.STALE_SETTINGS, "stale_source",
                        "That source was edited elsewhere. Reload the current settings.");
            });
        });
    }

    public GuildOperationOutcome<View> remove(Access access, NotificationGuildDirectory directory, String target) {
        return operate(access, directory, (authorized, guild) -> locked(access, authorized, () -> {
            var source = repository.findTarget(access.guildId(), authorized.enrollment(), target.strip()).orElse(null);
            if (source == null) return unknownSource();
            repository.remove(source.id(), clock.instant());
            return view(authorized, guild);
        }));
    }

    private GuildOperationOutcome<View> operate(Access access, NotificationGuildDirectory directory,
                                                BiFunction<Authorized, GuildView, GuildOperationOutcome<View>> operation) {
        try {
            Authorized authorized;
            if (access.actor() instanceof GuildActor.Dashboard actor) {
                var check = Objects.requireNonNull(tx.execute(_ -> {
                    boolean current = configurations.hasActiveDashboardSession(actor.accountId(), actor.loginVersion(),
                            actor.sessionId(), clock.instant());
                    return new DashboardCheck(current, current
                            ? configurations.findClaim(actor.accountId(), access.guildId()).orElse(null) : null);
                }));
                if (!check.current()) return sessionEnded();
                var claim = check.claim();
                if (claim == null || !"ACTIVE".equals(claim.state())) return enrollmentRequired();
                if (access.expectedEnrollment() != null && !access.expectedEnrollment().equals(claim.enrollment())) {
                    return enrollmentChanged();
                }
                authorized = new Authorized(access.guildId(), claim.enrollment(), claim.applicationId());
            } else {
                var actor = (GuildActor.Discord) access.actor();
                if (!actor.enrollment().equals(routing.enrollment(access.guildId()))) return enrollmentRequired();
                authorized = new Authorized(access.guildId(), actor.enrollment(), null);
            }
            return switch (directory.inspect(access.guildId(), authorized.applicationId(), true)) {
                case NotificationGuildDirectory.LookupResult.Absent _ ->
                        new Conflict<>(Conflict.Reason.BOT_ABSENT, "bot_absent", "Invite the bot to this guild first.");
                case NotificationGuildDirectory.LookupResult.Unavailable _ ->
                        new Unavailable<>(Unavailable.Reason.DISCORD, "discord_unavailable", "Discord is unavailable. Try again later.");
                case NotificationGuildDirectory.LookupResult.Present(var guild) -> {
                    if (access.actor() instanceof GuildActor.Dashboard actor && !guild.ownerId().equals(actor.discordId())) {
                        yield new Forbidden<>(Forbidden.Reason.NOT_OWNER, "not_owner", "Only the current guild owner can manage these settings in the dashboard.");
                    }
                    // The Discord adapter runs after Discord accepts a guild command, including an explicit grant.
                    yield operation.apply(authorized, guild);
                }
            };
        } catch (YouTubeProvider.Unavailable _) {
            return new Unavailable<>(Unavailable.Reason.YOUTUBE, "youtube_unavailable", "YouTube is unavailable. Try again later.");
        } catch (DataAccessException | TransactionException _) {
            return new Unavailable<>(Unavailable.Reason.STORAGE, "storage_unavailable", "YouTube settings are unavailable. Try again later.");
        }
    }

    private GuildOperationOutcome<View> locked(Access access, Authorized authorized,
                                               Supplier<GuildOperationOutcome<View>> operation) {
        return tx.execute(_ -> {
            if (access.actor() instanceof GuildActor.Dashboard actor) {
                if (configurations.lockDashboardAccount(actor.accountId(), actor.loginVersion(),
                        actor.sessionId(), clock.instant()).isEmpty()) return sessionEnded();
                var claim = configurations.lockClaim(actor.accountId(), access.guildId()).orElse(null);
                if (claim == null || !authorized.enrollment().equals(claim.enrollment())
                        || !Objects.equals(authorized.applicationId(), claim.applicationId())) {
                    return enrollmentChanged();
                }
                if (configurations.owned(access.guildId(), actor.accountId(), authorized.enrollment()).isEmpty()) {
                    return enrollmentRequired();
                }
            } else if (configurations.lockActiveEnrollment(access.guildId(), authorized.enrollment()).isEmpty()) {
                return enrollmentRequired();
            }
            return operation.get();
        });
    }

    private GuildOperationOutcome<View> view(Authorized authorized, GuildView guild) {
        var now = clock.instant();
        boolean ready = installation.youTubeSettings().ready();
        var uncertain = repository.uncertainSources(authorized.enrollment());
        var follows = repository.list(authorized.guildId(), authorized.enrollment()).stream().map(source -> {
            String status;
            @Nullable String problem;
            if (!ready) {
                status = "DISABLED";
                problem = null;
            } else if (source.verified(now)) {
                status = "ACTIVE";
                problem = null;
            } else if (source.subscriptionError() != null || source.expired(now)) {
                status = "FAILED";
                problem = "YouTube announcements are paused right now because YouTube could not be reached. The bot will keep trying.";
            } else {
                status = "PENDING";
                problem = null;
            }
            return new Follow(source.channelId(), source.name(), source.destinationId(), source.message(), source.roleId(),
                    source.version(), status, problem, uncertain.contains(source.id()));
        }).toList();
        return new Success<>(new View(authorized.guildId(), authorized.enrollment(), ready, follows,
                guild.channels(), guild.roles(), guild.emojis()));
    }

    private static @Nullable ValidationFailed<View> validate(String guildId, Fields fields, GuildView guild) {
        var destination = fields.destinationId();
        if (destination != null && (!DISCORD_ID.matcher(destination).matches() || !guild.hasNotificationChannel(destination))) {
            return new ValidationFailed<>("invalid_destination", "Choose a text channel, announcement channel, or active public thread in this guild.");
        }
        var role = fields.roleId();
        if (role != null && (!DISCORD_ID.matcher(role).matches() || !guild.hasPingRole(role))) {
            return new ValidationFailed<>("invalid_role", "Choose a ping role in this guild.");
        }
        var message = fields.message();
        if (message != null && message.length() > MAX_MESSAGE_LENGTH) {
            return new ValidationFailed<>("invalid_message", "Enter an announcement message of up to 1900 characters.");
        }
        if (message != null && fields.roleSpecified() && !YouTubeDeliveryWorker.fitsDiscordLimit(guildId, role, message)) {
            return renderedMessageTooLong();
        }
        return null;
    }

    private static String normalizeMessage(@Nullable String message) {
        return message == null || message.isBlank() ? "" : message;
    }

    private static @Nullable String normalizeRole(@Nullable String roleId) {
        return roleId == null || roleId.isBlank() ? null : roleId.strip();
    }

    private static ValidationFailed<View> renderedMessageTooLong() {
        return new ValidationFailed<>("invalid_message", "The rendered announcement message exceeds Discord's 2000-character limit.");
    }

    private static Forbidden<View> enrollmentRequired() {
        return new Forbidden<>(Forbidden.Reason.NOT_ENROLLED, "guild_not_enrolled", "This guild needs an active enrollment.");
    }

    private static Conflict<View> enrollmentChanged() {
        return new Conflict<>(Conflict.Reason.STALE_ENROLLMENT, "enrollment_changed", "This guild enrollment changed. Reload the current settings.");
    }

    private static Unauthenticated<View> sessionEnded() {
        return new Unauthenticated<>("session_ended", "Sign in again to manage these settings.");
    }

    private static ValidationFailed<View> unknownSource() {
        return new ValidationFailed<>("unknown_source", "Choose a followed YouTube channel or enter its channel ID.");
    }

    private record Authorized(String guildId, UUID enrollment, @Nullable String applicationId) {}

    private record DashboardCheck(boolean current, GuildConfigurationRepository.@Nullable ClaimInfo claim) {}
}
