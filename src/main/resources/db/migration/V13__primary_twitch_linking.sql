ALTER TABLE installation_configuration
    ADD COLUMN twitch_oauth_verified_at TIMESTAMPTZ;

ALTER TABLE dashboard_account
    DROP COLUMN primary_twitch_id;

CREATE TABLE twitch_identity (
    twitch_user_id VARCHAR(20) PRIMARY KEY,
    login VARCHAR(64) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE twitch_grant (
    id UUID PRIMARY KEY,
    owner_type VARCHAR(16) NOT NULL CHECK (owner_type IN ('ACCOUNT', 'INSTALLATION')),
    account_id UUID REFERENCES dashboard_account(id) ON DELETE CASCADE,
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    twitch_client_id TEXT NOT NULL,
    access_token TEXT NOT NULL,
    refresh_token TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    scopes TEXT NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('ACTIVE', 'REAUTHORIZATION_REQUIRED')),
    status_reason VARCHAR(64),
    last_validated_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    CHECK ((owner_type = 'ACCOUNT' AND account_id IS NOT NULL)
        OR (owner_type = 'INSTALLATION' AND account_id IS NULL))
);

CREATE UNIQUE INDEX twitch_grant_account_identity
    ON twitch_grant (account_id, twitch_user_id)
    WHERE owner_type = 'ACCOUNT';

CREATE UNIQUE INDEX twitch_grant_installation_identity
    ON twitch_grant (twitch_user_id)
    WHERE owner_type = 'INSTALLATION';

REVOKE ALL ON twitch_grant FROM PUBLIC;

CREATE TABLE streamer_link (
    binding_id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES dashboard_account(id) ON DELETE CASCADE,
    twitch_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    grant_id UUID NOT NULL REFERENCES twitch_grant(id),
    state VARCHAR(24) NOT NULL CHECK (state IN ('ACTIVE', 'DEACTIVATING', 'PENDING_ACTIVATION', 'ACTIVATING')),
    operation VARCHAR(16) NOT NULL DEFAULT 'LINK' CHECK (operation IN ('LINK', 'REPLACE')),
    deadline TIMESTAMPTZ,
    retry_at TIMESTAMPTZ,
    failures INT NOT NULL DEFAULT 0,
    problem VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX one_current_streamer_link
    ON streamer_link (account_id)
    WHERE state IN ('ACTIVE', 'DEACTIVATING');

CREATE UNIQUE INDEX one_pending_streamer_link
    ON streamer_link (account_id)
    WHERE state IN ('PENDING_ACTIVATION', 'ACTIVATING');

CREATE UNIQUE INDEX unique_primary_twitch_user
    ON streamer_link (twitch_user_id);

CREATE TABLE twitch_audit (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    account_id UUID NOT NULL REFERENCES dashboard_account(id) ON DELETE CASCADE,
    discord_id VARCHAR(20) NOT NULL,
    twitch_user_id VARCHAR(20),
    previous_twitch_user_id VARCHAR(20),
    binding_id UUID,
    action VARCHAR(32) NOT NULL,
    outcome VARCHAR(32) NOT NULL
);

CREATE INDEX twitch_audit_account_history ON twitch_audit (account_id, id DESC);
