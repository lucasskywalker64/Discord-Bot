#!/bin/sh
set -eu

SECRET_DIR="${DISCORD_BOT_SECRET_DIR:-/run/discord-bot-secrets}"
SECRET_NAME="${DISCORD_BOT_SECRET_NAME:-db_password}"
SECRET_FILE="${SECRET_DIR}/${SECRET_NAME}"
PGDATA_DIR="${DISCORD_BOT_PGDATA_DIR:-/var/lib/postgresql/data}"
APP_DATA_DIR="${DISCORD_BOT_APP_DATA_DIR:-/var/lib/discord-bot}"
APP_UID="${DISCORD_BOT_APP_UID:-10001}"
APP_GID="${DISCORD_BOT_APP_GID:-10001}"
SECRET_GROUP_GID="${DISCORD_BOT_SECRET_GROUP_GID:-70}"
MAX_SECRET_BYTES=4096

fail() {
    printf 'discord-bot-bootstrap: error: %s\n' "$1" >&2
    exit 1
}

info() {
    printf 'discord-bot-bootstrap: %s\n' "$1"
}

if [ "$(id -u)" -ne 0 ]; then
    fail "bootstrap must run as root to enforce secret and volume ownership"
fi

case "$SECRET_NAME" in
    ""|*"/"*|"."|"..")
        fail "invalid secret filename: $SECRET_NAME"
        ;;
esac

for dir in "$SECRET_DIR" "$PGDATA_DIR" "$APP_DATA_DIR"; do
    if [ -L "$dir" ]; then
        fail "refusing to use symlink directory: $dir"
    fi
    if [ ! -d "$dir" ]; then
        fail "required directory does not exist: $dir"
    fi
done

# Reject unexpected or partial-bootstrap artifacts in the secret directory.
unexpected_secret_entries=$(find "$SECRET_DIR" -mindepth 1 -maxdepth 1 \
    ! -name lost+found \
    ! -name "$SECRET_NAME")
if [ -n "$unexpected_secret_entries" ]; then
    fail "partial or unexpected entries found in ${SECRET_DIR}; inspect and resolve before starting"
fi

pg_entries=$(find "$PGDATA_DIR" -mindepth 1 -maxdepth 1 ! -name lost+found)
if [ -n "$pg_entries" ]; then
    pg_initialized=1
else
    pg_initialized=0
fi

if [ -L "$SECRET_FILE" ]; then
    fail "database secret path is a symlink (${SECRET_FILE}); refusing to use or replace it"
fi

