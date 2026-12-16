#!/usr/bin/env bash
set -euo pipefail
umask 077
if [[ $# -ne 1 ]]; then
    printf '%s\n' 'Usage: scripts/labpool-db-backup.sh /path/to/new-backup.dump' >&2
    exit 2
fi

output=$(realpath -m -- "$1")
cd "$(dirname "$0")/.."
temporary=$(mktemp -- "$(dirname -- "$output")/.labpool-backup.XXXXXX")
trap 'rm -f -- "$temporary"' EXIT
docker compose exec -T db pg_dump --format=custom --no-owner --no-acl --username=labpool labpool > "$temporary"
test -s "$temporary"
ln -T -- "$temporary" "$output"
printf 'Backup created: %s\n' "$output"
