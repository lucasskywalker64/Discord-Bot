CREATE TABLE session_guild (
    session_id varchar(64) REFERENCES dashboard_session ON DELETE CASCADE,
    guild_id varchar(20),
    name text NOT NULL,
    PRIMARY KEY (session_id, guild_id)
);


CREATE TABLE guild_claim (
    guild_id varchar(20) PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES dashboard_account,
    enrollment uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    state text NOT NULL CHECK (state IN ('ACTIVE','SUSPENDED','LEAVING','RESERVED')),
    login_version bigint NOT NULL DEFAULT 0,
    deadline timestamptz,
    retry_at timestamptz,
    failures integer NOT NULL DEFAULT 0,
    problem text,
    CHECK ((state = 'RESERVED') = (deadline IS NOT NULL))
);
CREATE UNIQUE INDEX one_managed_guild ON guild_claim(account_id) WHERE state <> 'RESERVED';
CREATE UNIQUE INDEX one_reservation ON guild_claim(account_id) WHERE state = 'RESERVED';

INSERT INTO guild_claim(guild_id, account_id, state, login_version)
SELECT managed_guild_id, id, 'ACTIVE', discord_login_version
FROM dashboard_account WHERE managed_guild_id IS NOT NULL;
ALTER TABLE dashboard_account DROP COLUMN managed_guild_id;

CREATE TABLE guild_preparation (
    account_id uuid PRIMARY KEY REFERENCES dashboard_account,
    attempt uuid NOT NULL DEFAULT gen_random_uuid(),
    guild_id varchar(20) NOT NULL,
    login_version bigint NOT NULL,
    source uuid
);

CREATE TABLE guild_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at timestamptz NOT NULL,
    account_id uuid NOT NULL,
    discord_id varchar(20) NOT NULL,
    guild_id varchar(20) NOT NULL,
    destination varchar(20),
    action text NOT NULL,
    outcome text NOT NULL
);
CREATE INDEX guild_history ON guild_audit(account_id, id DESC);


CREATE TABLE guild_release (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    enrollment uuid NOT NULL,
    guild_id varchar(20) NOT NULL,
    requester uuid NOT NULL REFERENCES dashboard_account,
    requester_discord varchar(20) NOT NULL,
    login_version bigint NOT NULL,
    requested_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('PENDING','APPROVED','REJECTED','RELEASING','RESOLVED')),
    reviewer text,
    reason varchar(300),
    reviewed_at timestamptz
);
CREATE UNIQUE INDEX one_open_request ON guild_release(enrollment, requester, login_version)
    WHERE status IN ('PENDING','APPROVED','RELEASING');
