package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
class JdaYouTubeDiscordGateway implements YouTubeDiscordGateway {

    private static final int HISTORY_PAGES = 3;
    private static final int HISTORY_PAGE_SIZE = 50;
    private static final int HISTORY_REQUEST_SECONDS = 5;
    private final DiscordLifecycle discord;

    JdaYouTubeDiscordGateway(DiscordLifecycle discord) {
        this.discord = discord;
    }

    @Override
    public CompletableFuture<SendResult> send(String guildId, String destination, String content,
                                              @Nullable String pingRoleId) {
        var guild = discord.guildById(guildId);
        if (guild == null) return CompletableFuture.completedFuture(new SendResult.Retry());
        var channel = guild.getChannelById(GuildMessageChannel.class, destination);
        if (channel == null || pingRoleId != null && !guildId.equals(pingRoleId) && guild.getRoleById(pingRoleId) == null) {
            return CompletableFuture.completedFuture(new SendResult.Rejected());
        }
        try {
            var action = channel.sendMessage(content).setAllowedMentions(EnumSet.noneOf(Message.MentionType.class));
            if (guildId.equals(pingRoleId)) action.setAllowedMentions(EnumSet.of(Message.MentionType.EVERYONE));
            else if (pingRoleId != null) action.mentionRoles(pingRoleId);
            // JDA can retry a gateway error internally and report only the final failure.
            return action.submit().handle((message, failure) -> failure == null
                    ? new SendResult.Sent(message.getId()) : new SendResult.Uncertain());
        } catch (InsufficientPermissionException | IllegalArgumentException _) {
            return CompletableFuture.completedFuture(new SendResult.Rejected());
        } catch (RejectedExecutionException _) {
            return CompletableFuture.completedFuture(new SendResult.Retry());
        } catch (RuntimeException _) {
            return CompletableFuture.completedFuture(new SendResult.Uncertain());
        }
    }

    @Override
    public @Nullable String findRecent(String guildId, String destination, String videoUrl, Instant since) {
        var guild = discord.guildById(guildId);
        if (guild == null) return null;
        var channel = guild.getChannelById(GuildMessageChannel.class, destination);
        if (channel == null) return null;
        var cutoff = since.minusSeconds(5);
        String botId = guild.getJDA().getSelfUser().getId();
        try {
            var history = channel.getHistory();
            for (int page = 0; page < HISTORY_PAGES; page++) {
                var messages = history.retrievePast(HISTORY_PAGE_SIZE).submit().get(HISTORY_REQUEST_SECONDS, TimeUnit.SECONDS);
                for (Message message : messages) {
                    if (message.getTimeCreated().toInstant().isBefore(cutoff)) return null;
                    String content = message.getContentRaw();
                    if (botId.equals(message.getAuthor().getId())
                            && (content.equals(videoUrl) || content.endsWith("\n" + videoUrl))) return message.getId();
                }
                if (messages.size() < HISTORY_PAGE_SIZE) return null;
            }
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | ExecutionException | TimeoutException _) {
            // An unreadable history cannot establish that the message was never sent.
        }
        return null;
    }

}
