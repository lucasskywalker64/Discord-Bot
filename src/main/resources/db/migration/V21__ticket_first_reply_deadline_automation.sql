ALTER TABLE ticket
    ADD COLUMN auto_close_paused BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX ticket_pending_deadline_idx ON ticket(first_reply_deadline_at, created_at, id)
    WHERE status = 'PENDING' AND first_reply_deadline_at IS NOT NULL AND auto_close_paused = FALSE;
