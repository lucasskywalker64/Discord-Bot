package com.github.lucasskywalker64.commands.general;

import com.github.lucasskywalker64.guild.general.MemberCountStatus;
import com.github.lucasskywalker64.guild.general.MemberCountVoiceChannelGateway;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class JdaMemberCountGateway implements MemberCountVoiceChannelGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaMemberCountGateway.class);
    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    private final Guild guild;

    public JdaMemberCountGateway(Guild guild) {
        this.guild = Objects.requireNonNull(guild, "guild");
    }

    @Override
    public RenameResult rename(String channelId, Duration timeout) {
        Objects.requireNonNull(channelId, "channelId");
        Objects.requireNonNull(timeout, "timeout");
        VoiceChannel channel = guild.getVoiceChannelById(channelId);
        if (channel == null) {
            return new RenameResult.MissingChannel();
        }
        int memberCount = guild.getMemberCount();
        String targetName = MemberCountStatus.formatChannelName(memberCount);
        if (targetName.equals(channel.getName())) {
            return new RenameResult.Unchanged(memberCount);
        }
        CompletableFuture<?> pending = null;
        try {
            pending = channel.getManager().setName(targetName).submit();
            pending.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return new RenameResult.Renamed(memberCount);
        } catch (InterruptedException interrupted) {
            if (pending != null) {
                pending.cancel(true);
            }
            Thread.currentThread().interrupt();
            log.warn("Interrupted while renaming member-count voice channel guild={} channel={}",
                    guild.getId(), channelId, interrupted);
            return new RenameResult.Failed();
        } catch (TimeoutException timeoutException) {
            if (pending != null) {
                pending.cancel(true);
            }
            log.warn("Timed out renaming member-count voice channel guild={} channel={}",
                    guild.getId(), channelId, timeoutException);
            return new RenameResult.Failed();
        } catch (ExecutionException | CompletionException failure) {
            return classifyFailure(channelId, failure.getCause() == null ? failure : failure.getCause());
        } catch (RuntimeException failure) {
            return classifyFailure(channelId, failure);
        }
    }

    private RenameResult classifyFailure(String channelId, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InsufficientPermissionException) {
                return new RenameResult.MissingPermission();
            }
            if (cause instanceof RateLimitedException) {
                return new RenameResult.RateLimited();
            }
            if (cause instanceof ErrorResponseException response) {
                ErrorResponse error = response.getErrorResponse();
                if (error == ErrorResponse.UNKNOWN_CHANNEL) {
                    return new RenameResult.MissingChannel();
                }
                if (error == ErrorResponse.MISSING_PERMISSIONS || error == ErrorResponse.MISSING_ACCESS) {
                    return new RenameResult.MissingPermission();
                }
                if (response.getResponse() != null && response.getResponse().code == HTTP_TOO_MANY_REQUESTS) {
                    return new RenameResult.RateLimited();
                }
            }
        }
        log.warn("Discord rejected member-count rename guild={} channel={}", guild.getId(), channelId, failure);
        return new RenameResult.Failed();
    }
}
