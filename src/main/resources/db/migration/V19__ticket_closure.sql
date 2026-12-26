ALTER TABLE ticket
    DROP CONSTRAINT ticket_status_check;

ALTER TABLE ticket
    ADD CONSTRAINT ticket_status_check
        CHECK (status IN ('CREATING', 'PENDING', 'OPEN', 'CLOSING', 'CLOSED'));

ALTER TABLE ticket
    ADD COLUMN closer_id VARCHAR(20),
    ADD COLUMN close_reason TEXT,
    ADD COLUMN close_prior_status TEXT CHECK (close_prior_status IS NULL OR close_prior_status IN ('PENDING', 'OPEN')),
    ADD COLUMN close_cutoff_at TIMESTAMPTZ,
    ADD COLUMN close_transcript_retained BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN close_log_attempted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN close_dm_attempted BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN close_channel_deleted_at TIMESTAMPTZ;

DROP INDEX ticket_guild_opener_active_idx;

CREATE INDEX ticket_guild_opener_active_idx ON ticket(guild_id, opener_id)
    WHERE status IN ('CREATING', 'PENDING', 'OPEN', 'CLOSING');

CREATE INDEX ticket_closing_in_flight_idx ON ticket(in_flight_until)
    WHERE status = 'CLOSING';
