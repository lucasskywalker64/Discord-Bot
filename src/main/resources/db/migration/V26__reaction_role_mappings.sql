CREATE TABLE reaction_role_mapping (
    guild_id VARCHAR(20) NOT NULL REFERENCES guild_configuration(guild_id) ON DELETE CASCADE,
    role_id VARCHAR(20) NOT NULL,
    role_name VARCHAR(100) NOT NULL,
    channel_id VARCHAR(20) NOT NULL,
    message_id VARCHAR(20) NOT NULL,
    emoji VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (guild_id, role_id),
    UNIQUE (guild_id, channel_id, message_id, emoji)
);
