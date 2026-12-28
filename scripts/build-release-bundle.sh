#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 <version> <output-dir>" >&2
    exit 1
fi

VERSION="$1"
OUT_DIR="$2"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEPLOY_DIR="${REPO_ROOT}/deploy"

if [ ! -d "$DEPLOY_DIR" ]; then
    echo "Missing deploy directory: $DEPLOY_DIR" >&2
    exit 1
fi

for required in compose.yaml .env.example README.md; do
    if [ ! -f "${DEPLOY_DIR}/${required}" ]; then
        echo "Missing required release bundle file: ${DEPLOY_DIR}/${required}" >&2
        exit 1
    fi
done

if [ -e "${DEPLOY_DIR}/setup.sh" ] || [ -e "${REPO_ROOT}/setup.sh" ]; then
    echo "Refusing to ship setup.sh in release bundle or repository root." >&2
    exit 1
fi

if ! grep -Eq '^[[:space:]]*-[[:space:]]*"127\.0\.0\.1:\$\{DISCORD_BOT_ADMIN_PORT:-8081\}:8081"[[:space:]]*$' "${DEPLOY_DIR}/compose.yaml"; then
    echo "compose.yaml must bind the private admin port (8081) to host loopback (127.0.0.1) only." >&2
    exit 1
fi

if ! grep -Eq '^[[:space:]]*image:[[:space:]]*postgres:17-alpine[[:space:]]*$' "${DEPLOY_DIR}/compose.yaml"; then
    echo "compose.yaml must pin PostgreSQL to postgres:17-alpine." >&2
    exit 1
fi

mkdir -p "$OUT_DIR"
STAGE_DIR="$(mktemp -d)"
trap 'rm -rf "$STAGE_DIR"' EXIT

BUNDLE_ROOT="discord-bot-${VERSION}-deploy"
mkdir -p "${STAGE_DIR}/${BUNDLE_ROOT}"
cp "${DEPLOY_DIR}/compose.yaml" "${DEPLOY_DIR}/.env.example" "${DEPLOY_DIR}/README.md" "${STAGE_DIR}/${BUNDLE_ROOT}/"

ARCHIVE_NAME="${BUNDLE_ROOT}.tar.gz"
ARCHIVE_PATH="$(cd "$OUT_DIR" && pwd)/${ARCHIVE_NAME}"

tar --sort=name --owner=0 --group=0 --numeric-owner --mtime='UTC 1970-01-01' \
    -C "$STAGE_DIR" -cf - "$BUNDLE_ROOT" | gzip -n > "$ARCHIVE_PATH"

if tar -tzf "$ARCHIVE_PATH" | grep -q 'setup\.sh'; then
    echo "Archive unexpectedly contains setup.sh" >&2
    exit 1
fi

(
    cd "$OUT_DIR"
    sha256sum "$ARCHIVE_NAME" > SHA256SUMS.txt
    sha256sum -c SHA256SUMS.txt
)

echo "Built release bundle: ${ARCHIVE_PATH}"
