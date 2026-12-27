#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 <image-ref> <bundle-tar-gz>" >&2
    exit 1
fi

IMAGE_REF="$1"
BUNDLE_ARCHIVE="$2"

if [ ! -f "$BUNDLE_ARCHIVE" ]; then
    echo "Bundle archive does not exist: $BUNDLE_ARCHIVE" >&2
    exit 1
fi

WORK_DIR="$(mktemp -d)"
PROJECT_MAIN="dbotv1$$"
PROJECT_FAIL="dbotv2$$"
DOCKER_RUN_NET="dbotv3-net-$$"
DOCKER_RUN_PG="dbotv3-pg-$$"
DOCKER_RUN_BOT="dbotv3-bot-$$"
DOCKER_RUN_VOL="dbotv3-data-$$"
COOKIE_JAR="${WORK_DIR}/admin.cookies"

cleanup() {
    local exit_code=$?
    set +e
    if [ -d "${WORK_DIR}/bundle" ]; then
        COMPOSE_FILE="${WORK_DIR}/bundle/compose.yaml"
        if [ -f "$COMPOSE_FILE" ]; then
            DISCORD_BOT_IMAGE="$IMAGE_REF" docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" down -v --remove-orphans >/dev/null 2>&1 || true
            DISCORD_BOT_IMAGE="$IMAGE_REF" docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" down -v --remove-orphans >/dev/null 2>&1 || true
        fi
    fi
    docker rm -f "$DOCKER_RUN_BOT" "${DOCKER_RUN_BOT}-file" "${DOCKER_RUN_BOT}-conflict" "$DOCKER_RUN_PG" >/dev/null 2>&1 || true
    docker network rm "$DOCKER_RUN_NET" >/dev/null 2>&1 || true
    docker volume rm "$DOCKER_RUN_VOL" >/dev/null 2>&1 || true
    rm -rf "$WORK_DIR"
    exit "$exit_code"
}
trap cleanup EXIT

log() {
    printf '\n=== %s ===\n' "$1"
}

fail() {
    printf 'VERIFICATION FAILED: %s\n' "$1" >&2
    exit 1
}

pick_free_port() {
    python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
    s.bind(("127.0.0.1", 0))
    print(s.getsockname()[1])
PY
}

wait_for_http_up() {
    local url="$1"
    local max_attempts="${2:-120}"
    local i
    for ((i = 1; i <= max_attempts; i++)); do
        if curl -fsS "$url" 2>/dev/null | grep -q '"UP"'; then
            return 0
        fi
        sleep 0.5
    done
    return 1
}

wait_for_container_healthy() {
    local container_id="$1"
    local max_attempts="${2:-120}"
    local status i
    for ((i = 1; i <= max_attempts; i++)); do
        status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id" 2>/dev/null || echo "missing")"
        if [ "$status" = "healthy" ]; then
            return 0
        fi
        if [ "$status" = "exited" ] || [ "$status" = "dead" ] || [ "$status" = "missing" ]; then
            docker logs "$container_id" >&2 || true
            return 1
        fi
        sleep 1
    done
    docker logs "$container_id" >&2 || true
    return 1
}

assert_http_code() {
    local url="$1"
    local expected="$2"
    local actual
    actual="$(curl -sS -o /dev/null -w '%{http_code}' "$url")"
    if [ "$actual" != "$expected" ]; then
        fail "Expected HTTP ${expected} from ${url}, got ${actual}"
    fi
}

log "1. Validate image metadata and extracted release bundle"
IMAGE_OS="$(docker image inspect --format '{{.Os}}' "$IMAGE_REF")"
IMAGE_ARCH="$(docker image inspect --format '{{.Architecture}}' "$IMAGE_REF")"
IMAGE_USER="$(docker image inspect --format '{{.Config.User}}' "$IMAGE_REF")"
[ "$IMAGE_OS" = "linux" ] || fail "Expected image OS linux, got ${IMAGE_OS}"
[ "$IMAGE_ARCH" = "amd64" ] || fail "Expected image architecture amd64, got ${IMAGE_ARCH}"
[ "$IMAGE_USER" = "10001:10001" ] || fail "Expected non-root image user 10001:10001, got ${IMAGE_USER}"

