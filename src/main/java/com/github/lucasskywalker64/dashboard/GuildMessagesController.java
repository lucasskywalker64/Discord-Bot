package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.Draft;
import com.github.lucasskywalker64.guild.message.GuildMessageDirectory.PartToRemove;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler.Access;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler.RoleEmoji;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/messages")
class GuildMessagesController {

    private final GuildMessageHandler handler;
    private final GuildMessageDirectory directory;

    GuildMessagesController(GuildMessageHandler handler, GuildMessageDirectory directory) {
        this.handler = handler;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> list(@AuthenticationPrincipal Principal principal, @PathVariable String guildId) {
        return respond(handler.list(access(principal, guildId, null), directory));
    }

    @GetMapping("/{channelId}/{messageId}")
    ResponseEntity<?> preview(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                              @PathVariable String channelId, @PathVariable String messageId,
                              @RequestParam UUID enrollment) {
        return respond(handler.preview(access(principal, guildId, enrollment), directory, channelId, messageId));
    }

    @PostMapping
    ResponseEntity<?> create(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                             @RequestBody CreateRequest request) {
        if (request.enrollment() == null || request.channelId() == null || request.embed() == null) {
            return invalidRequest();
        }
        var draft = draft(request.embed(), request.message(), request.text(), request.title(), request.image(),
                Boolean.TRUE.equals(request.notifyRoles()), PartToRemove.NONE);
        return respond(handler.create(access(principal, guildId, request.enrollment()), directory,
                request.channelId(), draft, request.pairs() == null ? List.of() : request.pairs()));
    }

    @PatchMapping("/{channelId}/{messageId}")
    ResponseEntity<?> edit(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                           @PathVariable String channelId, @PathVariable String messageId, @RequestBody EditRequest request) {
        if (request.enrollment() == null || request.embed() == null) {
            return invalidRequest();
        }
        var removePart = request.removePart() == null ? PartToRemove.NONE : request.removePart();
        var draft = draft(request.embed(), request.message(), request.text(), request.title(), request.image(),
                Boolean.TRUE.equals(request.notifyRoles()), removePart);
        return respond(handler.edit(access(principal, guildId, request.enrollment()), directory, channelId, messageId, draft));
    }

    @DeleteMapping("/{channelId}/{messageId}")
    ResponseEntity<?> remove(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                             @PathVariable String channelId, @PathVariable String messageId, @RequestParam UUID enrollment) {
        return respond(handler.remove(access(principal, guildId, enrollment), directory, channelId, messageId));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidRequest() {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", "Select the enrolled guild, channel, and message details.");
    }

    private static Draft draft(boolean embed, @Nullable String message, @Nullable String text,
                               @Nullable String title, @Nullable String image, boolean notifyRoles, PartToRemove removePart) {
        return new Draft(embed, embed ? text : message, embed ? message : null, title, image, notifyRoles, removePart);
    }

    private static Access access(Principal principal, String guildId, @Nullable UUID enrollment) {
        var actor = new GuildActor.Dashboard(
                principal.accountId(), principal.discord().id(), principal.sessionId(), principal.loginVersion());
        return new Access(actor, guildId, enrollment);
    }

    private static ResponseEntity<?> respond(GuildOperationOutcome<?> outcome) {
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

    record CreateRequest(@Nullable UUID enrollment, @Nullable String channelId, @Nullable Boolean embed,
                         @Nullable String message, @Nullable String text, @Nullable String title,
                         @Nullable String image, @Nullable Boolean notifyRoles, @Nullable List<@Nullable RoleEmoji> pairs) {}

    record EditRequest(@Nullable UUID enrollment, @Nullable Boolean embed, @Nullable String message,
                       @Nullable String text, @Nullable String title, @Nullable String image, @Nullable Boolean notifyRoles,
                       @Nullable PartToRemove removePart) {}

    record ErrorBody(String code, String message) {}
}
