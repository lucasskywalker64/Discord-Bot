package com.github.lucasskywalker64.commands.twitch;

import com.github.lucasskywalker64.guild.twitch.TwitchNotificationConstants;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.FollowedChannelView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SettingsView;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TwitchListEmbedTest {

    @Test
    void twentyFiveMaxLengthFollowsFitWithinDiscord6000CharEmbedLimit() {
        String maxLogin = "a".repeat(25);
        String maxId = "9".repeat(20);
        String maxMessage = "m".repeat(TwitchNotificationConstants.MAX_MESSAGE_LENGTH);
        List<FollowedChannelView> follows = IntStream.range(0, TwitchNotificationConstants.MAX_FOLLOWED_CHANNELS_PER_GUILD)
                .mapToObj(i -> new FollowedChannelView(
                        maxId,
                        maxLogin,
                        "12345678901234567890",
                        true,
                        maxMessage,
                        "12345678901234567890",
                        true,
                        1,
                        SubscriptionSyncStatus.DISABLED,
                        null))
                .toList();
        var view = new SettingsView("12345678901234567890", UUID.randomUUID(), false,
                follows, List.of(), List.of(), List.of());

        var embed = TwitchList.buildEmbed(view);
        assertEquals(25, embed.getFields().size());
        assertTrue(embed.getLength() <= 6000, () -> "Embed length exceeded 6000: " + embed.getLength());
    }
}