IMAGE_ENV="$(docker image inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$IMAGE_REF")"
if printf '%s\n' "$IMAGE_ENV" | grep -Eqi '(DISCORD_TOKEN|CLIENT_SECRET|POSTGRES_PASSWORD|SPRING_DATASOURCE_PASSWORD=|AWS_SECRET)'; then
    fail "Secret-like environment variable found baked into image metadata"
fi

mkdir -p "${WORK_DIR}/extracted"
tar -xzf "$BUNDLE_ARCHIVE" -C "${WORK_DIR}/extracted"
BUNDLE_SUBDIR="$(find "${WORK_DIR}/extracted" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
[ -n "$BUNDLE_SUBDIR" ] || fail "Extracted bundle did not contain a top-level directory"
mv "$BUNDLE_SUBDIR" "${WORK_DIR}/bundle"

for f in compose.yaml .env.example README.md; do
    [ -f "${WORK_DIR}/bundle/${f}" ] || fail "Missing ${f} in extracted release bundle"
done
[ ! -e "${WORK_DIR}/bundle/setup.sh" ] || fail "setup.sh must not exist in release bundle"

COMPOSE_FILE="${WORK_DIR}/bundle/compose.yaml"
grep -Eq '^[[:space:]]*-[[:space:]]*"127\.0\.0\.1:\$\{DISCORD_BOT_ADMIN_PORT:-8081\}:8081"[[:space:]]*$' "$COMPOSE_FILE" \
    || fail "Shipped compose.yaml does not bind admin port 8081 to 127.0.0.1 only"
grep -Eq '^[[:space:]]*image:[[:space:]]*postgres:17-alpine[[:space:]]*$' "$COMPOSE_FILE" \
    || fail "Shipped compose.yaml does not pin postgres:17-alpine"

log "2. Scenario A: Fresh Compose stack, bootstrap, loopback binding, listener isolation, wizard, restart, and password reset"
PUBLIC_PORT="$(pick_free_port)"
ADMIN_PORT="$(pick_free_port)"
while [ "$ADMIN_PORT" = "$PUBLIC_PORT" ]; do
    ADMIN_PORT="$(pick_free_port)"
done

export DISCORD_BOT_IMAGE="$IMAGE_REF"
export DISCORD_BOT_PUBLIC_BIND="127.0.0.1"
export DISCORD_BOT_PUBLIC_PORT="$PUBLIC_PORT"
export DISCORD_BOT_ADMIN_PORT="$ADMIN_PORT"

docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" up -d

BOT_CID="$(docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" ps -q bot)"
BOOTSTRAP_CID="$(docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" ps -a -q db-bootstrap)"
[ -n "$BOT_CID" ] || fail "bot container not found"
[ -n "$BOOTSTRAP_CID" ] || fail "db-bootstrap container not found"

BOOTSTRAP_EXIT="$(docker inspect --format '{{.State.ExitCode}}' "$BOOTSTRAP_CID")"
[ "$BOOTSTRAP_EXIT" = "0" ] || fail "db-bootstrap exited with ${BOOTSTRAP_EXIT}"

wait_for_container_healthy "$BOT_CID" 120 || fail "bot container did not become healthy"

# Check effective host-port binding of private admin port 8081.
ADMIN_BINDINGS="$(docker inspect --format '{{range index .NetworkSettings.Ports "8081/tcp"}}{{.HostIp}}:{{.HostPort}} {{end}}' "$BOT_CID")"
echo "Effective 8081/tcp host bindings: ${ADMIN_BINDINGS}"
[ "$ADMIN_BINDINGS" = "127.0.0.1:${ADMIN_PORT} " ] \
    || fail "Expected admin port 8081 bound strictly to 127.0.0.1:${ADMIN_PORT}, got: ${ADMIN_BINDINGS}"

