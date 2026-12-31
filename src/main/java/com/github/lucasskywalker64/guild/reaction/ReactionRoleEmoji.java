package com.github.lucasskywalker64.guild.reaction;

import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ReactionRoleEmoji {

    public static final int MAX_EMOJI_LENGTH = 128;

    private static final Pattern CUSTOM_EMOJI_PATTERN =
            Pattern.compile("^<(a?):([A-Za-z0-9_]{1,64}):(\\d{1,20})>$");
    private static final int VARIATION_SELECTOR_16 = 0xFE0F;
    private static final int ZERO_WIDTH_JOINER = 0x200D;
    private static final int COMBINING_ENCLOSING_KEYCAP = 0x20E3;
    private static final int REGIONAL_INDICATOR_START = 0x1F1E6;
    private static final int REGIONAL_INDICATOR_END = 0x1F1FF;
    private static final int SKIN_TONE_START = 0x1F3FB;
    private static final int SKIN_TONE_END = 0x1F3FF;
    private static final int BLACK_FLAG = 0x1F3F4;
    private static final int TAG_START = 0xE0020;
    private static final int TAG_END = 0xE007E;
    private static final int CANCEL_TAG = 0xE007F;

    private ReactionRoleEmoji() {}

    public sealed interface Parsed {
        record Unicode(String value) implements Parsed {}

        record Custom(String id, String name, boolean animated) implements Parsed {}

        record Invalid() implements Parsed {}
    }

    public static Parsed parse(String raw) {
        if (raw == null) {
            return new Parsed.Invalid();
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_EMOJI_LENGTH) {
            return new Parsed.Invalid();
        }
        Matcher custom = CUSTOM_EMOJI_PATTERN.matcher(trimmed);
        if (custom.matches()) {
            return new Parsed.Custom(custom.group(3), custom.group(2), "a".equals(custom.group(1)));
        }
        if (isValidSingleUnicodeEmoji(trimmed)) {
            return new Parsed.Unicode(trimmed);
        }
        return new Parsed.Invalid();
    }

    public static String formatCustom(String id, String name, boolean animated) {
        return (animated ? "<a:" : "<:") + name + ":" + id + ">";
    }

    public static Optional<String> extractCustomId(String formatted) {
        if (formatted == null) {
            return Optional.empty();
        }
        Matcher matcher = CUSTOM_EMOJI_PATTERN.matcher(formatted.trim());
        return matcher.matches() ? Optional.of(matcher.group(3)) : Optional.empty();
    }

    public static String toReactionCode(String formatted) {
        Matcher matcher = CUSTOM_EMOJI_PATTERN.matcher(formatted.trim());
        if (matcher.matches()) {
            return matcher.group(2) + ":" + matcher.group(3);
        }
        return formatted.trim();
    }

    public static boolean matches(String storedEmoji, String candidateFormatted, @Nullable String candidateCustomId) {
        if (storedEmoji.equals(candidateFormatted)) {
            return true;
        }
        Optional<String> storedCustomId = extractCustomId(storedEmoji);
        String resolvedCandidateCustomId = candidateCustomId != null
                ? candidateCustomId
                : extractCustomId(candidateFormatted).orElse(null);
        if (storedCustomId.isPresent() || resolvedCandidateCustomId != null) {
            return storedCustomId.isPresent() && storedCustomId.get().equals(resolvedCandidateCustomId);
        }
        return stripVariationSelector16(storedEmoji).equals(stripVariationSelector16(candidateFormatted));
    }

    private static String stripVariationSelector16(String value) {
        return value.indexOf('\uFE0F') < 0 ? value : value.replace("\uFE0F", "");
    }

    private static boolean isValidSingleUnicodeEmoji(String input) {
        int[] codePoints = input.codePoints().toArray();
        if (codePoints.length == 0) {
            return false;
        }
        for (int cp : codePoints) {
            if (Character.isWhitespace(cp) || Character.isISOControl(cp)
                    || cp == '<' || cp == '>' || cp == ':') {
                return false;
            }
        }
        if (isKeycapSequence(codePoints)) {
            return true;
        }
        if (isRegionalIndicatorPair(codePoints)) {
            return true;
        }
        if (isFlagTagSequence(codePoints)) {
            return true;
        }
        return isStandardOrZwjSequence(codePoints);
    }

    private static boolean isKeycapSequence(int[] cps) {
        int first = cps[0];
        boolean keycapBase = (first >= '0' && first <= '9') || first == '#' || first == '*';
        if (!keycapBase) {
            return false;
        }
        if (cps.length == 2) {
            return cps[1] == COMBINING_ENCLOSING_KEYCAP;
        }
        return cps.length == 3 && cps[1] == VARIATION_SELECTOR_16 && cps[2] == COMBINING_ENCLOSING_KEYCAP;
    }

    private static boolean isRegionalIndicatorPair(int[] cps) {
        return cps.length == 2 && isRegionalIndicator(cps[0]) && isRegionalIndicator(cps[1]);
    }

    private static boolean isFlagTagSequence(int[] cps) {
        if (cps.length < 3 || cps.length > 32 || cps[0] != BLACK_FLAG || cps[cps.length - 1] != CANCEL_TAG) {
            return false;
        }
        for (int i = 1; i < cps.length - 1; i++) {
            if (cps[i] < TAG_START || cps[i] > TAG_END) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStandardOrZwjSequence(int[] cps) {
        int index = 0;
        while (true) {
            if (index >= cps.length || !isUnicodeEmojiBase(cps[index])) {
                return false;
            }
            index++;
            boolean seenVs16 = false;
            boolean seenModifier = false;
            while (index < cps.length) {
                int cp = cps[index];
                if (cp == VARIATION_SELECTOR_16 && !seenVs16) {
                    seenVs16 = true;
                    index++;
                } else if (isSkinToneModifier(cp) && !seenModifier) {
                    seenModifier = true;
                    index++;
                } else {
                    break;
                }
            }
            if (index == cps.length) {
                return true;
            }
            if (cps[index] != ZERO_WIDTH_JOINER) {
                return false;
            }
            index++;
        }
    }

    private static boolean isUnicodeEmojiBase(int cp) {
        if (cp <= 0x7F || isRegionalIndicator(cp) || isSkinToneModifier(cp)
                || cp == VARIATION_SELECTOR_16 || cp == ZERO_WIDTH_JOINER
                || cp == COMBINING_ENCLOSING_KEYCAP) {
            return false;
        }
        return Character.isExtendedPictographic(cp)
                || Character.isEmojiPresentation(cp)
                || Character.isEmoji(cp);
    }

    private static boolean isRegionalIndicator(int cp) {
        return cp >= REGIONAL_INDICATOR_START && cp <= REGIONAL_INDICATOR_END;
    }

    private static boolean isSkinToneModifier(int cp) {
        return cp >= SKIN_TONE_START && cp <= SKIN_TONE_END;
    }
}
