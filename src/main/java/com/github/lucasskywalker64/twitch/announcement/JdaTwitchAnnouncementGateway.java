package com.github.lucasskywalker64.twitch.announcement;

import com.github.lucasskywalker64.discord.DiscordLifecycle;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;

@Component
public class JdaTwitchAnnouncementGateway implements TwitchAnnouncementDiscordGateway {

    private static final Logger log = LoggerFactory.getLogger(JdaTwitchAnnouncementGateway.class);
    private static final String TWITCH_BASE_URL = "https://twitch.tv/";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int HISTORY_PAGE_SIZE = 50;
    private static final int MAX_HISTORY_PAGES = 5;
    private static final int RECONCILE_SKEW_SECONDS = 5;
    static final int MAX_EMBED_TITLE_LENGTH = 256;
    private static final int MAX_EMBED_FIELD_LENGTH = 1024;

    private final DiscordLifecycle discord;

    public JdaTwitchAnnouncementGateway(DiscordLifecycle discord) {
        this.discord = discord;
    }

    @Override
    public SendResult sendLiveAnnouncement(String guildId, String channelId, LivePayload payload) {
        Guild guild = discord.guildById(guildId);
        if (guild == null) {
            return new SendResult.BotAbsent();
        }
        GuildMessageChannel channel = guild.getChannelById(GuildMessageChannel.class, channelId);
        if (channel == null) {
            return new SendResult.PermanentFailure("unknown_channel", "Target Discord channel no longer exists.");
        }
        try {
            String watchUrl = watchStreamUrl(payload.broadcasterLogin());
            String content = buildLiveContent(guildId, payload.roleId(), payload.messageText());
            MessageEmbed embed = buildLiveEmbed(guild.getJDA().getSelfUser().getName(), payload);

            var action = content.isEmpty()
                    ? channel.sendMessageEmbeds(embed)
                    : channel.sendMessage(content).addEmbeds(embed);
            action.setComponents(ActionRow.of(Button.link(watchUrl, "Watch Stream")));
            if (payload.roleId() == null) {
                action.setAllowedMentions(EnumSet.noneOf(Message.MentionType.class));
            } else if (guildId.equals(payload.roleId())) {
                action.setAllowedMentions(EnumSet.of(Message.MentionType.EVERYONE));
            } else {
                action.setAllowedMentions(EnumSet.noneOf(Message.MentionType.class))
                        .mentionRoles(payload.roleId());
            }

            Message sent = action.complete();
            return new SendResult.Sent(sent.getId());
        } catch (InsufficientPermissionException failure) {
            return new SendResult.PermanentFailure("missing_permissions",
                    "Missing Discord permission: " + failure.getPermission().getName());
        } catch (ErrorResponseException failure) {
            return classifySendError(failure);
        } catch (RuntimeException failure) {
            if (isPreConnectFailure(failure)) {
                return new SendResult.TransientFailure("Unable to reach Discord before sending.");
            }
            if (isAmbiguousIoFailure(failure)) {
                log.warn("Ambiguous Discord live announcement send failure guildId={} channelId={}",
                        guildId, channelId, failure);
                return new SendResult.AmbiguousFailure("Discord send timed out or failed ambiguously.");
            }
            log.warn("Unexpected Discord live announcement send failure guildId={} channelId={}",
                    guildId, channelId, failure);
            return new SendResult.TransientFailure("Discord live announcement send failed.");
        }
    }

    @Override
    public ReconcileResult findRecentLiveAnnouncement(String guildId, String channelId, Instant since,
                                                      String watchStreamUrl, String expectedTitle) {
        Guild guild = discord.guildById(guildId);
        if (guild == null) {
            return new ReconcileResult.BotAbsent();
        }
        GuildMessageChannel channel = guild.getChannelById(GuildMessageChannel.class, channelId);
        if (channel == null) {
            return new ReconcileResult.NotFound();
        }
        try {
            String selfId = guild.getJDA().getSelfUser().getId();
            Instant cutoff = since.minusSeconds(RECONCILE_SKEW_SECONDS);
            var history = channel.getHistory();
            for (int page = 0; page < MAX_HISTORY_PAGES; page++) {
                List<Message> batch = history.retrievePast(HISTORY_PAGE_SIZE).complete();
                if (batch.isEmpty()) {
                    return new ReconcileResult.NotFound();
                }
                boolean reachedBeforeCutoff = false;
                for (Message message : batch) {
                    if (message.getTimeCreated().toInstant().isBefore(cutoff)) {
                        reachedBeforeCutoff = true;
                        continue;
                    }
                    if (!selfId.equals(message.getAuthor().getId())) {
                        continue;
                    }
                    if (matchesFingerprint(message, watchStreamUrl, expectedTitle)) {
                        return new ReconcileResult.Found(message.getId());
                    }
                }
                if (reachedBeforeCutoff || batch.size() < HISTORY_PAGE_SIZE) {
                    return new ReconcileResult.NotFound();
                }
            }
            return new ReconcileResult.Inconclusive(
                    "Ambiguous send could not be verified within the channel history scan limit.");
        } catch (InsufficientPermissionException _) {
            return new ReconcileResult.HistoryUnreadable();
        } catch (ErrorResponseException failure) {
            ErrorResponse resp = failure.getErrorResponse();
            if (resp == ErrorResponse.MISSING_PERMISSIONS || resp == ErrorResponse.MISSING_ACCESS) {
                return new ReconcileResult.HistoryUnreadable();
            }
            if (resp == ErrorResponse.UNKNOWN_CHANNEL || resp == ErrorResponse.UNKNOWN_GUILD) {
                return new ReconcileResult.NotFound();
            }
            return new ReconcileResult.TransientFailure("Discord history lookup failed.");
        } catch (RuntimeException failure) {
            log.warn("Discord history lookup failed guildId={} channelId={}", guildId, channelId, failure);
            return new ReconcileResult.TransientFailure("Discord history lookup failed.");
        }
    }

