package com.github.lucasskywalker64.guild.ticket.transcript;

import org.jspecify.annotations.Nullable;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

import java.net.URI;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class TranscriptHtmlSanitizer {

    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern EMOJI_URL =
            Pattern.compile("^https://cdn\\.discordapp\\.com/emojis/[1-9][0-9]{0,19}\\.(png|gif)\\?size=48$");
    private static final Pattern TIMESTAMP_STYLE = Pattern.compile("^[tTdDfFR]$");

    private static final Set<String> LEGACY_SPAN_CLASSES = Set.of("mention", "spoiler", "small-text");
    private static final Set<String> MARKDOWN_SPAN_CLASSES = Set.of("mention", "spoiler", "small-text");

    private static final Safelist LEGACY_SAFELIST = baseSafelist();
    private static final Safelist RENDERED_MARKDOWN_SAFELIST = baseSafelist()
            .addTags("time", "img")
            .addAttributes("time", "datetime", "class", "data-style")
            .addAttributes("img", "src", "alt", "title", "class")
            .addProtocols("img", "src", "https");

    private TranscriptHtmlSanitizer() {
    }

    public static String sanitizeLegacyFragment(@Nullable String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        Document dirty = Jsoup.parseBodyFragment(html);
        Document clean = new Cleaner(LEGACY_SAFELIST).clean(dirty);
        clean.outputSettings().prettyPrint(false);
        hardenElements(clean, LEGACY_SPAN_CLASSES, false);
        return clean.body().html();
    }

    public static String sanitizeRenderedMarkdown(@Nullable String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        Document dirty = Jsoup.parseBodyFragment(html);
        Document clean = new Cleaner(RENDERED_MARKDOWN_SAFELIST).clean(dirty);
        clean.outputSettings().prettyPrint(false);
        hardenElements(clean, MARKDOWN_SPAN_CLASSES, true);
        return clean.body().html();
    }

    public static @Nullable String safeHttpUrl(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x1F || ch == 0x7F) {
                return null;
            }
        }
        try {
            var uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                return null;
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return null;
            }
            return uri.toASCIIString();
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    public static @Nullable String safeHexColor(@Nullable String color) {
        if (color == null) {
            return null;
        }
        String trimmed = color.strip();
        return HEX_COLOR.matcher(trimmed).matches() ? trimmed : null;
    }

    private static Safelist baseSafelist() {
        return new Safelist()
                .addTags("p", "br", "strong", "b", "em", "i", "u", "s", "del",
                        "code", "pre", "blockquote", "ul", "ol", "li", "a", "span",
                        "h1", "h2", "h3", "hr")
                .addAttributes("a", "href")
                .addProtocols("a", "href", "http", "https")
                .addAttributes("span", "class");
    }

    private static void hardenElements(Document doc, Set<String> allowedSpanClasses, boolean allowCustomEmojiAndTime) {
        for (Element anchor : doc.select("a")) {
            String safeHref = safeHttpUrl(anchor.attr("href"));
            if (safeHref == null) {
                anchor.unwrap();
            } else {
                anchor.attr("href", safeHref);
                anchor.attr("target", "_blank");
                anchor.attr("rel", "noopener noreferrer nofollow");
            }
        }

        for (Element span : doc.select("span")) {
            String filtered = filterClasses(span.attr("class"), allowedSpanClasses);
            if (filtered.isEmpty()) {
                span.removeAttr("class");
            } else {
                span.attr("class", filtered);
                if (filtered.contains("spoiler")) {
                    span.attr("tabindex", "0");
                    span.attr("role", "button");
                    span.attr("aria-label", "Reveal spoiler");
                }
            }
        }

        if (allowCustomEmojiAndTime) {
            for (Element img : doc.select("img")) {
                String src = img.attr("src");
                if (!"custom-emoji".equals(img.attr("class")) || !EMOJI_URL.matcher(src).matches()) {
                    img.remove();
                } else {
                    img.attr("loading", "lazy");
                }
            }
            for (Element time : doc.select("time")) {
                String filtered = filterClasses(time.attr("class"), Set.of("discord-timestamp"));
                if (filtered.isEmpty()) {
                    time.removeAttr("class");
                } else {
                    time.attr("class", filtered);
                }
                String style = time.attr("data-style");
                if (!style.isEmpty() && !TIMESTAMP_STYLE.matcher(style).matches()) {
                    time.removeAttr("data-style");
                }
            }
        }
    }

    private static String filterClasses(String rawClasses, Set<String> allowed) {
        if (rawClasses.isBlank()) {
            return "";
        }
        return Arrays.stream(rawClasses.trim().split("\\s+"))
                .filter(allowed::contains)
                .distinct()
                .collect(Collectors.joining(" "));
    }
}
