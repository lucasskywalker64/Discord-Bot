package com.github.lucasskywalker64.twitch.checkin;

import com.github.lucasskywalker64.guild.GuildActor;
import com.github.lucasskywalker64.guild.twitch.TwitchNotificationOperations.SubscriptionSyncStatus;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class CheckInRewardOperations {

    private CheckInRewardOperations() {
    }

    public record ListQuery(GuildActor actor, String guildId) {
        public ListQuery {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
        }
    }

    public record AddCommand(
            GuildActor actor,
            String guildId,
            UUID expectedEnrollment,
            UUID expectedStreamerBindingId,
            String rewardId,
            TrackingMode mode,
            @Nullable Boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays
    ) {
        public AddCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(rewardId, "rewardId");
            Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
            Objects.requireNonNull(expectedStreamerBindingId, "expectedStreamerBindingId");
            Objects.requireNonNull(mode, "mode");
        }
    }

    public record EditCommand(
            GuildActor actor,
            String guildId,
            UUID expectedEnrollment,
            UUID expectedStreamerBindingId,
            String rewardId,
            int expectedVersion,
            TrackingMode mode,
            @Nullable Boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays
    ) {
        public EditCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(rewardId, "rewardId");
            Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
            Objects.requireNonNull(expectedStreamerBindingId, "expectedStreamerBindingId");
            Objects.requireNonNull(mode, "mode");
        }
    }

    public record RemoveCommand(
            GuildActor actor,
            String guildId,
            UUID expectedEnrollment,
            UUID expectedStreamerBindingId,
            String rewardId,
            int expectedVersion
    ) {
        public RemoveCommand {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(rewardId, "rewardId");
            Objects.requireNonNull(expectedEnrollment, "expectedEnrollment");
            Objects.requireNonNull(expectedStreamerBindingId, "expectedStreamerBindingId");
        }
    }

    public enum TrackingMode {
        FIRST,
        CHECK_IN
    }

    public enum StreamerState {
        NONE,
        TRANSITIONING,
        ACTIVE
    }

    public enum ChatStatus {
        READY,
        NOT_CONFIGURED,
        DISABLED_BY_ADMIN,
        REAUTHORIZATION_REQUIRED,
        TWITCH_DISABLED
    }

    public enum CatalogStatus {
        AVAILABLE,
        NOT_AFFILIATE,
        REAUTHORIZATION_REQUIRED,
        TWITCH_DISABLED,
        UNAVAILABLE,
        NO_STREAMER
    }

    public enum VipStatus {
        READY,
        CAPABILITY_MISSING,
        REAUTHORIZATION_REQUIRED,
        RETRYING,
        FAILED,
        TWITCH_DISABLED,
        NO_STREAMER
    }

    public record VipStatusView(
            VipStatus status,
            @Nullable String detail,
            int activeManagedVipCount,
            int pendingGrantRetries,
            int pendingExpirationRetries,
            @Nullable String lastFailureCode,
            @Nullable String lastFailureMessage,
            @Nullable Instant lastFailureAt
    ) {
        public VipStatusView {
            Objects.requireNonNull(status, "status");
        }
    }

    public record StreamerSummary(
            UUID bindingId,
            String twitchUserId,
            String login,
            boolean reauthorizationRequired,
            @Nullable String reauthorizationReason,
            boolean redemptionsCapabilityReady,
            boolean vipManagementCapabilityReady
    ) {}

    public record AvailableRewardView(
            String rewardId,
            String title,
            int cost,
            boolean enabled,
            boolean paused,
            boolean configured
    ) {}

    public record ConfiguredRewardView(
            String rewardId,
            String title,
            TrackingMode mode,
            boolean vipEnabled,
            @Nullable Integer requiredCount,
            @Nullable Integer durationDays,
            int version,
            boolean missingOnTwitch,
            boolean twitchEnabled,
            boolean twitchPaused
    ) {}

    public record SettingsView(
            String guildId,
            UUID enrollment,
            boolean twitchEnabled,
            StreamerState streamerState,
            @Nullable StreamerSummary streamer,
            ChatStatus chatStatus,
            @Nullable String chatDetail,
            SubscriptionSyncStatus eventSubStatus,
            @Nullable String eventSubError,
            CatalogStatus catalogStatus,
            @Nullable String catalogMessage,
            VipStatusView vipStatus,
            List<AvailableRewardView> availableRewards,
            List<ConfiguredRewardView> configuredRewards
    ) {
        public SettingsView {
            Objects.requireNonNull(guildId, "guildId");
            Objects.requireNonNull(enrollment, "enrollment");
            Objects.requireNonNull(streamerState, "streamerState");
            Objects.requireNonNull(chatStatus, "chatStatus");
            Objects.requireNonNull(eventSubStatus, "eventSubStatus");
            Objects.requireNonNull(catalogStatus, "catalogStatus");
            Objects.requireNonNull(vipStatus, "vipStatus");
            availableRewards = List.copyOf(availableRewards);
            configuredRewards = List.copyOf(configuredRewards);
        }
    }
}
