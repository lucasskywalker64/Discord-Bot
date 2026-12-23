package com.github.lucasskywalker64.guild.ticket;

import org.jspecify.annotations.Nullable;

import java.util.List;

public interface TicketStaffGateway {

    @Nullable String botUserId();

    boolean removeClaimButton();

    void postClaimNotice(String channelId, String claimerId);

    MemberResolution resolveAddTargets(List<String> userIds);

    RemoveTargetCheck checkRemoveTargets(String channelId, List<String> userIds);

    PermissionUpdateResult addParticipantOverrides(String channelId, List<String> userIds);

    PermissionUpdateResult removeParticipantOverrides(String channelId, List<String> userIds);

    sealed interface MemberResolution {
        record AllValid() implements MemberResolution {}

        record InvalidTargets(List<String> missingUserIds, List<String> botUserIds) implements MemberResolution {}

        record DiscordUnavailable() implements MemberResolution {}
    }

    sealed interface RemoveTargetCheck {
        record Valid() implements RemoveTargetCheck {}

        record ProtectedRoles(List<String> roleIds) implements RemoveTargetCheck {}

        record ChannelMissing() implements RemoveTargetCheck {}
    }

    sealed interface PermissionUpdateResult {
        record Updated() implements PermissionUpdateResult {}

        record ChannelMissing(List<String> confirmedUserIds) implements PermissionUpdateResult {}

        record MissingPermissions(List<String> confirmedUserIds) implements PermissionUpdateResult {}

        record Unavailable(List<String> confirmedUserIds) implements PermissionUpdateResult {}
    }
}
