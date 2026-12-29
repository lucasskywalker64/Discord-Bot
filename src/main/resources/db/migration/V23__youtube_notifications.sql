ALTER TABLE installation_configuration ADD COLUMN youtube_api_key text;

CREATE SEQUENCE youtube_source_version AS integer;

CREATE TABLE youtube_notification_source (
    id uuid PRIMARY KEY,
    guild_id varchar(20) NOT NULL REFERENCES guild_configuration(guild_id) ON DELETE CASCADE,
    enrollment uuid NOT NULL REFERENCES guild_claim(enrollment) ON DELETE CASCADE,
    youtube_channel_id varchar(24) NOT NULL,
    source_name text NOT NULL,
    destination_id varchar(20) NOT NULL,
    message text NOT NULL,
    role_id varchar(20) NOT NULL,
    version integer NOT NULL DEFAULT nextval('youtube_source_version'),
    callback_url text NOT NULL,
    signing_secret text NOT NULL,
    requested_at timestamptz,
    next_request_at timestamptz NOT NULL,
    verified_at timestamptz,
    lease_expires_at timestamptz,
    subscription_error text,
    UNIQUE (guild_id, youtube_channel_id)
);

CREATE INDEX youtube_pending_subscription ON youtube_notification_source(next_request_at)
    WHERE verified_at IS NULL;

CREATE TABLE youtube_delivery (
    enrollment uuid NOT NULL REFERENCES guild_claim(enrollment) ON DELETE CASCADE,
    youtube_channel_id varchar(24) NOT NULL,
    video_id varchar(11) NOT NULL,
    source_id uuid NOT NULL,
    phase text NOT NULL CHECK (phase IN ('CHECK', 'WATCH', 'SENDING', 'SENT', 'WAIT_WEBHOOK', 'UNCERTAIN', 'FAILED')),
    next_at timestamptz NOT NULL,
    watch_until timestamptz,
    attempt_id uuid,
    send_failures integer NOT NULL DEFAULT 0,
    send_started_at timestamptz,
    discord_channel_id varchar(20),
    discord_message_id varchar(20),
    PRIMARY KEY (enrollment, youtube_channel_id, video_id),
    UNIQUE (source_id, video_id)
);

CREATE INDEX youtube_delivery_due ON youtube_delivery(next_at) WHERE phase IN ('CHECK', 'WATCH', 'SENDING');
