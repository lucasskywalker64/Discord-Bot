package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.Access;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.Fields;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings.View;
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

import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/youtube/notifications")
class GuildYouTubeNotificationsController {

    private final YouTubeNotificationSettings settings;
    private final DiscordNotificationDirectory directory;

    GuildYouTubeNotificationsController(YouTubeNotificationSettings settings, DiscordNotificationDirectory directory) {
        this.settings = settings;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> list(@AuthenticationPrincipal DashboardAccounts.Principal principal, @PathVariable String guildId) {
        return respond(settings.list(access(principal, guildId, null), directory));
    }

    @PostMapping
    ResponseEntity<?> add(@AuthenticationPrincipal DashboardAccounts.Principal principal, @PathVariable String guildId,
                          @RequestBody AddRequest request) {
        if (request.enrollment() == null || request.source() == null) return invalidRequest();
        return respond(settings.add(access(principal, guildId, request.enrollment()), directory,
                request.source(), new Fields(request.destinationId(), request.message(), request.roleId(), true)));
    }

    @PutMapping("/{channelId}")
    ResponseEntity<?> edit(@AuthenticationPrincipal DashboardAccounts.Principal principal,
                           @PathVariable String guildId, @PathVariable String channelId,
                           @RequestBody EditRequest request) {
        if (request.enrollment() == null || request.version() == null) return invalidRequest();
        boolean roleSpecified = request.roleId() != null || Boolean.TRUE.equals(request.clearRole());
        String roleId = Boolean.TRUE.equals(request.clearRole()) ? null : request.roleId();
        return respond(settings.edit(access(principal, guildId, request.enrollment()), directory,
                channelId, request.version(), new Fields(request.destinationId(), request.message(), roleId, roleSpecified)));
    }

    @DeleteMapping("/{channelId}")
    ResponseEntity<?> remove(@AuthenticationPrincipal DashboardAccounts.Principal principal,
                             @PathVariable String guildId, @PathVariable String channelId, @RequestParam UUID enrollment) {
        return respond(settings.remove(access(principal, guildId, enrollment), directory, channelId));
    }

    private static Access access(DashboardAccounts.Principal principal, String guildId, @Nullable UUID enrollment) {
        return new Access(new GuildActor.Dashboard(principal.accountId(), principal.discord().id(), principal.sessionId(),
                principal.loginVersion()), guildId, enrollment);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidRequest() {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", "Check the YouTube notification settings you submitted.");
    }

    private static ResponseEntity<?> respond(GuildOperationOutcome<View> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var value) -> ResponseEntity.ok(value);
            case GuildOperationOutcome.ValidationFailed(var code, var message) -> error(HttpStatus.BAD_REQUEST, code, message);
            case GuildOperationOutcome.Unauthenticated(var code, var message) -> error(HttpStatus.UNAUTHORIZED, code, message);
            case GuildOperationOutcome.Forbidden(_, var code, var message) -> error(HttpStatus.FORBIDDEN, code, message);
            case GuildOperationOutcome.Conflict(_, var code, var message) -> error(HttpStatus.CONFLICT, code, message);
            case GuildOperationOutcome.Unavailable(_, var code, var message) -> error(HttpStatus.SERVICE_UNAVAILABLE, code, message);
        };
    }

    private static ResponseEntity<ErrorBody> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message));
    }

    private record ErrorBody(String code, String message) {}

    record AddRequest(@Nullable UUID enrollment, @Nullable String source, @Nullable String destinationId,
                      @Nullable String message, @Nullable String roleId) {}

    record EditRequest(@Nullable UUID enrollment, @Nullable Integer version, @Nullable String destinationId,
                       @Nullable String message, @Nullable String roleId, @Nullable Boolean clearRole) {}
}
