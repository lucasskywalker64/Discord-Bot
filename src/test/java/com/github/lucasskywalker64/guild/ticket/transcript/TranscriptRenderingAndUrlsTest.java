package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Attachment;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ContentFormat;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Embed;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedAuthor;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedField;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.EmbedFooter;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Message;
import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.ReplyReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranscriptRenderingAndUrlsTest {

    private final TranscriptHtmlRenderer renderer = new TranscriptHtmlRenderer();

    @Test
    void buildsCanonicalTranscriptUrlsAndValidatesReturnPaths() {
        assertEquals("/transcripts/guilds/111111111111111111/tickets/3",
                TranscriptUrls.relativePath("111111111111111111", 3));
        assertEquals("/transcripts/guilds/111111111111111111/tickets/3/attachments",
                TranscriptUrls.attachmentsPath("111111111111111111", 3));
        assertEquals("/transcripts/guilds/111111111111111111/tickets/3/attachments/1441518057536356503",
                TranscriptUrls.attachmentPath("111111111111111111", 3, "1441518057536356503"));
        assertThrows(IllegalArgumentException.class,
                () -> TranscriptUrls.attachmentPath("111111111111111111", 3, "guild-1/ticket-3/bad.png"));
        assertEquals("https://bot.example.test/transcripts/guilds/111111111111111111/tickets/3",
                TranscriptUrls.canonicalUrl("https://bot.example.test", "111111111111111111", 3));
        assertNull(TranscriptUrls.canonicalUrl(null, "111111111111111111", 3));

        assertTrue(TranscriptUrls.isValidReturnPath("/transcripts/guilds/111111111111111111/tickets/3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "https://evil.example/transcripts/guilds/111/tickets/1",
            "//evil.example/transcripts/guilds/111/tickets/1",
            "/dashboard/",
            "/admin/",
            "/transcripts/guilds/0/tickets/1",
            "/transcripts/guilds/111/tickets/0",
            "/transcripts/guilds/111/tickets/1?foo=bar",
            "/transcripts/guilds/111/tickets/1#frag",
            "/transcripts/guilds/111/tickets/1/attachments",
            "/transcripts/guilds/111/tickets/../1"
    })
    void rejectsUntrustedOrNonTranscriptReturnPaths(String candidate) {
        assertFalse(TranscriptUrls.isValidReturnPath(candidate));
    }

    @Test
    void rendersDiscordMarkdownMentionsCodeAndEscapesUserHtml() {
        var mentions = new Mentions(
                Map.of("101", "Alice<script>"),
                Map.of("202", "Support"),
                Map.of("303", "ticket-1"));

        String raw = """
                Hello <@101> <@&202> <#303> **bold** __underline__ ~~strike~~ ||secret|| <t:1760555907:F> <:wave:999888777>
                -# ||<@&202>|| subtle note
                Inline `<@101> ||not-spoiler|| <script>x</script>`
                <script>alert(1)</script><img src=x onerror=alert(1)>
                [bad](javascript:alert(1))
                """;

        String html = TranscriptMarkdownRenderer.render(raw, mentions);

        assertTrue(html.contains("<span class=\"mention\">@Alice&lt;script&gt;</span>"));
        assertTrue(html.contains("<span class=\"mention\">@Support</span>"));
        assertTrue(html.contains("<span class=\"mention\">#ticket-1</span>"));
        assertTrue(html.contains("<strong>bold</strong>"));
        assertTrue(html.contains("<u>underline</u>"));
        assertTrue(html.contains("<del>strike</del>"));
        assertTrue(html.contains("<span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\">secret</span>"));
        assertTrue(html.contains("<span class=\"small-text\"><span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\"><span class=\"mention\">@Support</span></span> subtle note</span>"));
        assertTrue(html.contains("class=\"discord-timestamp\""));
        assertTrue(html.contains("https://cdn.discordapp.com/emojis/999888777.png?size=48"));
        assertTrue(html.contains("<code>&lt;@101&gt; ||not-spoiler|| &lt;script&gt;x&lt;/script&gt;</code>"));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("<img src=x"));
        assertTrue(html.contains("&lt;img src=x onerror=alert(1)&gt;"));
        assertFalse(html.contains("href=\"javascript:"));
        assertFalse(html.contains("javascript:alert(1)"));
    }

    @Test
    void sanitizesMigratedLegacyHtmlFragmentsStrictly() {
        String dirty = """
                <span class="mention evil-class" onclick="alert(1)">@SupportRole</span>
                <span class="spoiler">hidden</span>
                <a href="https://example.test/help" onclick="steal()">Help</a>
                <a href="javascript:alert(1)">BadLink</a>
                <script>alert('xss')</script>
                <img src="https://evil.test/pixel.png" onerror="alert(1)">
                <iframe src="https://evil.test"></iframe>
                """;

        String clean = TranscriptHtmlSanitizer.sanitizeLegacyFragment(dirty);

        assertTrue(clean.contains("<span class=\"mention\">@SupportRole</span>"));
        assertTrue(clean.contains("class=\"spoiler\""));
        assertTrue(clean.contains("href=\"https://example.test/help\""));
        assertTrue(clean.contains("rel=\"noopener noreferrer nofollow\""));
        assertFalse(clean.contains("evil-class"));
        assertFalse(clean.contains("onclick"));
        assertFalse(clean.contains("<script"));
        assertFalse(clean.contains("<img"));
        assertFalse(clean.contains("<iframe"));
        assertFalse(clean.contains("javascript:"));
    }

    @Test
    void rendersNewAndMigratedSnapshotsWithOneTemplateAndZeroInlineScriptsOrStyles() {
        Instant t1 = Instant.parse("2026-11-21T19:00:00Z");
        Instant t2 = Instant.parse("2026-11-21T19:05:00Z");

        var newMessage = new Message(
                "1001", "101", "Alice", "https://cdn.discordapp.com/avatars/101/a.png", false,
                t1, t2, ContentFormat.MARKDOWN, "Need help <@&202>!",
                new Mentions(Map.of(), Map.of("202", "Support"), Map.of()),
                new ReplyReference("999", "Bot", "Welcome!"),
                List.of(new Embed("Ticket Info", "https://example.test", "Assigned to <@101>", "#5865f2",
                        new EmbedAuthor("SupportBot", "javascript:alert(1)", "https://cdn.discordapp.com/avatars/1/b.png"),
                        new EmbedFooter("Footer text", null),
                        "https://cdn.discordapp.com/thumb.png",
                        "https://cdn.discordapp.com/img.png",
                        t1,
                        List.of(new EmbedField("Status", "**Open**", true)))),
                List.of(new Attachment("777", "screenshot <script>.png", "image/png", 148_290)),
                null);

        var migratedMessage = new Message(
                null, null, "LegacyUser", null, false,
                t2, null, ContentFormat.HTML_FRAGMENT,
                "<span class=\"mention\">@Support</span> Legacy content <script>alert(1)</script>",
                Mentions.EMPTY, null, List.of(), List.of(), null);

        var snapshot = new TranscriptSnapshot(
                TranscriptSnapshot.CURRENT_FORMAT_VERSION,
                "111111111111111111", 3, "ticket-3",
                "101", "202", "202", "Resolved <script>",
                t1, t2, t2,
                List.of(newMessage, migratedMessage));

        String html = renderer.renderTranscript(snapshot, "ReaderName", "csrf-123",
                "/transcripts/guilds/111111111111111111/tickets/3");

        assertTrue(html.contains("Ticket #3"));
        assertTrue(html.contains("2 messages"));
        assertTrue(html.contains("Resolved &lt;script&gt;"));
        assertTrue(html.contains("Replying to"));
        assertTrue(html.contains("(edited)"));
        assertTrue(html.contains("data-accent-color=\"#5865f2\""));
        assertTrue(html.contains("screenshot &lt;script&gt;.png"));
        assertTrue(html.contains("Attachment not archived"));
        assertTrue(html.contains("<span class=\"mention\">@Support</span> Legacy content"));
        assertTrue(html.contains("Signed in as <strong>ReaderName</strong>"));
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("javascript:"));
        assertFalse(html.contains("style=\""));
    }

    @Test
    void rendersEmptyHistorySnapshotCleanly() {
        Instant now = Instant.parse("2026-11-21T19:00:00Z");
        var empty = new TranscriptSnapshot(
                TranscriptSnapshot.CURRENT_FORMAT_VERSION,
                "111111111111111111", 4, "ticket-4",
                "101", null, "101", null, now, now, now, List.of());

        String html = renderer.renderTranscript(empty, "Reader", "csrf-1",
                "/transcripts/guilds/111111111111111111/tickets/4");

        assertTrue(html.contains("0 messages"));
        assertTrue(html.contains("No messages in this transcript"));
    }

    @Test
    void resistsPlaceholderCollisionAndExponentialExpansionInMarkdown() {
        var mentions = new Mentions(Map.of("101", "Alice"), Map.of(), Map.of());
        String codeOut = TranscriptMarkdownRenderer.render("`XDISCORDBOTTOKEN0X` <@101>", mentions);
        assertTrue(codeOut.contains("<code>XDISCORDBOTTOKEN0X</code>"));
        assertTrue(codeOut.contains("<span class=\"mention\">@Alice</span>"));

        String subtextOut = TranscriptMarkdownRenderer.render("-# <@101> XDISCORDBOTTOKEN0X", mentions);
        assertTrue(subtextOut.contains("<span class=\"mention\">@Alice</span> XDISCORDBOTTOKEN0X"));

        var bomb = new StringBuilder("||a||");
        for (int i = 0; i < 20; i++) {
            bomb.append(" ||XDISCORDBOTTOKEN").append(i).append("XXDISCORDBOTTOKEN").append(i).append("X||");
        }
        String bombOut = TranscriptMarkdownRenderer.render(bomb.toString(), Mentions.EMPTY);
        assertTrue(bombOut.length() < 10_000, "Output must stay linear, got length " + bombOut.length());
    }

    @Test
    void rendersNestedMentionsEmojiTimestampsAndMultiBacktickCodeSpansCleanly() {
        var mentions = new Mentions(
                Map.of("101", "Alice"),
                Map.of("202", "Support"),
                Map.of());

        String raw = """
                ||<@101>|| __<@&202>__ ||<t:1760555907:F>|| ||<:wave:999888777>|| __||secret||__
                <:a__b__c:999888777>
                -# <:a__b__c:999888777>
                ``a ` <@101> b``
                """;

        String html = TranscriptMarkdownRenderer.render(raw, mentions);

        assertFalse(html.contains("TRPH"), "Placeholder token leaked in rendered HTML: " + html);
        assertTrue(html.contains("<span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\"><span class=\"mention\">@Alice</span></span>"));
        assertTrue(html.contains("<u><span class=\"mention\">@Support</span></u>"));
        assertTrue(html.contains("<span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\"><time class=\"discord-timestamp\""));
        assertTrue(html.contains("<span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\"><img class=\"custom-emoji\" src=\"https://cdn.discordapp.com/emojis/999888777.png?size=48\""));
        assertTrue(html.contains("<u><span class=\"spoiler\" tabindex=\"0\" role=\"button\" aria-label=\"Reveal spoiler\">secret</span></u>"));
        assertTrue(html.contains("alt=\":a__b__c:\""));
        assertTrue(html.contains("<span class=\"small-text\"><img class=\"custom-emoji\" src=\"https://cdn.discordapp.com/emojis/999888777.png?size=48\" alt=\":a__b__c:\""));
        assertTrue(html.contains("<code>a ` &lt;@101&gt; b</code>"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 2, 99})
    void rejectsUnsupportedTranscriptSnapshotFormatVersions(int unsupportedVersion) {
        Instant now = Instant.parse("2026-11-21T19:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> new TranscriptSnapshot(
                unsupportedVersion, "111111111111111111", 1, "ticket-1",
                "101", null, "101", null, now, now, now, List.of()));
    }

    @Test
    void escapesQuotesInHtmlAttributesToPreventAttributeInjection() {
        Instant now = Instant.parse("2026-11-21T19:00:00Z");
        var message = new Message(
                "1001\" data-evil=\"1",
                "101",
                "Bob \"Admin\" 'O'Reilly' x\" srcset=\"https://evil.example/track\" x=\"",
                "https://cdn.discordapp.com/avatars/101/a.png",
                false,
                now, null, ContentFormat.MARKDOWN, "Hello",
                Mentions.EMPTY, null, List.of(),
                List.of(new Attachment("att\" onclick=\"alert(1)", "doc.txt", "text/plain", 12)),
                null);
        var snapshot = new TranscriptSnapshot(
                TranscriptSnapshot.CURRENT_FORMAT_VERSION,
                "111111111111111111", 5, "ticket-5",
                "101", null, "101", null, now, now, now, List.of(message));

        String html = renderer.renderTranscript(snapshot, "Reader", "csrf-1",
                "/transcripts/guilds/111111111111111111/tickets/5");

        assertTrue(html.contains(
                "alt=\"Bob &quot;Admin&quot; &apos;O&apos;Reilly&apos; x&quot; srcset=&quot;https://evil.example/track&quot; x=&quot; avatar\""), html);
        assertTrue(html.contains("id=\"msg-1001&quot; data-evil=&quot;1\""), html);
        assertTrue(html.contains("data-attachment-id=\"att&quot; onclick=&quot;alert(1)\""), html);
        assertFalse(html.contains(" srcset=\""));
        assertFalse(html.contains(" onclick=\""));
        assertFalse(html.contains(" data-evil=\""));
    }

    @Test
    void rendersArchivedMediaSafeDownloadCardsMissingMimeUnavailableStatesAndAdditionalLegacyAttachments() {
        Instant now = Instant.parse("2026-12-26T16:00:00Z");
        UUID ticketId = UUID.randomUUID();
        var png = new Attachment("1001", "スクリーン ショット.png", "image/png", 999);
        var svg = new Attachment("1002", "vector.svg", "image/svg+xml", 250);
        var video = new Attachment("1003", "clip.mp4", "video/mp4", 2_097_152);
        var audio = new Attachment("1004", "voice.ogg", "audio/ogg; codecs=opus", 4096);
        var noMime = new Attachment("1005", "mystery blob", null, 512);
        var failed = new Attachment("1006", "failed.pdf", "application/pdf", 1024);
        var skipped = new Attachment("1007", "huge.zip", "application/zip", 99_000_000);

        var msg = new Message("2001", "101", "Alice", null, false, now, null,
                ContentFormat.MARKDOWN, "Files", Mentions.EMPTY, null, List.of(),
                List.of(png, svg, video, audio, noMime, failed, skipped), null);
        var snapshot = new TranscriptSnapshot(
                TranscriptSnapshot.CURRENT_FORMAT_VERSION, "111", 9, "ticket-9",
                "101", null, "101", null, now, now, now, List.of(msg));

        Map<String, TicketAttachmentRecord> records = new LinkedHashMap<>();
        records.put("1001", new TicketAttachmentRecord(ticketId, "1001", "2001", "スクリーン ショット.png", "image/png",
                999, 2048L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1001-file.png", null, now));
        records.put("1002", new TicketAttachmentRecord(ticketId, "1002", "2001", "vector.svg", "image/svg+xml",
                250, 250L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1002-vector.svg", null, now));
        records.put("1003", new TicketAttachmentRecord(ticketId, "1003", "2001", "clip.mp4", "video/mp4",
                2_097_152, 2_097_152L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1003-clip.mp4", null, now));
        records.put("1004", new TicketAttachmentRecord(ticketId, "1004", "2001", "voice.ogg", "audio/ogg; codecs=opus",
                4096, 4096L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1004-voice.ogg", null, now));
        records.put("1005", new TicketAttachmentRecord(ticketId, "1005", "2001", "mystery blob", null,
                512, 512L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1005-mystery_blob", null, now));
        records.put("1006", new TicketAttachmentRecord(ticketId, "1006", "2001", "failed.pdf", "application/pdf",
                1024, null, TicketAttachmentStatus.FAILED, null, "Attachment upload failed", now));
        records.put("1007", new TicketAttachmentRecord(ticketId, "1007", "2001", "huge.zip", "application/zip",
                99_000_000, null, TicketAttachmentStatus.SKIPPED, null, "Attachment exceeds the 50 MB archival limit", now));
        records.put("1008", new TicketAttachmentRecord(ticketId, "1008", null, "legacy-extra.txt", "text/plain",
                42, 42L, TicketAttachmentStatus.ARCHIVED, "guild-111/ticket-9/1008-legacy-extra.txt", null, now));

        String html = renderer.renderTranscript(snapshot, records, true, "Reader", "csrf-1",
                "/transcripts/guilds/111/tickets/9");

        // Safe raster image, video, and audio render inline media containers + download links.
        assertTrue(html.contains("data-attachment-id=\"1001\" data-media-kind=\"image\""));
        assertTrue(html.contains("2 KB &middot; image/png")); // stored size (2048), not advertised (999)
        assertTrue(html.contains("href=\"/transcripts/guilds/111/tickets/9/attachments/1001\""));
        assertTrue(html.contains("data-attachment-id=\"1003\" data-media-kind=\"video\""));
        assertTrue(html.contains("data-attachment-id=\"1004\" data-media-kind=\"audio\""));

        // SVG and null MIME render strictly as download-only cards (no inline img/media).
        assertTrue(html.contains("class=\"message-attachment attachment-file\" data-attachment-id=\"1002\""));
        assertFalse(html.contains("data-attachment-id=\"1002\" data-media-kind"));
        assertTrue(html.contains("class=\"message-attachment attachment-file\" data-attachment-id=\"1005\""));
        assertTrue(html.contains("512 B &middot; Unknown file type"));

        // Failed & skipped render explicitly as unavailable cards; raw S3 keys never appear in HTML.
        assertTrue(html.contains("Attachment upload failed"));
        assertTrue(html.contains("Attachment exceeds the 50 MB archival limit"));
        assertFalse(html.contains("guild-111/ticket-9/"));

        // Unmatched archived attachments (such as #74 legacy imports) render in an explicit section.
        assertTrue(html.contains("Additional archived attachments"));
        assertTrue(html.contains("legacy-extra.txt"));

        // When storage is disabled at read time, archived attachments degrade to unavailable without failing page render.
        String disabledHtml = renderer.renderTranscript(snapshot, records, false, "Reader", "csrf-1",
                "/transcripts/guilds/111/tickets/9");
        assertTrue(disabledHtml.contains("Attachment storage unavailable"));
        assertFalse(disabledHtml.contains("class=\"attachment-download\""));
    }
}
