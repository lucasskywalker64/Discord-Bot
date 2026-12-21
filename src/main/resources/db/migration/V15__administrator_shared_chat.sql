ALTER TABLE chat_assignment
    DROP CONSTRAINT chat_assignment_mode_check,
    ADD CONSTRAINT chat_assignment_mode_check CHECK (mode IN ('STREAMER', 'PRIVATE', 'SHARED'));

CREATE TABLE shared_chat_account (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    grant_id UUID NOT NULL REFERENCES twitch_grant(id),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL
);

REVOKE ALL ON shared_chat_account FROM PUBLIC;

CREATE TABLE shared_chat_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    actor_type VARCHAR(16) NOT NULL CHECK (actor_type IN ('ADMIN', 'SYSTEM')),
    actor_username VARCHAR(64),
    twitch_user_id VARCHAR(20),
    previous_twitch_user_id VARCHAR(20),
    grant_id UUID,
    affected_consumers INT NOT NULL DEFAULT 0,
    action VARCHAR(32) NOT NULL,
    outcome VARCHAR(32) NOT NULL
);

CREATE INDEX shared_chat_audit_history ON shared_chat_audit (id DESC);
