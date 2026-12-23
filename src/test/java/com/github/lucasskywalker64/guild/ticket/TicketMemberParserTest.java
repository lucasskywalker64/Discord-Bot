package com.github.lucasskywalker64.guild.ticket;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class TicketMemberParserTest {

    @Test
    void parsesMentionsNicknameMentionsAndRawIdsWithDeduplicationInOrder() {
        String input = " <@10000000000000001>, <@!200000000000000002>\n"
                + "3000000000000000003   10000000000000001,18446744073709551615, <@200000000000000002> ";

        var result = assertInstanceOf(TicketMemberParser.ParseResult.Valid.class, TicketMemberParser.parse(input));
        assertEquals(List.of(
                "10000000000000001",
                "200000000000000002",
                "3000000000000000003",
                "18446744073709551615"
        ), result.userIds());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", ",,,", " , \n , "})
    void rejectsEmptyInput(String input) {
        assertInstanceOf(TicketMemberParser.ParseResult.Empty.class, TicketMemberParser.parse(input));
    }

    @Test
    void rejectsUnrecognizedOverflowAndNonCanonicalPaddedTokensAllOrNothing() {
        String input = "<@100000000000000001> alice <@&500000000000000001> <#600000000000000001> "
                + "1234567890123456 123456789012345678901 99999999999999999999 "
                + "0123456789012345678 00000000000000001 <@0123456789012345678>";

        var result = assertInstanceOf(TicketMemberParser.ParseResult.Invalid.class, TicketMemberParser.parse(input));
        assertEquals(List.of(
                "alice",
                "<@&500000000000000001>",
                "<#600000000000000001>",
                "1234567890123456",
                "123456789012345678901",
                "99999999999999999999",
                "0123456789012345678",
                "00000000000000001",
                "<@0123456789012345678>"
        ), result.invalidTokens());
    }
}
