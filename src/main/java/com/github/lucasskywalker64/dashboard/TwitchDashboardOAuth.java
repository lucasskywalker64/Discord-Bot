package com.github.lucasskywalker64.dashboard;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.TwitchOAuthSettings;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatIdentityView;
import com.github.lucasskywalker64.twitch.ChatAssignments.ChatMode;
import com.github.lucasskywalker64.twitch.SharedChatAccounts;
import com.github.lucasskywalker64.twitch.StreamerLinks.CapabilityView;
import com.github.lucasskywalker64.twitch.StreamerLinks.IdentityView;
import com.github.lucasskywalker64.twitch.TwitchCapability;
import com.github.lucasskywalker64.twitch.TwitchOAuthClient;
import com.github.lucasskywalker64.twitch.VerifiedTwitchGrant;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

@Service
public class TwitchDashboardOAuth {
    private static final Logger log = LoggerFactory.getLogger(TwitchDashboardOAuth.class);
    static final String TEST_STATE_PREFIX = "admin.";
    static final String SHARED_STATE_PREFIX = "admin-shared.";
    static final Duration ATTEMPT_LIFETIME = Duration.ofMinutes(5);
    static final int MAX_ATTEMPTS = 10_000;
    static final int MAX_ATTEMPTS_PER_BROWSER = 4;
    static final int MAX_ATTEMPTS_PER_ACCOUNT = 4;

    private final InstallationConfigurationService installation;
    private final TwitchOAuthClient twitch;
    private final Clock clock;
    private final Map<String, Attempt> userAttempts = new LinkedHashMap<>();
    private final Map<String, Attempt> adminTestAttempts = new LinkedHashMap<>();
    private final Map<String, Attempt> adminSharedAttempts = new LinkedHashMap<>();
    private final Map<String, Proof> proofs = new HashMap<>();
    private final Map<String, AdminTest> launches = new HashMap<>();
    private final Map<String, AdminSharedFlow> sharedLaunches = new HashMap<>();

    TwitchDashboardOAuth(InstallationConfigurationService installation, TwitchOAuthClient twitch, Clock clock) {
        this.installation = installation;
        this.twitch = twitch;
        this.clock = clock;
    }

    @Nullable TwitchOAuthSettings settings() {
        var settings = installation.twitchOAuthSettings();
        return settings.enabled() && settings.callbackUrl() != null ? settings : null;
    }

    @Nullable TwitchOAuthSettings settings(long revision) {
        var current = settings();
        return current != null && current.revision() == revision ? current : null;
    }

    @Nullable TwitchOAuthSettings settings(Attempt attempt) {
        return clock.instant().isBefore(attempt.expiresAt()) ? settings(attempt.revision()) : null;
    }

    URI begin(TwitchOAuthSettings settings, String browser, Purpose purpose, String sessionId, UUID accountId,
              @Nullable IdentityView expectedCurrent) {
        return begin(settings, browser, purpose, sessionId, accountId, expectedCurrent,
                TwitchCapability.primaryStreamerScopes(), false);
    }

    URI begin(TwitchOAuthSettings settings, String browser, Purpose purpose, String sessionId, UUID accountId,
              @Nullable IdentityView expectedCurrent, List<String> scopes, boolean includesChatScopes) {
        return registerAttempt(settings, browser,
                new Intent(purpose, sessionId, accountId, expectedCurrent, includesChatScopes, null, null, null),
                clock.instant().plus(ATTEMPT_LIFETIME), scopes);
    }

    URI beginChat(TwitchOAuthSettings settings, String browser, Purpose purpose, String sessionId, UUID accountId,
                  ChatIntent chat, List<String> scopes) {
        return registerAttempt(settings, browser,
                new Intent(purpose, sessionId, accountId, null, true, chat, null, null),
                clock.instant().plus(ATTEMPT_LIFETIME), scopes);
    }

    synchronized @Nullable Attempt take(@Nullable String state, @Nullable String browser) {
        if (state == null || browser == null) {
            return null;
        }
        Map<String, Attempt> pool;
        if (state.startsWith(SHARED_STATE_PREFIX)) {
            pool = adminSharedAttempts;
        } else if (state.startsWith(TEST_STATE_PREFIX)) {
            pool = adminTestAttempts;
        } else {
            pool = userAttempts;
        }
        var attempt = pool.get(state);
        if (attempt == null || !Objects.equals(attempt.browser(), browser)) {
            return null;
        }
        pool.remove(state);
        return clock.instant().isBefore(attempt.expiresAt()) ? attempt : null;
    }

