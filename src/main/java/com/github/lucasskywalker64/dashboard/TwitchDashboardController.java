package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.dashboard.DashboardAccounts.Principal;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.Attempt;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.ChatIntent;
import com.github.lucasskywalker64.dashboard.TwitchDashboardOAuth.Purpose;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.twitch.ChatAssignments;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatAssignmentView;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatIdentityView;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatMode;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatNoticeView;
import com.github.lucasskywalker64.twitch.SharedChatAccounts;
import com.github.lucasskywalker64.twitch.SharedChatAccounts.PublicSharedChatView;
import com.github.lucasskywalker64.twitch.StreamerLinks;
import com.github.lucasskywalker64.twitch.StreamerLinks.ActionOutcome;
import com.github.lucasskywalker64.twitch.StreamerLinks.CancellationView;
import com.github.lucasskywalker64.twitch.StreamerLinks.CapabilityView;
import com.github.lucasskywalker64.twitch.StreamerLinks.CommitOutcome;
import com.github.lucasskywalker64.twitch.StreamerLinks.IdentityView;
import com.github.lucasskywalker64.twitch.StreamerLinks.LinkAuthority;
import com.github.lucasskywalker64.twitch.StreamerLinks.LinkView;
import com.github.lucasskywalker64.twitch.TwitchActor;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchOAuthClient;
import com.github.lucasskywalker64.twitch.VerifiedTwitchGrant;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

