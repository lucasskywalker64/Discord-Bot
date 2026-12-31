package com.github.lucasskywalker64.guild.reaction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReactionRoleEmojiAndTargetTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "👍",
            "👍🏽",
            "❤️",
            "❤",
            "1️⃣",
            "#️⃣",
            "🇺🇸",
            "👨‍👩‍👧‍👦",
            "🏳️‍🌈",
            "🏴󠁧󠁢󠁳󠁣󠁴󠁿",
            "©️",
            "⭐"
    })
    void parsesValidSingleUnicodeEmojis(String emoji) {
        var parsed = ReactionRoleEmoji.parse(emoji);
        var unicode = assertInstanceOf(ReactionRoleEmoji.Parsed.Unicode.class, parsed);
        assertEquals(emoji, unicode.value());
        assertEquals(emoji, ReactionRoleEmoji.toReactionCode(emoji));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "hello",
            "a",
            "1",
            "#",
            ":thumbsup:",
            "👍🔥",
            "👍 hello",
            "🇺🇸🇬🇧",
            "🏽",
            "👍\u200D",
            "<:bad>",
            "<:foo:notanumber>",
            "<x:foo:123456789012345678>"
    })
    void rejectsInvalidEmojiInputs(String invalid) {
        assertInstanceOf(ReactionRoleEmoji.Parsed.Invalid.class, ReactionRoleEmoji.parse(invalid));
    }

    @Test
    void parsesAndFormatsStaticAndAnimatedCustomEmojis() {
        var staticParsed = assertInstanceOf(ReactionRoleEmoji.Parsed.Custom.class,
                ReactionRoleEmoji.parse("<:party_blob:123456789012345678>"));
        assertEquals("123456789012345678", staticParsed.id());
        assertEquals("party_blob", staticParsed.name());
        assertEquals("<:party_blob:123456789012345678>",
                ReactionRoleEmoji.formatCustom(staticParsed.id(), staticParsed.name(), false));
        assertEquals("party_blob:123456789012345678",
                ReactionRoleEmoji.toReactionCode("<:party_blob:123456789012345678>"));
        assertEquals("123456789012345678",
                ReactionRoleEmoji.extractCustomId("<:party_blob:123456789012345678>").orElseThrow());

        var animatedParsed = assertInstanceOf(ReactionRoleEmoji.Parsed.Custom.class,
                ReactionRoleEmoji.parse("<a:spin:987654321098765432>"));
        assertTrue(animatedParsed.animated());
        assertEquals("<a:spin:987654321098765432>",
                ReactionRoleEmoji.formatCustom(animatedParsed.id(), animatedParsed.name(), true));
        assertEquals("spin:987654321098765432",
                ReactionRoleEmoji.toReactionCode("<a:spin:987654321098765432>"));
    }

    @Test
    void resolvesRawMessageIdAndDiscordMessageLinksWithConsistencyChecks() {
        var raw = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Valid.class,
                ReactionRoleMessageTarget.resolve("111", "222", "333"));
        assertEquals("222", raw.channelId());
        assertEquals("333", raw.messageId());

        var link = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Valid.class,
                ReactionRoleMessageTarget.resolve("111", "222", "https://discord.com/channels/111/222/333"));
        assertEquals("222", link.channelId());
        assertEquals("333", link.messageId());

        var canaryLinkNoChannel = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Valid.class,
                ReactionRoleMessageTarget.resolve("111", null, "https://canary.discord.com/channels/111/222/333/"));
        assertEquals("222", canaryLinkNoChannel.channelId());
        assertEquals("333", canaryLinkNoChannel.messageId());

        var crossGuild = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Error.class,
                ReactionRoleMessageTarget.resolve("111", "222", "https://discord.com/channels/999/222/333"));
        assertEquals("cross_guild_message_link", crossGuild.code());

        var mismatchChannel = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Error.class,
                ReactionRoleMessageTarget.resolve("111", "222", "https://discord.com/channels/111/444/333"));
        assertEquals("message_link_channel_mismatch", mismatchChannel.code());

        var badInput = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Error.class,
                ReactionRoleMessageTarget.resolve("111", "222", "https://example.com/channels/111/222/333"));
        assertEquals("invalid_message_id", badInput.code());

        var foreignChannel = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Error.class,
                ReactionRoleMessageTarget.resolve("111", "foreign:9001", "333"));
        assertEquals("invalid_channel", foreignChannel.code());

        var nonNumericChannel = assertInstanceOf(ReactionRoleMessageTarget.Resolution.Error.class,
                ReactionRoleMessageTarget.resolve("111", "abc", "333"));
        assertEquals("invalid_channel", nonNumericChannel.code());
    }

    @Test
    void matchesUnicodeVariationSelectorsAndRenamedCustomEmojiIds() {
        assertTrue(ReactionRoleEmoji.matches("❤️", "❤", null));
        assertTrue(ReactionRoleEmoji.matches("❤", "❤️", null));
        assertTrue(ReactionRoleEmoji.matches("<:old_name:555555555555555555>",
                "<:new_name:555555555555555555>", "555555555555555555"));
        assertFalse(ReactionRoleEmoji.matches("<:wave:555555555555555555>",
                "<:wave:555555555555555556>", "555555555555555556"));
        assertFalse(ReactionRoleEmoji.matches("👍", "🔥", null));
    }
}
