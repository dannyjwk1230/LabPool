#!/usr/bin/env bash
set -euo pipefail
umask 077

root=$(cd "$(dirname "$0")/.." && pwd -P)
run="$root/run"
secrets="$root/secrets"
pid_file="$run/app.pid"
login_url=http://127.0.0.1:60000/login
mkdir -p "$run"
exec 9>"$run/control.lock"
flock 9

owned_process() {
    [[ -f "$pid_file" ]] || return 1
    pid=$(<"$pid_file")
    [[ "$pid" =~ ^[1-9][0-9]+$ && -r "/proc/$pid/cmdline" ]] || return 1
    awk -v RS='\0' -v prefix="$root/releases/labpool-" '
        index($0, prefix) == 1 && $0 ~ /\.jar$/ { found = 1 }
        END { exit !found }
    ' "/proc/$pid/cmdline"
}

case ${1:-} in
    start|verify)
        mode=$1
        if owned_process || [[ -n "$(ss -H -ltn 'sport = :60000')" ]]; then
            printf '%s\n' 'Port 60000 is already in use.' >&2
            exit 1
        fi
        release=$(<"$run/release")
        [[ "$release" =~ ^labpool-[a-f0-9]{64}\.jar$ ]]
        jar="$root/releases/$release"
        test -r "$jar"
        java_bin=$(<"$run/java-path")
        test -x "$java_bin"
        unset LABPOOL_DEMO_PASSWORD LABPOOL_ADMIN_PASSWORD
        export LABPOOL_DB_SCHEMA=labpool
        if [[ "$mode" = verify ]]; then
            LABPOOL_DB_SCHEMA=$(<"$secrets/verify-schema")
            [[ "$LABPOOL_DB_SCHEMA" =~ ^labpool_verify_[a-f0-9]{12}$ ]]
            export LABPOOL_DEMO_PASSWORD
            LABPOOL_DEMO_PASSWORD=$(<"$secrets/verify-password")
        else
            export LABPOOL_ADMIN_PASSWORD
            LABPOOL_ADMIN_PASSWORD=$(<"$secrets/admin-password")
        fi
        export LABPOOL_DB_USER
        LABPOOL_DB_USER=$(id -un)
        export LABPOOL_DB_URL="jdbc:postgresql://127.0.0.1:5433/$LABPOOL_DB_USER?currentSchema=$LABPOOL_DB_SCHEMA"
        export LABPOOL_DB_PASSWORD LABPOOL_WORKER_TOKEN LABPOOL_KEY_SECRET
        LABPOOL_DB_PASSWORD=$(<"$secrets/db-password")
        LABPOOL_WORKER_TOKEN=$(<"$secrets/worker-token")
        LABPOOL_KEY_SECRET=$(<"$secrets/key-secret")
        export LABPOOL_BIND=127.0.0.1 PORT=60000 LABPOOL_PROVIDER=proxmox
        nohup "$java_bin" -Xmx384m -jar "$jar" 9>&- </dev/null >>"$run/app.$mode.log" 2>&1 &
        printf '%s\n' "$!" >"$pid_file"
        for attempt in {1..25}; do
            if curl --fail --silent --max-time 2 -o /dev/null "$login_url"; then
                printf 'LabPool started in mode %s on 127.0.0.1:60000.\n' "$mode"
                exit 0
            fi
            owned_process || break
            sleep 1
        done
        printf 'Startup failed. See %s.\n' "$run/app.$mode.log" >&2
        exit 1
        ;;
    stop)
        if owned_process; then
            kill -TERM -- "$pid"
            for attempt in {1..16}; do
                owned_process || break
                sleep 1
            done
            if owned_process; then
                printf '%s\n' 'LabPool is still stopping.' >&2
                exit 1
            fi
        fi
        printf '%s\n' 'LabPool is stopped.'
        ;;
    status)
        owned_process
        curl --fail --silent --max-time 3 -o /dev/null "$login_url"
        printf 'LabPool is running (PID %s).\n' "$pid"
        ;;
    *)
        printf '%s\n' 'Usage: labpool {start|verify|stop|status}' >&2
        exit 2
        ;;
esac
