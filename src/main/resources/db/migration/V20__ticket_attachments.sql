CREATE TABLE ticket_attachment (
    ticket_id UUID NOT NULL REFERENCES ticket(id) ON DELETE CASCADE,
    attachment_id VARCHAR(20) NOT NULL,
    message_id VARCHAR(20),
    original_file_name TEXT NOT NULL,
    content_type VARCHAR(255),
    advertised_size BIGINT NOT NULL CHECK (advertised_size >= 0),
    stored_size BIGINT CHECK (stored_size IS NULL OR stored_size >= 0),
    status TEXT NOT NULL CHECK (status IN ('ARCHIVED', 'FAILED', 'SKIPPED')),
    object_key TEXT,
    failure_reason TEXT,
    recorded_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (ticket_id, attachment_id),
    CONSTRAINT ticket_attachment_object_key_check CHECK (
        (status = 'ARCHIVED' AND object_key IS NOT NULL AND length(btrim(object_key)) > 0)
        OR (status <> 'ARCHIVED' AND object_key IS NULL)
    )
);

ALTER TABLE ticket
    ADD COLUMN close_attachments_attempted BOOLEAN NOT NULL DEFAULT FALSE;
