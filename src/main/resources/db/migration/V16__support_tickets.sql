CREATE TABLE ticket_configuration (
    guild_id VARCHAR(20) PRIMARY KEY REFERENCES guild_configuration(guild_id) ON DELETE CASCADE,
    category_id VARCHAR(20) NOT NULL,
    support_role_id VARCHAR(20) NOT NULL,
    log_channel_id VARCHAR(20) NOT NULL,
    max_open_tickets_per_user INTEGER NOT NULL CHECK (max_open_tickets_per_user BETWEEN 1 AND 25),
    auto_close_after_hours INTEGER NOT NULL CHECK (auto_close_after_hours BETWEEN 1 AND 720),
    intro_message TEXT,
    panel_title VARCHAR(256),
    panel_description TEXT,
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1)
);

CREATE TABLE ticket_counter (
    guild_id VARCHAR(20) PRIMARY KEY,
    next_ticket_number INTEGER NOT NULL CHECK (next_ticket_number >= 1)
);

CREATE TABLE ticket (
    id UUID PRIMARY KEY,
    guild_id VARCHAR(20) NOT NULL,
    ticket_number INTEGER NOT NULL CHECK (ticket_number >= 1),
    opener_id VARCHAR(20) NOT NULL,
    channel_id VARCHAR(20),
    status TEXT NOT NULL CHECK (status IN ('CREATING', 'PENDING', 'OPEN', 'CLOSED')),
    correlation_id UUID NOT NULL UNIQUE,
    in_flight_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    first_reply_deadline_at TIMESTAMPTZ,
    opened_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    UNIQUE (guild_id, ticket_number),
    UNIQUE (channel_id)
);

CREATE INDEX ticket_guild_opener_idx ON ticket(guild_id, opener_id, ticket_number DESC);
CREATE INDEX ticket_guild_opener_active_idx ON ticket(guild_id, opener_id)
    WHERE status IN ('CREATING', 'PENDING', 'OPEN');
CREATE UNIQUE INDEX ticket_one_creating_per_opener ON ticket(guild_id, opener_id)
    WHERE status = 'CREATING';
