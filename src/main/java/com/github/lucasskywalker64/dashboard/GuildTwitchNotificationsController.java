package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationGuildDirectory;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.AddCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.EditCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.ListQuery;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/twitch/notifications")
class GuildTwitchNotificationsController {

    private final TwitchNotificationHandler handler;
    private final TwitchNotificationGuildDirectory directory;

    GuildTwitchNotificationsController(TwitchNotificationHandler handler,
                                       TwitchNotificationGuildDirectory directory) {
        this.handler = handler;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> list(@AuthenticationPrincipal Principal principal, @PathVariable String guildId) {
        return respond(handler.list(new ListQuery(actor(principal), guildId), directory));
    }

    @PostMapping
    ResponseEntity<?> add(@AuthenticationPrincipal Principal principal,
                          @PathVariable String guildId,
                          @RequestBody AddRequest request) {
        if (request == null || request.enrollment() == null
                || request.username() == null || request.channelId() == null || request.message() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request",
                            "Enrollment, Twitch username, destination channel, and message are required."));
        }
        return respond(handler.add(new AddCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.username(),
                request.channelId(),
                request.message(),
                request.roleId()), directory));
    }

    @PutMapping("/{twitchUserId}")
    ResponseEntity<?> edit(@AuthenticationPrincipal Principal principal,
                           @PathVariable String guildId,
                           @PathVariable String twitchUserId,
                           @RequestBody EditRequest request) {
        if (request == null || request.enrollment() == null || request.version() == null
                || request.channelId() == null || request.message() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request",
                            "Enrollment, version, destination channel, and message are required."));
        }
        return respond(handler.edit(new EditCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                twitchUserId,
                request.version(),
                request.channelId(),
                request.message(),
                true,
                request.roleId()), directory));
    }

    @DeleteMapping("/{twitchUserId}")
    ResponseEntity<?> remove(@AuthenticationPrincipal Principal principal,
                             @PathVariable String guildId,
                             @PathVariable String twitchUserId,
                             @RequestParam("enrollment") UUID enrollment) {
        return respond(handler.remove(new RemoveCommand(
                actor(principal),
                guildId,
                enrollment,
                twitchUserId), directory));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidRequest() {
        return ResponseEntity.badRequest()
                .body(new ErrorBody("invalid_request", "Invalid request parameters."));
    }

    private static GuildActor.Dashboard actor(Principal principal) {
        return new GuildActor.Dashboard(
                principal.accountId(), principal.discord().id(), principal.sessionId(), principal.loginVersion());
    }

    private static ResponseEntity<?> respond(GuildOperationOutcome<SettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> ResponseEntity.ok(toResponse(view));
            case GuildOperationOutcome.ValidationFailed(var code, var message) ->
                    ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ErrorBody(code, message));
            case GuildOperationOutcome.Unauthenticated(var code, var message) ->
                    ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ErrorBody(code, message));
            case GuildOperationOutcome.Forbidden(_, var code, var message) ->
                    ResponseEntity.status(HttpStatus.FORBIDDEN).body(new ErrorBody(code, message));
            case GuildOperationOutcome.Conflict(_, var code, var message) ->
                    ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorBody(code, message));
            case GuildOperationOutcome.Unavailable(_, var code, var message) ->
                    ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(new ErrorBody(code, message));
        };
    }

    private static SettingsResponse toResponse(SettingsView view) {
        return new SettingsResponse(
                view.guildId(),
                view.enrollment(),
                view.twitchEnabled(),
                view.follows().stream().map(f -> new FollowResponse(
                        f.twitchUserId(),
                        f.login(),
                        f.channelId(),
                        f.channelMissing(),
                        f.message(),
                        f.roleId(),
                        f.roleMissing(),
                        f.version(),
                        f.syncStatus().name(),
                        f.syncError())).toList(),
                view.channels().stream().map(c -> new ChannelResponse(c.id(), c.name(), c.announcement())).toList(),
                view.roles().stream().map(r -> new RoleResponse(r.id(), r.name(), r.everyone())).toList(),
                view.emojis().stream().map(e -> new EmojiResponse(e.id(), e.name(), e.animated())).toList());
    }

    record AddRequest(
            @Nullable UUID enrollment,
            @Nullable String username,
            @Nullable String channelId,
            @Nullable String message,
            @Nullable String roleId
    ) {}

    record EditRequest(
            @Nullable UUID enrollment,
            @Nullable Integer version,
            @Nullable String channelId,
            @Nullable String message,
            @Nullable String roleId
    ) {}

    record SettingsResponse(
            String guildId,
            UUID enrollment,
            boolean twitchEnabled,
            List<FollowResponse> follows,
            List<ChannelResponse> channels,
            List<RoleResponse> roles,
            List<EmojiResponse> emojis
    ) {}

    record FollowResponse(
            String twitchUserId,
            String login,
            String channelId,
            boolean channelMissing,
            String message,
            @Nullable String roleId,
            boolean roleMissing,
            int version,
            String syncStatus,
            @Nullable String syncError
    ) {}

    record ChannelResponse(String id, String name, boolean announcement) {}

    record RoleResponse(String id, String name, boolean everyone) {}

    record EmojiResponse(String id, String name, boolean animated) {}

    record ErrorBody(String code, String message) {}
}
