-- Prefer the origin already registered for active Discord sign-in so the upgrade preserves its redirect URI.
WITH origins AS (
    SELECT id, coalesce(
        CASE WHEN discord_oauth_enabled THEN
            substring(discord_callback_url FROM '^' || pattern || '/dashboard/oauth/discord/callback$')
        END,
        substring(public_url FROM '^' || pattern || '(?:[/?#]|$)'),
        CASE WHEN twitch_enabled THEN substring(twitch_callback_url FROM '^' || pattern || '(?:[/?#]|$)') END
    ) AS public_origin
    FROM installation_configuration
    CROSS JOIN (VALUES ('(https://[^/?#@]+|http://(?:[Ll][Oo][Cc][Aa][Ll][Hh][Oo][Ss][Tt]|127[.]0[.]0[.]1|\[::1\])(?::[0-9]+)?)')) AS origin(pattern)
)
UPDATE installation_configuration AS configuration
SET public_url = origins.public_origin,
    discord_oauth_enabled = configuration.discord_oauth_enabled AND origins.public_origin IS NOT NULL,
    discord_oauth_revision = CASE
        WHEN configuration.discord_oauth_enabled
            AND (origins.public_origin IS NULL
                OR configuration.discord_callback_url IS DISTINCT FROM origins.public_origin || '/dashboard/oauth/discord/callback')
            THEN configuration.discord_oauth_revision + 1
        ELSE configuration.discord_oauth_revision
    END,
    twitch_enabled = configuration.twitch_enabled AND origins.public_origin IS NOT NULL,
    twitch_oauth_revision = CASE
        WHEN configuration.twitch_enabled AND origins.public_origin IS NULL
            THEN configuration.twitch_oauth_revision + 1
        ELSE configuration.twitch_oauth_revision
    END,
    setup_step = CASE configuration.setup_step
        WHEN 'PROVIDERS' THEN 'SERVER'
        WHEN 'DEPLOYMENT' THEN CASE
            WHEN origins.public_origin IS NULL AND (configuration.discord_oauth_enabled OR configuration.twitch_enabled)
                THEN 'SERVER'
            ELSE 'STORAGE'
        END
        ELSE configuration.setup_step
    END
FROM origins
WHERE configuration.id = origins.id;

ALTER TABLE installation_configuration
    ALTER COLUMN setup_step SET DEFAULT 'SERVER',
    DROP COLUMN discord_callback_url,
    DROP COLUMN twitch_callback_url;