    public AdminTest startTest(Predicate<AdminTest> sessionIsCurrent) {
        var settings = settings();
        if (settings == null) {
            throw new UnavailableSettings();
        }
        var now = clock.instant();
        String launch = DashboardTokens.create();
        URI launchUrl = URI.create(settings.callbackUrl() + "?test=" + launch);
        var test = new AdminTest(launchUrl, settings.revision(), now.plus(ATTEMPT_LIFETIME), sessionIsCurrent);
        synchronized (this) {
            launches.values().removeIf(pending -> !now.isBefore(pending.expiresAt));
            if (launches.size() >= MAX_ATTEMPTS) {
                throw new AttemptsFull();
            }
            launches.put(launch, test);
        }
        return test;
    }

    @Nullable TestLaunch launchTest(String launch, String browser) {
        AdminTest test;
        synchronized (this) {
            test = launches.remove(launch);
        }
        if (test == null || !test.active(clock.instant())) {
            return null;
        }
        var settings = settings(test.revision);
        if (settings == null) {
            return null;
        }
        return new TestLaunch(
                registerAttempt(settings, browser, new Intent(test), test.expiresAt, List.of()),
                settings.callbackUrl());
    }

    public TestStatus testStatus(@Nullable AdminTest test) {
        if (test == null) {
            return TestStatus.IDLE;
        }
        if (settings(test.revision) == null) {
            return TestStatus.EXPIRED;
        }
        return test.result == TestStatus.PENDING && !clock.instant().isBefore(test.expiresAt)
                ? TestStatus.EXPIRED : test.result;
    }

    @Nullable String finishTest(String state, @Nullable String browser, @Nullable String code) {
        var attempt = take(state, browser);
        var test = attempt == null ? null : attempt.intent().test();
        if (test == null || !test.active(clock.instant())) {
            return null;
        }
        var settings = settings(test.revision);
        if (settings == null) {
            return null;
        }
        var result = TestStatus.REJECTED;
        if (code != null) {
            try {
                twitch.exchangeForTest(settings, code);
                result = TestStatus.SUCCEEDED;
            } catch (RestClientException _) {
                // Record only the test outcome.
            }
        }
        var completedAt = clock.instant();
        if (!test.active(completedAt)) {
            return null;
        }
        boolean currentSettings = result == TestStatus.SUCCEEDED
                ? installation.recordTwitchOAuthVerification(test.revision, completedAt)
                : settings(test.revision) != null;
        if (!currentSettings) {
            return null;
        }
        test.result = result;
        return settings.callbackUrl();
    }

    public AdminSharedFlow startSharedChat(SharedChatAction action, String adminUsername,
                                           @Nullable String expectedCurrentUserId,
                                           Predicate<AdminSharedFlow> sessionIsCurrent) {
        var settings = settings();
        if (settings == null) {
            throw new UnavailableSettings();
        }
        var now = clock.instant();
        String launch = DashboardTokens.create();
        URI launchUrl = URI.create(settings.callbackUrl() + "?sharedChat=" + launch);
        var flow = new AdminSharedFlow(action, adminUsername, expectedCurrentUserId, launchUrl,
                settings.revision(), now.plus(ATTEMPT_LIFETIME), sessionIsCurrent);
        synchronized (this) {
            sharedLaunches.values().removeIf(pending -> !now.isBefore(pending.expiresAt));
            if (sharedLaunches.size() >= MAX_ATTEMPTS) {
                throw new AttemptsFull();
            }
            sharedLaunches.put(launch, flow);
        }
        return flow;
    }

    @Nullable TestLaunch launchSharedChat(String launch, String browser) {
        AdminSharedFlow flow;
        synchronized (this) {
            flow = sharedLaunches.remove(launch);
        }
        if (flow == null || !isSharedPendingActive(flow, clock.instant())) {
            return null;
        }
        var settings = settings(flow.revision);
        if (settings == null) {
            return null;
        }
        return new TestLaunch(
                registerAttempt(settings, browser, new Intent(flow), flow.expiresAt, TwitchCapability.chatScopes()),
                settings.callbackUrl());
    }

