package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.GenericSessionEvent;
import net.dv8tion.jda.api.hooks.EventListener;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import com.github.lucasskywalker64.installation.InstallationConfiguration.State;
import org.springframework.context.ApplicationEventPublisher;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class DiscordListener extends ListenerAdapter {

    private final ConfiguredGuilds configuredGuilds;
    private final CommandRegistry commands;
    private final GuildCommandRegistration registrations;
    private final ApplicationEventPublisher events;

    public DiscordListener(ConfiguredGuilds configuredGuilds, CommandRegistry commands,
                           GuildCommandRegistration registrations, ApplicationEventPublisher events) {
        this.events = events;
        this.configuredGuilds = configuredGuilds;
        this.commands = commands;
        this.registrations = registrations;
    }

    EventListener forSession(long registrationSession, BooleanSupplier active, Consumer<State> status) {
        return event -> {
            if (!active.getAsBoolean()) {
                return;
            }
            if (event instanceof GenericSessionEvent session) {
                switch (session.getState()) {
                    case READY, RESUMED, RECREATED -> status.accept(State.CONNECTED);
                    case DISCONNECTED, INVALIDATED, SHUTDOWN -> status.accept(State.UNAVAILABLE);
                }
            }
            switch (event) {
                case GuildLeaveEvent left -> removed(left.getGuild().getId());
                case ReadyEvent ready -> {
                    var jda = ready.getJDA();
                    for (String id : configuredGuilds.snapshot().keySet()) {
                        if (jda.getGuildById(id) == null && !jda.getUnavailableGuilds().contains(id)) {
                            removed(id);
                        }
                    }
                }
                case GuildReadyEvent ready -> registrations.register(ready.getGuild(), registrationSession);
                case GuildJoinEvent joined -> registrations.register(joined.getGuild(), registrationSession);
                case GuildAvailableEvent available -> registrations.register(available.getGuild(), registrationSession);
                default -> onEvent(event);
            }
        };
    }

    public record RemovalObserved() {}

    private void removed(String id) {
        if (configuredGuilds.removed(id)) {
            registrations.discardStale();
            events.publishEvent(new RemovalObserved());
        }
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        var guild = event.getGuild();
        var enrollment = guild == null ? null : configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) {
            event.reply("Use this command in a configured guild.").setEphemeral(true).queue();
            return;
        }
        commands.dispatch(event, enrollment);
    }

    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        var guild = event.getGuild();
        var enrollment = guild == null ? null : configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) {
            event.replyChoices(List.of()).queue();
            return;
        }
        commands.dispatchAutoComplete(event, enrollment);
    }

}
