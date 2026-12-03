#!/bin/sh
set -eu
umask 077

script_dir=$(CDPATH= cd -P "$(dirname "$0")" && pwd)
repo_dir=$(CDPATH= cd -P "$script_dir/../.." && pwd)
target="$repo_dir/.env"

fail() {
    printf '%s\n' 'Cannot initialize .env; existing paths and settings were preserved.' >&2
    exit 1
}

keep_existing() {
    [ ! -L "$target" ] && [ -f "$target" ] || fail
    printf '%s\n' 'Kept existing .env'
    exit 0
}

if [ -e "$target" ] || [ -L "$target" ]; then
    keep_existing
fi

random_hex() {
    raw=$(od -An -N32 -tx1 /dev/urandom) || return 1
    hex=$(printf '%s' "$raw" | tr -d '[:space:]') || return 1
    [ "${#hex}" -eq 64 ] || return 1
    case "$hex" in *[!0123456789abcdef]*) return 1 ;; esac
    printf '%s' "$hex"
}

mysql_root_password=$(random_hex) || fail
mysql_password=$(random_hex) || fail
rabbitmq_password=$(random_hex) || fail

temporary=$(mktemp "$repo_dir/.env-init.XXXXXXXXXX") || fail
trap 'rm -f "$temporary"' 0
trap 'exit 1' HUP INT TERM

# mktemp reserves a private file before cleanup is registered.
if ! (
    {
        printf '%s\n' '# Generated locally. Keep this file private and outside Git.'
        printf '%s\n' 'MYSQL_DATABASE=crawler' 'MYSQL_USER=crawler'
        printf 'MYSQL_ROOT_PASSWORD=%s\n' "$mysql_root_password"
        printf 'MYSQL_PASSWORD=%s\n' "$mysql_password"
        printf '%s\n' 'RABBITMQ_USER=crawler' 'RABBITMQ_VHOST=crawler'
        printf 'RABBITMQ_PASSWORD=%s\n' "$rabbitmq_password"
        printf '%s\n' 'CRAWLER_BIND_IP=0.0.0.0' 'CRAWLER_HTTP_PORT=8080'
    } > "$temporary"
); then
    fail
fi

# A hard link publishes the complete file atomically and cannot replace .env.
if ln "$temporary" "$target" 2>/dev/null; then
    printf '%s\n' 'Created .env with independent random passwords'
else
    keep_existing
fi
