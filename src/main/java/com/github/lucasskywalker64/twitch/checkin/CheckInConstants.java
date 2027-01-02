package com.github.lucasskywalker64.twitch.checkin;

import java.time.Duration;

public final class CheckInConstants {

    public static final String EVENT_REDEMPTION_ADD = "channel.channel_points_custom_reward_redemption.add";
    public static final String EVENT_VERSION_1 = "1";

    public static final int MAX_REWARD_ID_LENGTH = 64;
    public static final int MAX_REWARD_TITLE_LENGTH = 255;
    public static final int MAX_CHAT_MESSAGE_LENGTH = 500;

    public static final Duration CHAT_OUTBOX_TTL = Duration.ofMinutes(5);
    public static final int CHAT_OUTBOX_MAX_ATTEMPTS = 6;
    public static final Duration CHAT_OUTBOX_LEASE = Duration.ofSeconds(30);
    public static final Duration CHAT_OUTBOX_TERMINAL_RETENTION = Duration.ofHours(24);

    public static final Duration VIP_PROMPT_ANNOUNCEMENT_WINDOW = Duration.ofSeconds(30);
    public static final Duration VIP_TASK_LEASE = Duration.ofSeconds(30);
    public static final Duration VIP_GRANT_RETRY_TTL = Duration.ofHours(6);
    public static final Duration VIP_TASK_TERMINAL_RETENTION = Duration.ofDays(7);
    public static final Duration VIP_PERMISSION_RETRY_BACKOFF = Duration.ofMinutes(5);

    public static final String SELECT_CUSTOM_ID_PREFIX = "twitchCheckInSelect:";
    public static final String MODAL_CUSTOM_ID_PREFIX = "twitchCheckInModal:";
    public static final String MODAL_REQUIRED_COUNT_INPUT_ID = "requiredCount";
    public static final String MODAL_DURATION_DAYS_INPUT_ID = "durationDays";
    public static final Duration INTERACTION_LIFETIME = Duration.ofMinutes(15);

    private CheckInConstants() {
    }

    public static String formatOrdinaryCountMessage(String userName, String rewardTitle, int count) {
        String suffix = count == 1 ? " time!" : " times!";
        String formatted = "@" + userName + " has redeemed \"" + rewardTitle + "\" " + count + suffix;
        if (formatted.length() <= MAX_CHAT_MESSAGE_LENGTH) {
            return formatted;
        }
        String prefix = "@" + userName + " has redeemed \"";
        String tail = "\" " + count + suffix;
        int maxTitleLength = MAX_CHAT_MESSAGE_LENGTH - prefix.length() - tail.length();
        if (maxTitleLength > 3) {
            return prefix + rewardTitle.substring(0, maxTitleLength - 3) + "..." + tail;
        }
        return formatted.substring(0, MAX_CHAT_MESSAGE_LENGTH);
    }

    public static String formatVipEarnedMessage(String userName, String rewardTitle, int count, int durationDays) {
        String daySuffix = durationDays == 1 ? " day!" : " days!";
        String prefix = "@" + userName + " has reached " + count + " ";
        String tail = " redeems and earned VIP for " + durationDays + daySuffix;
        String formatted = prefix + rewardTitle + tail;
        if (formatted.length() <= MAX_CHAT_MESSAGE_LENGTH) {
            return formatted;
        }
        int maxTitleLength = MAX_CHAT_MESSAGE_LENGTH - prefix.length() - tail.length();
        if (maxTitleLength > 3) {
            return prefix + rewardTitle.substring(0, maxTitleLength - 3) + "..." + tail;
        }
        return formatted.substring(0, MAX_CHAT_MESSAGE_LENGTH);
    }
}
