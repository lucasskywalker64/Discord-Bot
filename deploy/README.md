# Deploying Discord-Bot

Deploy Discord-Bot with Docker Compose (or Dockge) and finish setup in the private browser wizard. No external installer script, manual SQL provisioning, or provider environment-variable list is required.

## Quick start with Docker Compose or Dockge

1. Place `compose.yaml` (and optionally copy `.env.example` to `.env`) in your stack directory.
2. Start the stack:

   ```sh
   docker compose up -d
   ```

   On first boot, `db-bootstrap` generates a 256-bit random database password inside the restricted `bootstrap_secrets` volume (`0:70`, mode `0640`), initializes the `app_data` volume, and exits. PostgreSQL (`postgres:17-alpine`) and `bot` both mount `bootstrap_secrets` read-only and consume the same password. On subsequent starts, `db-bootstrap` preserves the stored password verbatim and fails fast if `postgres_data` is already initialized while the secret is missing, empty, or corrupted.

3. Open the private administrator console on the host loopback port:

   ```text
   http://127.0.0.1:8081/admin/
   ```

   From a remote machine, forward the loopback port over SSH instead of exposing port `8081` on a public interface:

   ```sh
   ssh -L 8081:127.0.0.1:8081 <user>@<host>
   ```

4. Create the local administrator account (12 to 256 characters), sign in, and complete the browser setup wizard (public HTTPS origin, Discord bot/OAuth credentials, optional Twitch and S3 attachment storage).

## Selecting channels, tags, and digests

