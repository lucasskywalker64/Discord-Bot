package com.github.lucasskywalker64.guild.general;

import com.github.lucasskywalker64.guild.GuildDirectory;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record GeneralSettingsView(
        String guildId,
        UUID enrollment,
        @Nullable String memberCountChannelId,
        boolean memberCountChannelMissing,
        List<GuildDirectory.VoiceChannel> voiceChannels,
        MemberCountStatus memberCountStatus,
        @Nullable String previousMemberCountChannelId
) {
    public GeneralSettingsView {
        Objects.requireNonNull(guildId, "guildId");
        Objects.requireNonNull(enrollment, "enrollment");
        Objects.requireNonNull(memberCountStatus, "memberCountStatus");
        voiceChannels = List.copyOf(voiceChannels);
    }
}
