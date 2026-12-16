#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
test ! -L secrets
mkdir -p secrets
chmod 700 secrets

for file in db-password key-secret admin-password; do
    test ! -L "secrets/$file"
    if [[ ! -e "secrets/$file" ]]; then
        set -o noclobber
        if [[ "$file" = key-secret ]]; then
            openssl rand -base64 32 > "secrets/$file"
        else
            openssl rand -hex 24 > "secrets/$file"
        fi
        set +o noclobber
    fi
    test -s "secrets/$file"
    chmod 444 "secrets/$file"
done
printf '%s\n' 'Secrets ready. The initial administrator password is in secrets/admin-password.'
