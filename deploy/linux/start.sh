#!/bin/sh
# Foreground launcher for an extracted, already-compiled Linux server release.
set -eu

if [ "$#" -gt 2 ]; then
    printf '%s\n' 'Usage: sh deploy/linux/start.sh [HTTP_PORT] [WS_PORT]' >&2
    exit 2
fi

http_port=${1:-8080}
ws_port=${2:-8081}
for candidate_port in "$http_port" "$ws_port"; do
    case "$candidate_port" in
        ''|*[!0-9]*) printf '%s\n' 'Ports must be integers from 1 to 65535.' >&2; exit 2 ;;
    esac
    if [ "${#candidate_port}" -gt 5 ] || [ "$candidate_port" -lt 1 ] || [ "$candidate_port" -gt 65535 ]; then
        printf '%s\n' 'Ports must be integers from 1 to 65535.' >&2
        exit 2
    fi
done
if [ "$http_port" -eq "$ws_port" ]; then
    printf '%s\n' 'HTTP and WebSocket ports must differ.' >&2
    exit 2
fi

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
release_root=$(CDPATH= cd -- "$script_dir/../.." && pwd -P)
cd "$release_root/backend"

if ! command -v java >/dev/null 2>&1; then
    printf '%s\n' 'Java 17 is required. Install a JRE/JDK 17 before starting.' >&2
    exit 1
fi
if [ ! -r out/App.class ] || [ ! -d api ] || [ ! -r ../frontend/dist/index.html ] || [ ! -r ../shared/script-sdk.json ]; then
    printf '%s\n' 'Incomplete release: compiled classes, API source filenames, UI and shared SDK are required.' >&2
    exit 1
fi
if [ ! -r data/db.json ] || [ ! -w data ]; then
    printf '%s\n' 'Provide readable backend/data/db.json and a writable backend/data directory before starting.' >&2
    exit 1
fi

exec java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 \
    -Duser.timezone=Asia/Shanghai -cp out App "$http_port" "$ws_port"
