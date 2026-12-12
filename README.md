# Discord-Bot rewrite

The rewrite on `develop` requires Java 25 and PostgreSQL. The legacy application
remains on `main` until the rewrite release is accepted.

## Database configuration

Create an empty PostgreSQL database and supply Spring Boot's environment variables:

| Variable | Value |
| --- | --- |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/discord_bot` |
| `SPRING_DATASOURCE_USERNAME` | Database user |
| `SPRING_DATASOURCE_PASSWORD` | Database password |

The database user needs permission to create and alter tables in the configured
schema. Flyway applies versioned migrations from `src/main/resources/db/migration`
at startup. Hibernate validates the resulting schema without changing it. Failed
migrations or incompatible schemas prevent startup. Add schema changes as new
migrations; do not edit applied migrations.

The first production deployment assumes an empty database. Before upgrading a
development database with existing guild bindings through V10, verify that
`installation_configuration.discord_client_id` matches the Discord application
that enrolled every guild. V10 copies that value into each claim. If it is
missing or incorrect, stop the upgrade. Changing OAuth settings later cannot
repair those claims, and departures may stay pending.

`guild_configuration` stores one row per Discord guild ID and an optional
member-count voice-channel ID. Discord IDs use decimal strings to preserve the
full unsigned snowflake range. An unset channel is stored as SQL `NULL`.

## Private administrator console

Open `http://127.0.0.1:8081/admin/` on the application host. The first
administrator creates a local account with a passphrase of 12 to 256 characters.
Sign in to finish setup. The wizard saves your progress in PostgreSQL. Enter a
Discord bot token to finish. Public Discord sign-in, Twitch and attachment
storage can be configured later. Settings remain available during provider
outages. The integration status panel updates automatically. To update a saved
credential, type over its mask. To clear it, delete the mask and save. Disable
the associated feature when clearing a credential it requires.

Saving enabled integrations checks Discord bot and OAuth credentials, Twitch
application credentials, or the configured S3 bucket. A rejection or provider
outage preserves previously saved settings. To check the saved Discord redirect,
choose **Test authorization** in Discord settings, open **Continue to Discord**
and return to the console for the result. The storage check uploads, reads and deletes a temporary object
under `discord-bot/validation/`. Its credentials need permission for those
operations, including reading and deleting the test object's version when the
bucket uses versioning.

The normal HTTP listener serves public routes and readiness. The private
listener defaults to `127.0.0.1:8081`. Set `INSTALLATION_ADMIN_PORT` and
`INSTALLATION_ADMIN_ADDRESS` as bootstrap settings if needed. For a container,
listen on the container interface and publish the admin port to host loopback,
for example `-p 127.0.0.1:8081:8081` with
`INSTALLATION_ADMIN_ADDRESS=0.0.0.0`. Attach the container to trusted networks
and direct public ingress to the public port. For a remote host, use an SSH
tunnel to its loopback port.

The console uses its own `DISCORD_BOT_LOCAL_ADMIN` cookie and local administrator
authority. Password changes sign out all local administrator sessions. After
eight password checks within one minute, try again after the window expires.

### Public Discord dashboard

Serve `/dashboard/` on the public HTTPS origin. Save that public base origin
(for example, `https://bot.example`) in **Server** settings, then register the
derived `<origin>/dashboard/oauth/discord/callback` URL in the Discord
Developer Portal under **OAuth2 > Redirects**. For local testing the public
base URL can use loopback HTTP.

The first Discord sign-in creates a dashboard account. To change its login,
verify your current login if prompted, authorize the proposed Discord identity
and confirm the two identities shown in the dashboard. Changing the identity
signs out other dashboard sessions for that account.

Generate a recovery code in the dashboard while you can still sign in. Save
it somewhere safe. If you lose access to Discord, start at **Use a recovery
code**, authorize the new Discord identity, and confirm the change. If you
also lost the code, contact the installation administrator.

In the private console, **Accounts** lists registered accounts and their linked
Discord, Twitch and guild IDs. After verifying the user's ownership, choose
**Issue recovery link**, record how you verified ownership, and enter your
administrator password. Send the link privately. Anyone holding it can choose
the new Discord identity. The link expires after 30 minutes. Issuing another
link or choosing **Revoke recovery link** invalidates the previous link.

Successful recovery keeps the same account and its links, signs out its old
dashboard sessions, and invalidates outstanding recovery credentials. Sign in
with the new Discord identity to generate a new code. The database records
recovery link issuance, revocation and completed recovery without recording
the codes or links.

### Reset the local administrator password

Run this on the host from an interactive terminal with the same database
configuration as the application:

```sh
java -jar target/DiscordBot-6.0.0-SNAPSHOT.jar reset-local-admin
```

For a container, run the same Java command in that container with `docker exec
-it`, using the path to its application JAR. Enter and confirm the replacement
password at the prompt. The reset opens a database connection, preserves the
username, setup progress, integrations and guild/account data, and invalidates
all existing local administrator sessions. The running application can stay up.

## Discord configuration