# Inspect generated database secret permissions, ownership, format, and fingerprint.
SECRET_VOLUME="${PROJECT_MAIN}_bootstrap_secrets"
APP_VOLUME="${PROJECT_MAIN}_app_data"
SECRET_INFO="$(docker run --rm --user 0:0 --entrypoint sh -v "${SECRET_VOLUME}:/secrets:ro" "$IMAGE_REF" -c '
    set -eu
    dir_stat=$(stat -c "%u:%g:%a" /secrets)
    file_stat=$(stat -c "%u:%g:%a" /secrets/db_password)
    len=$(wc -c < /secrets/db_password | tr -d " ")
    hash=$(sha256sum /secrets/db_password | awk "{print \$1}")
    printf "%s|%s|%s|%s\n" "$dir_stat" "$file_stat" "$len" "$hash"
')"
IFS='|' read -r DIR_STAT FILE_STAT SECRET_LEN SECRET_HASH <<< "$SECRET_INFO"
echo "Generated secret stats: dir=${DIR_STAT} file=${FILE_STAT} len=${SECRET_LEN}"
[ "$DIR_STAT" = "0:70:750" ] || fail "Unexpected secret dir stat: ${DIR_STAT}"
[ "$FILE_STAT" = "0:70:640" ] || fail "Unexpected secret file stat: ${FILE_STAT}"
[ "$SECRET_LEN" = "64" ] || fail "Expected 64-byte hex password, got ${SECRET_LEN}"

# Readiness, liveness, and listener isolation checks.
READINESS_BODY="$(curl -fsS "http://127.0.0.1:${PUBLIC_PORT}/actuator/health/readiness")"
echo "Readiness response: ${READINESS_BODY}"
python3 - "$READINESS_BODY" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data.get("status") == "UP", data
assert "components" not in data, data
PY

LIVENESS_BODY="$(curl -fsS "http://127.0.0.1:${PUBLIC_PORT}/actuator/health/liveness")"
python3 - "$LIVENESS_BODY" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data.get("status") == "UP", data
assert "components" not in data, data
PY

assert_http_code "http://127.0.0.1:${PUBLIC_PORT}/admin/" "404"
assert_http_code "http://127.0.0.1:${PUBLIC_PORT}/admin/api/session" "404"
assert_http_code "http://127.0.0.1:${PUBLIC_PORT}/admin/api/claim" "404"
assert_http_code "http://127.0.0.1:${PUBLIC_PORT}/admin/api/configuration" "404"
assert_http_code "http://127.0.0.1:${ADMIN_PORT}/actuator/health/readiness" "404"
assert_http_code "http://127.0.0.1:${ADMIN_PORT}/actuator/health/liveness" "404"
assert_http_code "http://127.0.0.1:${ADMIN_PORT}/dashboard/" "404"
assert_http_code "http://127.0.0.1:${ADMIN_PORT}/admin/" "200"

# Reverse-proxy forwarded HTTPS header check.
PROXY_HEADERS="$(curl -fsS -D - -o /dev/null -H "X-Forwarded-Proto: https" "http://127.0.0.1:${PUBLIC_PORT}/dashboard/api/session")"
printf '%s\n' "$PROXY_HEADERS" | grep -iq '^set-cookie:.*DISCORD_BOT_DASHBOARD_CSRF=.*;.*Secure' \
    || fail "Expected Secure CSRF cookie when X-Forwarded-Proto: https is forwarded from loopback"

# Complete private wizard local admin claim + save authenticated settings with no live providers.
SESSION_JSON="$(curl -fsS -c "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/session")"
CSRF_TOKEN="$(python3 - "$SESSION_JSON" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["claimAvailable"] is True, data
assert data["authenticated"] is False, data
print(data["csrfToken"])
PY
)"

CLAIM_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
    -H "X-CSRF-TOKEN: ${CSRF_TOKEN}" \
    --data-urlencode "username=release-admin" \
    --data-urlencode "password=initial-admin-passphrase-123" \
    "http://127.0.0.1:${ADMIN_PORT}/admin/api/claim")"
