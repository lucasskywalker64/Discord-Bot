package com.github.lucasskywalker64.transcript;

import com.github.lucasskywalker64.dashboard.DashboardTokens;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptUrls;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.WebUtils;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class TranscriptWeb {

    static final String SESSION_COOKIE = "DISCORD_BOT_TRANSCRIPT";
    static final String OAUTH_COOKIE = "DISCORD_BOT_TRANSCRIPT_OAUTH";
    static final String CSRF_COOKIE = "DISCORD_BOT_TRANSCRIPT_CSRF";

    @Bean
    TranscriptCsrfTokens transcriptCsrfTokens() {
        var repository = new CookieCsrfTokenRepository();
        repository.setCookieName(CSRF_COOKIE);
        repository.setHeaderName("X-CSRF-TOKEN");
        repository.setCookieCustomizer(cookie -> cookie.path(TranscriptUrls.BASE_PATH).sameSite("Strict"));
        return new TranscriptCsrfTokens(repository);
    }

    @Bean
    @Order(3)
    SecurityFilterChain transcripts(HttpSecurity http, TranscriptReaderSessions sessions,
                                    TranscriptCsrfTokens csrfTokens,
                                    InstallationConfigurationService installation) {
        return http.securityMatcher(TranscriptUrls.BASE_PATH, TranscriptUrls.BASE_PATH + "/**")
                .sessionManagement(AbstractHttpConfigurer::disable)
                .securityContext(context -> context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .csrf(config -> config.csrfTokenRepository(csrfTokens.repository()))
                .addFilterBefore(cspFilter(installation), AnonymousAuthenticationFilter.class)
                .addFilterBefore((request, response, chain) -> {
                    var token = cookie((HttpServletRequest) request, SESSION_COOKIE);
                    sessions.authenticate(token).ifPresent(principal ->
                            SecurityContextHolder.getContext().setAuthentication(
                                    UsernamePasswordAuthenticationToken.authenticated(principal, null,
                                            List.of(new SimpleGrantedAuthority(TranscriptReaderSessions.AUTHORITY)))));
                    chain.doFilter(request, response);
                }, AnonymousAuthenticationFilter.class)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .headers(headers -> headers
                        .referrerPolicy(policy -> policy.policy(ReferrerPolicy.NO_REFERRER)))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET,
                                TranscriptUrls.ASSETS_PREFIX + "**",
                                TranscriptUrls.SIGN_IN_PATH,
                                OAuthCallbackUrls.TRANSCRIPT_DISCORD_PATH,
                                TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}",
                                TranscriptUrls.BASE_PATH + "/guilds/{guildId}/tickets/{ticketNumber}/attachments")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST,
                                TranscriptUrls.AUTH_START_PATH,
                                TranscriptUrls.LOGOUT_PATH)
                        .permitAll()
                        .anyRequest().hasAuthority(TranscriptReaderSessions.AUTHORITY))
                .build();
    }

    private static OncePerRequestFilter cspFilter(InstallationConfigurationService installation) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                String loopbackOrigin = installation.storageLoopbackHttpOrigin();
                String mediaExtra = loopbackOrigin == null ? "" : " " + loopbackOrigin;
                String csp = "default-src 'self'; script-src 'self'; style-src 'self'; "
                        + "img-src 'self' https:" + mediaExtra + "; "
                        + "media-src 'self' https:" + mediaExtra + "; "
                        + "object-src 'none'; frame-ancestors 'none'; base-uri 'none'; "
                        + "form-action 'self' https://discord.com";
                response.setHeader("Content-Security-Policy", csp);
                chain.doFilter(request, response);
            }
        };
    }

    static @Nullable String cookie(HttpServletRequest request, String name) {
        var cookie = WebUtils.getCookie(request, name);
        return cookie == null ? null : cookie.getValue();
    }

    static String oauthBrowser(HttpServletRequest request, HttpServletResponse response, String callbackUrl) {
        String browser = cookie(request, OAUTH_COOKIE);
        if (browser == null || !DashboardTokens.valid(browser)) {
            browser = DashboardTokens.create();
        }
        setCookie(response, OAUTH_COOKIE, browser, TranscriptDiscordOAuth.ATTEMPT_LIFETIME, secureCallback(callbackUrl));
        return browser;
    }

    static void setCookie(HttpServletResponse response, String name, String value, Duration age, boolean secure) {
        response.addHeader("Set-Cookie", ResponseCookie.from(name, value)
                .path(TranscriptUrls.BASE_PATH)
                .httpOnly(true)
                .sameSite("Lax")
                .secure(secure)
                .maxAge(age)
                .build().toString());
    }

    static boolean secureCallback(String callbackUrl) {
        return "https".equals(URI.create(callbackUrl).getScheme());
    }

    static final class TranscriptCsrfTokens {
        private final CookieCsrfTokenRepository repository;

        TranscriptCsrfTokens(CookieCsrfTokenRepository repository) {
            this.repository = repository;
        }

        CookieCsrfTokenRepository repository() {
            return repository;
        }

        void clear(HttpServletRequest request, HttpServletResponse response) {
            repository.saveToken(null, request, response);
        }
    }
}
