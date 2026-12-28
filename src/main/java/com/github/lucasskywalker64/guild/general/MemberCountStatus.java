package com.github.lucasskywalker64.guild.general;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;

public record MemberCountStatus(
        State state,
        @Nullable Instant lastSyncedAt,
        @Nullable Integer lastMemberCount,
        @Nullable String failureReason
) {

    public static final String MISSING_CHANNEL_MESSAGE =
            "Configured voice channel no longer exists in Discord.";
    public static final String MISSING_PERMISSION_MESSAGE =
            "Bot lacks Manage Channels permission for the configured voice channel.";
    public static final String RATE_LIMITED_MESSAGE =
            "Discord rate-limited channel renames. Updates will retry automatically.";
    public static final String SYNC_FAILED_MESSAGE =
            "Discord rejected the channel rename. Updates will retry automatically.";

    public MemberCountStatus {
        Objects.requireNonNull(state, "state");
    }

    public static String formatChannelName(int memberCount) {
        return "Member count: " + memberCount;
    }

    public static MemberCountStatus unset() {
        return new MemberCountStatus(State.UNSET, null, null, null);
    }

    public static MemberCountStatus pending() {
        return new MemberCountStatus(State.PENDING, null, null, null);
    }

    public static MemberCountStatus active(Instant syncedAt, int memberCount) {
        return new MemberCountStatus(State.ACTIVE, Objects.requireNonNull(syncedAt, "syncedAt"), memberCount, null);
    }

    public static MemberCountStatus missingChannel(@Nullable Instant lastSyncedAt, @Nullable Integer lastMemberCount) {
        return new MemberCountStatus(State.MISSING_CHANNEL, lastSyncedAt, lastMemberCount, MISSING_CHANNEL_MESSAGE);
    }

    public static MemberCountStatus missingPermission(@Nullable Instant lastSyncedAt,
                                                      @Nullable Integer lastMemberCount) {
        return new MemberCountStatus(State.MISSING_PERMISSION, lastSyncedAt, lastMemberCount, MISSING_PERMISSION_MESSAGE);
    }

    public static MemberCountStatus rateLimited(@Nullable Instant lastSyncedAt, @Nullable Integer lastMemberCount) {
        return new MemberCountStatus(State.SYNC_FAILED, lastSyncedAt, lastMemberCount, RATE_LIMITED_MESSAGE);
    }

    public static MemberCountStatus syncFailed(@Nullable Instant lastSyncedAt, @Nullable Integer lastMemberCount) {
        return new MemberCountStatus(State.SYNC_FAILED, lastSyncedAt, lastMemberCount, SYNC_FAILED_MESSAGE);
    }

    public enum State {
        UNSET,
        PENDING,
        ACTIVE,
        MISSING_CHANNEL,
        MISSING_PERMISSION,
        SYNC_FAILED
    }
}