[ "$CLAIM_CODE" = "204" ] || fail "Expected 204 from /admin/api/claim, got ${CLAIM_CODE}"

AUTH_SESSION_JSON="$(curl -fsS -b "$COOKIE_JAR" -c "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/session")"
AUTH_CSRF="$(python3 - "$AUTH_SESSION_JSON" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["claimAvailable"] is False, data
assert data["authenticated"] is True, data
assert data["username"] == "release-admin", data
print(data["csrfToken"])
PY
)"

CONFIG_BEFORE="$(curl -fsS -b "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/configuration")"
python3 - "$CONFIG_BEFORE" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["setupStep"] == "SERVER", data
assert data["discord"]["botTokenConfigured"] is False, data
assert data["twitch"]["clientSecretConfigured"] is False, data
PY

SAVE_RESPONSE="$(curl -fsS -b "$COOKIE_JAR" -H "Content-Type: application/json" -H "X-CSRF-TOKEN: ${AUTH_CSRF}" \
    -d '{"publicUrl":"https://bot.example"}' \
    "http://127.0.0.1:${ADMIN_PORT}/admin/api/setup/deployment")"
python3 - "$SAVE_RESPONSE" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["publicUrl"] == "https://bot.example", data
assert data["setupStep"] == "PROVIDERS", data
PY

# Seed a user-owned optional Spring override file in app_data to verify bootstrap preserves it
# and Spring Boot loads optional:file:/var/lib/discord-bot/config/application.properties.
INITIAL_BOT_LOGS="$(docker logs "$BOT_CID" 2>&1)"
printf '%s\n' "$INITIAL_BOT_LOGS" | grep -Fq ':: Spring Boot ::' \
    || fail "Expected default Spring Boot banner on initial boot before external override"

docker run --rm --user 10001:10001 --entrypoint sh -v "${APP_VOLUME}:/var/lib/discord-bot" "$IMAGE_REF" -c '
    printf "# user override\nspring.main.banner-mode=off\n" > /var/lib/discord-bot/config/application.properties
'

log "3. Recreate Compose stack and verify password reuse, custom app config loading, and persisted DB state"
docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" down
docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" up -d

BOT_CID="$(docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" ps -q bot)"
wait_for_container_healthy "$BOT_CID" 120 || fail "recreated bot container did not become healthy"

SECRET_HASH_AFTER="$(docker run --rm --user 0:0 --entrypoint sh -v "${SECRET_VOLUME}:/secrets:ro" "$IMAGE_REF" -c '
    sha256sum /secrets/db_password | awk "{print \$1}"
')"
[ "$SECRET_HASH_AFTER" = "$SECRET_HASH" ] || fail "Database password changed across restart/recreation"

CUSTOM_CONFIG_AFTER="$(docker run --rm --user 10001:10001 --entrypoint sh -v "${APP_VOLUME}:/var/lib/discord-bot:ro" "$IMAGE_REF" -c '
    cat /var/lib/discord-bot/config/application.properties
')"
printf '%s\n' "$CUSTOM_CONFIG_AFTER" | grep -q 'spring.main.banner-mode=off' \
    || fail "User config file in app_data was modified or lost across recreation"
RECREATED_BOT_LOGS="$(docker logs "$BOT_CID" 2>&1)"
if printf '%s\n' "$RECREATED_BOT_LOGS" | grep -Fq ':: Spring Boot ::'; then
    fail "Expected /var/lib/discord-bot/config/application.properties to disable Spring Boot banner on recreated boot"
fi

rm -f "$COOKIE_JAR"
LOGIN_SESSION="$(curl -fsS -c "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/session")"
LOGIN_CSRF="$(python3 - "$LOGIN_SESSION" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["claimAvailable"] is False, data
assert data["authenticated"] is False, data
print(data["csrfToken"])
PY
)"

LOGIN_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
    -H "X-CSRF-TOKEN: ${LOGIN_CSRF}" \
    --data-urlencode "username=release-admin" \
    --data-urlencode "password=initial-admin-passphrase-123" \
    "http://127.0.0.1:${ADMIN_PORT}/admin/api/login")"
