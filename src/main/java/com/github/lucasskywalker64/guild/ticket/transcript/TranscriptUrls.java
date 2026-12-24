package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.util.regex.Pattern;

public final class TranscriptUrls {

    public static final String BASE_PATH = "/transcripts";
    public static final String SIGN_IN_PATH = BASE_PATH + "/sign-in";
    public static final String AUTH_START_PATH = BASE_PATH + "/auth/discord";
    public static final String LOGOUT_PATH = BASE_PATH + "/logout";
    public static final String ASSETS_PREFIX = BASE_PATH + "/assets/";

    private static final Pattern SNOWFLAKE = Pattern.compile("[1-9][0-9]{0,19}");
    private static final Pattern RETURN_PATH =
            Pattern.compile("^/transcripts/guilds/([1-9][0-9]{0,19})/tickets/([1-9][0-9]{0,8})$");

    private TranscriptUrls() {
    }

    public static String relativePath(String guildId, int ticketNumber) {
        validateSelector(guildId, ticketNumber);
        return BASE_PATH + "/guilds/" + guildId + "/tickets/" + ticketNumber;
    }

    public static String attachmentsPath(String guildId, int ticketNumber) {
        return relativePath(guildId, ticketNumber) + "/attachments";
    }

    public static @Nullable String canonicalUrl(@Nullable String publicUrl, String guildId, int ticketNumber) {
        validateSelector(guildId, ticketNumber);
        if (publicUrl == null || publicUrl.isBlank()) {
            return null;
        }
        String trimmed = publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
        return trimmed + relativePath(guildId, ticketNumber);
    }

    public static boolean isValidGuildId(@Nullable String guildId) {
        if (guildId == null || !SNOWFLAKE.matcher(guildId).matches()) {
            return false;
        }
        try {
            Long.parseUnsignedLong(guildId);
            return true;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    public static boolean isValidTicketNumber(int ticketNumber) {
        return ticketNumber >= 1;
    }

    public static boolean isValidReturnPath(@Nullable String path) {
        if (path == null) {
            return false;
        }
        var matcher = RETURN_PATH.matcher(path);
        if (!matcher.matches()) {
            return false;
        }
        if (!isValidGuildId(matcher.group(1))) {
            return false;
        }
        try {
            return Integer.parseInt(matcher.group(2)) >= 1;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private static void validateSelector(String guildId, int ticketNumber) {
        if (!isValidGuildId(guildId)) {
            throw new IllegalArgumentException("Invalid guildId: " + guildId);
        }
        if (!isValidTicketNumber(ticketNumber)) {
            throw new IllegalArgumentException("Invalid ticketNumber: " + ticketNumber);
        }
    }
}
