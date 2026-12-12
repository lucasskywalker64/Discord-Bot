-- Gateway membership now controls service independently of the retained enrollment.
UPDATE guild_claim SET state='ACTIVE' WHERE state='SUSPENDED';
ALTER TABLE guild_claim DROP CONSTRAINT guild_claim_state_check,
    ADD CONSTRAINT guild_claim_state_check CHECK (state IN ('ACTIVE','LEAVING','RESERVED'));
