ALTER TABLE youtube_notification_source
    ADD COLUMN callback_id uuid,
    ADD COLUMN pending_action text NOT NULL DEFAULT 'SUBSCRIBE',
    ADD COLUMN renew_at timestamptz,
    ADD COLUMN failure_count integer NOT NULL DEFAULT 0,
    ADD COLUMN challenge_pending boolean NOT NULL DEFAULT false;

UPDATE youtube_notification_source
SET callback_id = id,
    pending_action = CASE
        WHEN verified_at IS NOT NULL AND lease_expires_at IS NOT NULL THEN 'NONE'
        ELSE 'SUBSCRIBE'
    END,
    renew_at = CASE
        WHEN verified_at IS NOT NULL AND lease_expires_at IS NOT NULL THEN
            lease_expires_at - LEAST(
                INTERVAL '24 hours',
                GREATEST(INTERVAL '1 second', (lease_expires_at - verified_at) * 0.2)
            )
        ELSE NULL
    END;

ALTER TABLE youtube_notification_source
    ALTER COLUMN callback_id SET NOT NULL,
    ADD CONSTRAINT youtube_notification_source_callback_id_key UNIQUE (callback_id),
    ADD CONSTRAINT youtube_notification_source_pending_action_check
        CHECK (pending_action IN ('NONE', 'SUBSCRIBE', 'RENEW', 'REBIND'));

DROP INDEX youtube_pending_subscription;

CREATE INDEX youtube_subscription_due
    ON youtube_notification_source (next_request_at)
    WHERE pending_action <> 'NONE';

CREATE INDEX youtube_subscription_renew_due
    ON youtube_notification_source (renew_at)
    WHERE pending_action = 'NONE' AND renew_at IS NOT NULL;

CREATE TABLE youtube_subscription_cleanup (
    callback_id uuid PRIMARY KEY,
    youtube_channel_id varchar(24) NOT NULL,
    callback_url text NOT NULL,
    expires_at timestamptz NOT NULL,
    requested_at timestamptz,
    next_request_at timestamptz NOT NULL,
    failure_count integer NOT NULL DEFAULT 0,
    challenge_pending boolean NOT NULL DEFAULT false,
    last_error text
);

CREATE INDEX youtube_cleanup_due
    ON youtube_subscription_cleanup (next_request_at);