[ "$LOGIN_CODE" = "204" ] || fail "Expected 204 logging in after recreation, got ${LOGIN_CODE}"

CONFIG_AFTER="$(curl -fsS -b "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/configuration")"
python3 - "$CONFIG_AFTER" <<'PY'
import json, sys
data = json.loads(sys.argv[1])
assert data["publicUrl"] == "https://bot.example", data
assert data["setupStep"] == "PROVIDERS", data
PY

log "4. Exercise reset-local-admin inside running container using SPRING_DATASOURCE_PASSWORD_FILE"
python3 - "$BOT_CID" <<'PY'
import os, pty, select, subprocess, sys, time

container_id = sys.argv[1]
master, slave = pty.openpty()
proc = subprocess.Popen(
    ["docker", "exec", "-it", container_id, "discord-bot", "reset-local-admin"],
    stdin=slave,
    stdout=slave,
    stderr=slave,
    close_fds=True,
)
os.close(slave)

buf = b""
sent_first = False
sent_second = False
deadline = time.time() + 60
while time.time() < deadline:
    r, _, _ = select.select([master], [], [], 0.5)
    if r:
        try:
            chunk = os.read(master, 4096)
        except OSError:
            break
        if not chunk:
            break
        buf += chunk
        text = buf.decode("utf-8", errors="replace")
        if not sent_first and "New local administrator password:" in text:
            os.write(master, b"reset-admin-passphrase-456\n")
            sent_first = True
        if sent_first and not sent_second and "Confirm new password:" in text:
            os.write(master, b"reset-admin-passphrase-456\n")
            sent_second = True
    if not r and proc.poll() is not None:
        break

os.close(master)
rc = proc.wait(timeout=10)
output = buf.decode("utf-8", errors="replace")
print(output)
assert rc == 0, f"reset-local-admin exited {rc}"
assert "Local administrator password reset." in output, output
PY

# Old session must be invalidated and new password must authenticate cleanly.
assert_http_code "http://127.0.0.1:${ADMIN_PORT}/admin/api/configuration" "401"
OLD_SESSION_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/configuration")"
[ "$OLD_SESSION_CODE" = "401" ] || fail "Expected old session invalidated (401) after reset, got ${OLD_SESSION_CODE}"

rm -f "$COOKIE_JAR"
RESET_CSRF="$(curl -fsS -c "$COOKIE_JAR" "http://127.0.0.1:${ADMIN_PORT}/admin/api/session" | python3 -c 'import json,sys; print(json.load(sys.stdin)["csrfToken"])')"
OLD_LOGIN_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
    -H "X-CSRF-TOKEN: ${RESET_CSRF}" \
    --data-urlencode "username=release-admin" \
    --data-urlencode "password=initial-admin-passphrase-123" \
    "http://127.0.0.1:${ADMIN_PORT}/admin/api/login")"
[ "$OLD_LOGIN_CODE" = "401" ] || fail "Old password should fail (401) after reset, got ${OLD_LOGIN_CODE}"

NEW_LOGIN_CODE="$(curl -sS -o /dev/null -w '%{http_code}' -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
    -H "X-CSRF-TOKEN: ${RESET_CSRF}" \
    --data-urlencode "username=release-admin" \
    --data-urlencode "password=reset-admin-passphrase-456" \
    "http://127.0.0.1:${ADMIN_PORT}/admin/api/login")"
[ "$NEW_LOGIN_CODE" = "204" ] || fail "Reset password should authenticate (204), got ${NEW_LOGIN_CODE}"

docker compose -p "$PROJECT_MAIN" -f "$COMPOSE_FILE" down -v

log "5. Scenario B: Failed / partial bootstrap fail-fast checks"
FAIL_PUB_PORT="$(pick_free_port)"
FAIL_ADM_PORT="$(pick_free_port)"
while [ "$FAIL_ADM_PORT" = "$FAIL_PUB_PORT" ]; do
    FAIL_ADM_PORT="$(pick_free_port)"
