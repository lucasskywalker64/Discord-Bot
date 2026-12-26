package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class TicketAttachmentKeys {

    private static final int MAX_SANITIZED_FILENAME_LENGTH = 120;
    private static final int MAX_EXTENSION_LENGTH = 16;
    private static final int MAX_EXTENSION_WITH_DOT_LENGTH = MAX_EXTENSION_LENGTH + 1;
    private static final String DEFAULT_FILENAME = "file";
    private static final String DEFAULT_DOWNLOAD_FILENAME = "attachment";
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private TicketAttachmentKeys() {
    }

    public static String buildObjectKey(String guildId, int ticketNumber, String attachmentId,
                                        @Nullable String originalFileName) {
        if (!TranscriptUrls.isValidDiscordId(guildId)) {
            throw new IllegalArgumentException("Invalid guildId: " + guildId);
        }
        if (!TranscriptUrls.isValidTicketNumber(ticketNumber)) {
            throw new IllegalArgumentException("Invalid ticketNumber: " + ticketNumber);
        }
        if (!TranscriptUrls.isValidDiscordId(attachmentId)) {
            throw new IllegalArgumentException("Invalid attachmentId: " + attachmentId);
        }
        String sanitized = sanitizeFileNameForKey(originalFileName);
        return "guild-" + guildId + "/ticket-" + ticketNumber + "/" + attachmentId + "-" + sanitized;
    }

    public static String sanitizeFileNameForKey(@Nullable String originalFileName) {
        if (originalFileName == null || originalFileName.isBlank()) {
            return DEFAULT_FILENAME;
        }
        String base = stripPath(originalFileName).strip();
        String replaced = base.replaceAll("[^a-zA-Z0-9_.-]", "_");
        while (replaced.startsWith(".")) {
            replaced = replaced.substring(1);
        }
        if (hasBlankStem(replaced)) {
            return defaultWithExtension(DEFAULT_FILENAME, replaced, true);
        }
        if (replaced.length() <= MAX_SANITIZED_FILENAME_LENGTH) {
            return replaced;
        }
        int lastDot = replaced.lastIndexOf('.');
        if (lastDot > 0 && replaced.length() - lastDot <= MAX_EXTENSION_WITH_DOT_LENGTH) {
            String ext = replaced.substring(lastDot);
            int prefixLen = Math.max(1, MAX_SANITIZED_FILENAME_LENGTH - ext.length());
            return replaced.substring(0, prefixLen) + ext;
        }
        return replaced.substring(0, MAX_SANITIZED_FILENAME_LENGTH);
    }

    public static String attachmentContentDisposition(@Nullable String originalFileName) {
        String cleanUtf8 = sanitizeDisplayFileName(originalFileName);
        String asciiFallback = buildAsciiFallback(cleanUtf8);
        String encodedUtf8 = encodeRfc5987(cleanUtf8);
        return "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encodedUtf8;
    }

    public static String sanitizeDisplayFileName(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_DOWNLOAD_FILENAME;
        }
        String stripped = stripPath(raw);
        var sb = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char ch = stripped.charAt(i);
            if (ch >= 0x20 && ch != 0x7F && ch != '/' && ch != '\\') {
                sb.append(ch);
            }
        }
        String cleaned = sb.toString().strip();
        return cleaned.isEmpty() ? DEFAULT_DOWNLOAD_FILENAME : cleaned;
    }

    private static String stripPath(String raw) {
        int slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
        return slash >= 0 ? raw.substring(slash + 1) : raw;
    }

    private static String buildAsciiFallback(String cleanUtf8) {
        var sb = new StringBuilder(cleanUtf8.length());
        for (int i = 0; i < cleanUtf8.length(); i++) {
            char ch = cleanUtf8.charAt(i);
            if (ch >= 0x20 && ch <= 0x7E && ch != '"' && ch != '\\' && ch != ';' && ch != '/' && ch != '%') {
                sb.append(ch);
            } else {
                sb.append('_');
            }
        }
        String fallback = sb.toString().strip();
        if (hasBlankStem(fallback)) {
            return defaultWithExtension(DEFAULT_DOWNLOAD_FILENAME, cleanUtf8, false);
        }
        return fallback;
    }

    private static boolean hasBlankStem(String name) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return stem.isEmpty() || stem.chars().allMatch(c -> c == '_' || c == '.' || c == '-' || c == ' ');
    }

    private static String defaultWithExtension(String defaultStem, String source, boolean lowercaseExt) {
        int dot = source.lastIndexOf('.');
        if (dot > 0 && dot < source.length() - 1) {
            String ext = source.substring(dot + 1).replaceAll("[^a-zA-Z0-9]", "");
            if (!ext.isEmpty() && ext.length() <= MAX_EXTENSION_LENGTH) {
                return defaultStem + "." + (lowercaseExt ? ext.toLowerCase(Locale.ROOT) : ext);
            }
        }
        return defaultStem;
    }

    private static String encodeRfc5987(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        var sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if (isRfc5987AttrChar(c)) {
                sb.append((char) c);
            } else {
                sb.append('%').append(HEX[(c >>> 4) & 0x0F]).append(HEX[c & 0x0F]);
            }
        }
        return sb.toString();
    }

    private static boolean isRfc5987AttrChar(int c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '!' || c == '#' || c == '$' || c == '&'
                || c == '+' || c == '-' || c == '.' || c == '^'
                || c == '_' || c == '`' || c == '|' || c == '~';
    }
}
