package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.general.GeneralHelp;
import com.github.lucasskywalker64.commands.general.GeneralMemberCountAdd;
import com.github.lucasskywalker64.commands.general.GeneralMemberCountRemove;
import com.github.lucasskywalker64.commands.general.GeneralPing;
import com.github.lucasskywalker64.commands.message.MessageCommand;
import com.github.lucasskywalker64.commands.reaction.ReactionRoleAdd;
import com.github.lucasskywalker64.commands.reaction.ReactionRoleDisplay;
import com.github.lucasskywalker64.commands.reaction.ReactionRoleEventHandler;
import com.github.lucasskywalker64.commands.reaction.ReactionRoleRemove;
import com.github.lucasskywalker64.commands.ticket.TicketAdminPanel;
import com.github.lucasskywalker64.commands.ticket.TicketAdminSetup;
import com.github.lucasskywalker64.commands.ticket.TicketAdminUpdate;
import com.github.lucasskywalker64.commands.ticket.TicketClose;
import com.github.lucasskywalker64.commands.ticket.TicketCreate;
import com.github.lucasskywalker64.commands.ticket.TicketInteractionHandler;
import com.github.lucasskywalker64.commands.ticket.TicketList;
import com.github.lucasskywalker64.commands.ticket.TicketModAddMembers;
import com.github.lucasskywalker64.commands.ticket.TicketModRemoveMembers;
import com.github.lucasskywalker64.commands.twitch.TwitchAdd;
import com.github.lucasskywalker64.commands.twitch.ShoutoutCommand;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInAdd;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInEdit;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInInteractionHandler;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInList;
import com.github.lucasskywalker64.commands.twitch.TwitchCheckInRemove;
import com.github.lucasskywalker64.commands.twitch.TwitchEdit;
import com.github.lucasskywalker64.commands.twitch.TwitchList;
import com.github.lucasskywalker64.commands.twitch.TwitchRemove;
import com.github.lucasskywalker64.commands.youtube.YouTubeCommand;
import com.github.lucasskywalker64.twitch.checkin.CheckInRewardHandler;
import com.github.lucasskywalker64.youtube.YouTubeNotificationSettings;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.guild.general.GeneralSettingsHandler;
import com.github.lucasskywalker64.guild.message.GuildMessageHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleHandler;
import com.github.lucasskywalker64.guild.reaction.ReactionRoleRepository;
import com.github.lucasskywalker64.guild.ticket.TicketConfigurationHandler;
import com.github.lucasskywalker64.guild.ticket.TicketService;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationHandler;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;
import com.github.lucasskywalker64.twitch.shoutout.ShoutoutSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

@Configuration(proxyBeanMethods = false)
public class DiscordConfiguration {

    @Bean
    @ConditionalOnMissingBean
    DiscordGatewayFactory discordGatewayFactory() {
        return (token, httpClient) -> JDABuilder.createDefault(token)
                .enableIntents(GatewayIntent.GUILD_MEMBERS, GatewayIntent.MESSAGE_CONTENT)
                .setHttpClient(httpClient);
    }

    @Bean
    GeneralPing generalPing() {
        return new GeneralPing();
    }

    @Bean
    GeneralHelp generalHelp(ObjectProvider<GuildCommandRegistration> registrations) {
        return new GeneralHelp(registrations::getObject);
    }

    @Bean(destroyMethod = "close")
    SimpleAsyncTaskExecutor guildSettingsExecutor() {
        var executor = new SimpleAsyncTaskExecutor("guild-settings-");
        executor.setVirtualThreads(true);
        executor.setTaskTerminationTimeout(5_000);
        return executor;
    }

    @Bean
    GeneralMemberCountAdd generalMemberCountAdd(GeneralSettingsHandler handler,
                                                SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new GeneralMemberCountAdd(handler, guildSettingsExecutor);
    }

    @Bean
    GeneralMemberCountRemove generalMemberCountRemove(GeneralSettingsHandler handler,
                                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new GeneralMemberCountRemove(handler, guildSettingsExecutor);
    }