    @Nullable String finishSharedChat(String state, @Nullable String browser, @Nullable String code,
                                      SharedChatAccounts sharedChatAccounts) {
        var attempt = take(state, browser);
        var flow = attempt == null ? null : attempt.intent().sharedFlow();
        if (flow == null || !isSharedPendingActive(flow, clock.instant())) {
            return null;
        }
        var settings = settings(flow.revision);
        if (settings == null) {
            return null;
        }
        if (code == null) {
            if (!isSharedPendingActive(flow, clock.instant()) || settings(flow.revision) == null) {
                return null;
            }
            markSharedRejected(flow, "REJECTED");
            return settings.callbackUrl();
        }
        VerifiedTwitchGrant verified = null;
        String failureCode = null;
        try {
            var exchanged = twitch.exchange(settings, code);
            var validated = twitch.validate(exchanged.accessToken());
            if (!Objects.equals(validated.clientId(), settings.clientId())) {
                failureCode = "REJECTED";
            } else {
                Instant expiresAt = clock.instant().plusSeconds(validated.expiresInSeconds());
                verified = new VerifiedTwitchGrant(settings.clientId(), validated.userId(), validated.login(),
                        exchanged.accessToken(), exchanged.refreshToken(), expiresAt, validated.scopes());
            }
        } catch (TwitchOAuthClient.PermanentRejection _) {
            failureCode = "REJECTED";
        } catch (TwitchOAuthClient.TransientFailure | RestClientException _) {
            failureCode = "UNAVAILABLE";
        }

        var completedAt = clock.instant();
        if (!isSharedPendingActive(flow, completedAt) || settings(flow.revision) == null) {
            return null;
        }
        if (failureCode != null || verified == null) {
            markSharedRejected(flow, failureCode == null ? "REJECTED" : failureCode);
            return settings.callbackUrl();
        }
        if (!TwitchCapability.allSatisfiedBy(TwitchCapability.chatCapabilities(), verified.scopes())) {
            markSharedRejected(flow, "CHAT_MISSING_SCOPES");
            return settings.callbackUrl();
        }
        switch (flow.action) {
            case REAUTHORIZE -> {
                if (!Objects.equals(flow.expectedCurrentUserId, verified.userId())) {
                    markSharedRejected(flow, "MISMATCHED_REAUTH");
                    return settings.callbackUrl();
                }
                var outcome = sharedChatAccounts.reauthorize(flow.adminUsername,
                        Objects.requireNonNull(flow.expectedCurrentUserId), verified, flow.revision);
                switch (outcome) {
                    case SharedChatAccounts.AdminOutcome.Succeeded _ -> {
                        if (isSharedPendingActive(flow, clock.instant())) {
                            markSharedSucceeded(flow);
                        } else {
                            log.warn("twitch_shared_reauthorize_committed_after_flow_ended userId={}",
                                    verified.userId());
                        }
                    }
                    case SharedChatAccounts.AdminOutcome.SettingsChanged _ -> {
                        return null;
                    }
                    case SharedChatAccounts.AdminOutcome.Conflict(var errCode, _) -> {
                        if (!isSharedPendingActive(flow, clock.instant())) {
                            return null;
                        }
                        markSharedRejected(flow, errCode);
                    }
                }
            }
            case REPLACE -> {
                if (Objects.equals(flow.expectedCurrentUserId, verified.userId())) {
                    markSharedRejected(flow, "SAME_IDENTITY");
                    return settings.callbackUrl();
                }
                if (!stageSharedGrant(flow, verified, completedAt.plus(ATTEMPT_LIFETIME))) {
                    return null;
                }
            }
            case PROVISION -> {
                if (!stageSharedGrant(flow, verified, completedAt.plus(ATTEMPT_LIFETIME))) {
                    return null;
                }
            }
        }
        return settings.callbackUrl();
    }

    public synchronized @Nullable URI pendingLaunchUrl(@Nullable AdminSharedFlow flow) {
        if (flow == null || !isSharedPendingActive(flow, clock.instant()) || settings(flow.revision) == null) {
            return null;
        }
        return sharedLaunches.containsValue(flow) ? flow.launchUrl() : null;
    }

