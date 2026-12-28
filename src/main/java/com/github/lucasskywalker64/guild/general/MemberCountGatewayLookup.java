package com.github.lucasskywalker64.guild.general;

import org.jspecify.annotations.Nullable;

@FunctionalInterface
public interface MemberCountGatewayLookup {

    @Nullable MemberCountVoiceChannelGateway gatewayFor(String guildId);
}
