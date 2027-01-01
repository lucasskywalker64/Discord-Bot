package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.GuildOperationOutcome;
import com.github.lucasskywalker64.twitch.checkin.CheckInGuildDirectory;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutSettings;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutSettings.Operation;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

@RestController
@RequestMapping("/dashboard/api/guilds/{guildId}/settings/twitch/shoutouts")
class GuildTwitchShoutoutsController {

    private final ShoutoutSettings settings;
    private final CheckInGuildDirectory directory;

    GuildTwitchShoutoutsController(ShoutoutSettings settings, CheckInGuildDirectory directory) {
        this.settings = settings;
        this.directory = directory;
    }

    @GetMapping
    ResponseEntity<?> display(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                              HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) {
            return invalidRequest();
        }
        return execute(principal, guildId, Operation.DISPLAY, List.of(), false);
    }

    @PostMapping("/add")
    ResponseEntity<?> add(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                          @RequestBody JsonNode body, HttpServletRequest request) {
        return batch(principal, guildId, body, request, Operation.ADD);
    }

    @PostMapping("/remove")
    ResponseEntity<?> remove(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                             @RequestBody JsonNode body, HttpServletRequest request) {
        return batch(principal, guildId, body, request, Operation.REMOVE);
    }

    @PostMapping("/removeall")
    ResponseEntity<?> removeAll(@AuthenticationPrincipal Principal principal, @PathVariable String guildId,
                                @RequestBody JsonNode body, HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty() || !hasOnly(body, "confirmed")
                || !body.path("confirmed").isBoolean()) {
            return invalidRequest();
        }
        return execute(principal, guildId, Operation.REMOVE_ALL, List.of(), body.path("confirmed").asBoolean());
    }

    private ResponseEntity<?> batch(Principal principal, String guildId, JsonNode body,
                                    HttpServletRequest request, Operation operation) {
        if (!request.getParameterMap().isEmpty() || !hasOnly(body, "names") || !body.path("names").isArray()) {
            return invalidRequest();
        }
        var names = new ArrayList<String>();
        for (JsonNode name : body.path("names")) {
            if (!name.isString()) {
                return invalidRequest();
            }
            names.add(name.asString());
        }
        return execute(principal, guildId, operation, names, false);
    }

    private ResponseEntity<?> execute(Principal principal, String guildId, Operation operation,
                                      List<String> names, boolean confirmed) {
        var actor = new GuildActor.Dashboard(
                principal.accountId(), principal.discord().id(), principal.sessionId(), principal.loginVersion());
        return switch (settings.execute(actor, guildId, directory, operation, names, confirmed)) {
            case GuildOperationOutcome.Success(var view) -> ResponseEntity.ok(view);
            case GuildOperationOutcome.ValidationFailed(var code, var message) -> error(400, code, message);
            case GuildOperationOutcome.Unauthenticated(var code, var message) -> error(401, code, message);
            case GuildOperationOutcome.Forbidden(_, var code, var message) -> error(403, code, message);
            case GuildOperationOutcome.Conflict(_, var code, var message) -> error(409, code, message);
            case GuildOperationOutcome.Unavailable(_, var code, var message) -> error(503, code, message);
        };
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ErrorBody> malformedBody() {
        return invalidRequest();
    }

    private static boolean hasOnly(JsonNode body, String property) {
        return body.isObject() && body.size() == 1 && body.has(property);
    }

    private static ResponseEntity<ErrorBody> invalidRequest() {
        return error(400, "invalid_request", "Supply only the fields required for this shoutout action.");
    }

    private static ResponseEntity<ErrorBody> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message));
    }

    record ErrorBody(String code, String message) {}
}