    public synchronized SharedFlowView sharedChatFlowView(@Nullable AdminSharedFlow flow) {
        if (flow == null) {
            return SharedFlowView.idle();
        }
        var now = clock.instant();
        boolean sessionValid = flow.sessionIsCurrent.test(flow);
        if (!sessionValid) {
            clearFlowState(flow);
            return new SharedFlowView(SharedFlowStatus.EXPIRED, flow.action.name(), null, null, null, null, List.of());
        }
        if (flow.status == SharedFlowStatus.SUCCEEDED || flow.status == SharedFlowStatus.REJECTED
                || flow.status == SharedFlowStatus.EXPIRED || flow.status == SharedFlowStatus.IDLE) {
            return new SharedFlowView(flow.status, flow.action.name(), flow.errorCode, null, null, null, List.of());
        }
        if (settings(flow.revision) == null) {
            clearFlowState(flow);
            flow.status = SharedFlowStatus.EXPIRED;
            return new SharedFlowView(SharedFlowStatus.EXPIRED, flow.action.name(), null, null, null, null, List.of());
        }
        if (flow.status == SharedFlowStatus.PENDING && !now.isBefore(flow.expiresAt)) {
            flow.status = SharedFlowStatus.EXPIRED;
        }
        if (flow.status == SharedFlowStatus.STAGED
                && (flow.stagedGrant == null || flow.stagedExpiresAt == null || !now.isBefore(flow.stagedExpiresAt))) {
            clearFlowState(flow);
            flow.status = SharedFlowStatus.EXPIRED;
        }
        if (flow.status == SharedFlowStatus.STAGED && flow.stagedGrant != null) {
            var grant = flow.stagedGrant;
            var capabilities = TwitchCapability.chatCapabilities().stream()
                    .map(cap -> new CapabilityView(cap.name(), cap.label(), cap.isSatisfiedBy(grant.scopes())))
                    .toList();
            return new SharedFlowView(SharedFlowStatus.STAGED, flow.action.name(), null, flow.confirmation,
                    grant.userId(), grant.login(), capabilities);
        }
        return new SharedFlowView(flow.status, flow.action.name(), flow.errorCode, null, null, null, List.of());
    }

    public synchronized @Nullable StagedSharedCommit takeStagedSharedChat(@Nullable AdminSharedFlow flow,
                                                                          String confirmation) {
        if (flow == null || confirmation == null || confirmation.isBlank()) {
            return null;
        }
        var now = clock.instant();
        if (flow.status != SharedFlowStatus.STAGED || flow.stagedGrant == null
                || flow.stagedExpiresAt == null || !now.isBefore(flow.stagedExpiresAt)
                || !Objects.equals(flow.confirmation, confirmation)
                || !flow.sessionIsCurrent.test(flow)
                || settings(flow.revision) == null) {
            return null;
        }
        var grant = flow.stagedGrant;
        clearFlowState(flow);
        flow.status = SharedFlowStatus.IDLE;
        return new StagedSharedCommit(flow.action, flow.adminUsername, flow.expectedCurrentUserId, grant, flow.revision);
    }

    public synchronized void discardSharedChat(@Nullable AdminSharedFlow flow) {
        if (flow == null) {
            return;
        }
        clearFlowState(flow);
        flow.status = SharedFlowStatus.IDLE;
        sharedLaunches.values().removeIf(candidate -> candidate == flow);
        adminSharedAttempts.values().removeIf(attempt -> attempt.intent().sharedFlow() == flow);
    }

    synchronized void stage(Attempt attempt, @Nullable IdentityView current,
                            VerifiedTwitchGrant proposed) {
        var now = clock.instant();
        String key = Objects.requireNonNull(attempt.intent().sessionId());
        UUID accountId = Objects.requireNonNull(attempt.intent().accountId());
        proofs.values().removeIf(proof -> !now.isBefore(proof.expiresAt()));
        if (proofs.size() >= MAX_ATTEMPTS && !proofs.containsKey(key)) {
            throw new AttemptsFull();
        }
        proofs.put(key, new Proof(DashboardTokens.create(), attempt.browser(), attempt.revision(),
                attempt.intent().purpose(), accountId, current, attempt.intent().chat(),
                proposed, now.plus(ATTEMPT_LIFETIME)));
    }

    synchronized @Nullable Proof proof(@Nullable String sessionId, @Nullable String browser) {
        if (sessionId == null || browser == null) {
            return null;
        }
        var proof = proofs.get(sessionId);
        if (proof == null) {
            return null;
        }
        if (!clock.instant().isBefore(proof.expiresAt())) {
            proofs.remove(sessionId);
            return null;
        }
        return Objects.equals(proof.browser(), browser) ? proof : null;
    }

