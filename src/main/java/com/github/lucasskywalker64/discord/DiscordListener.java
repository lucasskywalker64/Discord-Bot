package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.commands.reaction.ReactionRoleEventHandler;
import com.github.lucasskywalker64.commands.ticket.TicketInteractionHandler;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository.Membership;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildLeaveEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildReadyEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionAddEvent;
import net.dv8tion.jda.api.events.message.react.MessageReactionRemoveEvent;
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
    private final TicketInteractionHandler ticketInteractions;
    private final TwitchCheckInInteractionHandler checkInInteractions;
    private final ReactionRoleEventHandler reactionRoles;
    private final ApplicationEventPublisher events;

    public DiscordListener(ConfiguredGuilds configuredGuilds, CommandRegistry commands,
                           GuildCommandRegistration registrations, TicketInteractionHandler ticketInteractions,
                           TwitchCheckInInteractionHandler checkInInteractions,
                           ReactionRoleEventHandler reactionRoles, ApplicationEventPublisher events) {
        this.events = events;
        this.configuredGuilds = configuredGuilds;
        this.commands = commands;
        this.registrations = registrations;
        this.ticketInteractions = ticketInteractions;
        this.checkInInteractions = checkInInteractions;
        this.reactionRoles = reactionRoles;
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
                case GuildLeaveEvent left -> membership(left.getGuild().getId(), false);
                case GuildUnavailableEvent unavailable -> unavailable(unavailable.getGuild().getId());
                case ReadyEvent ready -> {
                    var jda = ready.getJDA();
                    for (String id : configuredGuilds.snapshot().keySet()) {
                        if (jda.getUnavailableGuilds().contains(id)) unavailable(id);
                        else membership(id, jda.getGuildById(id) != null);
                    }
                }
                case GuildReadyEvent ready -> available(ready.getGuild(), registrationSession);
                case GuildJoinEvent joined -> available(joined.getGuild(), registrationSession);
                case GuildAvailableEvent available -> available(available.getGuild(), registrationSession);
                default -> onEvent(event);
            }
        };
    }

    public record MembershipChanged(Membership membership, boolean installed) {}

    public record GuildAvailable(Guild guild) {}

    public record GuildUnavailable(String guildId) {}

    private void unavailable(String guild) {
        configuredGuilds.unavailable(guild);
        registrations.discardStale();
        events.publishEvent(new GuildUnavailable(guild));
    }

    private void available(Guild guild, long session) {
        membership(guild.getId(), true);
        registrations.register(guild, session);
        if (configuredGuilds.contains(guild.getId())) {
            events.publishEvent(new GuildAvailable(guild));
        }
    }

    private void membership(String guild, boolean installed) {
        var previous = configuredGuilds.membership(guild, installed);
        if (previous != null && previous == installed) return;
        if (!installed) {
            registrations.discardStale();
            events.publishEvent(new GuildUnavailable(guild));
        }
        var enrollment = configuredGuilds.snapshot().get(guild);
        if (enrollment != null && (!installed || previous != null)) {
            events.publishEvent(new MembershipChanged(enrollment, installed));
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

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        var guild = event.getGuild();
        var enrollment = guild == null ? null : configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) {
            event.reply("Use this command in a configured guild.").setEphemeral(true).queue();
            return;
        }
        ticketInteractions.handleButton(event);
    }

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        var guild = event.getGuild();
        var enrollment = guild == null ? null : configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) {
            event.reply("Use this command in a configured guild.").setEphemeral(true).queue();
            return;
        }
        checkInInteractions.handleStringSelect(event, enrollment);
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        var guild = event.getGuild();
        var enrollment = guild == null ? null : configuredGuilds.enrollment(guild.getId());
        if (enrollment == null) {
            event.reply("Use this command in a configured guild.").setEphemeral(true).queue();
            return;
        }
        if (!ticketInteractions.handleModal(event)) {
            checkInInteractions.handleModal(event, enrollment);
        }
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (!event.isFromGuild()) {
            return;
        }
        if (configuredGuilds.enrollment(event.getGuild().getId()) == null) {
            return;
        }
        ticketInteractions.handleGuildMessage(event);
    }

    @Override
    public void onMessageReactionAdd(MessageReactionAddEvent event) {
        if (!event.isFromGuild()) {
            return;
        }
        if (configuredGuilds.enrollment(event.getGuild().getId()) == null) {
            return;
        }
        reactionRoles.handleReactionAdd(event);
    }

    @Override
    public void onMessageReactionRemove(MessageReactionRemoveEvent event) {
        if (!event.isFromGuild()) {
            return;
        }
        if (configuredGuilds.enrollment(event.getGuild().getId()) == null) {
            return;
        }
        reactionRoles.handleReactionRemove(event);
    }

}
