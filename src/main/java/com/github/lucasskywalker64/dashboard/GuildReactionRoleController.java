package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleGuildDirectory;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.AddResult;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.ListQuery;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveCommand;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.RemoveResult;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleOperations.SettingsView;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/reaction-roles")
class GuildReactionRoleController {

    private final ReactionRoleHandler handler;
    private final ReactionRoleGuildDirectory directory;

    GuildReactionRoleController(ReactionRoleHandler handler, ReactionRoleGuildDirectory directory) {
        this.handler = handler;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> list(@AuthenticationPrincipal Principal principal, @PathVariable String guildId) {
        return respond(handler.list(new ListQuery(actor(principal), guildId), directory),
                view -> toSettingsResponse(view, null));
    }

    @PostMapping
    ResponseEntity<?> add(@AuthenticationPrincipal Principal principal,
                          @PathVariable String guildId,
                          @RequestBody AddRequest request) {
        if (request == null || request.enrollment() == null
                || request.messageInput() == null
                || request.roleId() == null
                || request.emoji() == null) {
            return ResponseEntity.badRequest()
                    .body(new ErrorBody("invalid_request",
                            "Enrollment, target message, role, and emoji are required."));
        }
        return respond(handler.add(new AddCommand(
                actor(principal),
                guildId,
                request.enrollment(),
                request.channelId(),
                request.messageInput(),
                request.roleId(),
                request.emoji()), directory),
                (AddResult result) -> toSettingsResponse(result.settings(), null));
    }

    @DeleteMapping("/{roleId}")
    ResponseEntity<?> remove(@AuthenticationPrincipal Principal principal,
                             @PathVariable String guildId,
                             @PathVariable String roleId,
                             @RequestParam("enrollment") UUID enrollment) {
        return respond(handler.remove(new RemoveCommand(
                actor(principal),
                guildId,
                enrollment,
                roleId), directory),
                (RemoveResult result) -> toSettingsResponse(result.settings(), result.warning()));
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

    private static <T> ResponseEntity<?> respond(GuildOperationOutcome<T> outcome, Function<T, Object> onSuccess) {
        return switch (outcome) {
            case GuildOperationOutcome.Success(var value) -> ResponseEntity.ok(onSuccess.apply(value));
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

    private static SettingsResponse toSettingsResponse(SettingsView view, @Nullable String warning) {
        return new SettingsResponse(
                view.guildId(),
                view.enrollment(),
                warning,
                view.mappings().stream().map(m -> new MappingResponse(
                        m.roleId(),
                        m.roleName(),
                        m.channelId(),
                        m.channelName(),
                        m.messageId(),
                        m.emoji(),
                        m.channelMissing(),
                        m.roleMissing(),
                        m.roleUnassignable())).toList(),
                view.channels().stream().map(c -> new ChannelResponse(
                        c.id(), c.name(), c.kind().name())).toList(),
                view.roles().stream().map(r -> new RoleResponse(r.id(), r.name())).toList(),
                view.emojis().stream().map(e -> new EmojiResponse(e.id(), e.name(), e.animated())).toList());
    }

    record AddRequest(
            @Nullable UUID enrollment,
            @Nullable String channelId,
            @Nullable String messageInput,
            @Nullable String roleId,
            @Nullable String emoji
    ) {}

    record SettingsResponse(
            String guildId,
            UUID enrollment,
            @Nullable String warning,
            List<MappingResponse> mappings,
            List<ChannelResponse> channels,
            List<RoleResponse> roles,
            List<EmojiResponse> emojis
    ) {}

    record MappingResponse(
            String roleId,
            String roleName,
            String channelId,
            @Nullable String channelName,
            String messageId,
            String emoji,
            boolean channelMissing,
            boolean roleMissing,
            boolean roleUnassignable
    ) {}

    record ChannelResponse(String id, String name, String kind) {}

    record RoleResponse(String id, String name) {}

    record EmojiResponse(String id, String name, boolean animated) {}

    record ErrorBody(String code, String message) {}
}
