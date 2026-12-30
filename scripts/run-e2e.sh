#!/usr/bin/env bash
set -euo pipefail

# Boots a packaged Discord-Bot JAR against ephemeral PostgreSQL 17 with isolated
# public and private admin listeners, runs the committed Playwright smoke suite,
# and tears down both processes cleanly.
#
# Usage:
#   ./scripts/run-e2e.sh [path/to/discord-bot.jar]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAR="${1:-}"
if [ -z "$JAR" ]; then
  set -- target/DiscordBot-*.jar
  if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "Expected a single JAR in target/DiscordBot-*.jar (or pass JAR path as \$1)" >&2
    exit 1
  fi
  JAR="$1"
fi

pick_port() {
  python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()'
}

PUBLIC_PORT="$(pick_port)"
ADMIN_PORT="$(pick_port)"
while [ "$ADMIN_PORT" = "$PUBLIC_PORT" ]; do
  ADMIN_PORT="$(pick_port)"
done

PG_CID=""
APP_PID=""
LOG_FILE="$(mktemp -t discord-bot-e2e-XXXXXX.log)"

cleanup() {
  if [ -n "$APP_PID" ]; then
    kill "$APP_PID" 2>/dev/null || true
    wait "$APP_PID" 2>/dev/null || true
  fi
  if [ -n "$PG_CID" ]; then
    docker rm -f "$PG_CID" >/dev/null 2>&1 || true
  fi
  rm -f "$LOG_FILE"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

PG_CID="$(docker run -d --rm --tmpfs /var/lib/postgresql/data:rw \
  -p 127.0.0.1:0:5432 \
  -e POSTGRES_DB=discord_bot_e2e \
  -e POSTGRES_USER=discord_e2e \
  -e POSTGRES_PASSWORD=discord_e2e \
  postgres:17-alpine)"

PG_PORT="$(docker port "$PG_CID" 5432/tcp | awk -F: '{print $NF}')"
for ((i = 0; i < 60; i++)); do
  docker exec "$PG_CID" pg_isready -h 127.0.0.1 -p 5432 -U discord_e2e -d discord_bot_e2e >/dev/null 2>&1 && break
  sleep 0.5
done
docker exec "$PG_CID" pg_isready -h 127.0.0.1 -p 5432 -U discord_e2e -d discord_bot_e2e >/dev/null 2>&1

SERVER_ADDRESS=127.0.0.1 \
SERVER_PORT="$PUBLIC_PORT" \
INSTALLATION_ADMIN_ADDRESS=127.0.0.1 \
INSTALLATION_ADMIN_PORT="$ADMIN_PORT" \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${PG_PORT}/discord_bot_e2e" \
SPRING_DATASOURCE_USERNAME=discord_e2e \
SPRING_DATASOURCE_PASSWORD=discord_e2e \
java -jar "$JAR" >"$LOG_FILE" 2>&1 &
APP_PID=$!

READY=0
for ((i = 0; i < 120; i++)); do
  if curl -sf "http://127.0.0.1:${PUBLIC_PORT}/actuator/health/readiness" | grep -q '"UP"'; then
    READY=1
    break
  fi
  if ! kill -0 "$APP_PID" 2>/dev/null; then
    tail -n 60 "$LOG_FILE" >&2
    exit 1
  fi
  sleep 0.5
done
if [ "$READY" -ne 1 ]; then
  echo "Discord-Bot did not become ready in time" >&2
  tail -n 60 "$LOG_FILE" >&2
  exit 1
fi

cd "$ROOT_DIR/e2e"
if [ ! -d node_modules ]; then
  npm ci --no-audit --no-fund
fi
E2E_PUBLIC_URL="http://127.0.0.1:${PUBLIC_PORT}" \
E2E_ADMIN_URL="http://127.0.0.1:${ADMIN_PORT}" \
npm test
