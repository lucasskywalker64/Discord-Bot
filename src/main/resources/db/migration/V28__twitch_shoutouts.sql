CREATE TABLE twitch_auto_shoutout (
    account_id UUID NOT NULL REFERENCES dashboard_account(id) ON DELETE CASCADE,
    chatter_login VARCHAR(25) NOT NULL CHECK (chatter_login ~ '^[a-z0-9_]{1,25}$'),
    PRIMARY KEY (account_id, chatter_login)
);

CREATE TABLE twitch_shoutout_session (
    binding_id UUID PRIMARY KEY REFERENCES streamer_link(binding_id) ON DELETE CASCADE,
    stream_id TEXT,
    boundary_at TIMESTAMPTZ NOT NULL,
    twitch_revision BIGINT NOT NULL,
    helix_offline BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE twitch_chat_shoutout (
    binding_id UUID NOT NULL REFERENCES twitch_shoutout_session(binding_id) ON DELETE CASCADE,
    stream_id TEXT NOT NULL,
    chatter_login VARCHAR(25) NOT NULL,
    assignment_id UUID NOT NULL,
    shared_pause_generation BIGINT,
    due_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (binding_id, stream_id, chatter_login)
);

CREATE INDEX twitch_chat_shoutout_due ON twitch_chat_shoutout(due_at) WHERE due_at IS NOT NULL;

CREATE TABLE twitch_raid_shoutout (
    message_id TEXT PRIMARY KEY,
    binding_id UUID NOT NULL REFERENCES streamer_link(binding_id) ON DELETE CASCADE,
    raider_id VARCHAR(20) NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    due_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0
);

CREATE INDEX twitch_raid_shoutout_due ON twitch_raid_shoutout(due_at);
CREATE INDEX twitch_raid_shoutout_binding ON twitch_raid_shoutout(binding_id);

CREATE TABLE twitch_raid_shoutout_cooldown (
    broadcaster_id VARCHAR(20) NOT NULL REFERENCES twitch_identity(twitch_user_id) ON DELETE CASCADE,
    target_id VARCHAR(20) NOT NULL,
    eligible_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (broadcaster_id, target_id)
);

-- Retire pending work in the same transaction that disables the sender or removes its scopes.
-- Keep the once-per-stream claim even if authorization is restored during that stream.
CREATE FUNCTION cancel_shoutouts_on_grant_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    UPDATE twitch_chat_shoutout q
    SET due_at = NULL, expires_at = '-infinity'
    FROM chat_assignment a, streamer_link l
    WHERE a.assignment_id = q.assignment_id AND l.binding_id = q.binding_id
      AND ((a.grant_id = NEW.id AND (
                NEW.status <> 'ACTIVE' OR NEW.twitch_client_id <> OLD.twitch_client_id
                OR NOT (regexp_split_to_array(NEW.scopes, '\s+') @> ARRAY['user:write:chat'])))
        OR (l.grant_id = NEW.id AND (
                NEW.status <> 'ACTIVE' OR NEW.twitch_client_id <> OLD.twitch_client_id
                OR NOT (regexp_split_to_array(NEW.scopes, '\s+') @> ARRAY['user:read:chat', 'user:bot']))));
    DELETE FROM twitch_raid_shoutout r
    USING streamer_link l
    WHERE l.binding_id = r.binding_id AND l.grant_id = NEW.id
      AND (NEW.status <> 'ACTIVE' OR NEW.twitch_client_id <> OLD.twitch_client_id
           OR NOT (regexp_split_to_array(NEW.scopes, '\s+') @> ARRAY['moderator:manage:shoutouts']));
    RETURN NEW;
END;
$$;

CREATE TRIGGER twitch_shoutout_grant_change
AFTER UPDATE OF status, scopes, twitch_client_id ON twitch_grant
FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status OR OLD.scopes IS DISTINCT FROM NEW.scopes
                   OR OLD.twitch_client_id IS DISTINCT FROM NEW.twitch_client_id)
EXECUTE FUNCTION cancel_shoutouts_on_grant_change();

ALTER TABLE shared_chat_account ADD COLUMN shoutout_pause_generation BIGINT NOT NULL DEFAULT 0;

CREATE FUNCTION cancel_shared_chat_shoutouts() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    NEW.shoutout_pause_generation := OLD.shoutout_pause_generation + 1;
    UPDATE twitch_chat_shoutout q
    SET due_at = NULL, expires_at = '-infinity'
    FROM chat_assignment a WHERE a.assignment_id = q.assignment_id AND a.mode = 'SHARED';
    RETURN NEW;
END;
$$;

CREATE TRIGGER twitch_shoutout_shared_chat_disabled
BEFORE UPDATE OF enabled ON shared_chat_account
FOR EACH ROW WHEN (OLD.enabled AND NOT NEW.enabled)
EXECUTE FUNCTION cancel_shared_chat_shoutouts();

CREATE FUNCTION cancel_shoutouts_on_installation_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    UPDATE twitch_chat_shoutout SET due_at = NULL, expires_at = '-infinity';
    DELETE FROM twitch_raid_shoutout;
    RETURN NEW;
END;
$$;

CREATE TRIGGER twitch_shoutout_installation_change
AFTER UPDATE OF twitch_enabled, twitch_client_id ON installation_configuration
FOR EACH ROW WHEN ((OLD.twitch_enabled AND NOT NEW.twitch_enabled)
                   OR OLD.twitch_client_id IS DISTINCT FROM NEW.twitch_client_id)
EXECUTE FUNCTION cancel_shoutouts_on_installation_change();
