package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import com.github.lucasskywalker64.discord.DiscordListener;
import com.github.lucasskywalker64.guild.general.MemberCountGatewayLookup;
import com.github.lucasskywalker64.guild.general.MemberCountService;
import com.github.lucasskywalker64.guild.general.MemberCountVoiceChannelGateway;
import net.dv8tion.jda.api.entities.Guild;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Component
public class MemberCountWorker implements MemberCountGatewayLookup {

    private static final Logger log = LoggerFactory.getLogger(MemberCountWorker.class);

    private final MemberCountService memberCountService;
    private final DiscordLifecycle discordLifecycle;
    private final Executor executor;

    public MemberCountWorker(MemberCountService memberCountService,
                             DiscordLifecycle discordLifecycle,
                             @Qualifier("guildSettingsExecutor") Executor executor) {
        this.memberCountService = Objects.requireNonNull(memberCountService, "memberCountService");
        this.discordLifecycle = Objects.requireNonNull(discordLifecycle, "discordLifecycle");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Scheduled(
            initialDelayString = "${discord.member-count.sweep-initial-delay-ms:10000}",
            fixedDelayString = "${discord.member-count.sweep-interval-ms:60000}"
    )
    public void sweepDueGuilds() {
        memberCountService.sweepDueGuilds(this::gatewayFor);
    }

    public @Nullable MemberCountVoiceChannelGateway gatewayFor(String guildId) {
        Guild guild = discordLifecycle.guildById(guildId);
        return guild == null ? null : new JdaMemberCountGateway(guild);
    }

    @EventListener
    void onGuildAvailable(DiscordListener.GuildAvailable event) {
        Guild guild = event.guild();
        try {
            executor.execute(() -> memberCountService.syncIfConfigured(guild.getId(), new JdaMemberCountGateway(guild)));
        } catch (RejectedExecutionException _) {
            log.debug("Guild settings executor is stopping; skipped member-count startup sync for guild={}",
                    guild.getId());
        }
    }

    @EventListener
    void onGuildUnavailable(DiscordListener.GuildUnavailable event) {
        memberCountService.invalidateGuild(event.guildId());
    }

    @EventListener
    void onStaleGuildsDiscarded(DiscordLifecycle.StaleGuildsDiscarded event) {
        memberCountService.discardStale();
    }

    @EventListener
    void onGatewayStopped(DiscordLifecycle.GatewayStopped event) {
        memberCountService.invalidateAll();
    }
}