    @Bean
    MessageCommand messageCreate(GuildMessageHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new MessageCommand(handler, guildSettingsExecutor, MessageCommand.Action.CREATE);
    }

    @Bean
    MessageCommand messageEdit(GuildMessageHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new MessageCommand(handler, guildSettingsExecutor, MessageCommand.Action.EDIT);
    }

    @Bean
    MessageCommand messageRemove(GuildMessageHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new MessageCommand(handler, guildSettingsExecutor, MessageCommand.Action.REMOVE);
    }

    @Bean
    ReactionRoleAdd reactionRoleAdd(ReactionRoleHandler handler,
                                    SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ReactionRoleAdd(handler, guildSettingsExecutor);
    }

    @Bean
    ReactionRoleDisplay reactionRoleDisplay(ReactionRoleHandler handler,
                                            SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ReactionRoleDisplay(handler, guildSettingsExecutor);
    }

    @Bean
    ReactionRoleRemove reactionRoleRemove(ReactionRoleHandler handler,
                                          SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ReactionRoleRemove(handler, guildSettingsExecutor);
    }

    @Bean
    ReactionRoleEventHandler reactionRoleEventHandler(ReactionRoleRepository repository,
                                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ReactionRoleEventHandler(repository, guildSettingsExecutor);
    }

    @Bean
    TicketAdminSetup ticketAdminSetup(TicketConfigurationHandler handler,
                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketAdminSetup(handler, guildSettingsExecutor);
    }

    @Bean
    TicketAdminUpdate ticketAdminUpdate(TicketConfigurationHandler handler,
                                        SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketAdminUpdate(handler, guildSettingsExecutor);
    }

    @Bean
    TicketAdminPanel ticketAdminPanel(TicketConfigurationHandler handler,
                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketAdminPanel(handler, guildSettingsExecutor);
    }

    @Bean
    TicketCreate ticketCreate(TicketService ticketService, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketCreate(ticketService, guildSettingsExecutor);
    }

    @Bean
    TicketList ticketList(TicketService ticketService, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketList(ticketService, guildSettingsExecutor);
    }

    @Bean
    TicketClose ticketClose(TicketService ticketService, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketClose(ticketService, guildSettingsExecutor);
    }

    @Bean
    TicketModAddMembers ticketModAddMembers(TicketService ticketService,
                                            SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketModAddMembers(ticketService, guildSettingsExecutor);
    }

    @Bean
    TicketModRemoveMembers ticketModRemoveMembers(TicketService ticketService,
                                                  SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketModRemoveMembers(ticketService, guildSettingsExecutor);
    }

    @Bean
    TicketInteractionHandler ticketInteractionHandler(TicketService ticketService,
                                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TicketInteractionHandler(ticketService, guildSettingsExecutor);
    }

    @Bean
    TwitchAdd twitchAdd(TwitchNotificationHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchAdd(handler, guildSettingsExecutor);
    }

    @Bean
    TwitchEdit twitchEdit(TwitchNotificationHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchEdit(handler, guildSettingsExecutor);
    }

    @Bean
    TwitchList twitchList(TwitchNotificationHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchList(handler, guildSettingsExecutor);
    }

    @Bean
    TwitchRemove twitchRemove(TwitchNotificationHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchRemove(handler, guildSettingsExecutor);
    }

    @Bean
    TwitchCheckInInteractionHandler twitchCheckInInteractionHandler(CheckInRewardHandler handler,
                                                                    SimpleAsyncTaskExecutor guildSettingsExecutor,
                                                                    Clock clock) {
        return new TwitchCheckInInteractionHandler(handler, guildSettingsExecutor, clock);
    }

    @Bean
    TwitchCheckInList twitchCheckInList(CheckInRewardHandler handler, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchCheckInList(handler, guildSettingsExecutor);
    }

    @Bean
    ShoutoutCommand shoutoutAdd(ShoutoutSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ShoutoutCommand(ShoutoutSettings.Operation.ADD, settings, guildSettingsExecutor);
    }

    @Bean
    ShoutoutCommand shoutoutRemove(ShoutoutSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ShoutoutCommand(ShoutoutSettings.Operation.REMOVE, settings, guildSettingsExecutor);
    }

