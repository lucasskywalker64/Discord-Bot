package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class GuildCommandRegistration {

    private static final Logger log = LoggerFactory.getLogger(GuildCommandRegistration.class);
    private static final int MAX_ATTEMPTS = 3;

    private final ConfiguredGuilds configuredGuilds;
    private final CommandRegistry commands;
    private final ScheduledExecutorService scheduler;
    private final Map<String, Registration> pending = new HashMap<>();
    private final Map<String, UUID> registered = new HashMap<>();
    private boolean running;
    private long generation;

    public GuildCommandRegistration(ConfiguredGuilds configuredGuilds, CommandRegistry commands,
                                    ScheduledExecutorService scheduler) {
        this.configuredGuilds = configuredGuilds;
        this.commands = commands;
        this.scheduler = scheduler;
    }

    public synchronized long start() {
        running = true;
        return ++generation;
    }

    public synchronized void stop() {
        running = false;
        generation++;
        pending.values().forEach(registration -> {
            if (registration.retry != null) {
                registration.retry.cancel(false);
            }
        });
        pending.clear();
        registered.clear();
    }

    public synchronized boolean ready(String id) {
        return configuredGuilds.contains(id) && configuredGuilds.snapshot().get(id) != null
                && configuredGuilds.snapshot().get(id).equals(registered.get(id));
    }

    synchronized void refresh(Guild guild) {
        register(guild, generation);
    }

    synchronized void discardStale() {
        registered.entrySet().removeIf(e -> !e.getValue().equals(configuredGuilds.snapshot().get(e.getKey())));
        pending.values().removeIf(registration -> !registration.current());
    }

    synchronized void register(Guild guild, long session) {
        if (!running || session != generation || !configuredGuilds.contains(guild.getId())
                || pending.containsKey(guild.getId())) {
            return;
        }
        var enrollment = configuredGuilds.snapshot().get(guild.getId());
        if (enrollment == null) return;
        registered.remove(guild.getId());
        var registration = new Registration(guild, enrollment);
        pending.put(guild.getId(), registration);
        attempt(registration);
    }

    private synchronized void attempt(Registration registration) {
        if (!running || pending.get(registration.guild.getId()) != registration) {
            return;
        }
        if (!registration.current()) {
            pending.remove(registration.guild.getId());
            return;
        }
        registration.retry = null;
        registration.attempt++;
        try {
            registration.guild.updateCommands().addCommands(commands.definitions().toArray(CommandData[]::new))
                    .queue(_ -> complete(registration), failure -> failed(registration, failure));
        } catch (RuntimeException failure) {
            failed(registration, failure);
        }
    }

    private synchronized void complete(Registration registration) {
        if (pending.remove(registration.guild.getId(), registration) && registration.current()) {
            registered.put(registration.guild.getId(), registration.enrollment);
        }
    }

    private synchronized void failed(Registration registration, Throwable failure) {
        String guildId = registration.guild.getId();
        if (!running || pending.get(guildId) != registration) {
            return;
        }
        if (registration.attempt < MAX_ATTEMPTS && isTransient(failure)) {
            long delay = 1L << (registration.attempt - 1);
            log.warn("Command registration failed for guild {}; retrying in {} seconds", guildId, delay, failure);
            try {
                registration.retry = scheduler.schedule(() -> attempt(registration), delay, TimeUnit.SECONDS);
                return;
            } catch (RuntimeException schedulingFailure) {
                failure.addSuppressed(schedulingFailure);
            }
        }
        pending.remove(guildId);
        log.error("Command registration failed for guild {} after {} attempts", guildId, registration.attempt, failure);
    }

    private static boolean isTransient(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrorResponseException response) {
                int status = response.getResponse().code;
                if (status > 0) {
                    return status >= 500 && status < 600;
                }
            }
            if (cause instanceof IOException || cause instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    private class Registration {
        private final UUID enrollment;
        private final Guild guild;
        private int attempt;
        private ScheduledFuture<?> retry;

        private Registration(Guild guild, UUID enrollment) {
            this.enrollment = enrollment;
            this.guild = guild;
        }

        private boolean current() {
            return configuredGuilds.contains(guild.getId())
                    && enrollment.equals(configuredGuilds.snapshot().get(guild.getId()));
        }
    }
}
