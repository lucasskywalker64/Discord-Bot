ALTER TABLE twitch_checkin_reward
    ADD COLUMN mode VARCHAR(8) NOT NULL DEFAULT 'CHECK_IN',
    ADD COLUMN mode_changed_at TIMESTAMPTZ,
    ALTER COLUMN required_count DROP NOT NULL,
    ALTER COLUMN duration_days DROP NOT NULL,
    ADD CONSTRAINT twitch_reward_tracking_settings CHECK (
        (mode = 'CHECK_IN' AND required_count IS NOT NULL AND duration_days IS NOT NULL)
        OR (mode = 'FIRST' AND required_count IS NULL AND duration_days IS NULL)
    );

UPDATE twitch_checkin_reward SET mode_changed_at = created_at;

-- A stale edit or removal must also fail after the same reward is removed and re-added.
CREATE SEQUENCE twitch_reward_config_version AS INTEGER;
SELECT setval('twitch_reward_config_version', COALESCE(MAX(version), 0) + 1, false)
FROM twitch_checkin_reward;

ALTER TABLE twitch_checkin_reward
    ALTER COLUMN mode_changed_at SET DEFAULT CURRENT_TIMESTAMP,
    ALTER COLUMN mode_changed_at SET NOT NULL,
    ALTER COLUMN version SET DEFAULT nextval('twitch_reward_config_version');
ALTER SEQUENCE twitch_reward_config_version OWNED BY twitch_checkin_reward.version;

CREATE INDEX twitch_redemption_count_ranking
    ON twitch_redemption_count (broadcaster_user_id, reward_id, redemption_count DESC);
