package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.dashboard.DiscordOAuthClient;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentRecord;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentService;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentService.PresignMapResult;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentService.PresignSingleResult;
import com.github.lucasskywalker64.guild.ticket.transcript.TicketAttachmentStatus;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptHtmlRenderer;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptService;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import com.github.lucasskywalker64.transcript.TranscriptReaderSessions.Principal;
import com.github.lucasskywalker64.transcript.TranscriptWeb.TranscriptCsrfTokens;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class TranscriptController {

    private static final MediaType HTML_UTF8 = new MediaType(MediaType.TEXT_HTML, java.nio.charset.StandardCharsets.UTF_8);

    private final TranscriptService transcripts;
    private final TicketAttachmentService ticketAttachments;
    private final TranscriptHtmlRenderer renderer;
    private final TranscriptDiscordOAuth oauth;
    private final DiscordOAuthClient discord;
    private final TranscriptReaderSessions sessions;
    private final TranscriptCsrfTokens csrfTokens;

    TranscriptController(TranscriptService transcripts, TicketAttachmentService ticketAttachments,
                         TranscriptHtmlRenderer renderer, TranscriptDiscordOAuth oauth,
                         DiscordOAuthClient discord, TranscriptReaderSessions sessions,
                         TranscriptCsrfTokens csrfTokens) {
        this.transcripts = transcripts;
        this.ticketAttachments = ticketAttachments;
        this.renderer = renderer;
        this.oauth = oauth;
        this.discord = discord;
        this.sessions = sessions;
        this.csrfTokens = csrfTokens;
    }

    @GetMapping(TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}")
    ResponseEntity<?> viewTranscript(@PathVariable String guildId,
                                     @PathVariable String ticketNumber,
                                     @AuthenticationPrincipal @Nullable Principal principal,
                                     CsrfToken csrf) {
        if (oauth.settings() == null) {
            return htmlResponse(HttpStatus.SERVICE_UNAVAILABLE, renderer.renderOAuthUnavailablePage());
        }
        Integer parsedNumber = TranscriptUrls.parseTicketNumber(ticketNumber);
        if (!TranscriptUrls.isValidDiscordId(guildId) || parsedNumber == null) {
            if (principal == null) {
                return redirect(HttpStatus.FOUND, signInUri(null, "invalid_return"));
            }
            return htmlResponse(HttpStatus.NOT_FOUND,
                    renderer.renderUnavailablePage(principal.discordUsername(), csrf.getToken(), null));
        }
        String returnPath = TranscriptUrls.relativePath(guildId, parsedNumber);
        if (principal == null) {
            return redirect(HttpStatus.FOUND, signInUri(returnPath, null));
        }
        var loaded = transcripts.findAuthorizedTranscript(guildId, parsedNumber, principal.discordId());
        if (loaded.isEmpty()) {
            return htmlResponse(HttpStatus.NOT_FOUND,
                    renderer.renderUnavailablePage(principal.discordUsername(), csrf.getToken(), returnPath));
        }
        var found = loaded.orElseThrow();
        Map<String, TicketAttachmentRecord> attachmentsById =
                ticketAttachments.listAttachmentsForTicket(found.stored().ticketId());
        boolean hasArchived = attachmentsById.values().stream()
                .anyMatch(record -> record.status() == TicketAttachmentStatus.ARCHIVED);
        boolean attachmentsSignable = !hasArchived
                || ticketAttachments.presignArchivedAttachments(found.stored().ticketId()) instanceof PresignMapResult.Signed;
        String html = renderer.renderTranscript(found.snapshot(), attachmentsById, attachmentsSignable,
                principal.discordUsername(), csrf.getToken(), returnPath);
        return htmlResponse(HttpStatus.OK, html);
    }

    @GetMapping(value = TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}/attachments",
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Object>> attachments(@PathVariable String guildId,
                                                    @PathVariable String ticketNumber,
                                                    @AuthenticationPrincipal @Nullable Principal principal) {
        if (oauth.settings() == null) {
            return jsonResponse(HttpStatus.SERVICE_UNAVAILABLE,
                    Map.of("error", "Transcript sign-in is not configured for this installation."));
        }
        if (principal == null) {
            return jsonResponse(HttpStatus.UNAUTHORIZED,
                    Map.of("error", "Transcript reader authentication is required."));
        }
        Integer parsedNumber = TranscriptUrls.parseTicketNumber(ticketNumber);
        if (!TranscriptUrls.isValidDiscordId(guildId) || parsedNumber == null) {
            return jsonResponse(HttpStatus.NOT_FOUND, Map.of("error", "Transcript not found."));
        }
        var ticketId = transcripts.findAuthorizedTicketId(guildId, parsedNumber, principal.discordId());
        if (ticketId.isEmpty()) {
            return jsonResponse(HttpStatus.NOT_FOUND, Map.of("error", "Transcript not found."));
        }
        return switch (ticketAttachments.presignArchivedAttachments(ticketId.get())) {
            case PresignMapResult.Signed(var urls) -> jsonResponse(HttpStatus.OK, new LinkedHashMap<>(urls));
            case PresignMapResult.StorageUnavailable _ -> jsonResponse(HttpStatus.SERVICE_UNAVAILABLE,
                    Map.of("error", "Attachment storage is currently unavailable."));
        };
    }

    @GetMapping(TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}/attachments/{attachmentId}")
    ResponseEntity<?> downloadAttachment(@PathVariable String guildId,
                                         @PathVariable String ticketNumber,
                                         @PathVariable String attachmentId,
                                         @AuthenticationPrincipal @Nullable Principal principal,
                                         CsrfToken csrf) {
        if (oauth.settings() == null) {
            return htmlResponse(HttpStatus.SERVICE_UNAVAILABLE, renderer.renderOAuthUnavailablePage());
        }
        Integer parsedNumber = TranscriptUrls.parseTicketNumber(ticketNumber);
        boolean validTicketSelector = TranscriptUrls.isValidDiscordId(guildId) && parsedNumber != null;
        if (principal == null) {
            return validTicketSelector
                    ? redirect(HttpStatus.FOUND, signInUri(TranscriptUrls.relativePath(guildId, parsedNumber), null))
                    : redirect(HttpStatus.FOUND, signInUri(null, "invalid_return"));
        }
        if (!validTicketSelector || !TranscriptUrls.isValidDiscordId(attachmentId)) {
            return htmlResponse(HttpStatus.NOT_FOUND,
                    renderer.renderUnavailablePage(principal.discordUsername(), csrf.getToken(),
                            validTicketSelector ? TranscriptUrls.relativePath(guildId, parsedNumber) : null));
        }
        String returnPath = TranscriptUrls.relativePath(guildId, parsedNumber);
        var ticketId = transcripts.findAuthorizedTicketId(guildId, parsedNumber, principal.discordId());
        if (ticketId.isEmpty()) {
            return htmlResponse(HttpStatus.NOT_FOUND,
                    renderer.renderUnavailablePage(principal.discordUsername(), csrf.getToken(), returnPath));
        }
        return switch (ticketAttachments.presignSingleAttachment(ticketId.get(), attachmentId)) {
            case PresignSingleResult.Signed(var url) -> redirect(HttpStatus.FOUND, URI.create(url));
            case PresignSingleResult.NotFound _ -> htmlResponse(HttpStatus.NOT_FOUND,
                    renderer.renderUnavailablePage(principal.discordUsername(), csrf.getToken(), returnPath));
            case PresignSingleResult.StorageUnavailable _ -> htmlResponse(HttpStatus.SERVICE_UNAVAILABLE,
                    renderer.renderAttachmentStorageUnavailablePage(returnPath));
        };
    }

    @GetMapping(TranscriptUrls.SIGN_IN_PATH)
    ResponseEntity<?> signInPage(@RequestParam(required = false) @Nullable String returnTo,
                                 @RequestParam(required = false) @Nullable String notice,
                                 @AuthenticationPrincipal @Nullable Principal principal,
                                 CsrfToken csrf) {
        if (oauth.settings() == null) {
            return htmlResponse(HttpStatus.SERVICE_UNAVAILABLE, renderer.renderOAuthUnavailablePage());
        }
        String validatedReturn = TranscriptUrls.isValidReturnPath(returnTo) ? returnTo : null;
        String effectiveNotice = notice;
        if (returnTo != null && !returnTo.isBlank() && validatedReturn == null) {
            effectiveNotice = "invalid_return";
        }
        if (principal != null && validatedReturn != null) {
            return redirect(HttpStatus.SEE_OTHER, URI.create(validatedReturn));
        }
        boolean promptAccountSelection = "signed_out".equals(effectiveNotice);
        return htmlResponse(HttpStatus.OK, renderer.renderSignInPage(
                validatedReturn, csrf.getToken(), noticeMessage(effectiveNotice), promptAccountSelection));
    }

    @PostMapping(TranscriptUrls.AUTH_START_PATH)
    ResponseEntity<?> startAuthorization(@RequestParam(required = false) @Nullable String returnTo,
                                         @RequestParam(required = false, defaultValue = "false") boolean reselect,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        var settings = oauth.settings();
        if (settings == null) {
            return htmlResponse(HttpStatus.SERVICE_UNAVAILABLE, renderer.renderOAuthUnavailablePage());
        }
        if (!TranscriptUrls.isValidReturnPath(returnTo)) {
            return redirect(HttpStatus.SEE_OTHER, signInUri(null, "invalid_return"));
        }
        String browser = TranscriptWeb.oauthBrowser(request, response, settings.callbackUrl());
        URI authorizeUri = oauth.begin(settings, browser, returnTo, reselect);
        return redirect(HttpStatus.SEE_OTHER, authorizeUri);
    }

    @GetMapping(OAuthCallbackUrls.TRANSCRIPT_DISCORD_PATH)
    ResponseEntity<?> callback(@RequestParam(required = false) @Nullable String state,
                               @RequestParam(required = false) @Nullable String code,
                               @RequestParam(required = false) @Nullable String error,
                               @RequestParam(required = false) @Nullable String iss,
                               @AuthenticationPrincipal @Nullable Principal principal,
                               HttpServletRequest request,
                               HttpServletResponse response) {
        boolean validIssuer = iss == null || "https://discord.com".equals(iss);
        String authorizationCode = validIssuer && error == null && code != null && !code.isBlank() ? code : null;
        var attempt = oauth.take(state, TranscriptWeb.cookie(request, TranscriptWeb.OAUTH_COOKIE));
        if (attempt == null) {
            return redirect(HttpStatus.SEE_OTHER, signInUri(null, "expired"));
        }
        var settings = oauth.settings(attempt);
        if (settings == null) {
            return redirect(HttpStatus.SEE_OTHER, signInUri(attempt.returnPath(), "expired"));
        }
        if (authorizationCode == null) {
            String callbackError = validIssuer && code == null ? error : null;
            if (!attempt.promptForConsent() && requiresInteraction(callbackError)) {
                String browser = TranscriptWeb.oauthBrowser(request, response, settings.callbackUrl());
                return redirect(HttpStatus.SEE_OTHER, oauth.begin(settings, browser, attempt.returnPath(), true));
            }
            return redirect(HttpStatus.SEE_OTHER, signInUri(attempt.returnPath(), "rejected"));
        }

        DiscordOAuthClient.Profile profile;
        try {
            profile = discord.identify(settings, authorizationCode, attempt.verifier(), false);
        } catch (RestClientException _) {
            return redirect(HttpStatus.SEE_OTHER, signInUri(attempt.returnPath(), "rejected"));
        }
        if (oauth.settings(attempt) == null) {
            return redirect(HttpStatus.SEE_OTHER, signInUri(attempt.returnPath(), "expired"));
        }

        String sessionToken = sessions.createSession(profile.identity(),
                principal == null ? null : principal.sessionId());
        boolean secure = TranscriptWeb.secureCallback(settings.callbackUrl());
        TranscriptWeb.setCookie(response, TranscriptWeb.OAUTH_COOKIE, "", Duration.ZERO, secure);
        TranscriptWeb.setCookie(response, TranscriptWeb.SESSION_COOKIE, sessionToken,
                TranscriptReaderSessions.SESSION_LIFETIME, secure);
        csrfTokens.clear(request, response);

        String target = TranscriptUrls.isValidReturnPath(attempt.returnPath())
                ? attempt.returnPath() : TranscriptUrls.SIGN_IN_PATH;
        return redirect(HttpStatus.SEE_OTHER, URI.create(target));
    }

    @PostMapping(TranscriptUrls.LOGOUT_PATH)
    ResponseEntity<Void> logout(@AuthenticationPrincipal @Nullable Principal principal,
                                @RequestParam(required = false) @Nullable String returnTo,
                                HttpServletRequest request,
                                HttpServletResponse response) {
        if (principal != null) {
            sessions.revoke(principal.sessionId());
        }
        var settings = oauth.settings();
        boolean secure = settings != null ? TranscriptWeb.secureCallback(settings.callbackUrl()) : request.isSecure();
        TranscriptWeb.setCookie(response, TranscriptWeb.SESSION_COOKIE, "", Duration.ZERO, secure);
        TranscriptWeb.setCookie(response, TranscriptWeb.OAUTH_COOKIE, "", Duration.ZERO, secure);
        csrfTokens.clear(request, response);
        String validatedReturn = TranscriptUrls.isValidReturnPath(returnTo) ? returnTo : null;
        return redirect(HttpStatus.SEE_OTHER, signInUri(validatedReturn, "signed_out"));
    }

    @ExceptionHandler(TranscriptDiscordOAuth.AttemptsFull.class)
    ResponseEntity<String> attemptsFull() {
        return htmlResponse(HttpStatus.SERVICE_UNAVAILABLE, renderer.renderOAuthUnavailablePage());
    }

    private static ResponseEntity<String> htmlResponse(HttpStatus status, String body) {
        return ResponseEntity.status(status)
                .contentType(HTML_UTF8)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> jsonResponse(HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    private static ResponseEntity<Void> redirect(HttpStatus status, URI location) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .location(location)
                .build();
    }

    private static URI signInUri(@Nullable String returnTo, @Nullable String notice) {
        var builder = UriComponentsBuilder.fromPath(TranscriptUrls.SIGN_IN_PATH);
        if (returnTo != null && TranscriptUrls.isValidReturnPath(returnTo)) {
            builder.queryParam("returnTo", returnTo);
        }
        if (notice != null && !notice.isBlank()) {
            builder.queryParam("notice", notice);
        }
        return builder.build().encode().toUri();
    }

    private static @Nullable String noticeMessage(@Nullable String notice) {
        return switch (notice) {
            case "expired" -> "Your sign-in attempt expired. Please try again.";
            case "rejected" -> "Discord sign-in could not be completed. Please try again.";
            case "signed_out" -> "You have been signed out. Sign in with another Discord account if needed.";
            case "invalid_return" -> "That transcript link is not valid. Open a transcript link directly from Discord.";
            case null, default -> null;
        };
    }

    private static boolean requiresInteraction(@Nullable String error) {
        return switch (error) {
            case "access_denied", "interaction_required", "login_required", "consent_required",
                 "account_selection_required" -> true;
            case null, default -> false;
        };
    }
}
