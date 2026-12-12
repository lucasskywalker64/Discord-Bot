ALTER TABLE guild_claim
    ADD COLUMN application_id text,
    ADD COLUMN verified_owner varchar(20),
    ADD COLUMN verification bigint NOT NULL DEFAULT 0;

UPDATE guild_claim SET application_id = (SELECT discord_client_id FROM installation_configuration WHERE id=1);

UPDATE guild_claim c SET verified_owner = a.discord_id
FROM dashboard_account a
WHERE c.account_id = a.id AND c.state = 'RESERVED' AND c.login_version = a.discord_login_version;
