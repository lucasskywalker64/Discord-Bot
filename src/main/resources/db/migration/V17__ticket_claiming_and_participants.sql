ALTER TABLE ticket
    ADD COLUMN claimer_id VARCHAR(20),
    ADD COLUMN claimed_at TIMESTAMPTZ,
    ADD CONSTRAINT ticket_claim_fields_consistent CHECK ((claimer_id IS NULL) = (claimed_at IS NULL));

CREATE TABLE ticket_participant (
    ticket_id UUID NOT NULL REFERENCES ticket(id) ON DELETE CASCADE,
    user_id VARCHAR(20) NOT NULL,
    added_by_id VARCHAR(20) NOT NULL,
    added_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (ticket_id, user_id)
);
