package com.github.lucasskywalker64.discord;

import com.github.lucasskywalker64.commands.CommandRegistry;
import com.github.lucasskywalker64.commands.SubcommandModule;
import com.github.lucasskywalker64.commands.general.GeneralPing;
import com.github.lucasskywalker64.commands.general.GeneralMemberCountAdd;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import com.github.lucasskywalker64.guild.ConfiguredGuilds;
import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import net.dv8tion.jda.api.JDABuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;

@Configuration(proxyBeanMethods = false)
public class DiscordConfiguration {

    @Bean
    @ConditionalOnMissingBean
    DiscordGatewayFactory discordGatewayFactory() {
        return (token, httpClient) -> JDABuilder.createLight(token).setHttpClient(httpClient);
    }

    @Bean
    GeneralPing generalPing() {
        return new GeneralPing();
    }

    @Bean(destroyMethod = "close")
    SimpleAsyncTaskExecutor guildSettingsExecutor() {
        var executor = new SimpleAsyncTaskExecutor("guild-settings-");
        executor.setVirtualThreads(true);
        executor.setTaskTerminationTimeout(5_000);
        return executor;
    }

    @Bean
    GeneralMemberCountAdd generalMemberCountAdd(GuildConfigurationRepository configurations,
                                               ConfiguredGuilds guilds,
                                               SimpleAsyncTaskExecutor guildSettingsExecutor,
                                               PlatformTransactionManager transactionManager) {
        return new GeneralMemberCountAdd(configurations, guilds, guildSettingsExecutor, transactionManager);
    }

    @Bean
    CommandRegistry commandRegistry(List<SubcommandModule> modules) {
        return new CommandRegistry(modules);
    }

    @Bean
    ConfiguredGuilds configuredGuilds(GuildConfigurationRepository configurations) {
        return new ConfiguredGuilds(configurations);
    }

    // Blocking Discord and storage calls must never delay the command registration timers.
    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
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
                                     GuildCommandRegistration registrations, ApplicationEventPublisher events) {
        return new DiscordListener(configuredGuilds, commands, registrations, events);
    }

    @Bean
    DiscordLifecycle discordLifecycle(DiscordGatewayFactory factory, DiscordListener listener,
                                      GuildCommandRegistration registrations, InstallationConfigurationService settings,
                                      ExecutorService discordLifecycleExecutor) {
        return new DiscordLifecycle(factory, listener, registrations, settings, discordLifecycleExecutor);
    }

    @Bean(destroyMethod = "shutdownNow")
    ExecutorService discordLifecycleExecutor() {
        return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("discord-lifecycle").factory());
    }
}
