package com.github.lucasskywalker64.guild.twitch;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

public final class TwitchNotificationConstants {

    public static final int MAX_FOLLOWED_CHANNELS_PER_GUILD = 25;
    public static final int MAX_MESSAGE_LENGTH = 1000;
    public static final Pattern TWITCH_LOGIN_PATTERN = Pattern.compile("[a-zA-Z0-9_]{1,25}");
    public static final Pattern TWITCH_USER_ID_PATTERN = Pattern.compile("[1-9][0-9]{0,19}");

    public static final String EVENT_STREAM_ONLINE = "stream.online";
    public static final String EVENT_STREAM_OFFLINE = "stream.offline";
    public static final String EVENT_VERSION_1 = "1";

    public static final Duration STALE_LIVE_WINDOW = Duration.ofMinutes(30);
    public static final Duration THUMBNAIL_REFRESH_DELAY = Duration.ofMinutes(5);
    public static final List<Duration> VOD_RECHECK_OFFSETS = List.of(
            Duration.ofMinutes(2),
            Duration.ofMinutes(5),
            Duration.ofMinutes(10)
    );
    public static final int MAX_ENRICHMENT_ATTEMPTS = 3;

    public static final int STREAM_THUMBNAIL_WIDTH = 852;
    public static final int STREAM_THUMBNAIL_HEIGHT = 480;
    public static final int GAME_BOX_ART_WIDTH = 600;
    public static final int GAME_BOX_ART_HEIGHT = 800;

    private TwitchNotificationConstants() {
    }
}