Discord is disabled by default. Provider settings now live in PostgreSQL;
`DISCORD_ENABLED` and `DISCORD_TOKEN` no longer configure the gateway. The
server-side `InstallationConfigurationService` provides typed reads and updates for
Discord bot/OAuth settings, Twitch application settings, public and callback URLs,
S3-compatible attachment storage, capability enablement and resumable setup
progress. The authenticated private console uses these operations.

Updates validate required fields for enabled capabilities and return errors keyed
by field. Secret updates explicitly choose `KEEP`, `REPLACE` or `CLEAR`. Reads
return presence flags, never saved tokens, client secrets or storage keys. Invalid
updates leave saved settings and running connections unchanged. Disabling a
capability retains its credentials unless explicitly cleared.

Successful commits queue Discord reconciliation on a dedicated worker. Changing
the bot token or enablement stops the old gateway before starting one new JDA
connection with one listener. OAuth, Twitch, storage, URL and setup changes do
not restart that gateway. Old session events and registration callbacks cannot
restart work or overwrite the new connection status. Gateway status events queue
database writes outside the callback thread. `retryDiscord()` retries a failed
connection without restarting HTTP. Startup also retries enabled connections.
Initial login runs on the worker so slow token validation cannot delay HTTP
readiness. Each connection owns its HTTP client. Shutdown and newer bot revisions
cancel pending HTTP calls and reject calls started after cancellation, releasing
JDA's token-verification wait and its allocated resources. Delayed
notifications from older commits cannot cancel the latest attempt.

Discord connection status and the last sanitized failure persist independently
of application/database readiness. Missing settings or provider rejection do not
prevent HTTP startup. Failure messages contain no provider exception text or
secrets. Twitch and storage report `CONFIGURED`, not connected: their consuming
features own live connectivity checks and workers.

Discord and Twitch OAuth application credential changes advance separate durable
`oauthRevision` values. Discord callback and enablement changes also advance
the Discord OAuth revision. Grant consumers must bind grants to the application
revision and require revalidation/reauthorization on a mismatch before use.
Configuration changes never delete personal grants or change their identities.

### Configuration backup and access

`installation_configuration` contains all installation settings, setup progress,
provider credentials and Discord failure state. Back up the entire PostgreSQL
database, including this table, guild data and Flyway history. Restore them
together. There is no application-local secret file or encryption key to lose
when recreating an application container. Credentials are stored as database
secrets, not encrypted by the application. Restrict PostgreSQL login/network
access to the application and trusted administrators, use encrypted volumes/backups,
and keep SQL parameter/body logging disabled. The migration revokes table access
from `PUBLIC`; do not grant this table to dashboard or reporting database roles.

Database connection credentials and private ingress/bind configuration remain
bootstrap inputs outside the database. Preserve them in the deployment's secret
store and back them up separately. Also back up the configured attachment bucket
and its objects when that feature is enabled. The future Compose packaging owns
database-secret bootstrap; provider configuration cannot supply the database
credentials needed to read itself.

A guild needs an active enrollment and a settings row. When Discord reports
that a guild is ready, joined, or newly available, the adapter registers the
guild commands `/general ping` and `/general addmembercount`. Registration replaces
the guild's command set. Ping replies ephemerally with REST and gateway latency
in milliseconds. DMs, missing guilds and unconfigured guilds receive a rejection
without using another guild's settings. No privileged gateway intents are needed.
The command retains the legacy administrator-only default. Guild administrators
can grant command access through Discord's integration settings.

Configured guild IDs load from PostgreSQL before JDA starts. Gateway callbacks
use an immutable in-memory snapshot instead of querying the database. A failed
initial load prevents startup. Enrollment takes effect without a restart.
Code that changes guild membership must call `ConfiguredGuilds.refresh()` after
the database transaction commits, outside gateway callbacks. A failed refresh
clears the snapshot, rejecting guild access until a refresh succeeds. This
snapshot covers provisioning only; feature authorization remains separate.

### Guild settings

Enable the bot and Discord OAuth for the same Discord application. You can
rotate its token. Finish pending departures before switching applications.
If cleanup stalls after a switch, restore the original application's bot
token so the worker can verify departure and retry. Sign in at
`/dashboard/` and choose a guild you own. Sign-in requests `identify guilds`.
Refresh the list after creating a guild. Invite the bot, return to the dashboard
and confirm enrollment. You may need to verify your login again after ten minutes.
Existing imported settings survive enrollment. New guilds start without a
member-count channel.

Removing the bot pauses service and keeps the enrollment and settings.
The dashboard shows "Bot not installed" and an invitation link. Service
resumes automatically when the bot rejoins, even after a restart.
Detaching or confirming a replacement permanently clears the old settings.
You can cancel a saved selection before confirmation. After confirmation,
abandoning the destination leaves cleanup running. The destination reservation
expires after 24 hours without progress. The bot must leave before the next
guild can activate.

