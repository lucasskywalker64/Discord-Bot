package com.github.lucasskywalker64.installation.admin;

import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.AdminSharedFlow;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.SharedChatAction;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.SharedFlowView;
import com.github.lucasskywalker64.twitch.SharedChatAccounts;
import com.github.lucasskywalker64.twitch.SharedChatAccounts.AdminOutcome;
import com.github.lucasskywalker64.twitch.SharedChatAccounts.AdminSharedChatView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

@RestController
@RequestMapping("/admin/api/twitch/shared-chat")
class AdminSharedChatController {
    private static final String FLOW_ATTRIBUTE = AdminSharedChatController.class.getName();

    private final TwitchDashboardOAuth oauth;
    private final SharedChatAccounts sharedChatAccounts;
    private final LocalAdministrator administrator;

    AdminSharedChatController(TwitchDashboardOAuth oauth, SharedChatAccounts sharedChatAccounts,
                              LocalAdministrator administrator) {
        this.oauth = oauth;
        this.sharedChatAccounts = sharedChatAccounts;
        this.administrator = administrator;
    }

    @GetMapping
    SharedChatResponse status(HttpServletRequest request) {
        var session = request.getSession(false);
        var flow = session == null ? null : (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        return new SharedChatResponse(sharedChatAccounts.adminOverview(), oauth.sharedChatFlowView(flow),
                oauth.pendingLaunchUrl(flow));
    }

    @PostMapping("/provision")
    ResponseEntity<?> startProvision(HttpSession session,
                                     @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal) {
        if (sharedChatAccounts.currentIdentity() != null) {
            return error(HttpStatus.CONFLICT, "already_configured",
                    "An administrator-provided chat account is already configured. Use Replace or Reauthorize.");
        }
        return startFlow(session, principal, SharedChatAction.PROVISION, null);
    }

    @PostMapping("/replace")
    ResponseEntity<?> startReplace(HttpSession session,
                                   @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal) {
        var current = sharedChatAccounts.currentIdentity();
        if (current == null) {
            return error(HttpStatus.CONFLICT, "not_configured",
                    "No administrator-provided chat account is configured.");
        }
        return startFlow(session, principal, SharedChatAction.REPLACE, current.userId());
    }

    @PostMapping("/reauthorize")
    ResponseEntity<?> startReauthorize(HttpSession session,
                                       @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal) {
        var current = sharedChatAccounts.currentIdentity();
        if (current == null) {
            return error(HttpStatus.CONFLICT, "not_configured",
                    "No administrator-provided chat account is configured.");
        }
        return startFlow(session, principal, SharedChatAction.REAUTHORIZE, current.userId());
    }

    @PostMapping("/confirm")
    ResponseEntity<?> confirm(@RequestBody ConfirmRequest body, HttpSession session) {
        var flow = (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        var staged = oauth.takeStagedSharedChat(flow, body == null ? null : body.confirmation());
        if (staged == null) {
            return error(HttpStatus.GONE, "expired",
                    "This shared chat confirmation expired. Start again.");
        }
        session.removeAttribute(FLOW_ATTRIBUTE);
        AdminOutcome outcome = switch (staged.action()) {
            case PROVISION -> sharedChatAccounts.provision(staged.adminUsername(), staged.grant(), staged.revision());
            case REPLACE -> sharedChatAccounts.replace(staged.adminUsername(),
                    Objects.requireNonNull(staged.expectedCurrentUserId()), staged.grant(), staged.revision());
            case REAUTHORIZE -> throw new IllegalStateException("Unexpected staged reauthorize flow");
        };
        return mapOutcome(outcome, null);
    }

    @PostMapping("/discard")
    SharedChatResponse discard(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session != null) {
            var flow = (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
            oauth.discardSharedChat(flow);
            session.removeAttribute(FLOW_ATTRIBUTE);
        }
        return new SharedChatResponse(sharedChatAccounts.adminOverview(), SharedFlowView.idle(), null);
    }

    @PostMapping("/disable")
    ResponseEntity<?> disable(@RequestBody TargetRequest body,
                              @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal,
                              HttpServletRequest request) {
        return toggleEnabled(body, principal, request, false);
    }

    @PostMapping("/enable")
    ResponseEntity<?> enable(@RequestBody TargetRequest body,
                             @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal,
                             HttpServletRequest request) {
        return toggleEnabled(body, principal, request, true);
    }

    @PostMapping("/remove")
    ResponseEntity<?> remove(@RequestBody TargetRequest body,
                             @AuthenticationPrincipal LocalAdministrator.AdminPrincipal principal,
                             HttpServletRequest request) {
        if (body == null || body.expectedUserId() == null || body.expectedUserId().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_request", "Expected shared chat Twitch user ID is required.");
        }
        var outcome = sharedChatAccounts.remove(principal.username(), body.expectedUserId());
        if (outcome instanceof AdminOutcome.Succeeded) {
            clearSessionFlow(request.getSession(false));
            return ResponseEntity.ok(new SharedChatResponse(
                    sharedChatAccounts.adminOverview(), SharedFlowView.idle(), null));
        }
        var session = request.getSession(false);
        var flow = session == null ? null : (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        return mapOutcome(outcome, flow);
    }

    @ExceptionHandler(TwitchDashboardOAuth.UnavailableSettings.class)
    ResponseEntity<ErrorBody> unavailableSettings() {
        return error(HttpStatus.CONFLICT, "unavailable_settings",
                "Save enabled Twitch settings with the dashboard callback URL first.");
    }

    @ExceptionHandler(TwitchDashboardOAuth.AttemptsFull.class)
    ResponseEntity<ErrorBody> attemptsFull() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "attempts_full",
                "Too many authorization attempts are active. Try again.");
    }

    private ResponseEntity<?> toggleEnabled(@Nullable TargetRequest body,
                                            LocalAdministrator.AdminPrincipal principal,
                                            HttpServletRequest request, boolean enabled) {
        if (body == null || body.expectedUserId() == null || body.expectedUserId().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_request", "Expected shared chat Twitch user ID is required.");
        }
        var outcome = sharedChatAccounts.setEnabled(principal.username(), enabled, body.expectedUserId());
        var session = request.getSession(false);
        var flow = session == null ? null : (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        if (outcome instanceof AdminOutcome.Succeeded && flow != null) {
            var status = oauth.sharedChatFlowView(flow).status();
            if (status == TwitchDashboardOAuth.SharedFlowStatus.SUCCEEDED
                    || status == TwitchDashboardOAuth.SharedFlowStatus.REJECTED
                    || status == TwitchDashboardOAuth.SharedFlowStatus.EXPIRED) {
                clearSessionFlow(session);
                flow = null;
            }
        }
        return mapOutcome(outcome, flow);
    }

    private void clearSessionFlow(@Nullable HttpSession session) {
        if (session == null) {
            return;
        }
        var flow = (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        oauth.discardSharedChat(flow);
        session.removeAttribute(FLOW_ATTRIBUTE);
    }

    private ResponseEntity<?> startFlow(HttpSession session, LocalAdministrator.AdminPrincipal principal,
                                        SharedChatAction action, @Nullable String expectedCurrentUserId) {
        var previous = (AdminSharedFlow) session.getAttribute(FLOW_ATTRIBUTE);
        if (previous != null) {
            oauth.discardSharedChat(previous);
        }
        String sessionId = session.getId();
        var flow = oauth.startSharedChat(action, principal.username(), expectedCurrentUserId, candidate -> {
            try {
                return sessionId.equals(session.getId())
                        && session.getAttribute(FLOW_ATTRIBUTE) == candidate
                        && administrator.isCurrent(principal);
            } catch (IllegalStateException _) {
                return false;
            }
        });
        session.setAttribute(FLOW_ATTRIBUTE, flow);
        return ResponseEntity.ok(new SharedChatResponse(
                sharedChatAccounts.adminOverview(), oauth.sharedChatFlowView(flow), flow.launchUrl()));
    }

    private ResponseEntity<?> mapOutcome(AdminOutcome outcome, @Nullable AdminSharedFlow flow) {
        return switch (outcome) {
            case AdminOutcome.Succeeded _ -> ResponseEntity.ok(new SharedChatResponse(
                    sharedChatAccounts.adminOverview(), oauth.sharedChatFlowView(flow), null));
            case AdminOutcome.SettingsChanged _ -> error(HttpStatus.GONE, "expired",
                    "Twitch installation settings changed. Start again.");
            case AdminOutcome.Conflict(var code, var message) ->
                    error(HttpStatus.CONFLICT, code.toLowerCase(Locale.ROOT), message);
        };
    }

    private static ResponseEntity<ErrorBody> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message));
    }

    record ConfirmRequest(@Nullable String confirmation) {
    }

    record TargetRequest(@Nullable String expectedUserId) {
    }

    record SharedChatResponse(AdminSharedChatView overview, SharedFlowView flow, @Nullable URI launchUrl) {
    }

    record ErrorBody(String code, String message) {
    }
}
