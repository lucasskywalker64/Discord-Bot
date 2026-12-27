package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.commands.GuildCommandCatalog;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class GuildCommandRegistration implements GuildCommandCatalog {

    private static final Logger log = LoggerFactory.getLogger(GuildCommandRegistration.class);
    private static final int MAX_ATTEMPTS = 3;

    private final ConfiguredGuilds configuredGuilds;
    private final CommandRegistry commands;
    private final ScheduledExecutorService scheduler;
    private final Map<String, Registration> pending = new HashMap<>();
    private final Map<String, UUID> registered = new HashMap<>();
    private final Map<String, Map<String, String>> commandIds = new HashMap<>();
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
        commandIds.clear();
        configuredGuilds.resetMembership();
    }

    @Override
    public List<CommandData> definitions() {
        return commands.definitions();
    }

    @Override
    public synchronized Map<String, String> commandIds(String guildId) {
        if (!ready(guildId)) {
            return Map.of();
        }
        return commandIds.getOrDefault(guildId, Map.of());
    }

    public synchronized boolean ready(String id) {
        var active = configuredGuilds.enrollment(id);
        return active != null && active.equals(registered.get(id));
    }

    synchronized boolean refresh(Guild guild) {
        return register(guild, generation);
    }

    synchronized boolean pending(String id) {
        var registration = pending.get(id);
        return registration != null && registration.current();
    }

    synchronized void discardStale() {
        registered.entrySet().removeIf(e -> !e.getValue().equals(configuredGuilds.enrollment(e.getKey())));
        commandIds.keySet().retainAll(registered.keySet());
        pending.values().removeIf(registration -> {
            if (registration.current()) return false;
            if (registration.retry != null) registration.retry.cancel(false);
            return true;
        });
    }

    synchronized boolean register(Guild guild, long session) {
        if (!running || session != generation) return false;
        if (pending.containsKey(guild.getId())) return pending(guild.getId());
        var enrollment = configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) return false;
        registered.remove(guild.getId());
        commandIds.remove(guild.getId());
        var registration = new Registration(guild, enrollment);
        pending.put(guild.getId(), registration);
        attempt(registration);
        return pending(guild.getId()) || ready(guild.getId());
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
                    .queue(registeredCommands -> complete(registration, registeredCommands),
                            failure -> failed(registration, failure));
        } catch (RuntimeException failure) {
            failed(registration, failure);
        }
    }

    private synchronized void complete(Registration registration, @Nullable List<Command> registeredCommands) {
        if (pending.remove(registration.guild.getId(), registration) && registration.current()) {
            registered.put(registration.guild.getId(), registration.enrollment);
            Map<String, String> ids = new HashMap<>();
            if (registeredCommands != null) {
                for (Command command : registeredCommands) {
                    if (command != null && command.getName() != null && !command.getName().isBlank()
                            && command.getId() != null && !command.getId().isBlank()) {
                        ids.put(command.getName(), command.getId());
                    }
                }
            }
            commandIds.put(registration.guild.getId(), Map.copyOf(ids));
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
            return enrollment.equals(configuredGuilds.enrollment(guild.getId()));
        }
    }
}
