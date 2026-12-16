#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 || ! -f "$1" || ! "$2" =~ ^labpool_restore_[a-z0-9_]{1,40}$ ]]; then
    printf '%s\n' 'Usage: scripts/labpool-db-restore.sh /path/to/backup.dump labpool_restore_YYYYMMDD' >&2
    exit 2
fi

input=$(realpath -- "$1")
target=$2
cd "$(dirname "$0")/.."

docker compose exec -T db pg_restore --list < "$input" > /dev/null
docker compose exec -T db createdb --username=labpool -- "$target"
docker compose exec -T db pg_restore --username=labpool --dbname="$target" \
    --single-transaction --no-owner --no-acl < "$input"
printf 'Restored into the new database: %s\n' "$target"
