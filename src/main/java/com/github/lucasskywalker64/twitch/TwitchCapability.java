package com.github.lucasskywalker64.twitch;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public enum TwitchCapability {
    CHANNEL_POINT_REDEMPTIONS(Role.STREAMER, "Channel point redemptions", List.of("channel:read:redemptions")),
    VIP_MANAGEMENT(Role.STREAMER, "VIP management", List.of("channel:manage:vips", "moderation:read")),
    RAID_SHOUTOUTS(Role.STREAMER, "Raid shoutouts", List.of("moderator:manage:shoutouts")),
    CHAT_READ(Role.STREAMER, "Chat-triggered shoutouts", List.of("user:read:chat", "user:bot")),
    CHAT_SEND(Role.CHAT, "Chat sending", List.of("user:write:chat"));

    private final Role role;
    private final String label;
    private final List<String> requiredScopes;

    TwitchCapability(Role role, String label, List<String> requiredScopes) {
        this.role = role;
        this.label = label;
        this.requiredScopes = List.copyOf(requiredScopes);
    }

    public Role role() {
        return role;
    }

    public String label() {
        return label;
    }

    public List<String> requiredScopes() {
        return requiredScopes;
    }

    public boolean isSatisfiedBy(Set<String> grantedScopes) {
        return grantedScopes.containsAll(requiredScopes);
    }

    public static List<TwitchCapability> streamerCapabilities() {
        return Arrays.stream(values()).filter(cap -> cap.role == Role.STREAMER).toList();
    }

    public static List<TwitchCapability> chatCapabilities() {
        return Arrays.stream(values()).filter(cap -> cap.role == Role.CHAT).toList();
    }

    public static List<TwitchCapability> streamerAndChatCapabilities() {
        return List.of(values());
    }

    public static List<String> primaryStreamerScopes() {
        return scopesFor(streamerCapabilities());
    }

    public static List<String> chatScopes() {
        return scopesFor(chatCapabilities());
    }

    public static List<String> combinedStreamerAndChatScopes() {
        return scopesFor(streamerAndChatCapabilities());
    }

    public static boolean allSatisfiedBy(Set<String> grantedScopes) {
        return allSatisfiedBy(streamerCapabilities(), grantedScopes);
    }

    public static boolean allSatisfiedBy(Collection<TwitchCapability> capabilities, Set<String> grantedScopes) {
        for (var capability : capabilities) {
            if (!capability.isSatisfiedBy(grantedScopes)) {
                return false;
            }
        }
        return true;
    }

    public static Set<String> parseScopes(String stored) {
        if (stored == null || stored.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(stored.trim().split("\\s+"))
                .filter(scope -> !scope.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public static String formatScopes(Collection<String> scopes) {
        return scopes.stream()
                .filter(scope -> scope != null && !scope.isBlank())
                .distinct()
                .sorted()
                .collect(Collectors.joining(" "));
    }

    private static List<String> scopesFor(Collection<TwitchCapability> capabilities) {
        var scopes = new LinkedHashSet<String>();
        for (var capability : capabilities) {
            scopes.addAll(capability.requiredScopes);
        }
        return List.copyOf(scopes);
    }

    public enum Role { STREAMER, CHAT }
}
