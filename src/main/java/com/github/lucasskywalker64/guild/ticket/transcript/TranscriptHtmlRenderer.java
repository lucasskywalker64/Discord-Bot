package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Attachment;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ContentFormat;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Embed;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedField;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Message;
import org.jspecify.annotations.Nullable;
import org.jsoup.nodes.Entities;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@Component
public class TranscriptHtmlRenderer {

    private static final DateTimeFormatter UTC_DISPLAY =
            DateTimeFormatter.ofPattern("MMMM d, yyyy, HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final long BYTES_PER_KB = 1024L;
    private static final long BYTES_PER_MB = 1_048_576L;

    public String renderTranscript(TranscriptSnapshot snapshot, String readerUsername,
                                   String csrfToken, String returnPath) {
        var html = new StringBuilder(4096);
        String title = "Transcript for #" + snapshot.channelName();
        appendDocumentStart(html, title, true);
        html.append("<body data-guild-id=\"").append(esc(snapshot.guildId()))
                .append("\" data-ticket-number=\"").append(snapshot.ticketNumber())
                .append("\" data-format-version=\"").append(snapshot.formatVersion()).append("\">\n");

        html.append("<div class=\"transcript-shell\">\n");
        html.append("<header class=\"transcript-header\">\n");
        html.append("  <div class=\"header-main\">\n");
        html.append("    <p class=\"eyebrow\">Ticket #").append(snapshot.ticketNumber()).append("</p>\n");
        html.append("    <h1>#").append(esc(snapshot.channelName())).append("</h1>\n");
        html.append("    <p class=\"header-meta\">").append(formatMessageCount(snapshot.messages().size()));
        if (snapshot.closedAt() != null) {
            html.append(" &middot; Closed ").append(renderTime(snapshot.closedAt()));
        } else {
            html.append(" &middot; Captured ").append(renderTime(snapshot.capturedAt()));
        }
        html.append("</p>\n");
        if (snapshot.closeReason() != null && !snapshot.closeReason().isBlank()) {
            html.append("    <p class=\"close-reason\"><strong>Close reason:</strong> ")
                    .append(esc(snapshot.closeReason())).append("</p>\n");
        }
        html.append("  </div>\n");
        appendReaderBar(html, readerUsername, csrfToken, returnPath);
        html.append("</header>\n");

        html.append("<main class=\"message-list\" aria-label=\"Transcript messages\">\n");
        if (snapshot.messages().isEmpty()) {
            html.append("<section class=\"empty-state\">\n");
            html.append("  <h2>No messages in this transcript</h2>\n");
            html.append("  <p>This ticket channel had no recorded messages when it was closed.</p>\n");
            html.append("</section>\n");
        } else {
            for (Message message : snapshot.messages()) {
                appendMessage(html, message);
            }
        }
        html.append("</main>\n");
        html.append("</div>\n");
        html.append("<script src=\"").append(TranscriptUrls.ASSETS_PREFIX).append("transcript.js\" defer></script>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    public String renderSignInPage(@Nullable String returnTo, String csrfToken,
                                   @Nullable String notice, boolean promptAccountSelection) {
        var html = new StringBuilder(1536);
        appendDocumentStart(html, "Sign in to view ticket transcript", false);
        html.append("<body class=\"status-page\">\n");
        html.append("<main class=\"status-card\">\n");
        html.append("  <p class=\"eyebrow\">Ticket Transcripts</p>\n");
        html.append("  <h1>Sign in with Discord</h1>\n");
        html.append("  <p class=\"status-copy\">Verify your Discord identity to check whether your account is authorized to view this retained ticket transcript. No dashboard account is created.</p>\n");
        if (notice != null && !notice.isBlank()) {
            html.append("  <p class=\"notice\" role=\"status\">").append(esc(notice)).append("</p>\n");
        }
        if (returnTo != null && TranscriptUrls.isValidReturnPath(returnTo)) {
            html.append("  <form method=\"post\" action=\"").append(TranscriptUrls.AUTH_START_PATH).append("\">\n");
            html.append("    <input type=\"hidden\" name=\"_csrf\" value=\"").append(esc(csrfToken)).append("\">\n");
            html.append("    <input type=\"hidden\" name=\"returnTo\" value=\"").append(esc(returnTo)).append("\">\n");
            if (promptAccountSelection) {
                html.append("    <input type=\"hidden\" name=\"reselect\" value=\"true\">\n");
            }
            html.append("    <button type=\"submit\" class=\"primary-button\">Continue with Discord</button>\n");
            html.append("  </form>\n");
        } else {
            html.append("  <p class=\"muted\">Open a ticket transcript link from Discord to continue.</p>\n");
        }
        html.append("</main>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    public String renderUnavailablePage(String readerUsername, String csrfToken, @Nullable String returnTo) {
        var html = new StringBuilder(1536);
        appendDocumentStart(html, "Transcript unavailable", false);
        html.append("<body class=\"status-page\">\n");
        html.append("<main class=\"status-card\">\n");
        html.append("  <p class=\"eyebrow\">Ticket Transcripts</p>\n");
        html.append("  <h1>Transcript unavailable</h1>\n");
        html.append("  <p class=\"status-copy\">This transcript does not exist, or your current Discord account (<strong>")
                .append(esc(readerUsername))
                .append("</strong>) does not have access to it.</p>\n");
        html.append("  <form method=\"post\" action=\"").append(TranscriptUrls.LOGOUT_PATH).append("\">\n");
        html.append("    <input type=\"hidden\" name=\"_csrf\" value=\"").append(esc(csrfToken)).append("\">\n");
        if (returnTo != null && TranscriptUrls.isValidReturnPath(returnTo)) {
            html.append("    <input type=\"hidden\" name=\"returnTo\" value=\"").append(esc(returnTo)).append("\">\n");
        }
        html.append("    <button type=\"submit\" class=\"secondary-button\">Sign out and switch Discord account</button>\n");
        html.append("  </form>\n");
        html.append("</main>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    public String renderOAuthUnavailablePage() {
        var html = new StringBuilder(1024);
        appendDocumentStart(html, "Transcript sign-in unavailable", false);
        html.append("<body class=\"status-page\">\n");
        html.append("<main class=\"status-card\">\n");
        html.append("  <p class=\"eyebrow\">Ticket Transcripts</p>\n");
        html.append("  <h1>Transcript sign-in unavailable</h1>\n");
        html.append("  <p class=\"status-copy\">Discord sign-in is not currently configured for this bot installation. Ask the installation administrator to enable public Discord sign-in.</p>\n");
        html.append("</main>\n");
        html.append("</body>\n</html>\n");
        return html.toString();
    }

    private static void appendDocumentStart(StringBuilder html, String title, boolean includeTranscriptMeta) {
        html.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n");
        html.append("  <meta charset=\"UTF-8\">\n");
        html.append("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        if (includeTranscriptMeta) {
            html.append("  <meta name=\"referrer\" content=\"no-referrer\">\n");
        }
        html.append("  <title>").append(esc(title)).append("</title>\n");
        html.append("  <link rel=\"stylesheet\" href=\"").append(TranscriptUrls.ASSETS_PREFIX).append("transcript.css\">\n");
        html.append("</head>\n");
    }

    private static void appendReaderBar(StringBuilder html, String readerUsername,
                                        String csrfToken, String returnPath) {
        html.append("  <div class=\"reader-bar\">\n");
        html.append("    <span class=\"reader-identity\">Signed in as <strong>")
                .append(esc(readerUsername)).append("</strong></span>\n");
        html.append("    <form method=\"post\" action=\"").append(TranscriptUrls.LOGOUT_PATH).append("\">\n");
        html.append("      <input type=\"hidden\" name=\"_csrf\" value=\"").append(esc(csrfToken)).append("\">\n");
        html.append("      <input type=\"hidden\" name=\"returnTo\" value=\"").append(esc(returnPath)).append("\">\n");
        html.append("      <button type=\"submit\" class=\"secondary-button\">Sign out</button>\n");
        html.append("    </form>\n");
        html.append("  </div>\n");
    }

    private static void appendMessage(StringBuilder html, Message message) {
        html.append("<article class=\"message-group\"");
        if (message.id() != null && !message.id().isBlank()) {
            html.append(" id=\"msg-").append(esc(message.id())).append("\"");
        }
        html.append(">\n");

        html.append("  <div class=\"author-avatar\">\n");
        String safeAvatar = TranscriptHtmlSanitizer.safeHttpUrl(message.avatarUrl());
        if (safeAvatar != null) {
            html.append("    <img src=\"").append(esc(safeAvatar)).append("\" alt=\"")
                    .append(esc(message.authorName())).append(" avatar\" loading=\"lazy\">\n");
        } else {
            html.append("    <span class=\"avatar-fallback\" aria-hidden=\"true\">")
                    .append(esc(initials(message.authorName()))).append("</span>\n");
        }
        html.append("  </div>\n");

        html.append("  <div class=\"message-content\">\n");
        if (message.replyTo() != null) {
            html.append("    <div class=\"reply-reference\">\n");
            html.append("      <span class=\"reply-author\">Replying to ")
                    .append(esc(message.replyTo().authorName() == null ? "Unknown" : message.replyTo().authorName()))
                    .append("</span>");
            if (message.replyTo().contentPreview() != null && !message.replyTo().contentPreview().isBlank()) {
                html.append(": <span class=\"reply-preview\">")
                        .append(esc(message.replyTo().contentPreview())).append("</span>");
            }
            html.append("\n    </div>\n");
        }

        html.append("    <div class=\"message-header\">\n");
        html.append("      <span class=\"author-name\">").append(esc(message.authorName())).append("</span>\n");
        if (message.bot()) {
            html.append("      <span class=\"bot-badge\">APP</span>\n");
        }
        html.append("      <span class=\"timestamp\">").append(renderTime(message.timestamp())).append("</span>\n");
        if (message.editedTimestamp() != null) {
            html.append("      <span class=\"edited-badge\" title=\"Edited ")
                    .append(esc(UTC_DISPLAY.format(message.editedTimestamp())))
                    .append("\">(edited)</span>\n");
        }
        html.append("    </div>\n");

        String bodyHtml = renderMessageBody(message);
        if (!bodyHtml.isEmpty()) {
            html.append("    <div class=\"message-text\">").append(bodyHtml).append("</div>\n");
        } else if (message.systemNotice() != null && !message.systemNotice().isBlank()) {
            html.append("    <div class=\"system-notice\">").append(esc(message.systemNotice())).append("</div>\n");
        }

        for (Embed embed : message.embeds()) {
            appendEmbed(html, embed, message);
        }

        for (Attachment attachment : message.attachments()) {
            appendAttachmentPlaceholder(html, attachment);
        }

        html.append("  </div>\n");
        html.append("</article>\n");
    }

    private static String renderMessageBody(Message message) {
        if (message.content().isBlank()) {
            return "";
        }
        if (message.contentFormat() == ContentFormat.HTML_FRAGMENT) {
            return TranscriptHtmlSanitizer.sanitizeLegacyFragment(message.content());
        }
        return TranscriptMarkdownRenderer.render(message.content(), message.mentions());
    }

    private static void appendEmbed(StringBuilder html, Embed embed, Message parent) {
        String safeColor = TranscriptHtmlSanitizer.safeHexColor(embed.color());
        html.append("    <div class=\"embed\"");
        if (safeColor != null) {
            html.append(" data-accent-color=\"").append(esc(safeColor)).append("\"");
        }
        html.append(">\n");
        html.append("      <div class=\"embed-body\">\n");
        appendEmbedAuthor(html, embed);
        appendEmbedTitle(html, embed);
        if (embed.description() != null && !embed.description().isBlank()) {
            html.append("        <div class=\"embed-description\">")
                    .append(TranscriptMarkdownRenderer.render(embed.description(), parent.mentions()))
                    .append("</div>\n");
        }
        appendEmbedFields(html, embed, parent);
        String safeImage = TranscriptHtmlSanitizer.safeHttpUrl(embed.imageUrl());
        if (safeImage != null) {
            html.append("        <div class=\"embed-image\"><img src=\"").append(esc(safeImage))
                    .append("\" alt=\"Embed image\" loading=\"lazy\"></div>\n");
        }
        appendEmbedFooter(html, embed);
        html.append("      </div>\n");
        String safeThumb = TranscriptHtmlSanitizer.safeHttpUrl(embed.thumbnailUrl());
        if (safeThumb != null) {
            html.append("      <div class=\"embed-thumbnail\"><img src=\"").append(esc(safeThumb))
                    .append("\" alt=\"Embed thumbnail\" loading=\"lazy\"></div>\n");
        }
        html.append("    </div>\n");
    }

    private static void appendEmbedAuthor(StringBuilder html, Embed embed) {
        if (embed.author() == null || embed.author().name() == null || embed.author().name().isBlank()) {
            return;
        }
        html.append("        <div class=\"embed-author\">");
        String iconUrl = TranscriptHtmlSanitizer.safeHttpUrl(embed.author().iconUrl());
        if (iconUrl != null) {
            html.append("<img class=\"embed-author-icon\" src=\"").append(esc(iconUrl))
                    .append("\" alt=\"\" loading=\"lazy\">");
        }
        String authorUrl = TranscriptHtmlSanitizer.safeHttpUrl(embed.author().url());
        if (authorUrl != null) {
            html.append("<a href=\"").append(esc(authorUrl))
                    .append("\" target=\"_blank\" rel=\"noopener noreferrer nofollow\">")
                    .append(esc(embed.author().name())).append("</a>");
        } else {
            html.append("<span>").append(esc(embed.author().name())).append("</span>");
        }
        html.append("</div>\n");
    }

    private static void appendEmbedTitle(StringBuilder html, Embed embed) {
        if (embed.title() == null || embed.title().isBlank()) {
            return;
        }
        html.append("        <div class=\"embed-title\">");
        String safeUrl = TranscriptHtmlSanitizer.safeHttpUrl(embed.url());
        if (safeUrl != null) {
            html.append("<a href=\"").append(esc(safeUrl))
                    .append("\" target=\"_blank\" rel=\"noopener noreferrer nofollow\">")
                    .append(esc(embed.title())).append("</a>");
        } else {
            html.append(esc(embed.title()));
        }
        html.append("</div>\n");
    }

    private static void appendEmbedFields(StringBuilder html, Embed embed, Message parent) {
        if (embed.fields().isEmpty()) {
            return;
        }
        html.append("        <div class=\"embed-fields\">\n");
        for (EmbedField field : embed.fields()) {
            html.append("          <div class=\"embed-field")
                    .append(field.inline() ? " inline" : "").append("\">\n");
            html.append("            <div class=\"embed-field-name\">").append(esc(field.name())).append("</div>\n");
            html.append("            <div class=\"embed-field-value\">")
                    .append(TranscriptMarkdownRenderer.render(field.value(), parent.mentions()))
                    .append("</div>\n");
            html.append("          </div>\n");
        }
        html.append("        </div>\n");
    }

    private static void appendEmbedFooter(StringBuilder html, Embed embed) {
        if (embed.footer() == null && embed.timestamp() == null) {
            return;
        }
        html.append("        <div class=\"embed-footer\">");
        if (embed.footer() != null) {
            String footerIcon = TranscriptHtmlSanitizer.safeHttpUrl(embed.footer().iconUrl());
            if (footerIcon != null) {
                html.append("<img class=\"embed-footer-icon\" src=\"").append(esc(footerIcon))
                        .append("\" alt=\"\" loading=\"lazy\">");
            }
            if (embed.footer().text() != null && !embed.footer().text().isBlank()) {
                html.append("<span>").append(esc(embed.footer().text())).append("</span>");
            }
        }
        if (embed.footer() != null && embed.footer().text() != null && !embed.footer().text().isBlank()
                && embed.timestamp() != null) {
            html.append("<span class=\"footer-sep\">&middot;</span>");
        }
        if (embed.timestamp() != null) {
            html.append(renderTime(embed.timestamp()));
        }
        html.append("</div>\n");
    }

    private static void appendAttachmentPlaceholder(StringBuilder html, Attachment attachment) {
        html.append("    <div class=\"message-attachment attachment-unavailable\" data-attachment-id=\"")
                .append(esc(attachment.id())).append("\">\n");
        html.append("      <div class=\"attachment-meta\">\n");
        html.append("        <span class=\"attachment-name\">").append(esc(attachment.fileName())).append("</span>\n");
        html.append("        <span class=\"attachment-details\">").append(esc(formatFileSize(attachment.size())));
        if (attachment.contentType() != null && !attachment.contentType().isBlank()) {
            html.append(" &middot; ").append(esc(attachment.contentType()));
        } else {
            html.append(" &middot; Unknown file type");
        }
        html.append("</span>\n");
        html.append("      </div>\n");
        html.append("      <span class=\"attachment-status\">Attachment not archived</span>\n");
        html.append("    </div>\n");
    }

    private static String renderTime(Instant instant) {
        return "<time datetime=\"" + esc(instant.toString()) + "\">" + esc(UTC_DISPLAY.format(instant)) + "</time>";
    }

    private static String formatMessageCount(int count) {
        return count == 1 ? "1 message" : count + " messages";
    }

    private static String formatFileSize(long bytes) {
        if (bytes >= BYTES_PER_MB) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (double) BYTES_PER_MB);
        }
        if (bytes >= BYTES_PER_KB) {
            return (bytes / BYTES_PER_KB) + " KB";
        }
        return bytes + " B";
    }

    private static String initials(String name) {
        String trimmed = name.strip();
        if (trimmed.isEmpty()) {
            return "?";
        }
        return trimmed.substring(0, 1).toUpperCase(Locale.ROOT);
    }

    private static String esc(String text) {
        return Entities.escape(text).replace("\"", "&quot;").replace("'", "&#39;");
    }
}
