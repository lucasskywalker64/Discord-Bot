package com.github.lucasskywalker64.installation;

import org.jspecify.annotations.Nullable;

import java.net.InetAddress;
import java.net.URI;

public final class OAuthCallbackUrls {
    public static final String DISCORD_PATH = "/dashboard/oauth/discord/callback";
    public static final String TRANSCRIPT_DISCORD_PATH = "/transcripts/oauth/discord/callback";
    public static final String TWITCH_PATH = "/dashboard/oauth/twitch/callback";
    public static final String TWITCH_EVENTSUB_PATH = "/api/webhooks/twitch";
    public static final String YOUTUBE_WEBSUB_PATH = "/api/webhooks/youtube";

    private OAuthCallbackUrls() {
    }

    static @Nullable String origin(@Nullable String value) {
        if (value == null) {
            return null;
        }
        try {
            var uri = URI.create(value);
            String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
                return null;
            }
            return "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && loopback(host))
                    ? uri.getScheme() + "://" + uri.getRawAuthority() : null;
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private static boolean loopback(String host) {
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        try {
            return InetAddress.ofLiteral(literal).isLoopbackAddress();
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    static @Nullable String callback(@Nullable String origin, String path) {
        return origin == null ? null : origin + path;
    }
}