Published GHCR images are multi-architecture OCI indexes (`linux/amd64` and `linux/arm64`). Set `DISCORD_BOT_IMAGE` in `.env` (or Dockge's environment editor) without editing `compose.yaml`:

- Stable channel: `ghcr.io/lucasskywalker64/discord-bot:latest`
- Development channel: `ghcr.io/lucasskywalker64/discord-bot:develop`
- Exact stable release tag: `ghcr.io/lucasskywalker64/discord-bot:v6.0.0`
- Exact prerelease tag: `ghcr.io/lucasskywalker64/discord-bot:v6.0.0-rc.1`
- Immutable digest: `ghcr.io/lucasskywalker64/discord-bot@sha256:<digest>`

Update the bot while PostgreSQL stays pinned on `postgres:17-alpine`:

```sh
docker compose pull bot db-bootstrap
docker compose up -d
```

## Persistent volumes and backups

The Compose stack stores all persistent state in three named volumes:

- `postgres_data`: PostgreSQL 17 database files (installation settings, local administrator account, setup progress, provider credentials and grants, guild settings, tickets, transcripts, and Flyway history).
- `bootstrap_secrets`: Generated database password file (`/run/discord-bot-secrets/db_password`).
- `app_data`: Persistent application storage mounted at `/var/lib/discord-bot`. Optional non-secret Spring Boot overrides placed in `/var/lib/discord-bot/config/application.properties` are loaded automatically and never modified by `db-bootstrap`.

Back up PostgreSQL (`pg_dump`), `bootstrap_secrets`, any custom files in `app_data`, and your external S3 bucket if ticket attachment archival is enabled.

## Resetting the local administrator password

Run the interactive recovery command inside the running `bot` container (it automatically uses the container's database connection and `SPRING_DATASOURCE_PASSWORD_FILE`):

```sh
docker compose exec -it bot discord-bot reset-local-admin
```

This resets only the local administrator password and invalidates active admin sessions without modifying settings, guilds, or provider data.

## Running with `docker run` against pre-existing PostgreSQL

Running the bot image directly with `docker run` connects to an existing PostgreSQL 17 database. It does **not** create, provision, or manage a PostgreSQL server or database; create the database and role in PostgreSQL first, then pass the database inputs and persistent app volume:

```sh
docker run -d \
  --name discord-bot \
  --restart unless-stopped \
  --security-opt no-new-privileges:true \
  -p 0.0.0.0:8080:8080 \
  -p 127.0.0.1:8081:8081 \
  -v discord_bot_data:/var/lib/discord-bot \
  -e SPRING_DATASOURCE_URL="jdbc:postgresql://<db-host>:5432/<db-name>" \
  -e SPRING_DATASOURCE_USERNAME="<db-user>" \
  -e SPRING_DATASOURCE_PASSWORD="<db-password>" \
  ghcr.io/lucasskywalker64/discord-bot:latest
```

To supply the database password from a mounted file instead of an environment variable (do not set both), mount the secret file readable by UID `10001` (or a shared group via `--group-add`) and set `SPRING_DATASOURCE_PASSWORD_FILE`:

```sh
docker run -d \
  --name discord-bot \
  --restart unless-stopped \
  --security-opt no-new-privileges:true \
  -p 0.0.0.0:8080:8080 \
  -p 127.0.0.1:8081:8081 \
  -v discord_bot_data:/var/lib/discord-bot \
  -v /path/to/db_password:/run/secrets/db_password:ro \
  -e SPRING_DATASOURCE_URL="jdbc:postgresql://<db-host>:5432/<db-name>" \
  -e SPRING_DATASOURCE_USERNAME="<db-user>" \
  -e SPRING_DATASOURCE_PASSWORD_FILE="/run/secrets/db_password" \
  ghcr.io/lucasskywalker64/discord-bot:latest
```

As with Compose, configure Discord, Twitch, S3 storage, and guilds in the private browser console (`http://127.0.0.1:8081/admin/`), not through container environment variables. Because the container listens on `0.0.0.0:8081` internally so `-p 127.0.0.1:8081:8081` works from the host, attach standalone containers only to dedicated, trusted Docker networks (not shared untrusted bridge networks with unrelated containers) and claim the first local administrator account promptly after startup.

## Ports, readiness, and reverse-proxy requirements

- **Public listener (`8080`):** Serves the public dashboard (`/dashboard/`), OAuth callbacks, authorized ticket transcripts (`/transcripts/**`), and health probes. Requests to `/admin/**` on port `8080` always return `404`.
- **Private administrator listener (`8081`):** Serves `/admin/**` only (bound to `127.0.0.1:8081` on the host by default). Requests to non-admin routes (including `/actuator/**`) on port `8081` return `404`. Never route public internet traffic to port `8081`, and keep the container on an isolated/trusted Docker network because port `8081` listens on the container interface to support host-loopback publishing.
- **Readiness vs provider connectivity:**
  - `GET /actuator/health/readiness` (port `8080`) reports application and live PostgreSQL readiness (`200 {"status":"UP"}` when both are ready, `503 {"status":"DOWN"}` when PostgreSQL is unavailable). Missing or failing Discord, Twitch, or S3 connections never mark readiness `DOWN`.
  - `GET /actuator/health/liveness` (port `8080`) reports JVM/application process liveness independently of database or provider connectivity.
  - Provider connection states (Discord gateway status, Twitch and S3 configuration/verification status) are exposed only on the authenticated private administrator console (`GET /admin/api/configuration` on port `8081`).
- **Reverse proxy:** Terminate HTTPS in your reverse proxy (Caddy, Nginx, Traefik) and forward traffic to the public listener (`8080`) only, preserving `Host` and replacing (not appending) client-supplied `X-Forwarded-Proto` and `X-Forwarded-For` headers. Restrict port `8080` to the proxy (for example, set `DISCORD_BOT_PUBLIC_BIND=127.0.0.1` in `.env` when the proxy runs on the same host). Forwarded headers are enabled in `native` mode by default, trusting loopback and RFC 1918 private proxy subnets. For Compose, set `SERVER_FORWARD_HEADERS_STRATEGY=none` in `.env` if exposing port `8080` directly without a proxy, and put custom proxy IP ranges (`server.tomcat.remoteip.internal-proxies=...`) in `/var/lib/discord-bot/config/application.properties` (for `docker run`, either setting can also be passed via `-e SERVER_FORWARD_HEADERS_STRATEGY=...` or `-e SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES=...`). Set the public HTTPS origin in the private console under **Server** settings so OAuth callbacks and secure cookies match your public URL.
