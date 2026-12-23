package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TicketMemberParser {

    private static final Pattern SPLIT_PATTERN = Pattern.compile("[\\s,]+");
    private static final Pattern USER_TOKEN_PATTERN = Pattern.compile("^(?:<@!?([1-9]\\d{16,19})>|([1-9]\\d{16,19}))$");

    private TicketMemberParser() {}

    public static ParseResult parse(@Nullable String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return new ParseResult.Empty();
        }
        String[] tokens = SPLIT_PATTERN.split(rawInput.trim());
        LinkedHashSet<String> validIds = new LinkedHashSet<>();
        List<String> invalidTokens = new ArrayList<>();

        for (String token : tokens) {
            if (token.isEmpty()) {
                continue;
            }
            Matcher matcher = USER_TOKEN_PATTERN.matcher(token);
            if (!matcher.matches()) {
                invalidTokens.add(token);
                continue;
            }
            String id = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            try {
                Long.parseUnsignedLong(id);
                validIds.add(id);
            } catch (NumberFormatException _) {
                invalidTokens.add(token);
            }
        }

        if (!invalidTokens.isEmpty()) {
            return new ParseResult.Invalid(List.copyOf(invalidTokens));
        }
        if (validIds.isEmpty()) {
            return new ParseResult.Empty();
        }
        return new ParseResult.Valid(List.copyOf(validIds));
    }

    public sealed interface ParseResult {
        record Valid(List<String> userIds) implements ParseResult {}

        record Empty() implements ParseResult {}

        record Invalid(List<String> invalidTokens) implements ParseResult {}
    }
}