done
export DISCORD_BOT_PUBLIC_PORT="$FAIL_PUB_PORT"
export DISCORD_BOT_ADMIN_PORT="$FAIL_ADM_PORT"

# 5a. Initialized PostgreSQL volume with deleted secret must fail fast and NOT regenerate a secret.
docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" up -d postgres
PG_FAIL_CID="$(docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" ps -q postgres)"
wait_for_container_healthy "$PG_FAIL_CID" 60 || fail "postgres did not initialize for failure test"
docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" down

FAIL_SECRET_VOL="${PROJECT_FAIL}_bootstrap_secrets"
docker run --rm --user 0:0 --entrypoint sh -v "${FAIL_SECRET_VOL}:/secrets" "$IMAGE_REF" -c 'rm -f /secrets/db_password'

if docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" up -d >/dev/null 2>&1; then
    fail "Compose stack unexpectedly succeeded with initialized PostgreSQL and missing db_password"
fi
REGEN_CHECK="$(docker run --rm --user 0:0 --entrypoint sh -v "${FAIL_SECRET_VOL}:/secrets:ro" "$IMAGE_REF" -c 'test -e /secrets/db_password && echo exists || echo missing')"
[ "$REGEN_CHECK" = "missing" ] || fail "db-bootstrap regenerated db_password against an initialized database"
docker compose -p "$PROJECT_FAIL" -f "$COMPOSE_FILE" down -v

# 5b. Leftover temp file in secret volume must fail fast.
docker volume create "${PROJECT_FAIL}_s" >/dev/null
docker volume create "${PROJECT_FAIL}_p" >/dev/null
docker volume create "${PROJECT_FAIL}_a" >/dev/null
docker run --rm --user 0:0 --entrypoint sh -v "${PROJECT_FAIL}_s:/secrets" "$IMAGE_REF" -c 'printf partial > /secrets/db_password.tmp.999'
if docker run --rm --user 0:0 --entrypoint /usr/local/bin/discord-bot-bootstrap \
    -v "${PROJECT_FAIL}_s:/run/discord-bot-secrets" \
    -v "${PROJECT_FAIL}_p:/var/lib/postgresql/data:ro" \
    -v "${PROJECT_FAIL}_a:/var/lib/discord-bot" \
    "$IMAGE_REF" >/dev/null 2>&1; then
    docker volume rm "${PROJECT_FAIL}_s" "${PROJECT_FAIL}_p" "${PROJECT_FAIL}_a" >/dev/null 2>&1 || true
    fail "db-bootstrap succeeded despite leftover partial temp file"
fi

# 5c. Empty secret file must fail fast.
docker run --rm --user 0:0 --entrypoint sh -v "${PROJECT_FAIL}_s:/secrets" "$IMAGE_REF" -c 'rm -f /secrets/db_password.tmp.999 && : > /secrets/db_password && chown 0:70 /secrets /secrets/db_password && chmod 0750 /secrets && chmod 0640 /secrets/db_password'
if docker run --rm --user 0:0 --entrypoint /usr/local/bin/discord-bot-bootstrap \
    -v "${PROJECT_FAIL}_s:/run/discord-bot-secrets" \
    -v "${PROJECT_FAIL}_p:/var/lib/postgresql/data:ro" \
    -v "${PROJECT_FAIL}_a:/var/lib/discord-bot" \
    "$IMAGE_REF" >/dev/null 2>&1; then
    docker volume rm "${PROJECT_FAIL}_s" "${PROJECT_FAIL}_p" "${PROJECT_FAIL}_a" >/dev/null 2>&1 || true
    fail "db-bootstrap succeeded despite empty db_password"
fi

