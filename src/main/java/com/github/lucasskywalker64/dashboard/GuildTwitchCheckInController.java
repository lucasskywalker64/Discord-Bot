package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.checkin.CheckInGuildDirectory;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.AddCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.EditCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.ListQuery;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.RemoveCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.SettingsView;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardOperations.TrackingMode;
import jakarta.servlet.http.HttpServletRequest;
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

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/twitch/check-in")
class GuildTwitchCheckInController {

    private static final Set<String> FORBIDDEN_PROVIDER_PARAMS = Set.of(
            "broadcasterId", "broadcasterUserId", "twitchUserId", "streamerId", "providerId", "accountId", "guildId");

    private final CheckInRewardHandler handler;
    private final CheckInGuildDirectory directory;

    GuildTwitchCheckInController(CheckInRewardHandler handler, CheckInGuildDirectory directory) {
        this.handler = handler;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> list(@AuthenticationPrincipal Principal principal,
                           @PathVariable String guildId,
                           HttpServletRequest servletRequest) {
        if (hasForbiddenProviderQueryParam(servletRequest, false)) {
            return forbiddenProviderId();
        }
        return respond(handler.list(new ListQuery(actor(principal), guildId), directory));
    }

    @PostMapping
    ResponseEntity<?> add(@AuthenticationPrincipal Principal principal,
                          @PathVariable String guildId,
                          @RequestBody AddRequest request,
                          HttpServletRequest servletRequest) {
        if (hasForbiddenProviderQueryParam(servletRequest, false) || (request != null && request.hasProviderId())) {
            return forbiddenProviderId();
        }
        if (request == null || request.enrollment() == null || request.streamerBindingId() == null
                || request.rewardId() == null) {
            return ResponseEntity.badRequest().body(new ErrorBody(
                    "invalid_request",
                    "Enrollment, streamer binding, and reward are required."));
        }
        TrackingMode mode = parseMode(request.mode());
        if (mode == null) {
            return ResponseEntity.badRequest().body(new ErrorBody(
                    "invalid_tracking_mode", "Choose either FIRST or Check-in tracking."));
        }
        return respond(handler.add(new AddCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.streamerBindingId(),
                request.rewardId(),
                mode,
                request.vipEnabled(),
                request.requiredCount(),
                request.durationDays()), directory));
    }

