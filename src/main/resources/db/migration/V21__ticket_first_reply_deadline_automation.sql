ALTER TABLE ticket
    ADD COLUMN auto_close_paused BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE ticket t
SET auto_close_paused = TRUE
WHERE t.status = 'PENDING'
  AND EXISTS (
      SELECT 1
      FROM guild_audit ga
      WHERE ga.guild_id = t.guild_id
        AND ga.outcome = 'LEAVING'
        AND ga.occurred_at >= t.created_at
  );

CREATE INDEX ticket_pending_deadline_idx ON ticket(first_reply_deadline_at, created_at, id)
    WHERE status = 'PENDING' AND first_reply_deadline_at IS NOT NULL AND auto_close_paused = FALSE;
