package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdaYouTubeDiscordGatewayTest {

    @Test
    void treatsTheFinalConnectionFailureAfterSubmissionAsUncertain() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var channel = mock(GuildMessageChannel.class);
        var action = mock(MessageCreateAction.class, RETURNS_SELF);
        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "222")).thenReturn(channel);
        when(channel.sendMessage("https://www.youtube.com/watch?v=abcdefghijk")).thenReturn(action);
        when(action.submit()).thenReturn(CompletableFuture.failedFuture(new ConnectException("Final request failed")));

        var result = new JdaYouTubeDiscordGateway(lifecycle)
                .send("111", "222", "https://www.youtube.com/watch?v=abcdefghijk", null).join();

        assertInstanceOf(YouTubeDiscordGateway.SendResult.Uncertain.class, result);
        verify(action).submit();
    }

    @Test
    void retriesWhenJdaRejectsSubmissionBeforeEnqueueing() {
        var lifecycle = mock(DiscordLifecycle.class);
        var guild = mock(Guild.class);
        var channel = mock(GuildMessageChannel.class);
        var action = mock(MessageCreateAction.class, RETURNS_SELF);
        when(lifecycle.guildById("111")).thenReturn(guild);
        when(guild.getChannelById(GuildMessageChannel.class, "222")).thenReturn(channel);
        when(channel.sendMessage("https://www.youtube.com/watch?v=abcdefghijk")).thenReturn(action);
        when(action.submit()).thenThrow(new RejectedExecutionException("The Requester has been stopped!"));

        var result = new JdaYouTubeDiscordGateway(lifecycle)
                .send("111", "222", "https://www.youtube.com/watch?v=abcdefghijk", null).join();

        assertInstanceOf(YouTubeDiscordGateway.SendResult.Retry.class, result);
        verify(action).submit();
    }
}
