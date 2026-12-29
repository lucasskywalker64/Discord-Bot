ALTER TABLE installation_configuration ADD COLUMN youtube_verified_at timestamptz;
ALTER TABLE youtube_notification_source ALTER COLUMN role_id DROP NOT NULL;