    @Bean
    ShoutoutCommand shoutoutDisplay(ShoutoutSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ShoutoutCommand(ShoutoutSettings.Operation.DISPLAY, settings, guildSettingsExecutor);
    }

    @Bean
    ShoutoutCommand shoutoutRemoveAll(ShoutoutSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new ShoutoutCommand(ShoutoutSettings.Operation.REMOVE_ALL, settings, guildSettingsExecutor);
    }

    @Bean
    TwitchCheckInAdd twitchCheckInAdd(CheckInRewardHandler handler,
                                      TwitchCheckInInteractionHandler interactions,
                                      SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchCheckInAdd(handler, interactions, guildSettingsExecutor);
    }

    @Bean
    TwitchCheckInEdit twitchCheckInEdit(CheckInRewardHandler handler,
                                        TwitchCheckInInteractionHandler interactions,
                                        SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchCheckInEdit(handler, interactions, guildSettingsExecutor);
    }

    @Bean
    TwitchCheckInRemove twitchCheckInRemove(CheckInRewardHandler handler,
                                            TwitchCheckInInteractionHandler interactions,
                                            SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new TwitchCheckInRemove(handler, interactions, guildSettingsExecutor);
    }

    @Bean
    YouTubeCommand youTubeAdd(YouTubeNotificationSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new YouTubeCommand(settings, guildSettingsExecutor, YouTubeCommand.Action.ADD);
    }

    @Bean
    YouTubeCommand youTubeEdit(YouTubeNotificationSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new YouTubeCommand(settings, guildSettingsExecutor, YouTubeCommand.Action.EDIT);
    }

    @Bean
    YouTubeCommand youTubeDisplay(YouTubeNotificationSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new YouTubeCommand(settings, guildSettingsExecutor, YouTubeCommand.Action.DISPLAY);
    }

    @Bean
    YouTubeCommand youTubeRemove(YouTubeNotificationSettings settings, SimpleAsyncTaskExecutor guildSettingsExecutor) {
        return new YouTubeCommand(settings, guildSettingsExecutor, YouTubeCommand.Action.REMOVE);
    }

    @Bean
    CommandRegistry commandRegistry(List<SubcommandModule> modules) {
        return new CommandRegistry(modules);
    }

    @Bean
    ConfiguredGuilds configuredGuilds(GuildConfigurationRepository configurations) {
        return new ConfiguredGuilds(configurations);
    }

    // Blocking Discord, storage, and Twitch validation calls must not starve each other or command timers.
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("guild-progress-");
        return scheduler;
    }

    @Bean(destroyMethod = "shutdownNow")
    @ConditionalOnMissingBean
    ScheduledExecutorService discordRegistrationScheduler() {
        return Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("discord-registration").factory());
    }

    @Bean
    GuildCommandRegistration guildCommandRegistration(ConfiguredGuilds configuredGuilds, CommandRegistry commands,
                                                      ScheduledExecutorService discordRegistrationScheduler) {
        return new GuildCommandRegistration(configuredGuilds, commands, discordRegistrationScheduler);
    }

    @Bean
    DiscordListener discordListener(ConfiguredGuilds configuredGuilds, CommandRegistry commands,
                                     GuildCommandRegistration registrations,
                                     TicketInteractionHandler ticketInteractions,
                                     TwitchCheckInInteractionHandler checkInInteractions,
                                     ReactionRoleEventHandler reactionRoles,
                                     ApplicationEventPublisher events) {
        return new DiscordListener(configuredGuilds, commands, registrations,
                ticketInteractions, checkInInteractions, reactionRoles, events);
    }

    @Bean
    DiscordLifecycle discordLifecycle(DiscordGatewayFactory factory, DiscordListener listener,
                                      GuildCommandRegistration registrations, InstallationConfigurationService settings,
                                      ExecutorService discordLifecycleExecutor, ApplicationEventPublisher events) {
        return new DiscordLifecycle(factory, listener, registrations, settings, discordLifecycleExecutor, events);
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService discordLifecycleExecutor() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("discord-lifecycle").factory());
    }
}