    @PutMapping("/{rewardId}")
    ResponseEntity<?> edit(@AuthenticationPrincipal Principal principal,
                           @PathVariable String guildId,
                           @PathVariable String rewardId,
                           @RequestBody EditRequest request,
                           HttpServletRequest servletRequest) {
        if (hasForbiddenProviderQueryParam(servletRequest, false) || (request != null && request.hasProviderId())) {
            return forbiddenProviderId();
        }
        if (request == null || request.enrollment() == null || request.streamerBindingId() == null
                || request.version() == null) {
            return ResponseEntity.badRequest().body(new ErrorBody(
                    "invalid_request",
                    "Enrollment, streamer binding, and version are required."));
        }
        TrackingMode mode = parseMode(request.mode());
        if (mode == null) {
            return ResponseEntity.badRequest().body(new ErrorBody(
                    "invalid_tracking_mode", "Choose either FIRST or Check-in tracking."));
        }
        return respond(handler.edit(new EditCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.streamerBindingId(),
                rewardId,
                request.version(),
                mode,
                request.vipEnabled(),
                request.requiredCount(),
                request.durationDays()), directory));
    }

    @DeleteMapping("/{rewardId}")
    ResponseEntity<?> remove(@AuthenticationPrincipal Principal principal,
                             @PathVariable String guildId,
                             @PathVariable String rewardId,
                             @RequestParam("enrollment") UUID enrollment,
                             @RequestParam UUID streamerBindingId,
                             @RequestParam int version,
                             HttpServletRequest servletRequest) {
        if (hasForbiddenProviderQueryParam(servletRequest, true)) {
            return forbiddenProviderId();
        }
        return respond(handler.remove(new RemoveCommand(
                actor(principal),
                guildId,
                enrollment,
                streamerBindingId,
                rewardId,
                version), directory));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidRequest() {
        return ResponseEntity.badRequest()
                .body(new ErrorBody("invalid_request", "Invalid request parameters."));
    }

    private static boolean hasForbiddenProviderQueryParam(HttpServletRequest request, boolean delete) {
        var params = request.getParameterMap().keySet();
        if (!delete && params.contains("streamerBindingId")) {
            return true;
        }
        for (String forbidden : FORBIDDEN_PROVIDER_PARAMS) {
            if (params.contains(forbidden)) {
                return true;
            }
        }
        return false;
    }

    private static ResponseEntity<ErrorBody> forbiddenProviderId() {
        return ResponseEntity.badRequest().body(new ErrorBody(
                "client_provider_id_forbidden",
                "Streamer and account identities are resolved from your session and cannot be supplied by the client."));
    }

    private static @Nullable TrackingMode parseMode(@Nullable String value) {
        return switch (value) {
            case null -> TrackingMode.CHECK_IN;
            case "CHECK_IN" -> TrackingMode.CHECK_IN;
            case "FIRST" -> TrackingMode.FIRST;
            default -> null;
        };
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
        StreamerResponse streamer = view.streamer() == null ? null : new StreamerResponse(
                view.streamer().bindingId(),
                view.streamer().twitchUserId(),
                view.streamer().login(),
                view.streamer().reauthorizationRequired(),
                view.streamer().reauthorizationReason(),
                view.streamer().redemptionsCapabilityReady(),
                view.streamer().vipManagementCapabilityReady());
        VipStatusResponse vipStatus = new VipStatusResponse(
                view.vipStatus().status().name(),
                view.vipStatus().detail(),
                view.vipStatus().activeManagedVipCount(),
                view.vipStatus().pendingGrantRetries(),
                view.vipStatus().pendingExpirationRetries(),
                view.vipStatus().lastFailureCode(),
                view.vipStatus().lastFailureMessage(),
                view.vipStatus().lastFailureAt());
        return new SettingsResponse(
                view.guildId(),
                view.enrollment(),
                view.twitchEnabled(),
                view.streamerState().name(),
                streamer,
                view.chatStatus().name(),
                view.chatDetail(),
                view.eventSubStatus().name(),
                view.eventSubError(),
                view.catalogStatus().name(),
                view.catalogMessage(),
                vipStatus,
                view.availableRewards().stream().map(r -> new AvailableRewardResponse(
                        r.rewardId(), r.title(), r.cost(), r.enabled(), r.paused(), r.configured())).toList(),
                view.configuredRewards().stream().map(r -> new ConfiguredRewardResponse(
                        r.rewardId(), r.title(), r.mode().name(), r.vipEnabled(), r.requiredCount(), r.durationDays(),
                        r.version(), r.missingOnTwitch(), r.twitchEnabled(), r.twitchPaused())).toList());
    }

    record AddRequest(
            @Nullable UUID enrollment,
            @Nullable UUID streamerBindingId,
            @Nullable String rewardId,
            @Nullable String mode,
            @Nullable Boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays,
            @Nullable String broadcasterId,
            @Nullable String broadcasterUserId,
            @Nullable String twitchUserId,
            @Nullable String streamerId,
            @Nullable String providerId,
            @Nullable String accountId,
            @Nullable String guildId
    ) {
        boolean hasProviderId() {
            return broadcasterId != null || broadcasterUserId != null || twitchUserId != null
                    || streamerId != null || providerId != null || accountId != null || guildId != null;
        }
    }

    record EditRequest(
            @Nullable UUID enrollment,
            @Nullable UUID streamerBindingId,
            @Nullable Integer version,
            @Nullable String mode,
            @Nullable Boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays,
            @Nullable String broadcasterId,
            @Nullable String broadcasterUserId,
            @Nullable String twitchUserId,
            @Nullable String streamerId,
            @Nullable String providerId,
            @Nullable String accountId,
            @Nullable String guildId
    ) {
        boolean hasProviderId() {
            return broadcasterId != null || broadcasterUserId != null || twitchUserId != null
                    || streamerId != null || providerId != null || accountId != null || guildId != null;
        }
    }

    record SettingsResponse(
            String guildId,
            UUID enrollment,
            boolean twitchEnabled,
            String streamerState,
            @Nullable StreamerResponse streamer,
            String chatStatus,
            @Nullable String chatDetail,
            String eventSubStatus,
            @Nullable String eventSubError,
            String catalogStatus,
            @Nullable String catalogMessage,
            VipStatusResponse vipStatus,
            List<AvailableRewardResponse> availableRewards,
            List<ConfiguredRewardResponse> configuredRewards
    ) {}

    record VipStatusResponse(
            String status,
            @Nullable String detail,
            int activeManagedVipCount,
            int pendingGrantRetries,
            int pendingExpirationRetries,
            @Nullable String lastFailureCode,
            @Nullable String lastFailureMessage,
            @Nullable Instant lastFailureAt
    ) {}

    record StreamerResponse(
            UUID bindingId,
            String twitchUserId,
            String login,
            boolean reauthorizationRequired,
            @Nullable String reauthorizationReason,
            boolean redemptionsCapabilityReady,
            boolean vipManagementCapabilityReady
    ) {}

    record AvailableRewardResponse(
            String rewardId,
            String title,
            int cost,
            boolean enabled,
            boolean paused,
            boolean configured
    ) {}

    record ConfiguredRewardResponse(
            String rewardId,
            String title,
            String mode,
            boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays,
            int version,
            boolean missingOnTwitch,
            boolean twitchEnabled,
            boolean twitchPaused
    ) {}

    record ErrorBody(String code, String message) {}
}
