---
name: verify-discord-bot
description: "Live E2E verification workflow for Discord-Bot: build the executable JAR, boot it against ephemeral PostgreSQL 17 with isolated public and private admin listeners, complete first-run admin setup, run health checks, drive both React dashboards in headless Playwright, capture evidence, and clean up safely. Use whenever verifying runtime, API, DB, auth, or dashboard changes in Discord-Bot."
---

# Verify Discord-Bot

End-to-end verification runbook for exercising the real packaged JAR against an ephemeral PostgreSQL 17 container with no production credentials.

For the committed baseline regression suite (listener isolation, first-run admin claim/login/CSRF, public dashboard OAuth error states, transcript boundary), run `./scripts/run-e2e.sh` after `./mvnw -B -ntp -DskipTests package`.

## Launch

1. Package the executable JAR (including both React dashboards):

```bash
./mvnw -B -ntp -DskipTests package
```

2. Start an ephemeral PostgreSQL 17 container on `tmpfs` with a dynamic host port:

```bash
PG_CID=$(docker run -d --rm --tmpfs /var/lib/postgresql/data:rw \
  -p 127.0.0.1:0:5432 \
  -e POSTGRES_DB=discord_bot_e2e \
  -e POSTGRES_USER=discord_e2e \
  -e POSTGRES_PASSWORD=discord_e2e \
  postgres:17-alpine)
PG_PORT=$(docker port "$PG_CID" 5432/tcp | awk -F: '{print $NF}')
until docker exec "$PG_CID" pg_isready -U discord_e2e -d discord_bot_e2e >/dev/null 2>&1; do sleep 0.5; done
```

3. Boot the packaged JAR on isolated public (`18080`) and private admin (`18081`) listeners, recording `APP_PID`:

```bash
JAR=$(ls -t target/DiscordBot-*.jar | head -n 1)
SERVER_ADDRESS=127.0.0.1 \
SERVER_PORT=18080 \
INSTALLATION_ADMIN_ADDRESS=127.0.0.1 \
INSTALLATION_ADMIN_PORT=18081 \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/discord_bot_e2e" \
SPRING_DATASOURCE_USERNAME=discord_e2e \
SPRING_DATASOURCE_PASSWORD=discord_e2e \
java -jar "$JAR" > /tmp/discord-bot-e2e.log 2>&1 &
APP_PID=$!
for ((i = 0; i < 120; i++)); do
  curl -sf http://127.0.0.1:18080/actuator/health/readiness | grep -q '"UP"' && break
  kill -0 "$APP_PID" 2>/dev/null || { tail -n 50 /tmp/discord-bot-e2e.log; docker rm -f "$PG_CID" >/dev/null 2>&1 || true; exit 1; }
  sleep 0.5
done
curl -sf http://127.0.0.1:18080/actuator/health/readiness | grep -q '"UP"' || { tail -n 50 /tmp/discord-bot-e2e.log; kill "$APP_PID" 2>/dev/null || true; docker rm -f "$PG_CID" >/dev/null 2>&1 || true; exit 1; }
```

4. Complete first-run local administrator setup (username: 3-64 `[A-Za-z0-9._-]`, password: 12-256 chars):

```bash
COOKIE_JAR=/tmp/discord-bot-e2e.cookies
CSRF=$(curl -sf -c "$COOKIE_JAR" http://127.0.0.1:18081/admin/api/session \
  | python3 -c 'import json, sys; print(json.load(sys.stdin)["csrfToken"])')

curl -sf -i -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
  -H "X-CSRF-TOKEN: $CSRF" \
  --data-urlencode "username=admin" \
  --data-urlencode "password=e2e-admin-passphrase-123" \
  http://127.0.0.1:18081/admin/api/claim
```

`/admin/api/claim` rotates the session, returns `204 No Content`, and sets the authenticated `DISCORD_BOT_LOCAL_ADMIN` cookie (`Path=/admin`). Re-fetch `GET /admin/api/session` with `-b "$COOKIE_JAR"` to get the new authenticated CSRF token before sending subsequent `POST`/`PUT`/`DELETE` admin requests.

## Doctor

Before driving flows (and after any unexpected failure), run a read-only listener-isolation and log check:

```bash
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/actuator/health/readiness)" = "200"
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18081/actuator/health/readiness)" = "404"
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18081/admin/api/session)" = "200"
test "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18080/admin/api/session)" = "404"
```

Inspect `/tmp/discord-bot-e2e.log` for Flyway or bean startup errors if any check fails.

## Drive

- **Selectors:** Target elements by ARIA role, accessible label, or specific test/semantic selector. Never click by coordinates or assert against `document.body.textContent`.
- **Private admin dashboard (`http://127.0.0.1:18081/admin/`):** Sign in through the login form with the claimed credentials (or inject the authenticated cookie) and exercise affected setup/settings/verification screens.
- **Public dashboard (`http://127.0.0.1:18080/dashboard/`):** Keep tests offline from live Discord; intercept outbound Discord OAuth redirects/endpoints in Playwright routes when exercising OAuth UX states.
- **Error and state-transition checks:** Exercise failed saves (such as 403 CSRF or 503 storage unavailable) and rapid section/tab switches to verify error messages stay human-readable and unsaved/prior state is not corrupted.

## Evidence

- Write screenshots and captured verification outputs to a separate artifact directory (such as `/tmp/discord-bot-e2e-artifacts/`) that Cleanup does not delete.
- Assert zero browser console errors, zero unexpected 4xx/5xx responses, and clean user-facing copy (no stack traces or untranslated backend exceptions).
- Inspect captured screenshots visually before declaring UI work done.

## Cleanup

Kill only the process and container you started (never `pkill java`), then confirm proof artifacts remain intact:

```bash
kill "$APP_PID" 2>/dev/null || true
rm -f "$COOKIE_JAR" /tmp/discord-bot-e2e.log
docker rm -f "$PG_CID" >/dev/null
```
