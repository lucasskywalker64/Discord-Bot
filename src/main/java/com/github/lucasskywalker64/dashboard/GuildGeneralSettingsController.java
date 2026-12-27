package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildDirectory;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.general.GeneralSettingsHandler;
import com.github.lucasskywalker64.guild.general.GeneralSettingsView;
import com.github.lucasskywalker64.guild.general.GetGeneralSettingsQuery;
import com.github.lucasskywalker64.guild.general.MemberCountGatewayLookup;
import com.github.lucasskywalker64.guild.general.MemberCountStatus;
import com.github.lucasskywalker64.guild.general.SetMemberCountChannelCommand;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/general")
class GuildGeneralSettingsController {

    private final GeneralSettingsHandler handler;
    private final GuildDirectory directory;
    private final MemberCountGatewayLookup gatewayLookup;

    GuildGeneralSettingsController(GeneralSettingsHandler handler, GuildDirectory directory,
                                   MemberCountGatewayLookup gatewayLookup) {
        this.handler = handler;
        this.directory = directory;
        this.gatewayLookup = gatewayLookup;
    }

    @GetMapping
    ResponseEntity<?> get(@AuthenticationPrincipal Principal principal, @PathVariable String guildId) {
        return respond(handler.get(new GetGeneralSettingsQuery(actor(principal), guildId), directory));
    }

    @PutMapping
    ResponseEntity<?> update(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                             @RequestBody UpdateRequest request) {
        if (request == null || request.enrollment() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request", "Enrollment is required."));
        }
        return respond(handler.setMemberCountChannel(
                new SetMemberCountChannelCommand(actor(principal), guildId, request.enrollment(),
                        request.memberCountChannelId()),
                directory,
                gatewayLookup.gatewayFor(guildId)));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorBody> unreadable() {
        return ResponseEntity.badRequest()
                .body(new ErrorBody("invalid_request", "Invalid request body."));
    }

    private static GuildActor.Dashboard actor(Principal principal) {
        return new GuildActor.Dashboard(
                principal.accountId(), principal.discord().id(), principal.sessionId(), principal.loginVersion());
    }

    private static ResponseEntity<?> respond(GuildOperationOutcome<GeneralSettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> ResponseEntity.ok(new SettingsResponse(
                    view.guildId(),
                    view.enrollment(),
                    view.memberCountChannelId(),
                    view.memberCountChannelMissing(),
                    view.voiceChannels().stream()
                            .map(channel -> new VoiceChannelResponse(channel.id(), channel.name()))
                            .toList(),
                    MemberCountStatusResponse.from(view.memberCountStatus())));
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

    record UpdateRequest(@Nullable UUID enrollment, @Nullable String memberCountChannelId) {}

    record SettingsResponse(String guildId, UUID enrollment, @Nullable String memberCountChannelId,
                            boolean memberCountChannelMissing, List<VoiceChannelResponse> voiceChannels,
                            MemberCountStatusResponse memberCountStatus) {}

    record MemberCountStatusResponse(String state, @Nullable Instant lastSyncedAt,
                                     @Nullable Integer lastMemberCount, @Nullable String failureReason) {
        static MemberCountStatusResponse from(MemberCountStatus status) {
            return new MemberCountStatusResponse(
                    status.state().name(),
                    status.lastSyncedAt(),
                    status.lastMemberCount(),
                    status.failureReason());
        }
    }

    record VoiceChannelResponse(String id, String name) {}

    record ErrorBody(String code, String message) {}
}
