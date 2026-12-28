package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.guild.general.MemberCountVoiceChannelGateway.RenameResult;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdaMemberCountGatewayTest {

    @Test
    void renamesVoiceChannelToFormattedMemberCount() {
        var guild = mock(Guild.class);
        var channel = mock(VoiceChannel.class);
        var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
        when(guild.getVoiceChannelById("2001")).thenReturn(channel);
        when(guild.getMemberCount()).thenReturn(42);
        when(channel.getName()).thenReturn("General Voice");
        when(channel.getManager()).thenReturn(manager);
        when(manager.submit()).thenReturn(CompletableFuture.completedFuture(null));

        var result = new JdaMemberCountGateway(guild).rename("2001", Duration.ofSeconds(5));

        assertEquals(new RenameResult.Renamed(42), result);
        verify(manager).setName("Member count: 42");
        verify(manager).submit();
    }

    @Test
    void skipsDiscordCallWhenChannelAlreadyHasMatchingName() {
        var guild = mock(Guild.class);
        var channel = mock(VoiceChannel.class);
        when(guild.getVoiceChannelById("2001")).thenReturn(channel);
        when(guild.getMemberCount()).thenReturn(42);
        when(channel.getName()).thenReturn("Member count: 42");

        var result = new JdaMemberCountGateway(guild).rename("2001", Duration.ofSeconds(5));

        assertEquals(new RenameResult.Unchanged(42), result);
        verify(channel, never()).getManager();
    }

    @Test
    void reportsMissingChannelWhenVoiceChannelIsAbsent() {
        var guild = mock(Guild.class);
        when(guild.getVoiceChannelById("2001")).thenReturn(null);

        var result = new JdaMemberCountGateway(guild).rename("2001", Duration.ofSeconds(5));

        assertInstanceOf(RenameResult.MissingChannel.class, result);
    }

    @Test
    void classifiesPermissionRateLimitUnknownChannelAndTimeoutFailures() {
        var guild = mock(Guild.class);
        when(guild.getId()).thenReturn("1001");
        when(guild.getMemberCount()).thenReturn(15);

        // InsufficientPermissionException thrown synchronously by JDA
        var noPermChannel = mock(VoiceChannel.class);
        when(noPermChannel.getGuild()).thenReturn(guild);
        when(noPermChannel.getName()).thenReturn("Old");
        var permFailure = new InsufficientPermissionException(noPermChannel, Permission.MANAGE_CHANNEL);
        when(noPermChannel.getManager()).thenThrow(permFailure);
        when(guild.getVoiceChannelById("perm")).thenReturn(noPermChannel);
        assertInstanceOf(RenameResult.MissingPermission.class,
                new JdaMemberCountGateway(guild).rename("perm", Duration.ofSeconds(5)));

        // ErrorResponse.MISSING_PERMISSIONS asynchronously
        var apiNoPerm = mockVoiceChannel(CompletableFuture.failedFuture(
                ErrorResponseException.create(ErrorResponse.MISSING_PERMISSIONS, new Response(null, 403, "Forbidden", 0, Set.of()))));
        when(guild.getVoiceChannelById("api-perm")).thenReturn(apiNoPerm);
        assertInstanceOf(RenameResult.MissingPermission.class,
                new JdaMemberCountGateway(guild).rename("api-perm", Duration.ofSeconds(5)));

        // ErrorResponse.UNKNOWN_CHANNEL asynchronously
        var deletedMidFlight = mockVoiceChannel(CompletableFuture.failedFuture(
                ErrorResponseException.create(ErrorResponse.UNKNOWN_CHANNEL, new Response(null, 404, "Not Found", 0, Set.of()))));
        when(guild.getVoiceChannelById("deleted")).thenReturn(deletedMidFlight);
        assertInstanceOf(RenameResult.MissingChannel.class,
                new JdaMemberCountGateway(guild).rename("deleted", Duration.ofSeconds(5)));

        // RateLimitedException asynchronously
        var rateLimited = mockVoiceChannel(CompletableFuture.failedFuture(new RateLimitedException("/channels/1", 60_000)));
        when(guild.getVoiceChannelById("rate")).thenReturn(rateLimited);
        assertInstanceOf(RenameResult.RateLimited.class,
                new JdaMemberCountGateway(guild).rename("rate", Duration.ofSeconds(5)));

        // Timeout cancels the queued JDA future so it cannot execute stale later
        var stalledFuture = new CompletableFuture<Void>();
        var stalled = mockVoiceChannel(stalledFuture);
        when(guild.getVoiceChannelById("timeout")).thenReturn(stalled);
        assertInstanceOf(RenameResult.Failed.class,
                new JdaMemberCountGateway(guild).rename("timeout", Duration.ofMillis(20)));
        assertTrue(stalledFuture.isCancelled(), "Timed-out rename future should be cancelled");
    }

    private static VoiceChannel mockVoiceChannel(CompletableFuture<Void> future) {
        var channel = mock(VoiceChannel.class);
        var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
        when(channel.getName()).thenReturn("Old");
        when(channel.getManager()).thenReturn(manager);
        when(manager.setName(anyString())).thenReturn(manager);
        when(manager.submit()).thenReturn(future);
        return channel;
    }
}
