CREATE TABLE chat_assignment (
    assignment_id UUID PRIMARY KEY,
    account_id UUID NOT NULL UNIQUE REFERENCES dashboard_account(id) ON DELETE CASCADE,
    streamer_binding_id UUID NOT NULL REFERENCES streamer_link(binding_id),
    mode VARCHAR(16) NOT NULL CHECK (mode IN ('STREAMER', 'PRIVATE')),
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    grant_id UUID NOT NULL REFERENCES twitch_grant(id),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX chat_assignment_grant_id ON chat_assignment (grant_id);
CREATE INDEX chat_assignment_streamer_binding ON chat_assignment (streamer_binding_id);
