package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.twitch.TwitchChatSender;
import com.github.lucasskywalker64.twitch.TwitchChatSender.SendResult;
import com.github.lucasskywalker64.twitch.checkin.TwitchChatOutboxRepository.OutboxEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class TwitchChatOutboxWorker {

    private static final Logger log = LoggerFactory.getLogger(TwitchChatOutboxWorker.class);
    private static final int BATCH_SIZE = 20;
    private static final int MAX_IMMEDIATE_PASSES = 4;
    private static final long MAX_TRANSIENT_BACKOFF_SECONDS = 60L;

    private final TwitchChatOutboxRepository repository;
    private final TwitchChatSender chatSender;
    private final Executor executor;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean rerunRequested = new AtomicBoolean();

    public TwitchChatOutboxWorker(TwitchChatOutboxRepository repository,
                                  TwitchChatSender chatSender,
                                  @Qualifier("guildSettingsExecutor") Executor executor,
                                  PlatformTransactionManager transactionManager,
                                  Clock clock) {
        this.repository = repository;
        this.chatSender = chatSender;
        this.executor = executor;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setTimeout(5);
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${dashboard.twitch.chat-outbox-interval-ms:1000}")
    public void scheduledPass() {
        processOnce();
    }

    public void triggerAsync() {
        executor.execute(this::processOnce);
    }

    public void processOnce() {
        if (!running.compareAndSet(false, true)) {
            rerunRequested.set(true);
            return;
        }
        try {
            int passes = 0;
            do {
                rerunRequested.set(false);
                drainOnce();
                passes++;
            } while (rerunRequested.get() && passes < MAX_IMMEDIATE_PASSES);
        } catch (RuntimeException failure) {
            log.warn("Twitch chat outbox worker pass failed", failure);
        } finally {
            running.set(false);
        }
    }

    private void drainOnce() {
        Instant now = clock.instant();
        List<OutboxEntry> claimed = Objects.requireNonNull(tx.execute(_ -> {
            repository.pruneTerminalBefore(now.minus(CheckInConstants.CHAT_OUTBOX_TERMINAL_RETENTION));
            return repository.claimDue(now, now.plus(CheckInConstants.CHAT_OUTBOX_LEASE), BATCH_SIZE);
        }));
        for (OutboxEntry entry : claimed) {
            try {
                deliver(entry);
            } catch (RuntimeException failure) {
                log.warn("Twitch chat outbox delivery failed outboxId={}", entry.id(), failure);
            }
        }
    }

    private void deliver(OutboxEntry entry) {
        Instant now = clock.instant();
        if (now.isAfter(entry.expiresAt())) {
            repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_EXPIRED, "EXPIRED", now);
            return;
        }

        SendResult result = chatSender.sendForBinding(
                entry.accountId(),
                entry.streamerBindingId(),
                entry.chatAssignmentId(),
                entry.message());
        Instant afterSend = clock.instant();

        switch (result) {
            case SendResult.Sent _ -> repository.markSent(entry.id(), afterSend);
            case SendResult.RateLimited(var retryAfter) -> {
                Duration delay = retryAfter != null && retryAfter.isPositive()
                        ? retryAfter
                        : Duration.ofSeconds(2);
                retryOrExpire(entry, afterSend, delay, "RATE_LIMITED");
            }
            case SendResult.TemporarilyUnavailable _ -> {
                int nextAttempts = entry.attempts() + 1;
                Duration delay = Duration.ofSeconds(
                        Math.min(MAX_TRANSIENT_BACKOFF_SECONDS, 2L << Math.min(nextAttempts, 5)));
                retryOrExpire(entry, afterSend, delay, "TEMPORARILY_UNAVAILABLE");
            }
            case SendResult.Paused(var reason) -> {
                log.info("twitch_chat_outbox_cancelled_paused outboxId={} reason={}", entry.id(), reason);
                repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_CANCELLED,
                        "PAUSED:" + reason, afterSend);
            }
            case SendResult.ReauthorizationRequired(var reason) -> {
                log.info("twitch_chat_outbox_cancelled_reauth outboxId={} reason={}", entry.id(), reason);
                repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_CANCELLED,
                        "REAUTH_REQUIRED:" + reason, afterSend);
            }
            case SendResult.StaleAssignment(var reason) -> {
                log.info("twitch_chat_outbox_cancelled_stale outboxId={} reason={}", entry.id(), reason);
                repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_CANCELLED,
                        "STALE:" + reason, afterSend);
            }
            case SendResult.DeliveryUnconfirmed _ -> repository.markTerminal(
                    entry.id(), TwitchChatOutboxRepository.STATE_FAILED, "DELIVERY_UNCONFIRMED", afterSend);
            case SendResult.Rejected(var code, var message) -> {
                log.warn("twitch_chat_outbox_rejected outboxId={} code={} detail={}", entry.id(), code, message);
                repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_FAILED,
                        code + ": " + message, afterSend);
            }
        }
    }

    private void retryOrExpire(OutboxEntry entry, Instant now, Duration delay, String reason) {
        int nextAttempts = entry.attempts() + 1;
        Instant nextAttemptAt = now.plus(delay);
        if (nextAttempts >= CheckInConstants.CHAT_OUTBOX_MAX_ATTEMPTS || nextAttemptAt.isAfter(entry.expiresAt())) {
            repository.markTerminal(entry.id(), TwitchChatOutboxRepository.STATE_EXPIRED,
                    reason + "_EXPIRED", now);
            return;
        }
        repository.scheduleRetry(entry.id(), nextAttempts, nextAttemptAt, reason, now);
    }
}
