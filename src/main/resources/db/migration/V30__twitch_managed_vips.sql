ALTER TABLE twitch_checkin_reward
    ADD COLUMN vip_enabled BOOLEAN NOT NULL DEFAULT TRUE;

UPDATE twitch_checkin_reward
SET vip_enabled = FALSE
WHERE mode = 'FIRST';

CREATE TABLE twitch_managed_vip (
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    twitch_user_id VARCHAR(20) NOT NULL,
    twitch_user_name VARCHAR(128) NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'REMOVING')),
    granted_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    version INT NOT NULL DEFAULT 1,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    lease_until TIMESTAMPTZ,
    failure_code VARCHAR(64),
    last_error VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (broadcaster_user_id, twitch_user_id)
);

CREATE INDEX twitch_managed_vip_expiry
    ON twitch_managed_vip (expires_at, next_attempt_at)
    WHERE state IN ('ACTIVE', 'REMOVING');

CREATE TABLE twitch_vip_grant_task (
    redemption_id VARCHAR(128) PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES dashboard_account(id) ON DELETE CASCADE,
    streamer_binding_id UUID NOT NULL,
    chat_assignment_id UUID,
    broadcaster_user_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id),
    reward_id VARCHAR(64) NOT NULL,
    reward_title VARCHAR(255) NOT NULL,
    twitch_user_id VARCHAR(20) NOT NULL,
    twitch_user_name VARCHAR(128) NOT NULL,
    redemption_count INT NOT NULL CHECK (redemption_count >= 1),
    duration_days INT NOT NULL CHECK (duration_days >= 1),
    state VARCHAR(24) NOT NULL CHECK (state IN ('PENDING', 'UNCERTAIN_GRANT', 'COMPLETED', 'SKIPPED', 'FAILED', 'CANCELLED')),
    precheck_not_vip BOOLEAN NOT NULL DEFAULT FALSE,
    precheck_checked_at TIMESTAMPTZ,
    chat_reply_enqueued BOOLEAN NOT NULL DEFAULT FALSE,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    lease_until TIMESTAMPTZ,
    failure_code VARCHAR(64),
    last_error VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX twitch_vip_grant_task_due
    ON twitch_vip_grant_task (next_attempt_at, created_at)
    WHERE state IN ('PENDING', 'UNCERTAIN_GRANT');

CREATE INDEX twitch_vip_grant_task_subject
    ON twitch_vip_grant_task (broadcaster_user_id, twitch_user_id)
    WHERE state IN ('PENDING', 'UNCERTAIN_GRANT');

CREATE INDEX twitch_vip_grant_task_binding
    ON twitch_vip_grant_task (streamer_binding_id)
    WHERE state IN ('PENDING', 'UNCERTAIN_GRANT');

CREATE INDEX twitch_vip_grant_task_cleanup
    ON twitch_vip_grant_task (updated_at)
    WHERE state NOT IN ('PENDING', 'UNCERTAIN_GRANT');

CREATE TABLE twitch_vip_broadcaster_status (
    broadcaster_user_id VARCHAR(20) PRIMARY KEY REFERENCES twitch_identity(twitch_user_id),
    reconcile_requested_at TIMESTAMPTZ,
    reconcile_retry_at TIMESTAMPTZ,
    reconcile_attempts INT NOT NULL DEFAULT 0,
    last_reconciled_at TIMESTAMPTZ,
    last_failure_code VARCHAR(64),
    last_failure_message VARCHAR(255),
    last_failure_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX twitch_vip_broadcaster_reconcile_due
    ON twitch_vip_broadcaster_status (reconcile_retry_at)
    WHERE reconcile_requested_at IS NOT NULL;
