CREATE TABLE ticket_transcript (
    ticket_id UUID PRIMARY KEY REFERENCES ticket(id) ON DELETE CASCADE,
    format_version INTEGER NOT NULL CHECK (format_version >= 1),
    channel_name VARCHAR(100) NOT NULL,
    message_count INTEGER NOT NULL CHECK (message_count >= 0),
    snapshot_json JSONB NOT NULL,
    captured_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE ticket_transcript_reader (
    ticket_id UUID NOT NULL REFERENCES ticket(id) ON DELETE CASCADE,
    user_id VARCHAR(20) NOT NULL,
    PRIMARY KEY (ticket_id, user_id)
);

CREATE TABLE transcript_reader_session (
    id VARCHAR(64) PRIMARY KEY,
    discord_id VARCHAR(20) NOT NULL,
    discord_username VARCHAR(64) NOT NULL,
    authenticated_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX transcript_reader_session_expiration ON transcript_reader_session (expires_at);