    synchronized @Nullable Proof confirm(@Nullable String sessionId, @Nullable String browser, String confirmation) {
        var proof = proof(sessionId, browser);
        if (proof == null || !proof.confirmation().equals(confirmation)) {
            return null;
        }
        proofs.remove(sessionId);
        return proof;
    }

    synchronized void clearProof(@Nullable String sessionId) {
        if (sessionId != null) {
            proofs.remove(sessionId);
        }
    }

    synchronized void clearProofIf(@Nullable String sessionId, Predicate<Proof> predicate) {
        if (sessionId == null) {
            return;
        }
        var existing = proofs.get(sessionId);
        if (existing != null && predicate.test(existing)) {
            proofs.remove(sessionId);
        }
    }

    private synchronized boolean isSharedPendingActive(AdminSharedFlow flow, Instant now) {
        return flow.status == SharedFlowStatus.PENDING && now.isBefore(flow.expiresAt)
                && flow.sessionIsCurrent.test(flow);
    }

    private synchronized void markSharedRejected(AdminSharedFlow flow, String errorCode) {
        if (flow.status == SharedFlowStatus.PENDING) {
            flow.status = SharedFlowStatus.REJECTED;
            flow.errorCode = errorCode;
        }
    }

    private synchronized void markSharedSucceeded(AdminSharedFlow flow) {
        if (flow.status == SharedFlowStatus.PENDING) {
            flow.status = SharedFlowStatus.SUCCEEDED;
            flow.errorCode = null;
        }
    }

    private synchronized boolean stageSharedGrant(AdminSharedFlow flow, VerifiedTwitchGrant grant,
                                                  Instant stagedExpiry) {
        if (flow.status != SharedFlowStatus.PENDING || !flow.sessionIsCurrent.test(flow)) {
            return false;
        }
        flow.status = SharedFlowStatus.STAGED;
        flow.errorCode = null;
        flow.confirmation = DashboardTokens.create();
        flow.stagedGrant = grant;
        flow.stagedExpiresAt = stagedExpiry;
        return true;
    }

    private static void clearFlowState(AdminSharedFlow flow) {
        flow.confirmation = null;
        flow.stagedGrant = null;
        flow.stagedExpiresAt = null;
    }

    private synchronized URI registerAttempt(TwitchOAuthSettings settings, String browser, Intent intent,
                                             Instant expiresAt, List<String> scopes) {
        var now = clock.instant();
        boolean isAdminTest = intent.purpose() == Purpose.ADMIN_TEST;
        boolean isAdminShared = intent.purpose() == Purpose.ADMIN_SHARED;
        var pool = isAdminShared ? adminSharedAttempts : (isAdminTest ? adminTestAttempts : userAttempts);
        pool.values().removeIf(attempt -> !now.isBefore(attempt.expiresAt()));
        evictExcess(pool, attempt -> attempt.browser().equals(browser), MAX_ATTEMPTS_PER_BROWSER);
        if (!isAdminTest && !isAdminShared && intent.accountId() != null) {
            UUID accountId = intent.accountId();
            evictExcess(pool, attempt -> accountId.equals(attempt.intent().accountId()), MAX_ATTEMPTS_PER_ACCOUNT);
        }
        if (pool.size() >= MAX_ATTEMPTS) {
            throw new AttemptsFull();
        }
        String prefix = isAdminShared ? SHARED_STATE_PREFIX : (isAdminTest ? TEST_STATE_PREFIX : "");
        String state = prefix + DashboardTokens.create();
        pool.put(state, new Attempt(browser, settings.revision(), intent, expiresAt));
        return twitch.authorization(settings, state, scopes, true);
    }

    private static void evictExcess(Map<String, Attempt> pool, Predicate<Attempt> matcher, int limit) {
        long count = pool.values().stream().filter(matcher).count();
        if (count < limit) {
            return;
        }
        var entries = pool.entrySet().iterator();
        while (entries.hasNext() && count >= limit) {
            if (matcher.test(entries.next().getValue())) {
                entries.remove();
                count--;
            }
        }
    }

