package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.guild.ticket.transcript.TranscriptSnapshot.Mentions;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;
import org.jspecify.annotations.Nullable;
import org.jsoup.nodes.Entities;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TranscriptMarkdownRenderer {

    private static final SecureRandom RANDOM = new SecureRandom();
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
        var tokens = new PlaceholderScope(normalized);
        String protectedText = transformOutsideCode(normalized, effectiveMentions, tokens);
        String html = renderMarkdownAndRestore(protectedText, tokens);
        return TranscriptHtmlSanitizer.sanitizeRenderedMarkdown(html);
    }

    private static String transformOutsideCode(String input, Mentions mentions, PlaceholderScope tokens) {
        var out = new StringBuilder(input.length());
        int plainStart = 0;
        int pos = 0;
        int len = input.length();
        while (pos < len) {
            if (input.charAt(pos) != '`') {
                pos++;
                continue;
            }
            int runEnd = pos;
            while (runEnd < len && input.charAt(runEnd) == '`') {
                runEnd++;
            }
            int tickCount = runEnd - pos;
            int closeEnd = findCodeClosing(input, runEnd, tickCount);
            if (closeEnd != -1) {
                if (pos > plainStart) {
                    out.append(transformPlainSegment(input.substring(plainStart, pos), mentions, tokens));
                }
                out.append(input, pos, closeEnd);
                plainStart = closeEnd;
                pos = closeEnd;
            } else {
                pos = runEnd;
            }
        }
        if (plainStart < len) {
            out.append(transformPlainSegment(input.substring(plainStart), mentions, tokens));
        }
        return out.toString();
    }

    private static int findCodeClosing(String input, int searchFrom, int tickCount) {
        int len = input.length();
        boolean fenced = tickCount >= 3;
        int i = searchFrom;
        while (i < len) {
            if (!fenced && input.charAt(i) == '\n' && i + 1 < len && input.charAt(i + 1) == '\n') {
                return -1;
            }
            if (input.charAt(i) != '`') {
                i++;
                continue;
            }
            int runEnd = i;
            while (runEnd < len && input.charAt(runEnd) == '`') {
                runEnd++;
            }
            int runLen = runEnd - i;
            if (fenced ? runLen >= tickCount : runLen == tickCount) {
                return runEnd;
            }
            i = runEnd;
        }
        return -1;
    }

    private static String transformPlainSegment(String segment, Mentions mentions, PlaceholderScope tokens) {
        String result = replacePattern(segment, SUBTEXT_LINE,
                m -> "<span class=\"small-text\">" + renderSubtextBody(m.group(1), mentions) + "</span>", tokens);
        result = replaceDiscordTokens(result, mentions, tokens);
        result = replaceSpoilersAndUnderline(result, mentions, tokens);
        return result;
    }

    private static String renderSubtextBody(String body, Mentions mentions) {
        var nested = new PlaceholderScope(body);
        String transformed = replaceDiscordTokens(body, mentions, nested);
        transformed = replaceSpoilersAndUnderline(transformed, mentions, nested);
        return renderMarkdownAndRestore(transformed, nested);
    }

    private static String replaceSpoilersAndUnderline(String text, Mentions mentions, PlaceholderScope tokens) {
        String out = replacePattern(text, SPOILER,
                m -> "<span class=\"spoiler\">"
                        + tokens.restoreSinglePass(renderInlineFragment(m.group(1), mentions)) + "</span>", tokens);
        return replacePattern(out, UNDERLINE,
                m -> "<u>" + tokens.restoreSinglePass(renderInlineFragment(m.group(1), mentions)) + "</u>", tokens);
    }

    private static String replaceDiscordTokens(String text, Mentions mentions, PlaceholderScope tokens) {
        String out = replacePattern(text, USER_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.users().getOrDefault(id, id);
            return "<span class=\"mention\">@" + escape(label) + "</span>";
        }, tokens);

        out = replacePattern(out, ROLE_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.roles().getOrDefault(id, "role");
            return "<span class=\"mention\">@" + escape(label) + "</span>";
        }, tokens);

        out = replacePattern(out, CHANNEL_MENTION, m -> {
            String id = m.group(1);
            String label = mentions.channels().getOrDefault(id, "channel");
            return "<span class=\"mention\">#" + escape(label) + "</span>";
        }, tokens);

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
        }, tokens);

        return replacePattern(out, CUSTOM_EMOJI, m -> {
            boolean animated = !m.group(1).isEmpty();
            String name = m.group(2);
            String id = m.group(3);
            String ext = animated ? "gif" : "png";
            String src = "https://cdn.discordapp.com/emojis/" + id + "." + ext + "?size=48";
            String alt = ":" + name + ":";
            return "<img class=\"custom-emoji\" src=\"" + src + "\" alt=\"" + escape(alt)
                    + "\" title=\"" + escape(alt) + "\">";
        }, tokens);
    }

    private static String renderInlineFragment(String fragment, Mentions mentions) {
        var nested = new PlaceholderScope(fragment);
        String withTokens = replaceDiscordTokens(fragment, mentions, nested);
        return renderMarkdownAndRestore(withTokens, nested);
    }

    private static String renderMarkdownAndRestore(String markdown, PlaceholderScope tokens) {
        Node document = PARSER.parse(markdown);
        String html = stripSingleParagraphWrapper(RENDERER.render(document));
        return tokens.restoreSinglePass(html);
    }

    private static String replacePattern(String input, Pattern pattern,
                                         Function<Matcher, String> mapper,
                                         PlaceholderScope tokens) {
        Matcher matcher = pattern.matcher(input);
        var sb = new StringBuilder();
        while (matcher.find()) {
            String html = mapper.apply(matcher);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(tokens.register(html)));
        }
        matcher.appendTail(sb);
        return sb.toString();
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

    private static final class PlaceholderScope {
        private final String prefix;
        private final Pattern tokenPattern;
        private final List<String> values = new ArrayList<>();

        private PlaceholderScope(String source) {
            this.prefix = uniquePrefix(source);
            this.tokenPattern = Pattern.compile(Pattern.quote(prefix) + "([0-9]+)Z");
        }

        private String register(String html) {
            int index = values.size();
            values.add(html);
            return prefix + index + "Z";
        }

        private String restoreSinglePass(String html) {
            if (values.isEmpty()) {
                return html;
            }
            Matcher matcher = tokenPattern.matcher(html);
            var sb = new StringBuilder(html.length());
            while (matcher.find()) {
                int index = Integer.parseInt(matcher.group(1));
                String replacement = index >= 0 && index < values.size() ? values.get(index) : matcher.group(0);
                matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(sb);
            return sb.toString();
        }

        private static String uniquePrefix(String source) {
            byte[] bytes = new byte[8];
            String candidate;
            do {
                RANDOM.nextBytes(bytes);
                candidate = "TRPH" + HexFormat.of().formatHex(bytes) + "P";
            } while (source.contains(candidate));
            return candidate;
        }
    }
}
