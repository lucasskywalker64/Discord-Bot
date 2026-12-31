CREATE TABLE twitch_checkin_reward (
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    reward_id VARCHAR(64) NOT NULL,
    reward_title VARCHAR(255) NOT NULL,
    required_count INT NOT NULL CHECK (required_count >= 1),
    duration_days INT NOT NULL CHECK (duration_days >= 1),
    version INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (broadcaster_user_id, reward_id)
);

CREATE TABLE twitch_redemption_event (
    redemption_id VARCHAR(128) PRIMARY KEY,
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    reward_id VARCHAR(64) NOT NULL,
    twitch_user_id VARCHAR(20) NOT NULL,
    twitch_user_login VARCHAR(64),
    twitch_user_name VARCHAR(128) NOT NULL,
    reward_title VARCHAR(255) NOT NULL,
    redeemed_at TIMESTAMPTZ NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX twitch_redemption_event_broadcaster_reward
    ON twitch_redemption_event (broadcaster_user_id, reward_id, redeemed_at DESC);

CREATE TABLE twitch_redemption_count (
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    reward_id VARCHAR(64) NOT NULL,
    twitch_user_id VARCHAR(20) NOT NULL,
    redemption_count INT NOT NULL CHECK (redemption_count >= 1),
    last_user_login VARCHAR(64),
    last_user_name VARCHAR(128) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (broadcaster_user_id, reward_id, twitch_user_id)
);

CREATE TABLE twitch_chat_outbox (
    id UUID PRIMARY KEY,
    redemption_id VARCHAR(128) NOT NULL UNIQUE,
    account_id UUID NOT NULL REFERENCES dashboard_account(id) ON DELETE CASCADE,
    streamer_binding_id UUID NOT NULL,
    chat_assignment_id UUID NOT NULL,
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    message VARCHAR(500) NOT NULL,
    state VARCHAR(24) NOT NULL CHECK (state IN ('PENDING', 'SENT', 'CANCELLED', 'EXPIRED', 'FAILED')),
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    lease_until TIMESTAMPTZ,
    last_error VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX twitch_chat_outbox_pending
    ON twitch_chat_outbox (next_attempt_at)
    WHERE state = 'PENDING';

CREATE INDEX twitch_chat_outbox_binding
    ON twitch_chat_outbox (streamer_binding_id)
    WHERE state = 'PENDING';

CREATE INDEX twitch_chat_outbox_assignment
    ON twitch_chat_outbox (chat_assignment_id)
    WHERE state = 'PENDING';

CREATE INDEX twitch_chat_outbox_terminal_cleanup
    ON twitch_chat_outbox (updated_at)
    WHERE state <> 'PENDING';