    enum Purpose { LINK, REAUTHORIZE, REPLACE, CHAT_STREAMER, CHAT_PRIVATE, CHAT_REAUTHORIZE, ADMIN_TEST, ADMIN_SHARED }

    public enum SharedChatAction { PROVISION, REPLACE, REAUTHORIZE }

    public enum SharedFlowStatus { IDLE, PENDING, STAGED, SUCCEEDED, REJECTED, EXPIRED }

    record ChatIntent(ChatMode mode, IdentityView streamer, @Nullable ChatIdentityView currentChat,
                      boolean includesStreamerScopes) {
    }

    record Intent(Purpose purpose, @Nullable String sessionId, @Nullable UUID accountId,
                  @Nullable IdentityView expectedCurrent, boolean includesChatScopes,
                  @Nullable ChatIntent chat, @Nullable AdminTest test, @Nullable AdminSharedFlow sharedFlow) {
        private Intent(AdminTest test) {
            this(Purpose.ADMIN_TEST, null, null, null, false, null, test, null);
        }

        private Intent(AdminSharedFlow sharedFlow) {
            this(Purpose.ADMIN_SHARED, null, null, null, false, null, null, sharedFlow);
        }
    }

    public record SharedFlowView(SharedFlowStatus status, @Nullable String action, @Nullable String errorCode,
                                 @Nullable String confirmation, @Nullable String proposedUserId,
                                 @Nullable String proposedLogin, List<CapabilityView> capabilities) {
        public static SharedFlowView idle() {
            return new SharedFlowView(SharedFlowStatus.IDLE, null, null, null, null, null, List.of());
        }
    }

    public record StagedSharedCommit(SharedChatAction action, String adminUsername,
                                     @Nullable String expectedCurrentUserId, VerifiedTwitchGrant grant,
                                     long revision) {
    }

    public static final class AdminSharedFlow {
        private final SharedChatAction action;
        private final String adminUsername;
        private final @Nullable String expectedCurrentUserId;
        private final URI launchUrl;
        private final long revision;
        private final Instant expiresAt;
        private final Predicate<AdminSharedFlow> sessionIsCurrent;
        private SharedFlowStatus status = SharedFlowStatus.PENDING;
        private @Nullable String errorCode;
        private @Nullable String confirmation;
        private @Nullable VerifiedTwitchGrant stagedGrant;
        private @Nullable Instant stagedExpiresAt;

        private AdminSharedFlow(SharedChatAction action, String adminUsername, @Nullable String expectedCurrentUserId,
                                URI launchUrl, long revision, Instant expiresAt,
                                Predicate<AdminSharedFlow> sessionIsCurrent) {
            this.action = action;
            this.adminUsername = adminUsername;
            this.expectedCurrentUserId = expectedCurrentUserId;
            this.launchUrl = launchUrl;
            this.revision = revision;
            this.expiresAt = expiresAt;
            this.sessionIsCurrent = sessionIsCurrent;
        }

        public URI launchUrl() {
            return launchUrl;
        }
    }

    record Attempt(String browser, long revision, Intent intent, Instant expiresAt) {
    }

    record Proof(String confirmation, String browser, long revision, Purpose purpose, UUID accountId,
                 @Nullable IdentityView current, @Nullable ChatIntent chat,
                 VerifiedTwitchGrant proposed, Instant expiresAt) {
    }

    record TestLaunch(URI authorization, String callbackUrl) {
    }

    public enum TestStatus { IDLE, PENDING, SUCCEEDED, REJECTED, EXPIRED }

    public static final class AttemptsFull extends RuntimeException {
    }

    public static final class UnavailableSettings extends RuntimeException {
    }

    public static final class AdminTest {
        private final URI launchUrl;
        private final long revision;
        private final Instant expiresAt;
        private final Predicate<AdminTest> sessionIsCurrent;
        private volatile TestStatus result = TestStatus.PENDING;

        private AdminTest(URI launchUrl, long revision, Instant expiresAt, Predicate<AdminTest> sessionIsCurrent) {
            this.launchUrl = launchUrl;
            this.revision = revision;
            this.expiresAt = expiresAt;
            this.sessionIsCurrent = sessionIsCurrent;
        }

        public URI launchUrl() {
            return launchUrl;
        }

        private boolean active(Instant now) {
            return result == TestStatus.PENDING && now.isBefore(expiresAt) && sessionIsCurrent.test(this);
        }
    }
}
