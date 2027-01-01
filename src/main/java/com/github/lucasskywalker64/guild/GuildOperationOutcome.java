package com.github.lucasskywalker64.guild;

import java.util.Objects;

public sealed interface GuildOperationOutcome<T> {
    static <T, U> GuildOperationOutcome<U> propagateFailure(GuildOperationOutcome<T> failure) {
        return switch (failure) {
            case GuildOperationOutcome.Success<T> _ -> throw new IllegalStateException("Expected failure outcome");
            case GuildOperationOutcome.ValidationFailed<T>(var code, var message) ->
                    new GuildOperationOutcome.ValidationFailed<>(code, message);
            case GuildOperationOutcome.Unauthenticated<T>(var code, var message) ->
                    new GuildOperationOutcome.Unauthenticated<>(code, message);
            case GuildOperationOutcome.Forbidden<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Forbidden<>(reason, code, message);
            case GuildOperationOutcome.Conflict<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Conflict<>(reason, code, message);
            case GuildOperationOutcome.Unavailable<T>(var reason, var code, var message) ->
                    new GuildOperationOutcome.Unavailable<>(reason, code, message);
        };
    }

    record Success<T>(T value) implements GuildOperationOutcome<T> {
        public Success {
            Objects.requireNonNull(value, "value");
        }
    }

    record ValidationFailed<T>(String code, String message) implements GuildOperationOutcome<T> {
        public ValidationFailed {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    record Unauthenticated<T>(String code, String message) implements GuildOperationOutcome<T> {
        public Unauthenticated {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    record Forbidden<T>(Reason reason, String code, String message) implements GuildOperationOutcome<T> {
        public Forbidden {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }

        public enum Reason {
            NOT_OWNER,
            NOT_ENROLLED,
            NOT_AUTHORIZED
        }
    }

    record Conflict<T>(Reason reason, String code, String message) implements GuildOperationOutcome<T> {
        public Conflict {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }

        public enum Reason {
            BOT_ABSENT,
            GUILD_NOT_ACTIVE,
            STALE_ENROLLMENT,
            STALE_SETTINGS,
            ALREADY_CONFIGURED,
            NOT_CONFIGURED,
            DISCORD_PERMISSION_DENIED
        }
    }

    record Unavailable<T>(Reason reason, String code, String message) implements GuildOperationOutcome<T> {
        public Unavailable {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }

        public enum Reason {
            STORAGE,
            DISCORD,
            TWITCH,
            YOUTUBE
        }
    }
}