# 5d. World-readable secret file (0644) and special-bit secret file (2640) must fail fast.
docker run --rm --user 0:0 --entrypoint sh -v "${PROJECT_FAIL}_s:/secrets" "$IMAGE_REF" -c 'printf "%s" "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" > /secrets/db_password && chown 0:70 /secrets /secrets/db_password && chmod 0750 /secrets && chmod 0644 /secrets/db_password'
if docker run --rm --user 0:0 --entrypoint /usr/local/bin/discord-bot-bootstrap \
    -v "${PROJECT_FAIL}_s:/run/discord-bot-secrets" \
    -v "${PROJECT_FAIL}_p:/var/lib/postgresql/data:ro" \
    -v "${PROJECT_FAIL}_a:/var/lib/discord-bot" \
    "$IMAGE_REF" >/dev/null 2>&1; then
    docker volume rm "${PROJECT_FAIL}_s" "${PROJECT_FAIL}_p" "${PROJECT_FAIL}_a" >/dev/null 2>&1 || true
    fail "db-bootstrap succeeded despite world-readable db_password (0644)"
fi
docker run --rm --user 0:0 --entrypoint sh -v "${PROJECT_FAIL}_s:/secrets" "$IMAGE_REF" -c 'chmod 2640 /secrets/db_password'
if docker run --rm --user 0:0 --entrypoint /usr/local/bin/discord-bot-bootstrap \
    -v "${PROJECT_FAIL}_s:/run/discord-bot-secrets" \
    -v "${PROJECT_FAIL}_p:/var/lib/postgresql/data:ro" \
    -v "${PROJECT_FAIL}_a:/var/lib/discord-bot" \
    "$IMAGE_REF" >/dev/null 2>&1; then
    docker volume rm "${PROJECT_FAIL}_s" "${PROJECT_FAIL}_p" "${PROJECT_FAIL}_a" >/dev/null 2>&1 || true
    fail "db-bootstrap succeeded despite setgid bit on db_password (2640)"
fi
docker volume rm "${PROJECT_FAIL}_s" "${PROJECT_FAIL}_p" "${PROJECT_FAIL}_a" >/dev/null

log "6. Scenario C: docker run against pre-existing PostgreSQL (env password, password file, and conflict rejection)"
docker network create "$DOCKER_RUN_NET" >/dev/null
docker volume create "$DOCKER_RUN_VOL" >/dev/null

EXISTING_PG_PW="existing-external-pg-password-9876"
docker run -d \
    --name "$DOCKER_RUN_PG" \
    --network "$DOCKER_RUN_NET" \
    --tmpfs /var/lib/postgresql/data:rw \
    -e POSTGRES_DB=existing_bot_db \
    -e POSTGRES_USER=existing_bot_user \
    -e "POSTGRES_PASSWORD=${EXISTING_PG_PW}" \
    postgres:17-alpine >/dev/null

for ((i = 1; i <= 60; i++)); do
    if docker exec "$DOCKER_RUN_PG" pg_isready -h 127.0.0.1 -U existing_bot_user -d existing_bot_db >/dev/null 2>&1 \
        && docker exec -e "PGPASSWORD=${EXISTING_PG_PW}" "$DOCKER_RUN_PG" psql -h 127.0.0.1 -U existing_bot_user -d existing_bot_db -c 'SELECT 1' >/dev/null 2>&1; then
        break
    fi
    sleep 0.5
done
if ! docker exec -e "PGPASSWORD=${EXISTING_PG_PW}" "$DOCKER_RUN_PG" psql -h 127.0.0.1 -U existing_bot_user -d existing_bot_db -c 'SELECT 1' >/dev/null 2>&1; then
    docker logs "$DOCKER_RUN_PG" >&2 || true
    fail "Pre-existing PostgreSQL container did not become ready"
fi

RUN_PUB_PORT="$(pick_free_port)"
RUN_ADM_PORT="$(pick_free_port)"
while [ "$RUN_ADM_PORT" = "$RUN_PUB_PORT" ]; do
    RUN_ADM_PORT="$(pick_free_port)"
done