if [ -e "$SECRET_FILE" ]; then
    if [ ! -f "$SECRET_FILE" ]; then
        fail "database secret path is not a regular file (${SECRET_FILE}); refusing to replace it"
    fi

    file_size=$(stat -c '%s' "$SECRET_FILE")
    if [ "$file_size" -le 0 ] || [ "$file_size" -gt "$MAX_SECRET_BYTES" ]; then
        fail "existing database secret file has invalid size (${file_size} bytes); refusing to regenerate"
    fi

    non_nul_bytes=$(tr -d '\0' < "$SECRET_FILE" | wc -c)
    if [ "$non_nul_bytes" -ne "$file_size" ]; then
        fail "existing database secret file contains NUL bytes; refusing to regenerate"
    fi

    raw_secret=$(cat "$SECRET_FILE")
    while :; do
        case "$raw_secret" in
            *"$(printf '\r')")
                raw_secret="${raw_secret%?}"
                ;;
            *)
                break
                ;;
        esac
    done

    stripped_ws=$(printf '%s' "$raw_secret" | tr -d ' \t\r\n')
    stripped_nl=$(printf '%s' "$raw_secret" | tr -d '\r\n')
    if [ -z "$stripped_ws" ] || [ "$stripped_nl" != "$raw_secret" ]; then
        fail "existing database secret file is empty or multi-line; refusing to regenerate"
    fi

    dir_owner=$(stat -c '%u' "$SECRET_DIR")
    dir_group=$(stat -c '%g' "$SECRET_DIR")
    dir_mode=$(stat -c '%a' "$SECRET_DIR")
    dir_special=$(( (0$dir_mode >> 9) & 7 ))
    dir_world=$(( 0$dir_mode & 7 ))
    dir_group_bits=$(( (0$dir_mode >> 3) & 7 ))
    if [ "$dir_owner" -ne 0 ] || [ "$dir_group" -ne "$SECRET_GROUP_GID" ] \
        || [ "$dir_special" -ne 0 ] || [ "$dir_world" -ne 0 ] \
        || [ $(( dir_group_bits & 2 )) -ne 0 ] || [ $(( dir_group_bits & 5 )) -ne 5 ]; then
        fail "existing secret directory ${SECRET_DIR} has unexpected ownership/mode (${dir_owner}:${dir_group} ${dir_mode}); expected 0:${SECRET_GROUP_GID} with restricted group read/exec and no world or special bits"
    fi

    file_owner=$(stat -c '%u' "$SECRET_FILE")
    file_group=$(stat -c '%g' "$SECRET_FILE")
    file_mode=$(stat -c '%a' "$SECRET_FILE")
    file_special=$(( (0$file_mode >> 9) & 7 ))
    file_world=$(( 0$file_mode & 7 ))
    file_group_bits=$(( (0$file_mode >> 3) & 7 ))
    if [ "$file_owner" -ne 0 ] || [ "$file_group" -ne "$SECRET_GROUP_GID" ] \
        || [ "$file_special" -ne 0 ] || [ "$file_world" -ne 0 ] \
        || [ $(( file_group_bits & 2 )) -ne 0 ] || [ $(( file_group_bits & 4 )) -ne 4 ]; then
        fail "existing database secret file ${SECRET_FILE} has unexpected ownership/mode (${file_owner}:${file_group} ${file_mode}); expected 0:${SECRET_GROUP_GID} with restricted group read and no world or special bits"
    fi

    info "preserving existing database secret at ${SECRET_FILE}"
else
    if [ "$pg_initialized" -ne 0 ]; then
        fail "PostgreSQL data directory (${PGDATA_DIR}) is already initialized, but ${SECRET_FILE} is missing; refusing to generate a mismatched password"
    fi

    umask 077
    chown "0:${SECRET_GROUP_GID}" "$SECRET_DIR"
    chmod 0750 "$SECRET_DIR"

    generated_secret=$(dd if=/dev/urandom bs=32 count=1 2>/dev/null | od -An -tx1 | tr -d ' \t\r\n')
    if [ "${#generated_secret}" -ne 64 ]; then
        fail "failed to generate 256-bit random database password"
    fi
    case "$generated_secret" in
        *[!0-9a-f]*)
            fail "generated database password failed format verification"
            ;;
    esac

    tmp_file="${SECRET_FILE}.tmp.$$"
    printf '%s' "$generated_secret" > "$tmp_file"
    chown "0:${SECRET_GROUP_GID}" "$tmp_file"
    chmod 0640 "$tmp_file"
    sync

    # Use hard link + unlink so we never overwrite a concurrently created secret file.
    if ! ln "$tmp_file" "$SECRET_FILE"; then
        rm -f "$tmp_file"
        fail "failed to atomically install ${SECRET_FILE}; refusing to overwrite existing file"
    fi
    rm -f "$tmp_file"
    sync

    info "generated new database secret at ${SECRET_FILE}"
fi

app_entries=$(find "$APP_DATA_DIR" -mindepth 1 -maxdepth 1 ! -name lost+found)
if [ -z "$app_entries" ]; then
    mkdir -p "${APP_DATA_DIR}/config"
    chown -R "${APP_UID}:${APP_GID}" "$APP_DATA_DIR"
    chmod 0750 "$APP_DATA_DIR" "${APP_DATA_DIR}/config"
    info "initialized persistent app storage at ${APP_DATA_DIR}"
else
    info "preserving existing persistent app storage at ${APP_DATA_DIR}"
fi
