package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jspecify.annotations.Nullable;
import org.jsoup.nodes.Entities;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TranscriptMarkdownRenderer {

    private static final DateTimeFormatter FALLBACK_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private static final Parser PARSER = Parser.builder()
            .extensions(List.of(StrikethroughExtension.create()))
            .build();

    private static final HtmlRenderer RENDERER = HtmlRenderer.builder()
            .extensions(List.of(StrikethroughExtension.create()))
            .escapeHtml(true)
            .sanitizeUrls(true)
            .softbreak("<br>\n")
            .build();

    private static final Pattern CODE_SEGMENT = Pattern.compile("```[\\s\\S]*?```|`[^`\\n]+`");
    private static final Pattern USER_MENTION = Pattern.compile("<@!?([1-9][0-9]{0,19})>");
    private static final Pattern ROLE_MENTION = Pattern.compile("<@&([1-9][0-9]{0,19})>");
    private static final Pattern CHANNEL_MENTION = Pattern.compile("<#([1-9][0-9]{0,19})>");
    private static final Pattern DISCORD_TIMESTAMP = Pattern.compile("<t:(-?[0-9]{1,12})(?::([tTdDfFR]))?>");
    private static final Pattern CUSTOM_EMOJI = Pattern.compile("<(a?):([A-Za-z0-9_]{1,32}):([1-9][0-9]{0,19})>");
    private static final Pattern SPOILER = Pattern.compile("\\|\\|([^|\\n][^|]*?)\\|\\|");
    private static final Pattern UNDERLINE = Pattern.compile("__(?!_)(.+?)(?<!_)__");
    private static final Pattern SUBTEXT_LINE = Pattern.compile("(?m)^-#\\s+(.+)$");

    private TranscriptMarkdownRenderer() {
    }

    public static String render(@Nullable String rawMarkdown, @Nullable Mentions mentions) {
        if (rawMarkdown == null || rawMarkdown.isBlank()) {
            return "";
        }
        Mentions effectiveMentions = mentions == null ? Mentions.EMPTY : mentions;
        String normalized = rawMarkdown.replace("\r\n", "\n").replace("\r", "\n");

        List<String> placeholders = new ArrayList<>();
        String protectedText = transformOutsideCode(normalized, effectiveMentions, placeholders);

        Node document = PARSER.parse(protectedText);
        String html = RENDERER.render(document);
        html = stripSingleParagraphWrapper(html);

        for (int i = placeholders.size() - 1; i >= 0; i--) {
            html = html.replace(token(i), placeholders.get(i));
        }
        return TranscriptHtmlSanitizer.sanitizeRenderedMarkdown(html);
    }

    private static String transformOutsideCode(String input, Mentions mentions, List<String> placeholders) {
        Matcher matcher = CODE_SEGMENT.matcher(input);
        var out = new StringBuilder(input.length());
        int cursor = 0;
        while (matcher.find()) {
            if (matcher.start() > cursor) {
                out.append(transformPlainSegment(input.substring(cursor, matcher.start()), mentions, placeholders));
            }
            out.append(matcher.group());
            cursor = matcher.end();
        }
        if (cursor < input.length()) {
            out.append(transformPlainSegment(input.substring(cursor), mentions, placeholders));
        }
        return out.toString();
    }

    private static String transformPlainSegment(String segment, Mentions mentions, List<String> placeholders) {
        String result = replaceSubtext(segment, mentions, placeholders);
        result = replaceDiscordTokens(result, mentions, placeholders);
        result = replaceSpoilers(result, mentions, placeholders);
        result = replaceUnderline(result, mentions, placeholders);
        return result;
    }

    private static String replaceSubtext(String text, Mentions mentions, List<String> placeholders) {
        Matcher matcher = SUBTEXT_LINE.matcher(text);
        var sb = new StringBuilder();
        while (matcher.find()) {
            String innerHtml = renderSubtextBody(matcher.group(1), mentions);
            String rendered = "<span class=\"small-text\">" + innerHtml + "</span>";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(register(placeholders, rendered)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String renderSubtextBody(String body, Mentions mentions) {
        List<String> nested = new ArrayList<>();
        String transformed = replaceDiscordTokens(body, mentions, nested);
        transformed = replaceSpoilers(transformed, mentions, nested);
        transformed = replaceUnderline(transformed, mentions, nested);
        String rendered = stripSingleParagraphWrapper(RENDERER.render(PARSER.parse(transformed)));
        for (int i = nested.size() - 1; i >= 0; i--) {
            rendered = rendered.replace(token(i), nested.get(i));
        }
        return rendered;
    }

    private static String replaceDiscordTokens(String text, Mentions mentions, List<String> placeholders) {
        String out = replacePattern(text, USER_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.users().getOrDefault(id, id);
            return "<span class=\"mention\">@" + escape(label) + "</span>";
        }, placeholders);

        out = replacePattern(out, ROLE_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.roles().getOrDefault(id, "role");
            return "<span class=\"mention\">@" + escape(label) + "</span>";
        }, placeholders);

        out = replacePattern(out, CHANNEL_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.channels().getOrDefault(id, "channel");
            return "<span class=\"mention\">#" + escape(label) + "</span>";
        }, placeholders);

        out = replacePattern(out, DISCORD_TIMESTAMP, m -> {
            long epochSeconds;
            try {
                epochSeconds = Long.parseLong(m.group(1));
            } catch (NumberFormatException _) {
                return escape(m.group(0));
            }
            Instant instant = Instant.ofEpochSecond(epochSeconds);
            String style = m.group(2) == null ? "f" : m.group(2);
            return "<time class=\"discord-timestamp\" datetime=\"" + escape(instant.toString())
                    + "\" data-style=\"" + escape(style) + "\">"
                    + escape(FALLBACK_TIMESTAMP.format(instant)) + "</time>";
        }, placeholders);

        out = replacePattern(out, CUSTOM_EMOJI, m -> {
            boolean animated = !m.group(1).isEmpty();
            String name = m.group(2);
            String id = m.group(3);
            String ext = animated ? "gif" : "png";
            String src = "https://cdn.discordapp.com/emojis/" + id + "." + ext + "?size=48";
            String alt = ":" + name + ":";
            return "<img class=\"custom-emoji\" src=\"" + src + "\" alt=\"" + escape(alt)
                    + "\" title=\"" + escape(alt) + "\">";
        }, placeholders);

        return out;
    }

    private static String replaceSpoilers(String text, Mentions mentions, List<String> placeholders) {
        Matcher matcher = SPOILER.matcher(text);
        var sb = new StringBuilder();
        while (matcher.find()) {
            String inner = renderInlineFragment(matcher.group(1), mentions);
            String rendered = "<span class=\"spoiler\">" + inner + "</span>";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(register(placeholders, rendered)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String replaceUnderline(String text, Mentions mentions, List<String> placeholders) {
        Matcher matcher = UNDERLINE.matcher(text);
        var sb = new StringBuilder();
        while (matcher.find()) {
            String inner = renderInlineFragment(matcher.group(1), mentions);
            String rendered = "<u>" + inner + "</u>";
            matcher.appendReplacement(sb, Matcher.quoteReplacement(register(placeholders, rendered)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String renderInlineFragment(String fragment, Mentions mentions) {
        List<String> nested = new ArrayList<>();
        String withTokens = replaceDiscordTokens(fragment, mentions, nested);
        String rendered = stripSingleParagraphWrapper(RENDERER.render(PARSER.parse(withTokens)));
        for (int i = nested.size() - 1; i >= 0; i--) {
            rendered = rendered.replace(token(i), nested.get(i));
        }
        return rendered;
    }

    private static String replacePattern(String input, Pattern pattern,
                                         java.util.function.Function<Matcher, String> mapper,
                                         List<String> placeholders) {
        Matcher matcher = pattern.matcher(input);
        var sb = new StringBuilder();
        while (matcher.find()) {
            String html = mapper.apply(matcher);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(register(placeholders, html)));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String register(List<String> placeholders, String html) {
        int index = placeholders.size();
        placeholders.add(html);
        return token(index);
    }

    private static String token(int index) {
        return "XDISCORDBOTTOKEN" + index + "X";
    }

    private static String stripSingleParagraphWrapper(String html) {
        String trimmed = html.strip();
        if (trimmed.startsWith("<p>") && trimmed.endsWith("</p>")
                && trimmed.indexOf("<p>", 3) == -1 && trimmed.indexOf("</p>") == trimmed.length() - 4) {
            return trimmed.substring(3, trimmed.length() - 4);
        }
        return trimmed;
    }

    private static String escape(String text) {
        return Entities.escape(text);
    }
}
