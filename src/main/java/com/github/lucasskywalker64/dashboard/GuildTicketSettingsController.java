package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.ticket.GetTicketSettingsQuery;
import com.github.lucasskywalker64.guild.ticket.PostTicketPanelCommand;
import com.github.lucasskywalker64.guild.ticket.PostedPanelView;
import com.github.lucasskywalker64.guild.ticket.SetupTicketSettingsCommand;
import com.github.lucasskywalker64.guild.ticket.TicketConfigurationHandler;
import com.github.lucasskywalker64.guild.ticket.TicketGuildDirectory;
import com.github.lucasskywalker64.guild.ticket.TicketSettingsView;
import com.github.lucasskywalker64.guild.ticket.UpdateTicketSettingsCommand;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/tickets")
class GuildTicketSettingsController {

    private final TicketConfigurationHandler handler;
    private final TicketGuildDirectory directory;

    GuildTicketSettingsController(TicketConfigurationHandler handler, TicketGuildDirectory directory) {
        this.handler = handler;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> get(@AuthenticationPrincipal Principal principal, @PathVariable String guildId) {
        return respondSettings(handler.get(new GetTicketSettingsQuery(actor(principal), guildId), directory));
    }

    @PostMapping("/setup")
    ResponseEntity<?> setup(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                            @RequestBody SetupRequest request) {
        if (request == null || request.enrollment() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request", "Enrollment is required."));
        }
        return respondSettings(handler.setup(new SetupTicketSettingsCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.categoryId(),
                request.supportRoleId(),
                request.logChannelId(),
                request.maxOpenTicketsPerUser(),
                request.autoCloseAfterHours(),
                request.introMessage(),
                request.panelTitle(),
                request.panelDescription()), directory));
    }

    @PutMapping
    ResponseEntity<?> update(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                             @RequestBody UpdateRequest request) {
        if (request == null || request.enrollment() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request", "Enrollment is required."));
        }
        if (request.categoryId() == null || request.supportRoleId() == null || request.logChannelId() == null
                || request.maxOpenTicketsPerUser() == null || request.autoCloseAfterHours() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request",
                            "Category, support role, log channel, and ticket limits are required."));
        }
        return respondSettings(handler.update(new UpdateTicketSettingsCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.categoryId(),
                request.supportRoleId(),
                request.logChannelId(),
                request.maxOpenTicketsPerUser(),
                request.autoCloseAfterHours(),
                true, request.introMessage(),
                true, request.panelTitle(),
                true, request.panelDescription()), directory));
    }

    @PostMapping("/panel")
    ResponseEntity<?> postPanel(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                                @RequestBody PanelRequest request) {
        if (request == null || request.enrollment() == null || request.channelId() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request", "Enrollment and target channel are required."));
        }
        return respondPanel(handler.postPanel(new PostTicketPanelCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.channelId(),
                request.title(),
                request.description()), directory));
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

    private static ResponseEntity<?> respondSettings(GuildOperationOutcome<TicketSettingsView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var view) -> {
                var c = view.configuration();
                yield ResponseEntity.ok(new SettingsResponse(
                        view.guildId(),
                        view.enrollment(),
                        view.configured(),
                        c == null ? null : new ConfigResponse(
                                c.categoryId(),
                                c.supportRoleId(),
                                c.logChannelId(),
                                c.maxOpenTicketsPerUser(),
                                c.autoCloseAfterHours(),
                                c.introMessage(),
                                c.panelTitle(),
                                c.panelDescription()),
                        view.categoryMissing(),
                        view.supportRoleMissing(),
                        view.logChannelMissing(),
                        view.categories().stream().map(x -> new ResourceItem(x.id(), x.name())).toList(),
                        view.textChannels().stream().map(x -> new ResourceItem(x.id(), x.name())).toList(),
                        view.roles().stream().map(x -> new ResourceItem(x.id(), x.name())).toList()));
            }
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

    private static ResponseEntity<?> respondPanel(GuildOperationOutcome<PostedPanelView> outcome) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var posted) ->
                    ResponseEntity.ok(new PanelResponse(posted.guildId(), posted.channelId(), posted.messageId()));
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

    record SetupRequest(
            @Nullable UUID enrollment,
            @Nullable String categoryId,
            @Nullable String supportRoleId,
            @Nullable String logChannelId,
            @Nullable Integer maxOpenTicketsPerUser,
            @Nullable Integer autoCloseAfterHours,
            @Nullable String introMessage,
            @Nullable String panelTitle,
            @Nullable String panelDescription
    ) {}

    record UpdateRequest(
            @Nullable UUID enrollment,
            @Nullable String categoryId,
            @Nullable String supportRoleId,
            @Nullable String logChannelId,
            @Nullable Integer maxOpenTicketsPerUser,
            @Nullable Integer autoCloseAfterHours,
            @Nullable String introMessage,
            @Nullable String panelTitle,
            @Nullable String panelDescription
    ) {}

    record PanelRequest(
            @Nullable UUID enrollment,
            @Nullable String channelId,
            @Nullable String title,
            @Nullable String description
    ) {}

    record SettingsResponse(
            String guildId,
            UUID enrollment,
            boolean configured,
            @Nullable ConfigResponse configuration,
            boolean categoryMissing,
            boolean supportRoleMissing,
            boolean logChannelMissing,
            List<ResourceItem> categories,
            List<ResourceItem> textChannels,
            List<ResourceItem> roles
    ) {}

    record ConfigResponse(
            String categoryId,
            String supportRoleId,
            String logChannelId,
            int maxOpenTicketsPerUser,
            int autoCloseAfterHours,
            @Nullable String introMessage,
            @Nullable String panelTitle,
            @Nullable String panelDescription
    ) {}

    record ResourceItem(String id, String name) {}

    record PanelResponse(String guildId, String channelId, String messageId) {}

    record ErrorBody(String code, String message) {}
}
