package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.installation.OAuthCallbackUrls;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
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
import org.springframework.web.util.WebUtils;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class DashboardWeb implements WebMvcConfigurer {
    static final String SESSION_COOKIE = "DISCORD_BOT_DASHBOARD";
    static final String OAUTH_COOKIE = "DISCORD_BOT_DISCORD_OAUTH";
    static final String TEST_COOKIE = "DISCORD_BOT_DISCORD_TEST";
    static final String TWITCH_OAUTH_COOKIE = "DISCORD_BOT_TWITCH_OAUTH";
    static final String TWITCH_TEST_COOKIE = "DISCORD_BOT_TWITCH_TEST";

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/dashboard", "/dashboard/");
        registry.addViewController("/dashboard/").setViewName("forward:/dashboard/index.html");
    }

    @Bean
    CookieCsrfTokenRepository dashboardCsrfTokens() {
        var csrf = new CookieCsrfTokenRepository();
        csrf.setCookieName("DISCORD_BOT_DASHBOARD_CSRF");
        csrf.setHeaderName("X-CSRF-TOKEN");
        csrf.setCookieCustomizer(cookie -> cookie.path("/dashboard").sameSite("Strict"));
        return csrf;
    }

    @Bean
    @Order(2)
    SecurityFilterChain dashboard(HttpSecurity http, DashboardAccounts accounts, CookieCsrfTokenRepository csrf,
                                  @Value("${dashboard.twitch.authorize-base:https://id.twitch.tv}") String twitchAuthorizeBase) {
        String twitchOrigin = originOf(twitchAuthorizeBase, "https://id.twitch.tv");
        return http.securityMatcher("/dashboard", "/dashboard/**")
                // Restoring a dashboard session from its cookie is ordinary request authentication.
                .sessionManagement(AbstractHttpConfigurer::disable)
                .securityContext(context -> context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .csrf(config -> config.csrfTokenRepository(csrf))
                .addFilterBefore((request, response, chain) -> {
                    var token = cookie((HttpServletRequest) request, SESSION_COOKIE);
                    accounts.authenticate(token).ifPresent(principal ->
                            SecurityContextHolder.getContext().setAuthentication(
                                    UsernamePasswordAuthenticationToken.authenticated(principal, null,
                                            List.of(new SimpleGrantedAuthority(DashboardAccounts.AUTHORITY)))));
                    chain.doFilter(request, response);
                }, AnonymousAuthenticationFilter.class)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .headers(headers -> headers
                        .referrerPolicy(policy -> policy.policy(ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; "
                                        + "form-action 'self' https://discord.com https://www.twitch.tv " + twitchOrigin)))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET, "/dashboard", "/dashboard/", "/dashboard/index.html",
                                "/dashboard/assets/**", "/dashboard/api/session",
                                "/dashboard/api/recovery", OAuthCallbackUrls.DISCORD_PATH,
                                OAuthCallbackUrls.TWITCH_PATH).permitAll()
                        .requestMatchers(HttpMethod.POST, "/dashboard/api/sign-in", "/dashboard/api/recover",
                                "/dashboard/api/confirm-recovery", "/dashboard/api/discard-recovery").permitAll()
                        .anyRequest().hasAuthority(DashboardAccounts.AUTHORITY))
                .build();
    }

    static @Nullable String cookie(HttpServletRequest request, String name) {
        var cookie = WebUtils.getCookie(request, name);
        return cookie == null ? null : cookie.getValue();
    }

    static String oauthBrowser(HttpServletRequest request, HttpServletResponse response, String callback) {
        return browserCookie(request, response, OAUTH_COOKIE, DiscordDashboardOAuth.ATTEMPT_LIFETIME, callback);
    }

    static String twitchOauthBrowser(HttpServletRequest request, HttpServletResponse response, String callback) {
        return browserCookie(request, response, TWITCH_OAUTH_COOKIE, TwitchDashboardOAuth.ATTEMPT_LIFETIME, callback);
    }

    private static String browserCookie(HttpServletRequest request, HttpServletResponse response, String cookieName,
                                        Duration lifetime, String callback) {
        String browser = cookie(request, cookieName);
        if (browser == null || !DashboardTokens.valid(browser)) {
            browser = DashboardTokens.create();
        }
        setCookie(response, cookieName, browser, lifetime, "https".equals(URI.create(callback).getScheme()));
        return browser;
    }

    private static String originOf(String uriValue, String fallback) {
        try {
            var uri = URI.create(uriValue);
            return uri.getScheme() != null && uri.getRawAuthority() != null
                    ? uri.getScheme() + "://" + uri.getRawAuthority() : fallback;
        } catch (IllegalArgumentException _) {
            return fallback;
        }
    }

    static void setCookie(HttpServletResponse response, String name, String value, Duration age, boolean secure) {
        response.addHeader("Set-Cookie", ResponseCookie.from(name, value).path("/dashboard").httpOnly(true)
                .sameSite("Lax").secure(secure).maxAge(age).build().toString());
    }

    static ResponseEntity<Void> dashboard() {
        return redirect(URI.create("/dashboard/"));
    }

    static ResponseEntity<Void> dashboard(Outcome outcome) {
        return redirect(URI.create("/dashboard/?oauth=" + outcome.name().toLowerCase(Locale.ROOT)));
    }

    static ResponseEntity<Void> redirect(URI location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(location).build();
    }

    enum Outcome { CONFIRM, EXPIRED, REAUTHENTICATE, RECOVERY_CONFIRM, RECOVERY_INVALID, RECOVERY_SIGNED_IN, REJECTED,
        UNAVAILABLE }
}
