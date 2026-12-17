package com.github.lucasskywalker64.twitch;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

public enum TwitchCapability {
    CHANNEL_POINT_REDEMPTIONS("Channel point redemptions", List.of("channel:read:redemptions")),
    VIP_MANAGEMENT("VIP management", List.of("channel:manage:vips", "moderation:read")),
    RAID_SHOUTOUTS("Raid shoutouts", List.of("moderator:manage:shoutouts"));

    private final String label;
    private final List<String> requiredScopes;

    TwitchCapability(String label, List<String> requiredScopes) {
        this.label = label;
        this.requiredScopes = List.copyOf(requiredScopes);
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

    public static List<String> primaryStreamerScopes() {
        var scopes = new LinkedHashSet<String>();
        for (var capability : values()) {
            scopes.addAll(capability.requiredScopes);
        }
        return List.copyOf(scopes);
    }

    public static boolean allSatisfiedBy(Set<String> grantedScopes) {
        for (var capability : values()) {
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
}