Ownership changes leave integrations running. The account holder can detach
even after losing ownership. A new owner can request release in the dashboard.
The administrator reviews requests under Accounts in the private console.
If the bot is absent, the requester must verify ownership again after approval.
Release clears settings and requires separate enrollment. Historical ticket
access and personal authorizations stay with their original identities.

Only the current guild owner linked to the enrolled account can read or change
the member-count channel, including when
Discord grants another administrator access to the command. Use
`/general addmembercount` to read it, or
`/general addmembercount channel:<voice channel>` to set or replace it. The channel
must be an existing voice channel in the same guild. Replies are ephemeral.
The setting persists across restarts; storage failures return a command error
instead of reporting an unset channel. The command only stores the channel;
member-count renaming, scheduling and removal belong to rewrite ticket #61.

Settings transactions have a five-second timeout, including database lock waits.
On shutdown, the settings executor waits up to five seconds for active tasks,
then interrupts any remaining tasks.

Registration retries transport errors, timeouts and HTTP 5xx failures after
JDA's own request handling finishes. Each operation makes at most three
application attempts, with 1- and 2-second backoff. Permanent failures are
logged without retrying. Only one operation per guild can be pending; Spring
stop cancels retry timers before draining JDA, and stale callbacks cannot restart
work after a lifecycle restart. A later guild lifecycle event can retry an
operation that previously exhausted its attempts.

Declare each `SubcommandModule` as a Spring bean. Its `CommandDefinition` owns
root and group descriptions, default permissions and the subcommand definition.
`CommandRegistry` snapshots these definitions for registration and routing;
duplicate routes, conflicting root/group metadata, and a name shared by a
direct subcommand and a sibling group prevent startup.
Handlers receive explicit guild and actor IDs in `CommandContext`, alongside
the JDA event for Discord operations. Pass these IDs to feature operations.
Return the complete asynchronous operation as a `CompletionStage` so the registry
can handle thrown exceptions and failed stages consistently. It sends an
ephemeral error before acknowledgement, updates the response after
acknowledgement, or returns empty autocomplete choices. Failed error delivery is
logged without retrying. `GeneralPing` owns ping behavior; JDA lifecycle stays
separate.

Spring starts the gateway asynchronously. HTTP readiness confirms application
and database startup, not Discord connectivity. Check JDA's connection logs and
the live ping before accepting an installation. JDA's JVM shutdown hook
is disabled so Spring can drain requests for up to 10 seconds before cancelling
them. If the drain times out, Spring waits up to 5 more seconds after cancellation.
If the drain is interrupted, Spring cancels pending requests and restores the
thread's interrupt status. A timeout or interruption is logged.

### Opt-in live smoke test

Use a dedicated test bot, two test guilds and a disposable PostgreSQL database.
Invite the bot with the `bot` and `applications.commands` OAuth scopes. Supply
the database variables above. Do not use production credentials or data.

1. Build with `./mvnw -B -ntp verify` and start the packaged application with
   `java -jar target/DiscordBot-6.0.0-SNAPSHOT.jar`. Flyway creates the schema.
   Open the [private console](#private-administrator-console), create and sign in
   to the local administrator account, then enable the Discord bot and enter its
   test token and Discord OAuth settings in the wizard. Finish setup.
2. Sign in at `/dashboard/` separately as each guild's owner. Enroll one test
   guild per account. Wait for the dashboard to report that commands are ready.
3. As an administrator in each guild, invoke `/general ping` and check the ephemeral reply contains
   both measured latencies. Repeat to check subsequent interactions. If Discord
   offers the command in a DM, verify it rejects the request.
4. As the owner of each guild, run `/general addmembercount` and confirm the
   channel is unset. Set a different local voice channel in each guild with
   `/general addmembercount channel:<voice channel>`, then omit `channel` to
   read it back. Confirm each guild returns its own channel in an ephemeral reply.
   As an administrator who is not the owner, try both reading and setting the
   channel. Confirm both requests are rejected and the owner's read stays unchanged.
5. Stop the foreground application with Ctrl+C or send SIGTERM. Confirm the
   process exits without a shutdown timeout and the bot disconnects. Start it
   again and repeat both guild pings to check registration after reconnecting.
   As each guild's owner, read `/general addmembercount` again and confirm its
   previously selected channel persists.

Automated tests cover the missing-guild case even when Discord does not expose
the guild command in DMs. Real gateway delivery requires this opt-in check and
is not exercised by the automated suite.

## Verification

Maven installs a pinned Node runtime, checks TypeScript and builds the React
console into the executable JAR. To check frontend types with a local Node
installation, run `npm ci` and `npm run check` in `frontend/`.

Run `./mvnw -B -ntp verify`, or `.\mvnw.cmd -B -ntp verify` on Windows, with a
Docker-compatible runtime running. The startup tests create a disposable
PostgreSQL 17 container, apply the real migrations, check HTTP readiness and
independent guild settings across application restarts, and reject broken
migrations and incompatible schemas. They supply their own database connection
and require no production credentials or Discord/Twitch connections. Missing
Docker fails verification instead of skipping these checks.