import static com.github.lucasskywalker64.dashboard.DashboardWeb.redirect;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class TwitchDashboardController {
    private final TwitchDashboardOAuth oauth;
    private final TwitchOAuthClient twitch;
    private final StreamerLinks streamerLinks;
    private final ChatAssignments chatAssignments;
    private final SharedChatAccounts sharedChatAccounts;
    private final Clock clock;

    TwitchDashboardController(TwitchDashboardOAuth oauth, TwitchOAuthClient twitch,
                              StreamerLinks streamerLinks, ChatAssignments chatAssignments,
                              SharedChatAccounts sharedChatAccounts, Clock clock) {
        this.oauth = oauth;
        this.twitch = twitch;
        this.streamerLinks = streamerLinks;
        this.chatAssignments = chatAssignments;
        this.sharedChatAccounts = sharedChatAccounts;
        this.clock = clock;
    }

    @GetMapping("/dashboard/api/twitch")
    TwitchView overview(@AuthenticationPrincipal Principal principal, HttpServletRequest request) {
        return buildOverview(principal, DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE));
    }

    @PostMapping("/dashboard/api/twitch/link")
    ResponseEntity<?> link(@AuthenticationPrincipal Principal principal,
                           HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        if (streamerLinks.currentActiveIdentity(principal.accountId()) != null) {
            return startError(Outcome.ALREADY_LINKED);
        }
        var authorityFailure = authorityFailureOutcome(streamerLinks.checkLinkAuthority(actor(principal)));
        if (authorityFailure != null) {
            return startError(authorityFailure);
        }
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        URI authorizeUrl = oauth.begin(settings, browser, Purpose.LINK, principal.sessionId(),
                principal.accountId(), null);
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/reauthorize")
    ResponseEntity<?> reauthorize(@AuthenticationPrincipal Principal principal,
                                  HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        var current = streamerLinks.currentActiveIdentity(principal.accountId());
        if (current == null) {
            return startError(Outcome.EXPIRED);
        }
        boolean sharedWithChat = chatAssignments.usesSharedGrantWithStreamer(principal.accountId());
        List<String> scopes = sharedWithChat
                ? TwitchCapability.combinedStreamerAndChatScopes()
                : TwitchCapability.primaryStreamerScopes();
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        URI authorizeUrl = oauth.begin(settings, browser, Purpose.REAUTHORIZE, principal.sessionId(),
                principal.accountId(), current, scopes, sharedWithChat);
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/replace")
    ResponseEntity<?> replace(@AuthenticationPrincipal Principal principal,
                              HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        var current = streamerLinks.currentActiveIdentity(principal.accountId());
        if (current == null) {
            return startError(Outcome.EXPIRED);
        }
        var authorityFailure = authorityFailureOutcome(streamerLinks.checkLinkAuthority(actor(principal)));
        if (authorityFailure != null) {
            return startError(authorityFailure);
        }
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        URI authorizeUrl = oauth.begin(settings, browser, Purpose.REPLACE, principal.sessionId(),
                principal.accountId(), null);
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/chat/streamer")
    ResponseEntity<?> selectStreamerChat(@AuthenticationPrincipal Principal principal,
                                         HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
        if (activeStreamer == null) {
            return startError(Outcome.NO_ACTIVE_STREAMER);
        }
        var currentChat = chatAssignments.currentAssignment(principal.accountId());
        if (currentChat != null && currentChat.mode() == ChatMode.STREAMER) {
            return startError(Outcome.ALREADY_STREAMER_CHAT);
        }
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        var chatIntent = new ChatIntent(ChatMode.STREAMER, activeStreamer, currentChat, true);
        URI authorizeUrl = oauth.beginChat(settings, browser, Purpose.CHAT_STREAMER, principal.sessionId(),
                principal.accountId(), chatIntent, TwitchCapability.combinedStreamerAndChatScopes());
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/chat/private")
    ResponseEntity<?> selectPrivateChat(@AuthenticationPrincipal Principal principal,
                                        HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
        if (activeStreamer == null) {
            return startError(Outcome.NO_ACTIVE_STREAMER);
        }
        var currentChat = chatAssignments.currentAssignment(principal.accountId());
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        var chatIntent = new ChatIntent(ChatMode.PRIVATE, activeStreamer, currentChat, false);
        URI authorizeUrl = oauth.beginChat(settings, browser, Purpose.CHAT_PRIVATE, principal.sessionId(),
                principal.accountId(), chatIntent, TwitchCapability.chatScopes());
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/chat/reauthorize")
    ResponseEntity<?> reauthorizeChat(@AuthenticationPrincipal Principal principal,
                                      HttpServletRequest request, HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
        if (activeStreamer == null) {
            return startError(Outcome.NO_ACTIVE_STREAMER);
        }
        var currentChat = chatAssignments.currentAssignment(principal.accountId());
        if (currentChat == null) {
            return startError(Outcome.NO_CHAT_ASSIGNMENT);
        }
        if (currentChat.mode() == ChatMode.SHARED) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new ErrorBody("shared_reauth_forbidden",
                            "Only the installation administrator can reauthorize the administrator-provided chat account."));
        }
        boolean includeStreamer = currentChat.mode() == ChatMode.STREAMER;
        List<String> scopes = includeStreamer
                ? TwitchCapability.combinedStreamerAndChatScopes()
                : TwitchCapability.chatScopes();
        String browser = DashboardWeb.twitchOauthBrowser(request, response, settings.callbackUrl());
        var chatIntent = new ChatIntent(currentChat.mode(), activeStreamer, currentChat, includeStreamer);
        URI authorizeUrl = oauth.beginChat(settings, browser, Purpose.CHAT_REAUTHORIZE, principal.sessionId(),
                principal.accountId(), chatIntent, scopes);
        return ResponseEntity.ok(new AuthorizeResponse(authorizeUrl.toString()));
    }

    @PostMapping("/dashboard/api/twitch/chat/shared")
    ResponseEntity<?> selectSharedChat(@AuthenticationPrincipal Principal principal,
                                       @RequestParam String expectedUserId,
                                       HttpServletRequest request) {
        if (oauth.settings() == null) {
            return startError(Outcome.UNAVAILABLE);
        }
        if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
            return startError(Outcome.DEACTIVATING);
        }
        var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
        if (activeStreamer == null) {
            return startError(Outcome.NO_ACTIVE_STREAMER);
        }
        var currentChat = chatAssignments.currentAssignment(principal.accountId());
        UUID previousAssignmentId = currentChat == null ? null : currentChat.assignmentId();
        var outcome = chatAssignments.commitSharedAssignment(actor(principal), activeStreamer.bindingId(),
                previousAssignmentId, expectedUserId);
        if (outcome instanceof CommitOutcome.Succeeded) {
            oauth.clearProofIf(principal.sessionId(), proof -> proof.chat() != null);
        }
        String browser = DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE);
        return switch (outcome) {
            case CommitOutcome.Succeeded _ -> ResponseEntity.ok(buildOverview(principal, browser));
            case CommitOutcome.SettingsChanged _ -> ResponseEntity.status(HttpStatus.GONE)
                    .body(new ErrorBody("expired", "Twitch installation settings changed. Start again."));
            case CommitOutcome.Occupied _ -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("occupied",
                            "That Twitch account is already linked to another dashboard account."));
            case CommitOutcome.StaleSession _ -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ErrorBody("stale_session", "Your session expired. Sign in again."));
            case CommitOutcome.Forbidden(var code, var message) -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
            case CommitOutcome.Conflict(var code, var message) -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
            case CommitOutcome.Unavailable(var code, var message) -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
        };
    }

    @PostMapping("/dashboard/api/twitch/chat/detach")
    ResponseEntity<?> detachChat(@AuthenticationPrincipal Principal principal,
                                 @RequestParam UUID assignmentId, HttpServletRequest request) {
        var outcome = chatAssignments.detach(actor(principal), assignmentId);
        if (outcome == ActionOutcome.OK) {
            oauth.clearProofIf(principal.sessionId(), proof -> proof.chat() != null);
        }
        return respondAction(principal, request, outcome,
                "No Twitch chat assignment is configured.",
                "Your Twitch chat assignment changed. Reload and try again.");
    }

    @GetMapping(path = OAuthCallbackUrls.TWITCH_PATH, params = "test")
    ResponseEntity<?> launchTest(@RequestParam String test, HttpServletResponse response) {
        String browser = DashboardTokens.create();
        var launch = oauth.launchTest(test, browser);
        if (launch == null) {
            return expiredTest();
        }
        DashboardWeb.setCookie(response, DashboardWeb.TWITCH_TEST_COOKIE, browser, TwitchDashboardOAuth.ATTEMPT_LIFETIME,
                secureCallback(launch.callbackUrl()));
        return redirect(launch.authorization());
    }

    @GetMapping(path = OAuthCallbackUrls.TWITCH_PATH, params = "sharedChat")
    ResponseEntity<?> launchSharedChat(@RequestParam String sharedChat, HttpServletResponse response) {
        String browser = DashboardTokens.create();
        var launch = oauth.launchSharedChat(sharedChat, browser);
        if (launch == null) {
            return expiredSharedChat();
        }
        DashboardWeb.setCookie(response, DashboardWeb.TWITCH_SHARED_COOKIE, browser,
                TwitchDashboardOAuth.ATTEMPT_LIFETIME, secureCallback(launch.callbackUrl()));
        return redirect(launch.authorization());
    }

    @GetMapping(path = OAuthCallbackUrls.TWITCH_PATH, params = {"!test", "!sharedChat"})
    ResponseEntity<?> callback(@RequestParam(required = false) @Nullable String state,
                               @RequestParam(required = false) @Nullable String code,
                               @RequestParam(required = false) @Nullable String error,
                               @AuthenticationPrincipal @Nullable Principal principal,
                               HttpServletRequest request, HttpServletResponse response) {
        String authorizationCode = error == null && code != null && !code.isBlank() ? code : null;
        if (state != null && state.startsWith(TwitchDashboardOAuth.SHARED_STATE_PREFIX)) {
            return sharedChatCallback(state, authorizationCode, request, response);
        }
        if (state != null && state.startsWith(TwitchDashboardOAuth.TEST_STATE_PREFIX)) {
            return testCallback(state, authorizationCode, request, response);
        }
        var attempt = oauth.take(state, DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE));
        if (attempt == null || principal == null
                || !Objects.equals(attempt.intent().sessionId(), principal.sessionId())
                || !Objects.equals(attempt.intent().accountId(), principal.accountId())) {
            return twitchOutcome(Outcome.EXPIRED);
        }
        return completeAccountCallback(attempt, principal, authorizationCode, response);
    }

    @GetMapping("/dashboard/api/twitch/pending-confirmation")
    ResponseEntity<PendingConfirmationView> pendingConfirmation(@AuthenticationPrincipal Principal principal,
                                                                HttpServletRequest request) {
        String browser = DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE);
        var proof = oauth.proof(principal.sessionId(), browser);
        if (proof == null || !proof.accountId().equals(principal.accountId())
                || oauth.settings(proof.revision()) == null) {
            return ResponseEntity.status(HttpStatus.GONE).build();
        }
        var proposed = proof.proposed();
        if (proof.chat() != null) {
            var chat = proof.chat();
            var requiredCapabilities = chat.includesStreamerScopes()
                    ? TwitchCapability.streamerAndChatCapabilities()
                    : TwitchCapability.chatCapabilities();
            var capabilities = requiredCapabilities.stream()
                    .map(cap -> new CapabilityView(cap.name(), cap.label(), cap.isSatisfiedBy(proposed.scopes())))
                    .toList();
            var current = chat.currentChat() == null ? null
                    : new StagedIdentity(chat.currentChat().userId(), chat.currentChat().login());
            var channel = new StagedIdentity(chat.streamer().userId(), chat.streamer().login());
            return ResponseEntity.ok(new PendingConfirmationView(proof.confirmation(), proof.purpose().name(),
                    chat.mode().name(), current, channel,
                    new StagedIdentity(proposed.userId(), proposed.login()), capabilities));
        }
        var capabilities = TwitchCapability.streamerCapabilities().stream()
                .map(cap -> new CapabilityView(cap.name(), cap.label(), cap.isSatisfiedBy(proposed.scopes())))
                .toList();
        var current = proof.current() == null ? null
                : new StagedIdentity(proof.current().userId(), proof.current().login());
        return ResponseEntity.ok(new PendingConfirmationView(proof.confirmation(), proof.purpose().name(),
                null, current, null, new StagedIdentity(proposed.userId(), proposed.login()), capabilities));
    }

    @PostMapping("/dashboard/api/twitch/confirm")
    ResponseEntity<?> confirm(@AuthenticationPrincipal Principal principal,
                              @RequestParam String confirmation, HttpServletRequest request) {
        String browser = DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE);
        var proof = oauth.confirm(principal.sessionId(), browser, confirmation);
        if (proof == null || !proof.accountId().equals(principal.accountId())
                || oauth.settings(proof.revision()) == null) {
            return ResponseEntity.status(HttpStatus.GONE)
                    .body(new ErrorBody("expired", "This Twitch confirmation expired. Start again."));
        }
        var actor = actor(principal);
        CommitOutcome outcome = switch (proof.purpose()) {
            case LINK -> streamerLinks.commitFirstLink(actor, proof.proposed(), proof.revision());
            case REPLACE -> streamerLinks.commitReplacement(actor, proof.proposed(),
                    Objects.requireNonNull(proof.current()).bindingId(), proof.revision());
            case CHAT_STREAMER, CHAT_PRIVATE -> {
                var chat = Objects.requireNonNull(proof.chat());
                UUID previousAssignmentId = chat.currentChat() == null ? null : chat.currentChat().assignmentId();
                yield chatAssignments.commitAssignment(actor, chat.mode(), chat.streamer().bindingId(),
                        previousAssignmentId, proof.proposed(), proof.revision());
            }
            case REAUTHORIZE, CHAT_REAUTHORIZE -> throw new IllegalStateException("Unexpected staged reauthorize proof");
            case ADMIN_TEST, ADMIN_SHARED -> throw new IllegalStateException("Unexpected admin proof");
        };
        return switch (outcome) {
            case CommitOutcome.Succeeded _ -> ResponseEntity.ok(buildOverview(principal, browser));
            case CommitOutcome.SettingsChanged _ -> ResponseEntity.status(HttpStatus.GONE)
                    .body(new ErrorBody("expired", "Twitch installation settings changed. Start again."));
            case CommitOutcome.Occupied _ -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("occupied",
                            "That Twitch account is already linked to another dashboard account."));
            case CommitOutcome.StaleSession _ -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ErrorBody("stale_session", "Your session expired. Sign in again."));
            case CommitOutcome.Forbidden(var code, var message) -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
            case CommitOutcome.Conflict(var code, var message) -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
            case CommitOutcome.Unavailable(var code, var message) -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ErrorBody(code.toLowerCase(Locale.ROOT), message));
        };
    }

    @PostMapping("/dashboard/api/twitch/discard")
    ResponseEntity<Void> discard(@AuthenticationPrincipal Principal principal,
                                 @RequestParam String confirmation, HttpServletRequest request) {
        oauth.confirm(principal.sessionId(), DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE), confirmation);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/dashboard/api/twitch/detach")
    ResponseEntity<?> detach(@AuthenticationPrincipal Principal principal,
                             @RequestParam UUID bindingId, HttpServletRequest request) {
        var outcome = streamerLinks.detach(actor(principal), bindingId);
        if (outcome == ActionOutcome.OK) {
            oauth.clearProof(principal.sessionId());
        }
        return respondAction(principal, request, outcome,
                "No active Twitch streamer is linked.",
                "Your Twitch streamer link changed. Reload and try again.");
    }

    @PostMapping("/dashboard/api/twitch/abandon")
    ResponseEntity<?> abandon(@AuthenticationPrincipal Principal principal,
                              @RequestParam UUID bindingId, HttpServletRequest request) {
        var outcome = streamerLinks.abandonPending(actor(principal), bindingId);
        if (outcome == ActionOutcome.OK) {
            oauth.clearProof(principal.sessionId());
        }
        return respondAction(principal, request, outcome,
                "No pending Twitch replacement was found.",
                "Your Twitch streamer link changed. Reload and try again.");
    }

    @PostMapping("/dashboard/api/twitch/retry")
    ResponseEntity<?> retry(@AuthenticationPrincipal Principal principal, HttpServletRequest request) {
        return respondAction(principal, request, streamerLinks.retryProgress(actor(principal)),
                "No pending Twitch operation was found.",
                "Your Twitch streamer link changed. Reload and try again.");
    }

    @ExceptionHandler(TwitchDashboardOAuth.AttemptsFull.class)
    ResponseEntity<ErrorBody> attemptsFull() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorBody("attempts_full", "Too many authorization attempts are active. Try again."));
    }

    private TwitchView buildOverview(Principal principal, @Nullable String browser) {
        var overview = streamerLinks.overview(actor(principal));
        var chat = chatAssignments.overview(principal.accountId());
        var sharedChat = sharedChatAccounts.publicOverview();
        var chatNotice = chat == null && overview.current() != null && "ACTIVE".equals(overview.current().state())
                ? chatAssignments.latestRemovalNotice(principal.accountId()) : null;
        var proof = oauth.proof(principal.sessionId(), browser);
        boolean hasPendingConfirmation = proof != null
                && proof.accountId().equals(principal.accountId())
                && oauth.settings(proof.revision()) != null;
        return new TwitchView(overview.twitchAvailable(), overview.current(), overview.pending(),
                chat, sharedChat, chatNotice, hasPendingConfirmation, overview.lastCancellation());
    }

    private ResponseEntity<Void> completeAccountCallback(Attempt attempt, Principal principal,
                                                         @Nullable String code, HttpServletResponse response) {
        var settings = oauth.settings(attempt);
        if (settings == null) {
            return twitchOutcome(Outcome.EXPIRED);
        }
        if (code == null) {
            return twitchOutcome(Outcome.REJECTED);
        }
        var required = requiredCapabilitiesForCallback(attempt, principal.accountId());
        var missingOutcome = isChatPurpose(attempt.intent().purpose())
                ? Outcome.CHAT_MISSING_SCOPES : Outcome.MISSING_SCOPES;
        var verified = exchangeAndValidate(settings, code, required, missingOutcome);
        if (verified instanceof VerificationResult.Failed(var outcome)) {
            return twitchOutcome(outcome);
        }
        if (oauth.settings(attempt) == null) {
            return twitchOutcome(Outcome.EXPIRED);
        }
        var grant = ((VerificationResult.Valid) verified).grant();
        return stageForPurpose(attempt, principal, settings, grant, response);
    }

    private List<TwitchCapability> requiredCapabilitiesForCallback(Attempt attempt, UUID accountId) {
        return switch (attempt.intent().purpose()) {
            case LINK, REPLACE -> TwitchCapability.streamerCapabilities();
            case REAUTHORIZE -> (attempt.intent().includesChatScopes()
                    || chatAssignments.usesSharedGrantWithStreamer(accountId))
                    ? TwitchCapability.streamerAndChatCapabilities()
                    : TwitchCapability.streamerCapabilities();
            case CHAT_STREAMER -> TwitchCapability.streamerAndChatCapabilities();
            case CHAT_PRIVATE -> TwitchCapability.chatCapabilities();
            case CHAT_REAUTHORIZE -> {
                var chat = Objects.requireNonNull(attempt.intent().chat());
                yield chat.includesStreamerScopes()
                        ? TwitchCapability.streamerAndChatCapabilities()
                        : TwitchCapability.chatCapabilities();
            }
            case ADMIN_TEST, ADMIN_SHARED -> List.of();
        };
    }

    private static boolean isChatPurpose(Purpose purpose) {
        return purpose == Purpose.CHAT_STREAMER || purpose == Purpose.CHAT_PRIVATE
                || purpose == Purpose.CHAT_REAUTHORIZE;
    }

    private VerificationResult exchangeAndValidate(TwitchOAuthSettings settings, String code,
                                                   List<TwitchCapability> requiredCapabilities,
                                                   Outcome missingScopeOutcome) {
        TwitchOAuthClient.TokenBundle bundle;
        TwitchOAuthClient.ValidatedToken validated;
        try {
            bundle = twitch.exchange(settings, code);
            validated = twitch.validate(bundle.accessToken());
        } catch (RestClientException | TwitchOAuthClient.PermanentRejection | TwitchOAuthClient.TransientFailure _) {
            return new VerificationResult.Failed(Outcome.REJECTED);
        }
        if (!Objects.equals(settings.clientId(), validated.clientId())) {
            return new VerificationResult.Failed(Outcome.REJECTED);
        }
        if (!TwitchCapability.allSatisfiedBy(requiredCapabilities, validated.scopes())) {
            return new VerificationResult.Failed(missingScopeOutcome);
        }
        Instant validatedExpiry = clock.instant().plusSeconds(validated.expiresInSeconds());
        Instant effectiveExpiry = validatedExpiry.isBefore(bundle.expiresAt()) ? validatedExpiry : bundle.expiresAt();
        return new VerificationResult.Valid(new VerifiedTwitchGrant(validated.clientId(), validated.userId(),
                validated.login(), bundle.accessToken(), bundle.refreshToken(), effectiveExpiry, validated.scopes()));
    }

    private ResponseEntity<Void> stageForPurpose(Attempt attempt, Principal principal, TwitchOAuthSettings settings,
                                                 VerifiedTwitchGrant verified, HttpServletResponse response) {
        var actor = actor(principal);
        return switch (attempt.intent().purpose()) {
            case LINK -> {
                if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
                    yield twitchOutcome(Outcome.DEACTIVATING);
                }
                if (streamerLinks.currentActiveIdentity(principal.accountId()) != null) {
                    yield twitchOutcome(Outcome.ALREADY_LINKED);
                }
                if (streamerLinks.isOccupiedByAnotherAccount(principal.accountId(), verified.userId())) {
                    yield twitchOutcome(Outcome.OCCUPIED);
                }
                var authorityFailure = authorityFailureOutcome(streamerLinks.checkLinkAuthority(actor));
                if (authorityFailure != null) {
                    yield twitchOutcome(authorityFailure);
                }
                yield stageProof(attempt, null, verified, settings.callbackUrl(), response);
            }
            case REAUTHORIZE -> {
                var expected = attempt.intent().expectedCurrent();
                var current = streamerLinks.currentActiveIdentity(principal.accountId());
                if (current == null || expected == null
                        || !current.bindingId().equals(expected.bindingId())
                        || !current.userId().equals(expected.userId())) {
                    yield twitchOutcome(Outcome.EXPIRED);
                }
                if (!current.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.MISMATCHED_REAUTH);
                }
                yield switch (streamerLinks.commitReauthorize(actor, verified, current.bindingId(), attempt.revision())) {
                    case CommitOutcome.Succeeded _ -> twitchOutcome(Outcome.REAUTHORIZED);
                    case CommitOutcome.Unavailable _ -> twitchOutcome(Outcome.UNAVAILABLE);
                    case CommitOutcome.Conflict(var code, _) when "MISSING_SCOPES".equals(code) ->
                            twitchOutcome(Outcome.MISSING_SCOPES);
                    case CommitOutcome.SettingsChanged _, CommitOutcome.StaleSession _,
                         CommitOutcome.Conflict _, CommitOutcome.Forbidden _,
                         CommitOutcome.Occupied _ -> twitchOutcome(Outcome.EXPIRED);
                };
            }
            case REPLACE -> {
                if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
                    yield twitchOutcome(Outcome.DEACTIVATING);
                }
                var current = streamerLinks.currentActiveIdentity(principal.accountId());
                if (current == null) {
                    yield twitchOutcome(Outcome.EXPIRED);
                }
                if (current.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.SAME_IDENTITY);
                }
                if (streamerLinks.isOccupiedByAnotherAccount(principal.accountId(), verified.userId())) {
                    yield twitchOutcome(Outcome.OCCUPIED);
                }
                var authorityFailure = authorityFailureOutcome(streamerLinks.checkLinkAuthority(actor));
                if (authorityFailure != null) {
                    yield twitchOutcome(authorityFailure);
                }
                yield stageProof(attempt, current, verified, settings.callbackUrl(), response);
            }
            case CHAT_STREAMER -> {
                if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
                    yield twitchOutcome(Outcome.DEACTIVATING);
                }
                var chat = Objects.requireNonNull(attempt.intent().chat());
                var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
                if (activeStreamer == null || !activeStreamer.bindingId().equals(chat.streamer().bindingId())
                        || !activeStreamer.userId().equals(chat.streamer().userId())) {
                    yield twitchOutcome(Outcome.STREAMER_CHANGED);
                }
                if (!activeStreamer.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.CHAT_STREAMER_MISMATCH);
                }
                var currentChat = chatAssignments.currentAssignment(principal.accountId());
                if (currentChat != null && currentChat.mode() == ChatMode.STREAMER) {
                    yield twitchOutcome(Outcome.ALREADY_STREAMER_CHAT);
                }
                if (!sameChatAssignment(chat.currentChat(), currentChat)) {
                    yield twitchOutcome(Outcome.EXPIRED);
                }
                yield stageProof(attempt, null, verified, settings.callbackUrl(), response);
            }
            case CHAT_PRIVATE -> {
                if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
                    yield twitchOutcome(Outcome.DEACTIVATING);
                }
                var chat = Objects.requireNonNull(attempt.intent().chat());
                var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
                if (activeStreamer == null || !activeStreamer.bindingId().equals(chat.streamer().bindingId())
                        || !activeStreamer.userId().equals(chat.streamer().userId())) {
                    yield twitchOutcome(Outcome.STREAMER_CHANGED);
                }
                if (activeStreamer.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.CHAT_SAME_AS_STREAMER);
                }
                var currentChat = chatAssignments.currentAssignment(principal.accountId());
                if (!sameChatAssignment(chat.currentChat(), currentChat)) {
                    yield twitchOutcome(Outcome.EXPIRED);
                }
                if (currentChat != null && currentChat.mode() == ChatMode.PRIVATE
                        && currentChat.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.CHAT_SAME_IDENTITY);
                }
                yield stageProof(attempt, null, verified, settings.callbackUrl(), response);
            }
            case CHAT_REAUTHORIZE -> {
                if (streamerLinks.hasDeactivatingOrPending(principal.accountId())) {
                    yield twitchOutcome(Outcome.DEACTIVATING);
                }
                var chat = Objects.requireNonNull(attempt.intent().chat());
                var expectedChat = chat.currentChat();
                var activeStreamer = streamerLinks.currentActiveIdentity(principal.accountId());
                var currentChat = chatAssignments.currentAssignment(principal.accountId());
                if (expectedChat == null || activeStreamer == null || currentChat == null
                        || !activeStreamer.bindingId().equals(chat.streamer().bindingId())
                        || !currentChat.assignmentId().equals(expectedChat.assignmentId())
                        || !currentChat.userId().equals(expectedChat.userId())) {
                    yield twitchOutcome(Outcome.EXPIRED);
                }
                if (!currentChat.userId().equals(verified.userId())) {
                    yield twitchOutcome(Outcome.MISMATCHED_REAUTH);
                }
                yield switch (chatAssignments.commitReauthorize(actor, currentChat.assignmentId(),
                        verified, attempt.revision())) {
                    case CommitOutcome.Succeeded _ -> twitchOutcome(Outcome.CHAT_REAUTHORIZED);
                    case CommitOutcome.Unavailable _ -> twitchOutcome(Outcome.UNAVAILABLE);
                    case CommitOutcome.Conflict(var code, _) when "CHAT_MISSING_SCOPES".equals(code) ->
                            twitchOutcome(Outcome.CHAT_MISSING_SCOPES);
                    case CommitOutcome.SettingsChanged _, CommitOutcome.StaleSession _,
                         CommitOutcome.Conflict _, CommitOutcome.Forbidden _,
                         CommitOutcome.Occupied _ -> twitchOutcome(Outcome.EXPIRED);
                };
            }
            case ADMIN_TEST, ADMIN_SHARED -> throw new IllegalStateException("Unexpected admin callback");
        };
    }

    private static boolean sameChatAssignment(@Nullable ChatIdentityView expected, @Nullable ChatIdentityView current) {
        if (expected == null) {
            return current == null;
        }
        return current != null && expected.assignmentId().equals(current.assignmentId());
    }

    private ResponseEntity<Void> stageProof(Attempt attempt, @Nullable IdentityView current,
                                            VerifiedTwitchGrant verified, String callbackUrl,
                                            HttpServletResponse response) {
        DashboardWeb.setCookie(response, DashboardWeb.TWITCH_OAUTH_COOKIE, attempt.browser(),
                TwitchDashboardOAuth.ATTEMPT_LIFETIME, secureCallback(callbackUrl));
        oauth.stage(attempt, current, verified);
        return twitchOutcome(Outcome.CONFIRM);
    }

    private ResponseEntity<?> respondAction(Principal principal, HttpServletRequest request,
                                            ActionOutcome outcome, String notFoundMessage, String conflictMessage) {
        return switch (outcome) {
            case OK -> ResponseEntity.ok(buildOverview(
                    principal, DashboardWeb.cookie(request, DashboardWeb.TWITCH_OAUTH_COOKIE)));
            case STALE_SESSION -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ErrorBody("stale_session", "Your session expired. Sign in again."));
            case CONFLICT -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("link_changed", conflictMessage));
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("not_found", notFoundMessage));
        };
    }

    private ResponseEntity<String> testCallback(String state, @Nullable String code, HttpServletRequest request,
                                                HttpServletResponse response) {
        var callback = oauth.finishTest(state, DashboardWeb.cookie(request, DashboardWeb.TWITCH_TEST_COOKIE), code);
        if (callback == null) {
            return expiredTest();
        }
        DashboardWeb.setCookie(response, DashboardWeb.TWITCH_TEST_COOKIE, "", Duration.ZERO, secureCallback(callback));
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN)
                .body("Return to the private console to see the Twitch authorization test result.");
    }

    private ResponseEntity<String> sharedChatCallback(String state, @Nullable String code, HttpServletRequest request,
                                                      HttpServletResponse response) {
        var callback = oauth.finishSharedChat(state,
                DashboardWeb.cookie(request, DashboardWeb.TWITCH_SHARED_COOKIE), code, sharedChatAccounts);
        if (callback == null) {
            return expiredSharedChat();
        }
        DashboardWeb.setCookie(response, DashboardWeb.TWITCH_SHARED_COOKIE, "", Duration.ZERO,
                secureCallback(callback));
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN)
                .body("Return to the private console to confirm or review the administrator-provided Twitch chat authorization.");
    }

    private static ResponseEntity<String> expiredTest() {
        return ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.TEXT_PLAIN)
                .body("This Twitch authorization test expired. Start a new test from the private console.");
    }

    private static ResponseEntity<String> expiredSharedChat() {
        return ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.TEXT_PLAIN)
                .body("This administrator-provided Twitch chat authorization expired. Start again from the private console.");
    }

    private static @Nullable Outcome authorityFailureOutcome(LinkAuthority check) {
        return switch (check) {
            case LinkAuthority.Allowed _ -> null;
            case LinkAuthority.NotGuildOwner _ -> Outcome.NOT_OWNER;
            case LinkAuthority.BotAbsent _ -> Outcome.BOT_ABSENT;
            case LinkAuthority.DiscordUnavailable _ -> Outcome.DISCORD_UNAVAILABLE;
        };
    }

    private static ResponseEntity<ErrorBody> startError(Outcome outcome) {
        return switch (outcome) {
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ErrorBody("unavailable",
                            "Twitch linking is currently unavailable. Contact the installation administrator."));
            case DEACTIVATING -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("deactivating",
                            "Wait for the current Twitch transition to finish before starting another change."));
            case ALREADY_LINKED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("already_linked",
                            "A primary Twitch streamer is already linked. Use Reauthorize or Replace streamer."));
            case EXPIRED -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("no_current_link",
                            "No active primary Twitch streamer is linked to this account."));
            case NO_ACTIVE_STREAMER -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("no_active_streamer",
                            "Connect an active primary Twitch streamer before configuring a chat account."));
            case NO_CHAT_ASSIGNMENT -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("no_chat_assignment",
                            "No Twitch chat account is assigned to this account."));
            case ALREADY_STREAMER_CHAT -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("already_streamer_chat",
                            "Your connected streamer is already assigned for chat. Use Reauthorize to refresh it."));
            case NOT_OWNER -> ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new ErrorBody("not_owner",
                            "You must own the enrolled Discord guild to link or replace the primary Twitch streamer."));
            case BOT_ABSENT -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody("bot_absent",
                            "Reinvite the bot to your enrolled Discord guild before linking or replacing a Twitch streamer."));
            case DISCORD_UNAVAILABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ErrorBody("discord_unavailable",
                            "Discord could not be reached to verify guild ownership. Try again shortly."));
            default -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new ErrorBody(outcome.name().toLowerCase(Locale.ROOT),
                            "Twitch authorization could not be started."));
        };
    }

    private static ResponseEntity<Void> twitchOutcome(Outcome outcome) {
        return redirect(URI.create("/dashboard/?section=twitch&twitch=" + outcome.name().toLowerCase(Locale.ROOT)));
    }

    private static boolean secureCallback(String callback) {
        return "https".equals(URI.create(callback).getScheme());
    }

    private static TwitchActor actor(Principal principal) {
        return new TwitchActor(principal.accountId(), principal.discord().id(),
                principal.sessionId(), principal.loginVersion());
    }

    private sealed interface VerificationResult {
        record Valid(VerifiedTwitchGrant grant) implements VerificationResult {}
        record Failed(Outcome outcome) implements VerificationResult {}
    }

    private enum Outcome {
        CONFIRM, REAUTHORIZED, CHAT_REAUTHORIZED, EXPIRED, REJECTED, UNAVAILABLE, MISSING_SCOPES,
        CHAT_MISSING_SCOPES, MISMATCHED_REAUTH, SAME_IDENTITY, OCCUPIED, ALREADY_LINKED, DEACTIVATING,
        NOT_OWNER, BOT_ABSENT, DISCORD_UNAVAILABLE, NO_ACTIVE_STREAMER, NO_CHAT_ASSIGNMENT,
        ALREADY_STREAMER_CHAT, STREAMER_CHANGED, CHAT_STREAMER_MISMATCH, CHAT_SAME_AS_STREAMER, CHAT_SAME_IDENTITY
    }

    record StagedIdentity(String userId, String login) {
    }

    record TwitchView(boolean twitchAvailable, @Nullable LinkView current,
                      @Nullable LinkView pending, @Nullable ChatAssignmentView chat,
                      PublicSharedChatView sharedChat, @Nullable ChatNoticeView chatNotice,
                      boolean hasPendingConfirmation, @Nullable CancellationView lastCancellation) {
    }

    record PendingConfirmationView(String confirmation, String purpose, @Nullable String chatMode,
                                   @Nullable StagedIdentity current, @Nullable StagedIdentity channel,
                                   StagedIdentity proposed, List<CapabilityView> capabilities) {
    }

    record AuthorizeResponse(String authorizeUrl) {
    }

    record ErrorBody(String code, String message) {
    }
}
