ALTER TABLE installation_configuration
    ADD COLUMN twitch_eventsub_secret TEXT;

ALTER TABLE twitch_identity
    ADD COLUMN last_offline_at TIMESTAMPTZ;

CREATE TABLE twitch_eventsub_message (
    message_id VARCHAR(128) PRIMARY KEY,
    received_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX twitch_eventsub_message_expiry ON twitch_eventsub_message (expires_at);

CREATE TABLE twitch_eventsub_subscription (
    id UUID PRIMARY KEY,
    subscription_type VARCHAR(64) NOT NULL,
    subscription_version VARCHAR(16) NOT NULL,
    condition_key VARCHAR(255) NOT NULL,
    condition_json TEXT NOT NULL,
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    remote_subscription_id VARCHAR(64),
    twitch_client_id TEXT,
    callback_url TEXT,
    state VARCHAR(32) NOT NULL CHECK (state IN ('PENDING', 'ENABLED', 'FAILED', 'REVOKED', 'DELETING')),
    desired BOOLEAN NOT NULL DEFAULT TRUE,
    last_error VARCHAR(255),
    failures INT NOT NULL DEFAULT 0,
    retry_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (subscription_type, condition_key)
);

CREATE INDEX twitch_eventsub_subscription_work
    ON twitch_eventsub_subscription (state, retry_at);

CREATE INDEX twitch_eventsub_subscription_broadcaster
    ON twitch_eventsub_subscription (broadcaster_user_id);

CREATE TABLE twitch_notification_source (
    guild_id VARCHAR(20) NOT NULL REFERENCES guild_configuration(guild_id) ON DELETE CASCADE,
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    channel_id VARCHAR(20) NOT NULL,
    message VARCHAR(1000) NOT NULL,
    role_id VARCHAR(20),
    version INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (guild_id, twitch_user_id)
);

CREATE INDEX twitch_notification_source_broadcaster
    ON twitch_notification_source (twitch_user_id);

CREATE TABLE twitch_stream_announcement (
    id UUID PRIMARY KEY,
    guild_id VARCHAR(20) NOT NULL,
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    stream_id VARCHAR(64) NOT NULL,
    channel_id VARCHAR(20) NOT NULL,
    message_text VARCHAR(1000) NOT NULL,
    role_id VARCHAR(20),
    broadcaster_login VARCHAR(64) NOT NULL,
    broadcaster_name VARCHAR(128) NOT NULL,
    stream_started_at TIMESTAMPTZ NOT NULL,
    stream_title TEXT,
    game_name TEXT,
    game_box_art_url TEXT,
    profile_image_url TEXT,
    thumbnail_url_template TEXT,
    enrichment_attempts INT NOT NULL DEFAULT 0,
    state VARCHAR(32) NOT NULL CHECK (
        state IN ('PENDING_SEND', 'LIVE', 'OFFLINE_PENDING', 'COMPLETED', 'CANCELLED', 'EXPIRED', 'UNVERIFIED', 'FAILED')
    ),
    discord_message_id VARCHAR(20),
    send_attempt_started_at TIMESTAMPTZ,
    send_ambiguous BOOLEAN NOT NULL DEFAULT FALSE,
    thumbnail_refresh_at TIMESTAMPTZ,
    thumbnail_refreshed BOOLEAN NOT NULL DEFAULT FALSE,
    offline_at TIMESTAMPTZ,
    vod_check_attempts INT NOT NULL DEFAULT 0,
    vod_next_check_at TIMESTAMPTZ,
    retry_at TIMESTAMPTZ,
    failures INT NOT NULL DEFAULT 0,
    last_error VARCHAR(255),
    lease_until TIMESTAMPTZ,
    superseded BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (guild_id, twitch_user_id, stream_id)
);

CREATE INDEX twitch_stream_announcement_pending
    ON twitch_stream_announcement (state, retry_at)
    WHERE state = 'PENDING_SEND';

CREATE INDEX twitch_stream_announcement_refresh
    ON twitch_stream_announcement (thumbnail_refresh_at)
    WHERE state = 'LIVE' AND NOT thumbnail_refreshed AND NOT superseded AND thumbnail_refresh_at IS NOT NULL;

CREATE INDEX twitch_stream_announcement_vod
    ON twitch_stream_announcement (vod_next_check_at)
    WHERE state = 'OFFLINE_PENDING';

CREATE INDEX twitch_stream_announcement_latest
    ON twitch_stream_announcement (guild_id, twitch_user_id, stream_started_at DESC);