# 6a. docker run with direct SPRING_DATASOURCE_PASSWORD.
docker run -d \
    --name "$DOCKER_RUN_BOT" \
    --network "$DOCKER_RUN_NET" \
    --security-opt no-new-privileges:true \
    -p "127.0.0.1:${RUN_PUB_PORT}:8080" \
    -p "127.0.0.1:${RUN_ADM_PORT}:8081" \
    -v "${DOCKER_RUN_VOL}:/var/lib/discord-bot" \
    -e "SPRING_DATASOURCE_URL=jdbc:postgresql://${DOCKER_RUN_PG}:5432/existing_bot_db" \
    -e "SPRING_DATASOURCE_USERNAME=existing_bot_user" \
    -e "SPRING_DATASOURCE_PASSWORD=${EXISTING_PG_PW}" \
    "$IMAGE_REF" >/dev/null

wait_for_http_up "http://127.0.0.1:${RUN_PUB_PORT}/actuator/health/readiness" 120 \
    || { docker logs "$DOCKER_RUN_BOT" >&2 || true; fail "docker run (env password) did not become ready"; }
assert_http_code "http://127.0.0.1:${RUN_ADM_PORT}/admin/api/session" "200"
assert_http_code "http://127.0.0.1:${RUN_PUB_PORT}/admin/api/session" "404"
docker rm -f "$DOCKER_RUN_BOT" >/dev/null

# 6b. docker run with SPRING_DATASOURCE_PASSWORD_FILE.
PW_FILE_DIR="${WORK_DIR}/ext-secret"
mkdir -p "$PW_FILE_DIR"
printf '%s\n' "$EXISTING_PG_PW" > "${PW_FILE_DIR}/db_password"
chmod 0644 "${PW_FILE_DIR}/db_password"

docker run -d \
    --name "${DOCKER_RUN_BOT}-file" \
    --network "$DOCKER_RUN_NET" \
    --security-opt no-new-privileges:true \
    -p "127.0.0.1:${RUN_PUB_PORT}:8080" \
    -p "127.0.0.1:${RUN_ADM_PORT}:8081" \
    -v "${DOCKER_RUN_VOL}:/var/lib/discord-bot" \
    -v "${PW_FILE_DIR}/db_password:/run/secrets/db_password:ro" \
    -e "SPRING_DATASOURCE_URL=jdbc:postgresql://${DOCKER_RUN_PG}:5432/existing_bot_db" \
    -e "SPRING_DATASOURCE_USERNAME=existing_bot_user" \
    -e "SPRING_DATASOURCE_PASSWORD_FILE=/run/secrets/db_password" \
    "$IMAGE_REF" >/dev/null

wait_for_http_up "http://127.0.0.1:${RUN_PUB_PORT}/actuator/health/readiness" 120 \
    || { docker logs "${DOCKER_RUN_BOT}-file" >&2 || true; fail "docker run (password file) did not become ready"; }
assert_http_code "http://127.0.0.1:${RUN_ADM_PORT}/admin/api/session" "200"
docker rm -f "${DOCKER_RUN_BOT}-file" >/dev/null

# 6c. docker run with BOTH SPRING_DATASOURCE_PASSWORD and SPRING_DATASOURCE_PASSWORD_FILE must fail fast.
if docker run --rm \
    --name "${DOCKER_RUN_BOT}-conflict" \
    --network "$DOCKER_RUN_NET" \
    -v "${PW_FILE_DIR}/db_password:/run/secrets/db_password:ro" \
    -e "SPRING_DATASOURCE_URL=jdbc:postgresql://${DOCKER_RUN_PG}:5432/existing_bot_db" \
    -e "SPRING_DATASOURCE_USERNAME=existing_bot_user" \
    -e "SPRING_DATASOURCE_PASSWORD=${EXISTING_PG_PW}" \
    -e "SPRING_DATASOURCE_PASSWORD_FILE=/run/secrets/db_password" \
    "$IMAGE_REF" >/dev/null 2>&1; then
    fail "docker run unexpectedly started when both SPRING_DATASOURCE_PASSWORD and SPRING_DATASOURCE_PASSWORD_FILE were set"
fi

log "ALL CONTAINER RELEASE VERIFICATION SCENARIOS PASSED"
