package com.github.lucasskywalker64.guild.reaction;

import org.jspecify.annotations.Nullable;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ReactionRoleMessageTarget {

    private static final Pattern SNOWFLAKE_PATTERN = Pattern.compile("^\\d{1,20}$");
    private static final Pattern MESSAGE_LINK_PATTERN = Pattern.compile(
            "^https://(?:(?:ptb|canary)\\.)?(?:discord\\.com|discordapp\\.com)/channels/(\\d{1,20})/(\\d{1,20})/(\\d{1,20})/?$");

    private ReactionRoleMessageTarget() {}

    public sealed interface Resolution {
        record Valid(String channelId, String messageId) implements Resolution {}

        record Error(String code, String message) implements Resolution {}
    }

    public static Resolution resolve(String guildId, @Nullable String selectedChannelId, @Nullable String messageInput) {
        if (messageInput == null || messageInput.isBlank()) {
            return new Resolution.Error("invalid_message_id",
                    "Enter a valid Discord message ID or message link from this guild.");
        }
        String trimmedInput = messageInput.trim();
        String trimmedChannel = selectedChannelId == null ? "" : selectedChannelId.trim();

        Matcher linkMatcher = MESSAGE_LINK_PATTERN.matcher(trimmedInput);
        if (linkMatcher.matches()) {
            String linkGuildId = linkMatcher.group(1);
            String linkChannelId = linkMatcher.group(2);
            String linkMessageId = linkMatcher.group(3);
            if (!guildId.equals(linkGuildId)) {
                return new Resolution.Error("cross_guild_message_link",
                        "That Discord message link belongs to a different guild.");
            }
            if (!trimmedChannel.isEmpty() && !trimmedChannel.equals(linkChannelId)) {
                return new Resolution.Error("message_link_channel_mismatch",
                        "The pasted message link points to a different channel than the selected channel.");
            }
            return new Resolution.Valid(linkChannelId, linkMessageId);
        }

        if (!SNOWFLAKE_PATTERN.matcher(trimmedInput).matches()) {
            return new Resolution.Error("invalid_message_id",
                    "Enter a valid Discord message ID or message link from this guild.");
        }
        if (!isSnowflake(trimmedChannel)) {
            return new Resolution.Error("invalid_channel",
                    "Choose an existing text channel, announcement channel, or active public thread in this guild.");
        }
        return new Resolution.Valid(trimmedChannel, trimmedInput);
    }

    public static boolean isSnowflake(@Nullable String value) {
        return value != null && SNOWFLAKE_PATTERN.matcher(value.trim()).matches();
    }
}
