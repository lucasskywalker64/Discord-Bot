# Live E2E verification

Minimal headless boot recipe for exercising the real packaged JAR against an
ephemeral PostgreSQL 17 container with no production credentials.

## Booting a disposable instance

Package the executable JAR (including both React dashboards):

```bash
./mvnw -B -ntp -DskipTests package
```

Start a disposable PostgreSQL container with `tmpfs` storage and an ephemeral
host port:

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

Boot the packaged JAR on isolated public and private admin ports:

```bash
JAR=$(ls target/DiscordBot-*.jar | head -n 1)
SERVER_ADDRESS=127.0.0.1 \
SERVER_PORT=18080 \
INSTALLATION_ADMIN_ADDRESS=127.0.0.1 \
INSTALLATION_ADMIN_PORT=18081 \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/discord_bot_e2e" \
SPRING_DATASOURCE_USERNAME=discord_e2e \
SPRING_DATASOURCE_PASSWORD=discord_e2e \
java -jar "$JAR" > /tmp/discord-bot-e2e.log 2>&1 &
APP_PID=$!
```

Wait for readiness on the public listener:

```bash
until curl -sf http://127.0.0.1:18080/actuator/health/readiness | grep -q '"UP"'; do sleep 0.5; done
```

## Completing first-run administrator setup

Fetch an anonymous session cookie and CSRF token from the private admin
listener, then claim the local administrator account (username: 3 to 64
alphanumeric/`._-` characters; password: 12 to 256 characters):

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

`/admin/api/claim` invalidates the pre-claim session and returns `204 No Content`
with a new authenticated `DISCORD_BOT_LOCAL_ADMIN` cookie (`Path=/admin`). Re-fetch
`GET /admin/api/session` with `-b "$COOKIE_JAR"` to obtain the authenticated
CSRF token before subsequent `POST`/`PUT`/`DELETE` admin API calls.

## Notes

- **Listener isolation:** `/admin/**` is only served on the private admin
  listener (`18081`) and returns `404` on the public listener (`18080`). Public
  routes (`/dashboard/`, `/actuator/health/readiness`) are served on the public
  listener and return `404` on the private admin listener.
- **Cleanup:** Stop the Java process, remove the cookie jar and log file, and
  remove the PostgreSQL container when finished:

```bash
kill "$APP_PID" 2>/dev/null || true
rm -f "$COOKIE_JAR" /tmp/discord-bot-e2e.log
docker rm -f "$PG_CID" >/dev/null
```