    @Override
    public EditResult refreshLiveThumbnail(String guildId, String channelId, String messageId, LivePayload payload) {
        Guild guild = discord.guildById(guildId);
        if (guild == null) {
            return new EditResult.BotAbsent();
        }
        GuildMessageChannel channel = guild.getChannelById(GuildMessageChannel.class, channelId);
        if (channel == null) {
            return new EditResult.MessageNotFound();
        }
        try {
            MessageEmbed embed = buildLiveEmbed(guild.getJDA().getSelfUser().getName(), payload);
            channel.editMessageEmbedsById(messageId, embed).complete();
            return new EditResult.Edited();
        } catch (InsufficientPermissionException failure) {
            return new EditResult.PermanentFailure("Missing Discord permission: " + failure.getPermission().getName());
        } catch (ErrorResponseException failure) {
            return classifyEditError(failure);
        } catch (RuntimeException failure) {
            log.warn("Discord thumbnail refresh failed guildId={} channelId={} messageId={}",
                    guildId, channelId, messageId, failure);
            return new EditResult.TransientFailure("Discord thumbnail refresh failed.");
        }
    }

    @Override
    public EditResult updateOfflineVod(String guildId, String channelId, String messageId, OfflineVodPayload payload) {
        Guild guild = discord.guildById(guildId);
        if (guild == null) {
            return new EditResult.BotAbsent();
        }
        GuildMessageChannel channel = guild.getChannelById(GuildMessageChannel.class, channelId);
        if (channel == null) {
            return new EditResult.MessageNotFound();
        }
        try {
            MessageEmbed embed = buildOfflineEmbed(payload);
            channel.editMessageById(messageId, payload.broadcasterName() + " was live")
                    .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class))
                    .setEmbeds(embed)
                    .setComponents(ActionRow.of(Button.link(payload.vodUrl(), "Watch VOD")))
                    .complete();
            return new EditResult.Edited();
        } catch (InsufficientPermissionException failure) {
            return new EditResult.PermanentFailure("Missing Discord permission: " + failure.getPermission().getName());
        } catch (ErrorResponseException failure) {
            return classifyEditError(failure);
        } catch (RuntimeException failure) {
            log.warn("Discord offline VOD edit failed guildId={} channelId={} messageId={}",
                    guildId, channelId, messageId, failure);
            return new EditResult.TransientFailure("Discord offline VOD edit failed.");
        }
    }

    public static String watchStreamUrl(String broadcasterLogin) {
        return TWITCH_BASE_URL + broadcasterLogin;
    }

    static String formatMessageText(String raw) {
        return raw.replace("\\r\\n", "\n").replace("\\n", "\n");
    }

    static String buildLiveContent(String guildId, @Nullable String roleId, String messageText) {
        String formatted = formatMessageText(messageText);
        if (roleId == null || roleId.isBlank()) {
            return formatted;
        }
        String mention = guildId.equals(roleId) ? "@everyone" : "<@&" + roleId + ">";
        return formatted.isEmpty() ? mention : mention + " " + formatted;
    }

    static boolean matchesFingerprint(Message message, String watchStreamUrl, String expectedTitle) {
        boolean hasWatchButton = message.getComponents().stream()
                .filter(tree -> tree.getType() == net.dv8tion.jda.api.components.Component.Type.ACTION_ROW)
                .flatMap(tree -> tree.asActionRow().getButtons().stream())
                .anyMatch(btn -> btn.getUrl() != null && btn.getUrl().equalsIgnoreCase(watchStreamUrl));
        if (!hasWatchButton) {
            return false;
        }
        String normalizedExpectedTitle = truncate(expectedTitle, MAX_EMBED_TITLE_LENGTH);
        return message.getEmbeds().stream().anyMatch(embed ->
                embed.getTitle() != null && embed.getTitle().equals(normalizedExpectedTitle));
    }

    private static MessageEmbed buildLiveEmbed(String footerName, LivePayload payload) {
        String watchUrl = watchStreamUrl(payload.broadcasterLogin());
        EmbedBuilder builder = new EmbedBuilder()
                .setAuthor(payload.broadcasterName(), watchUrl, payload.profileImageUrl())
                .setTitle(truncate(payload.streamTitle(), MAX_EMBED_TITLE_LENGTH))
                .setFooter(footerName)
                .setTimestamp(payload.timestamp());
        if (payload.gameName() != null && !payload.gameName().isBlank()) {
            builder.addField("Game", truncate(payload.gameName(), MAX_EMBED_FIELD_LENGTH), false);
        }
        if (payload.streamThumbnailUrl() != null && !payload.streamThumbnailUrl().isBlank()) {
            builder.setImage(withCacheBuster(payload.streamThumbnailUrl()));
        }
        if (payload.boxArtUrl() != null && !payload.boxArtUrl().isBlank()) {
            builder.setThumbnail(payload.boxArtUrl());
        }
        return builder.build();
    }

    private static MessageEmbed buildOfflineEmbed(OfflineVodPayload payload) {
        String watchUrl = watchStreamUrl(payload.broadcasterLogin());
        EmbedBuilder builder = new EmbedBuilder()
                .setAuthor(payload.broadcasterName(), watchUrl, payload.profileImageUrl())
                .setTitle(truncate(payload.vodTitle(), MAX_EMBED_TITLE_LENGTH))
                .setFooter("Last online")
                .setTimestamp(payload.offlineAt());
        if (payload.gameName() != null && !payload.gameName().isBlank()) {
            builder.addField("Game", truncate(payload.gameName(), MAX_EMBED_FIELD_LENGTH), true);
        }
        if (payload.duration() != null && !payload.duration().isBlank()) {
            builder.addField("Duration", truncate(payload.duration(), MAX_EMBED_FIELD_LENGTH), true);
        }
        if (payload.vodThumbnailUrl() != null && !payload.vodThumbnailUrl().isBlank()) {
            builder.setImage(withCacheBuster(payload.vodThumbnailUrl()));
        }
        if (payload.boxArtUrl() != null && !payload.boxArtUrl().isBlank()) {
            builder.setThumbnail(payload.boxArtUrl());
        }
        return builder.build();
    }

    private static String withCacheBuster(String url) {
        byte[] nonce = new byte[4];
        RANDOM.nextBytes(nonce);
        String separator = url.contains("?") ? "&" : "?";
        return url + separator + "t=" + HexFormat.of().formatHex(nonce);
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength - 3) + "...";
    }

    private static SendResult classifySendError(ErrorResponseException failure) {
        ErrorResponse resp = failure.getErrorResponse();
        if (resp == ErrorResponse.UNKNOWN_CHANNEL || resp == ErrorResponse.UNKNOWN_GUILD) {
            return new SendResult.PermanentFailure("unknown_channel", "Target Discord channel no longer exists.");
        }
        if (resp == ErrorResponse.MISSING_PERMISSIONS || resp == ErrorResponse.MISSING_ACCESS) {
            return new SendResult.PermanentFailure("missing_permissions",
                    "Missing Discord permissions in target channel.");
        }
        int status = failure.getResponse().code;
        if (status >= 400 && status < 500 && status != 429) {
            return new SendResult.PermanentFailure("discord_rejected",
                    "Discord rejected the announcement (HTTP " + status + ").");
        }
        return new SendResult.TransientFailure("Discord returned HTTP " + status + ".");
    }

    private static EditResult classifyEditError(ErrorResponseException failure) {
        ErrorResponse resp = failure.getErrorResponse();
        if (resp == ErrorResponse.UNKNOWN_MESSAGE || resp == ErrorResponse.UNKNOWN_CHANNEL
                || resp == ErrorResponse.UNKNOWN_GUILD) {
            return new EditResult.MessageNotFound();
        }
        if (resp == ErrorResponse.MISSING_PERMISSIONS || resp == ErrorResponse.MISSING_ACCESS) {
            return new EditResult.PermanentFailure("Missing Discord permissions to edit announcement.");
        }
        int status = failure.getResponse().code;
        if (status >= 400 && status < 500 && status != 429) {
            return new EditResult.PermanentFailure("Discord rejected message edit (HTTP " + status + ").");
        }
        return new EditResult.TransientFailure("Discord edit returned HTTP " + status + ".");
    }

    private static boolean isPreConnectFailure(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof ConnectException || cursor instanceof UnknownHostException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isAmbiguousIoFailure(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof IOException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }
}
